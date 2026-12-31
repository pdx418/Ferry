package com.lsdlite.bt

import android.content.Context
import android.net.Uri
import android.util.Log
import com.lsdlite.mime.MimeTypes
import com.lsdlite.model.PickedFile
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.realtime.RealtimeStore
import com.lsdlite.receive.ReceiveServer
import com.lsdlite.receive.Saver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 蓝牙传输的一个文件状态。 */
data class BtFileProgress(
    val name: String,
    val size: Long,
    val sent: Long = 0,
    val done: Boolean = false,
    val failed: Boolean = false,
)

/** 蓝牙整体传输状态。 */
data class BtTransfer(
    val direction: Direction,
    val peerAlias: String,
    val files: List<BtFileProgress>,
    val currentIndex: Int = 0,
    val phase: String = "准备中",
    val done: Boolean = false,
    val failed: Boolean = false,
) {
    enum class Direction { SEND, RECEIVE }

    val total: Long get() = files.sumOf { it.size }
    val transferred: Long get() = files.sumOf { it.sent }

    val current: BtFileProgress? get() = files.getOrNull(currentIndex)

    val fraction: Float
        get() {
            val t = total
            return if (t <= 0) 0f else (transferred.toFloat() / t).coerceIn(0f, 1f)
        }

    val fileCount: Int get() = files.size
}

/** 别人通过蓝牙发来的、等我们点接受的请求。 */
data class BtIncoming(
    val sessionId: String,
    val senderAlias: String,
    val files: List<BtFileEntry>,
) {
    val totalBytes: Long get() = files.sumOf { it.size }
    val fileCount: Int get() = files.size
}

/**
 * 蓝牙通道上的文件收发。
 *
 * 和 [com.lsdlite.receive.ReceiveServer] 完全独立：那条走 LocalSend 协议
 * （HTTP over TLS），这条走自定义帧协议。两者唯一共享的是「落盘怎么写」——
 * 都用 [Saver]，所以收到的文件落在同一个「下载/LocalSendLite」目录里。
 *
 * ## 线程模型（这里有个必须守住的约束）
 *
 * **整条连接只有一个读者。** RFCOMM 是单条字节流，如果两个线程同时
 * `read()`，帧边界会错位、数据会丢。所以：
 *
 * - 一条专用的 reader 线程负责 [BtChannel.receive]，把帧塞进 [frames] 队列；
 * - 所有业务逻辑（等 ACCEPT、收 DATA、发送）都从 [frames] 里 `take()`。
 *
 * 曾经写成「接收循环自己读、发文件时另一个函数也读」，那样两边会抢流，
 * 表现为随机丢帧和「等待对方接受」永远等不到。
 */
object BtEngine {

    private const val TAG = "FerryBt"

    /** 进度推进的节流粒度。蓝牙慢，64KB 一次已经比界面刷新快得多。 */
    private const val PROGRESS_STEP = 64 * 1024L

    /**
     * 每发这么多字节主动 flush 一次。
     *
     * ★ 实测教训：这个值调大是**反效果**。
     *
     * 原来是每 256 KB flush，25 MB 文件跑出 57 KB/s（429.8 秒）。
     * 原因是 RFCOMM 是带流控的：接收端要确认才能继续，攒着不刷会让
     * ACK 往返被串行化，流水线被打断。
     *
     * 改成每 64 KB 刷一次，配合 4 KB 的块，让数据尽快推出去。
     * 刷得勤的代价（系统调用）远小于流控停顿的代价。
     */
    private const val FLUSH_EVERY = 64 * 1024L

    /**
     * 收到 DONE 之后，为补齐尾部数据最多再等这么久。
     *
     * 蓝牙没有优雅关闭握手，对端发完 DONE 立刻 close 时，最后一批字节
     * 可能还在 RFCOMM 缓冲里。实测差过 14960 字节。
     */
    private const val TAIL_GRACE_MS = 3000L

    /** 等对方点的接受的上限。 */
    private const val ACCEPT_TIMEOUT_MS = 120_000L

    /**
     * 发完 DONE 之后等对方 DONE_ACK 的上限。
     *
     * ★ 为什么必须等。
     *
     * 蓝牙没有 TCP 的优雅关闭握手。`write()` 返回成功只表示数据进了
     * **本地** RFCOMM 缓冲，不代表对端收到了。这时候如果直接 close 连接，
     * 缓冲里没发完的数据会被丢弃。
     *
     * 电脑端 Python 版实测过：发完 1100000 字节、日志显示「传完」，
     * 手机端只收到 638096 字节，**差 46%**。
     *
     * 30 秒是按 78 KB/s 传 1 MB 约 13 秒留的余量。
     */
    private const val DONE_ACK_TIMEOUT_MS = 30_000L

    private val _transfer = MutableStateFlow<BtTransfer?>(null)
    val transfer: StateFlow<BtTransfer?> = _transfer.asStateFlow()

    private val _incoming = MutableStateFlow<BtIncoming?>(null)
    val incoming: StateFlow<BtIncoming?> = _incoming.asStateFlow()

    private val _linkInfo = MutableStateFlow("")
    val linkInfo: StateFlow<String> = _linkInfo.asStateFlow()

    @Volatile
    private var channel: BtChannel? = null

    private var appContext: Context? = null

    @Volatile
    private var peerAlias: String = "电脑"

    /** 唯一的帧队列。reader 线程写，业务读。 */
    private val frames = LinkedBlockingQueue<BtChannel.Frame>(64)

    /** 读线程读到流结束或异常时置位，用来让等待方立刻返回。 */
    private val linkDead = AtomicBoolean(false)

    /** 收发同一时间只做一件事。 */
    private val busy = AtomicBoolean(false)

    /**
     * 用户点了取消。
     *
     * ★ 必须由收/发的循环自己检查 —— cancel() 只是发个 CANCEL 帧，
     * 它无法从外部杀掉正在跑 receiveFiles / sendFiles 的线程。
     *
     * 曾经的 bug：手机点了取消，界面变成"已取消"，但 receiveFiles 那个
     * 独立线程还在闷头收、闷头写盘；电脑端也没收到停止信号，继续传到底。
     */
    @Volatile
    private var cancelled = false

    /** 当前正在等待用户答复的 OFFER。 */
    private val pendingIncoming = AtomicReference<BtIncoming?>(null)

    private val decideLock = Object()

    @Volatile
    private var incomingDecision: Boolean? = null

    private var readerThread: Thread? = null

    /**
     * 链路代号。每建立一条新通道 +1。
     *
     * # 为什么需要它
     *
     * readLoop 是跟着某一条具体通道跑的线程。一条链路结束后，那个线程会
     * 在 finally 里调 `shutdownLink`。如果这时候**新链路已经建好**了，
     * 旧线程就会把新链路的状态一起清掉 —— 表现是新连接刚建好就「断开」。
     *
     * 单测里这个问题特别明显：每个用例注入一条新管道，上一条的 readLoop
     * 收尾时会调 shutdownLink，把 linkDead 置 true、frames 清空，
     * 于是新用例永远等不到帧。
     *
     * 有了代号，旧线程发现自己的代号已经不是当前代号，就不再动全局状态。
     */
    @Volatile
    private var generation: Int = 0

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /** 通道建立后调用：起 reader 线程，后续所有读取都归它。 */
    fun onChannelReady(ch: BtChannel, alias: String) {
        // 新链路开始：代号 +1，让上一条链路的 readLoop 收尾时别再动全局状态
        val gen = ++generation

        channel = ch
        peerAlias = alias.ifBlank { "电脑" }
        _linkInfo.value = "已连接 $peerAlias"
        linkDead.set(false)
        frames.clear()
        BtController.note("引擎接管通道")

        readerThread = Thread({ readLoop(ch, gen) }, "ferry-bt-reader").apply {
            isDaemon = true
            start()
        }
        BtController.note("reader 线程已启动")

        // 主动打招呼，让对方也知道我们是谁。
        val helloErr = runCatching {
            val ctx = appContext
            val me = ctx?.let { SettingsStore(it).alias } ?: "Ferry"
            ch.sendText(BtProtocol.Type.HELLO, LsJsonBt.encodeToString(BtHello.serializer(), BtHello(me)))
        }.exceptionOrNull()
        if (helloErr != null) {
            Log.w(TAG, "发 HELLO 失败：${helloErr.message}")
            BtController.note("发 HELLO 失败：${helloErr.message}")
        } else {
            BtController.note("已发 HELLO")
        }
    }

    /**
     * 唯一的读者。
     *
     * 它只做两件事：读帧、判断是否 OFFER。OFFER 要弹框等用户，所以在这里
     * 直接处理（它会阻塞 reader，但那正是我们想要的：用户没答复前不该收
     * 别的帧）。其余帧一律入队，交给业务层。
     */
    private fun readLoop(ch: BtChannel, gen: Int) {
        try {
            while (true) {
                val frame = ch.receive() ?: break
                when (frame.type) {
                    BtProtocol.Type.HELLO -> {
                        val hello = runCatching {
                            LsJsonBt.decodeFromString(BtHello.serializer(), frame.text())
                        }.getOrNull()
                        if (hello != null) {
                            peerAlias = hello.alias.ifBlank { "电脑" }
                            _linkInfo.value = "已连接 $peerAlias"
                        }
                    }
                    BtProtocol.Type.OFFER -> handleOffer(ch, frame)
                    else -> {
                        // 队列满说明业务侧没在消费（比如在等用户），丢掉最早的。
                        if (!frames.offer(frame)) {
                            frames.poll()
                            frames.offer(frame)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // 这里必须把异常内容暴露出去：release 里 logcat 抓不到，
            // 之前「连上就断」就是查不出原因卡了很久。
            if (!linkDead.get() && gen == generation) {
                Log.w(TAG, "读取线程退出：${e.message}")
                BtController.note("读取出错：${e.javaClass.simpleName} ${e.message}")
            }
        } finally {
            // ★ 只有「当前这一代」的通道才有资格收尾。
            //
            // 旧通道的 readLoop 在新通道建好之后才退出（很常见：单测里
            // 上一个用例的管道被关，线程稍后才醒来），如果它照样调
            // shutdownLink，就会把刚建好的新链路清掉 —— 表现是新连接
            // 一建立就「断开」，frames 被清空、linkDead 置 true。
            if (gen == generation) {
                if (!linkDead.get()) BtController.note("读取线程结束（流结束）")
                shutdownLink("连接断开")
            } else {
                Log.d(TAG, "旧通道（代号 $gen）的 reader 退出，当前是 $generation，忽略")
            }
        }
    }

    /**
     * 链路是否真的可用：有 channel 且没标记为死。
     *
     * 界面「能不能点发送」应该问这个，而不是问界面镜像的状态。
     */
    fun isLinkAlive(): Boolean = channel != null && !linkDead.get()

    /**
     * 通知引擎链路已关闭。由 [BtController] 在断开/关闭开关时调用，
     * 也可以由 reader 线程自己在读不到数据时调。
     */
    fun onChannelClosed(reason: String) {
        shutdownLink(reason)
    }

    private fun shutdownLink(reason: String) {
        val wasDead = linkDead.getAndSet(true)
        channel = null
        _linkInfo.value = ""
        _transfer.value = _transfer.value?.let {
            if (it.done || it.failed) it else it.copy(failed = true, phase = reason)
        }
        synchronized(decideLock) {
            if (incomingDecision == null) incomingDecision = false
            decideLock.notifyAll()
        }
        _incoming.value = null
        pendingIncoming.set(null)
        busy.set(false)
        frames.clear()

        // ★ 关键：还要通知 BtController 把界面的「已连接」收回去。
        //
        // 只清引擎自己的状态是不够的 —— 实测会出现界面一直显示「已连接」、
        // 但底下早就断了的情况。用户看到"已连接"就会以为还能发，实际发不出去。
        // 这是两条状态线（BtController._link 和 BtEngine）没同步导致的。
        if (!wasDead) BtController.onEngineClosed(reason)

        Log.d(TAG, "链路关闭：$reason")
    }

    /** 读线程和传输线程分离。短轮询同时限制取消响应时间和本轮总等待时间。 */
    private fun pollFrame(timeoutMs: Long): BtChannel.Frame? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (cancelled) throw IllegalStateException("用户取消")
            val left = deadline - System.nanoTime()
            if (left <= 0 || linkDead.get()) return null
            val frame = frames.poll(minOf(left, 100_000_000L), java.util.concurrent.TimeUnit.NANOSECONDS)
            if (cancelled) throw IllegalStateException("用户取消")
            if (frame != null) return frame
        }
    }

    // ---------------------------------------------------------------- 接收

    private fun handleOffer(ch: BtChannel, frame: BtChannel.Frame) {
        val offer = runCatching {
            LsJsonBt.decodeFromString(BtOffer.serializer(), frame.text())
        }.getOrNull()

        if (offer == null || offer.files.isEmpty()) {
            ch.sendText(
                BtProtocol.Type.ACCEPT,
                LsJsonBt.encodeToString(BtAccept.serializer(), BtAccept(false, reason = "清单无效")),
            )
            return
        }

        // ★ 新一轮传输开始，必须先清掉上一轮的取消标记。
        //
        // 不在这里清的话会出现：上一次取消留下的 cancelled=true，
        // 下一次一进接收循环就立刻抛「用户取消」，
        // 表现是「刚点接受就显示 0 B / 已取消」，看着像传送没开始。
        cancelled = false

        // ★ 同时清空帧队列，丢掉上一轮的残留 DATA 帧。
        //
        // 这是「取消后重传报字节数不符」的直接原因：上一轮电脑已经发来的
        // DATA 还堆在队列里，这一轮的 receiveFiles 会把它们当新数据写进去，
        // 于是实收（含残留）大于声明值。
        val stale = drainFrames()
        if (stale > 0) BtController.note("开始接收前丢弃 $stale 个残留帧")

        // 实时消息直达：纯文字 / 图片 / 图片+配文，免确认直接接收并写入「实时」对话流。
        if (isClipboardOffer(offer)) {
            BtController.note("收到实时 OFFER（${offer.files.size} 项，${offer.files.sumOf { it.size }} 字节）")
            runCatching {
                ch.sendText(
                    BtProtocol.Type.ACCEPT,
                    LsJsonBt.encodeToString(BtAccept.serializer(), BtAccept(true)),
                )
            }.onFailure {
                BtController.note("实时消息回 ACCEPT 失败：${it.message}")
                return
            }
            Thread({
                runCatching { receiveClipboard(ch, offer) }
                    .onFailure { err ->
                        BtController.note("接收实时消息失败：${err.message}")
                        runCatching { ch.sendText(BtProtocol.Type.ERROR, err.message ?: "保存失败") }
                    }
            }, "ferry-bt-recv-clip").apply {
                isDaemon = true
                start()
            }
            return
        }

        val request = BtIncoming(
            sessionId = UUID.randomUUID().toString(),
            senderAlias = offer.alias.ifBlank { "电脑" },
            files = offer.files,
        )
        BtController.note("收到 OFFER：${offer.files.size} 个，${offer.files.sumOf { it.size }} 字节")
        val auto = appContext?.let { SettingsStore(it).bluetoothAccept } == true
        val accepted = if (auto) true else {
            synchronized(decideLock) {
                incomingDecision = null
                pendingIncoming.set(request)
                _incoming.value = request
            }
            try {
                appContext?.let { BtReceiveAction.show(it, request, ACCEPT_TIMEOUT_MS) }
                synchronized(decideLock) {
                    val deadline = System.nanoTime() + ACCEPT_TIMEOUT_MS * 1_000_000L
                    while (incomingDecision == null && !linkDead.get() && ch === channel) {
                        val left = deadline - System.nanoTime()
                        if (left <= 0) break
                        decideLock.wait((left + 999_999L) / 1_000_000L)
                    }
                    incomingDecision == true
                }
            } finally {
                _incoming.compareAndSet(request, null)
                pendingIncoming.compareAndSet(request, null)
                appContext?.let { BtReceiveAction.dismiss(it, request.sessionId) }
            }
        }

        if (!accepted) {
            BtController.note("用户拒绝接收")
            runCatching {
                ch.sendText(
                    BtProtocol.Type.ACCEPT,
                    LsJsonBt.encodeToString(BtAccept.serializer(), BtAccept(false, reason = "已拒绝")),
                )
            }
            return
        }
        BtController.note("用户接受，开始接收")

        // ★ 接收必须放到**独立线程**里做，不能在这个 readLoop 线程里跑。
        //
        // 原因：readLoop 是本连接唯一的读取者（它负责把帧塞进 frames 队列）。
        // 如果这里直接 receiveFiles()，那它会一边等 DATA 帧一边又需要
        // 自己继续 readLoop 才能拿到 DATA —— 变成自锁：
        //   手机界面：0 B / 1.1 MB 永远不动
        //   电脑端：  「发送超时（对端没在收数据？）」
        // 这正是实测踩到的死锁。
        runCatching {
            ch.sendText(
                BtProtocol.Type.ACCEPT,
                LsJsonBt.encodeToString(BtAccept.serializer(), BtAccept(true)),
            )
        }.onFailure {
            Log.w(TAG, "发 ACCEPT 失败：${it.message}")
            BtController.note("发 ACCEPT 失败：${it.message}")
            return
        }

        // 收文件用独立线程，readLoop 立刻回去继续读帧。
        //
        // ★ 线程体必须自己 try/catch 到底。
        //
        // 曾经的致命 bug：直接写 Thread({ receiveFiles(...) })，而
        // receiveFiles 在用户取消时会 throw IllegalStateException("用户取消")。
        // 独立线程里没人接这个异常 —— 它不是 RuntimeException 传播路径上的
        // 东西，而是**未捕获异常**，Android 会直接把整个进程干掉：
        //
        //   FATAL EXCEPTION: ferry-bt-recv-files
        //   java.lang.IllegalStateException: 用户取消
        //     at BtEngine.receiveFiles(BtEngine.kt:401)
        //
        // 后果：用户点一次取消，App 进程消失、蓝牙监听一起没了，
        // 再想传就报 WSA 10049（地址不可用），必须重开蓝牙开关才行。
        //
        // 注意 handleOffer 外层那个 runCatching 覆盖不到这里 ——
        // 它包的是"启动线程"这个动作，不是线程内执行的内容。
        Thread({
            try {
                receiveFiles(ch, offer)
            } catch (e: Exception) {
                // 取消是正常结束，不算错误
                val cancelledNow = cancelled || e.message == "用户取消"
                BtController.note(
                    if (cancelledNow) "接收已取消"
                    else "接收异常：${e.javaClass.simpleName} ${e.message}"
                )
                if (!cancelledNow) {
                    runCatching { ch.sendText(BtProtocol.Type.ERROR, e.message ?: "保存失败") }
                    Log.w(TAG, "接收异常：${e.message}", e)
                    _transfer.value = _transfer.value?.copy(
                        failed = true,
                        phase = "接收失败：${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }, "ferry-bt-recv-files").apply {
            isDaemon = true
            start()
        }
    }

    /** 用户点了接受 / 拒绝。 */
    fun decideIncoming(accept: Boolean) {
        val request = _incoming.value ?: return
        decideIncoming(request.sessionId, accept)
    }

    internal fun decideIncoming(id: String, accept: Boolean) {
        synchronized(decideLock) {
            val request = pendingIncoming.get() ?: return
            if (request.sessionId != id || incomingDecision != null) return
            incomingDecision = accept
            _incoming.compareAndSet(request, null)
            decideLock.notifyAll()
        }
    }

    private fun receiveFiles(ch: BtChannel, offer: BtOffer) {
        val ctx = appContext ?: error("没有 context")

        val progress = offer.files.map { BtFileProgress(it.name.substringAfterLast('/'), it.size) }
            .toMutableList()
        _transfer.value = BtTransfer(
            direction = BtTransfer.Direction.RECEIVE,
            peerAlias = offer.alias.ifBlank { "电脑" },
            files = progress.toList(),
            phase = "接收中",
        )

        for ((i, entry) in offer.files.withIndex()) {
            _transfer.value = _transfer.value?.copy(currentIndex = i, phase = "接收中")

            // 保存器持有本次写入的 URI。每个文件使用自己的清理范围。
            val saver = Saver.create(ctx, SettingsStore(ctx))
            val safeName = sanitize(entry.name)
            var written = 0L
            var lastEmit = 0L

            try {
                val stream = saver.open(safeName, MimeTypes.guess(safeName) ?: "application/octet-stream")
                written = receiveAndConfirm(ch, entry, stream) { totalNow ->
                    if (totalNow - lastEmit > PROGRESS_STEP) {
                        lastEmit = totalNow
                        progress[i] = progress[i].copy(sent = totalNow)
                        _transfer.value = _transfer.value?.copy(files = progress.toList())
                    }
                }
                com.lsdlite.receive.ReceiveHistory.record(ctx, saver, safeName, written, offer.alias, "蓝牙")
                progress[i] = progress[i].copy(sent = written, done = true)
            } catch (e: Exception) {
                progress[i] = progress[i].copy(sent = written, failed = true)
                val isCancel = cancelled || e.message == "用户取消"
                _transfer.value = _transfer.value?.copy(
                    files = progress.toList(),
                    failed = true,
                    phase = if (isCancel) "已取消" else "接收失败：${e.message}",
                )
                // 用户取消 / 传输失败：删掉写到一半的文件，不留残件
                // （实测不清理会在手机上留 142 KB 的半截文件）
                runCatching { saver.abort(safeName) }
                throw e
            }

            _transfer.value = _transfer.value?.copy(files = progress.toList())
        }

        _transfer.value = _transfer.value?.copy(files = progress.toList(), done = true, phase = "接收完成")
    }

    private fun isClipboardOffer(offer: BtOffer): Boolean {
        if (offer.files.size == 1) {
            val f = offer.files[0]
            if (f.name == TextShareHelper.CLIPBOARD_MARKER_FILENAME) {
                return f.size in 1L..TextShareHelper.MAX_BT_CLIPBOARD_BYTES
            }
            if (TextShareHelper.isRealtimeImageFileName(f.name)) {
                return f.size in 1L..TextShareHelper.MAX_REALTIME_IMAGE_BYTES
            }
            return false
        }
        if (offer.files.size == 2) {
            val img = offer.files.firstOrNull { TextShareHelper.isRealtimeImageFileName(it.name) }
            val txt = offer.files.firstOrNull { it.name == TextShareHelper.CLIPBOARD_MARKER_FILENAME }
            return img != null && txt != null &&
                img.size in 1L..TextShareHelper.MAX_REALTIME_IMAGE_BYTES &&
                txt.size in 1L..TextShareHelper.MAX_BT_CLIPBOARD_BYTES
        }
        return false
    }

    private fun receiveClipboard(ch: BtChannel, offer: BtOffer) {
        val alias = offer.alias.ifBlank { peerAlias.ifBlank { "电脑" } }
        var caption = ""
        var savedImage: File? = null
        val ctx = appContext

        for (entry in offer.files) {
            if (TextShareHelper.isRealtimeImageFileName(entry.name)) {
                val ext = TextShareHelper.imageExtFromMimeOrName(null, entry.name)
                if (ctx != null) {
                    RealtimeStore.init(ctx)
                    val target = RealtimeStore.createImageTargetFile(ctx, ext)
                    try {
                        receiveAndConfirm(ch, entry, target.outputStream().buffered(64 * 1024))
                        savedImage = target
                    } catch (e: Throwable) {
                        runCatching { target.delete() }
                        throw e
                    }
                } else {
                    error("未初始化蓝牙图片存储")
                }
            } else {
                val buf = ByteArrayOutputStream(entry.size.toInt().coerceAtLeast(64))
                receiveAndConfirm(ch, entry, buf)
                caption = buf.toByteArray().toString(Charsets.UTF_8)
            }
        }

        if (savedImage != null && ctx != null) {
            RealtimeStore.addIncomingImage(
                senderAlias = alias,
                channel = "蓝牙",
                imageFile = savedImage,
                caption = caption,
            )
            ReceiveServer.postClipboard(
                senderAlias = alias,
                channel = "蓝牙",
                text = caption.ifBlank { "[图片]" },
                recordToStore = false,
            )
        } else if (caption.isNotBlank()) {
            if (ctx != null) {
                RealtimeStore.init(ctx)
                RealtimeStore.addIncomingText(alias, "蓝牙", caption)
            }
            ReceiveServer.postClipboard(
                senderAlias = alias,
                channel = "蓝牙",
                text = caption,
                recordToStore = ctx == null,
            )
        }
    }

    /** 输出流关闭时才会发布系统下载项。关闭或刷新失败，发送方必须保留重试副本。 */
    internal fun receiveAndConfirm(
        ch: BtChannel,
        entry: BtFileEntry,
        stream: OutputStream,
        onBytes: (Long) -> Unit = {},
    ): Long {
        val written = stream.use { out ->
            val count = receiveEntryStream(entry, out, onBytes)
            out.flush()
            count
        }
        runCatching {
            ch.sendText(
                BtProtocol.Type.DONE_ACK,
                LsJsonBt.encodeToString(
                    BtDoneFile.serializer(),
                    BtDoneFile(entry.id, written),
                ),
            )
        }.onFailure {
            Log.w(TAG, "发 DONE_ACK 失败：${it.message}")
        }
        return written
    }

    private fun receiveEntryStream(
        entry: BtFileEntry,
        out: OutputStream,
        onBytes: (Long) -> Unit,
    ): Long {
        var written = 0L
        while (true) {
            if (cancelled) throw IllegalStateException("用户取消")
            val f = pollFrame(60_000) ?: error(if (linkDead.get()) "连接提前断开" else "等待蓝牙数据超时")
            when (f.type) {
                BtProtocol.Type.DATA -> {
                    if (written + f.payload.size > entry.size) {
                        throw IllegalStateException(
                            "数据超出声明大小：已收 $written + ${f.payload.size} " +
                                "> 声明 ${entry.size}（可能有上一轮的残留帧）"
                        )
                    }
                    out.write(f.payload)
                    written += f.payload.size
                    onBytes(written)
                }
                BtProtocol.Type.DONE -> {
                    val done = runCatching {
                        LsJsonBt.decodeFromString(BtDoneFile.serializer(), f.text())
                    }.getOrNull()
                    val declared = done?.bytes ?: -1L
                    if (done == null || declared < 0) {
                        throw IllegalStateException(
                            "DONE 帧里没有合法字节数，无法校验（已收 $written 字节）"
                        )
                    }
                    check(done.id == entry.id && declared == entry.size) { "蓝牙回执与文件清单不一致" }
                    if (declared != written) {
                        if (declared > written) {
                            val tailDeadline = System.currentTimeMillis() + TAIL_GRACE_MS
                            while (written < declared && System.currentTimeMillis() < tailDeadline) {
                                val tail = pollFrame(tailDeadline - System.currentTimeMillis()) ?: break
                                if (tail.type == BtProtocol.Type.DATA) {
                                    out.write(tail.payload)
                                    written += tail.payload.size
                                } else break
                            }
                        }
                        if (written != declared) {
                            throw IllegalStateException("字节数不符：声明 $declared，实收 $written")
                        }
                    }
                    break
                }
                BtProtocol.Type.CANCEL -> throw IllegalStateException("对方取消")
                BtProtocol.Type.ERROR -> throw IllegalStateException(f.text())
                else -> Log.d(TAG, "接收中忽略 ${BtProtocol.typeName(f.type)}")
            }
        }

        return written
    }

    // ---------------------------------------------------------------- 发送

    /**
     * 通过已连接的蓝牙通道发送纯文字剪贴板，返回失败原因（null 表示成功）。
     */
    fun sendClipboard(context: Context, text: String, expected: String? = null): String? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) return "消息是空的"
        if (bytes.size > TextShareHelper.MAX_BT_CLIPBOARD_BYTES) {
            return "内容超过 1 MB，建议改用「发文本」存成 .md 发送"
        }
        val entry = BtFileEntry(
            id = UUID.randomUUID().toString(),
            name = TextShareHelper.CLIPBOARD_MARKER_FILENAME,
            size = bytes.size.toLong(),
        )
        return sendStreams(
            expected = expected,
            alias = SettingsStore(context).alias,
            entries = listOf(entry),
            openStream = { ByteArrayInputStream(bytes) },
            trackProgress = false,
        )
    }

    /** 通过蓝牙发送「实时」图片（可选附带文字配文，不提示压缩）。 */
    fun sendRealtimeImage(context: Context, imageFile: File, ext: String, caption: String = "", expected: String? = null): String? {
        if (!imageFile.exists() || imageFile.length() <= 0L) return "图片不存在"
        if (imageFile.length() > TextShareHelper.MAX_REALTIME_IMAGE_BYTES) {
            return "图片超过 20 MB 安全上限，请改用「选文件」发送"
        }
        val entries = mutableListOf(
            BtFileEntry(
                id = UUID.randomUUID().toString(),
                name = TextShareHelper.realtimeImageFileName(ext),
                size = imageFile.length(),
            )
        )
        val captionBytes = caption.trim().toByteArray(Charsets.UTF_8)
        if (captionBytes.isNotEmpty() && captionBytes.size <= TextShareHelper.MAX_BT_CLIPBOARD_BYTES) {
            entries += BtFileEntry(
                id = UUID.randomUUID().toString(),
                name = TextShareHelper.CLIPBOARD_MARKER_FILENAME,
                size = captionBytes.size.toLong(),
            )
        }
        return sendStreams(
            expected = expected,
            alias = SettingsStore(context).alias,
            entries = entries,
            openStream = { i ->
                if (i == 0) imageFile.inputStream().buffered(64 * 1024)
                else ByteArrayInputStream(captionBytes)
            },
            trackProgress = false,
        )
    }

    /**
     * 把文件发给已连接的电脑。**调用方要在 IO 线程上调**（里面会阻塞读队列）。
     */
    fun sendFiles(context: Context, files: List<PickedFile>, onDone: (Int) -> Unit = {}, onDecline: () -> Unit = {}, expected: String? = null): String? {
        if (files.isEmpty()) {
            _transfer.value = failure("没选文件")
            return "没选文件"
        }
        val entries = files.map {
            BtFileEntry(id = UUID.randomUUID().toString(), name = it.relativeName, size = it.size)
        }
        val resolver = context.contentResolver
        return sendStreams(
            expected = expected,
            onDone = onDone,
            onDecline = onDecline,
            alias = SettingsStore(context).alias,
            entries = entries,
            openStream = { idx ->
                val f = files[idx]
                f.clipboardText?.toByteArray(Charsets.UTF_8)?.let { ByteArrayInputStream(it) }
                    ?: resolver.openInputStream(f.uri)
                    ?: throw IllegalStateException("无法打开 ${f.displayName}")
            },
            trackProgress = true,
        )
    }

    private fun sendStreams(
        alias: String,
        entries: List<BtFileEntry>,
        openStream: (Int) -> InputStream,
        expected: String?,
        trackProgress: Boolean,
        onDone: (Int) -> Unit = {},
        onDecline: () -> Unit = {},
    ): String? {
        val ch = channel
        if (expected != null && expected != "bt:" + BtController.link.value.peerAddress) return "蓝牙连接已变化"
        BtController.note("sendStreams 进入：channel=${ch != null} 条目数=${entries.size} linkDead=${linkDead.get()}")
        if (ch == null) {
            if (trackProgress) _transfer.value = failure("还没连上电脑")
            return "蓝牙还没连上电脑"
        }
        if (!busy.compareAndSet(false, true)) {
            if (trackProgress) _transfer.value = failure("正在传输中，请稍候")
            return "蓝牙正在传输中，请稍候"
        }

        cancelled = false
        val staleOnSend = drainFrames()
        if (staleOnSend > 0) BtController.note("开始发送前丢弃 $staleOnSend 个残留帧")

        try {
            val progress = entries.map {
                BtFileProgress(it.name.substringAfterLast('/'), it.size)
            }.toMutableList()

            if (trackProgress) {
                _transfer.value = BtTransfer(
                    direction = BtTransfer.Direction.SEND,
                    peerAlias = peerAlias,
                    files = progress.toList(),
                    phase = "等待对方接受…",
                )
            }

            // 1) 递清单
            ch.sendText(
                BtProtocol.Type.OFFER,
                LsJsonBt.encodeToString(
                    BtOffer.serializer(),
                    BtOffer(alias = alias, files = entries),
                ),
            )

            // 2) 等答复（从队列取，不自己读流）
            val reply = waitForAccept()
            if (reply == null || !reply.accepted) {
                if (reply != null) onDecline()
                val reason = reply?.reason?.takeIf { it.isNotBlank() } ?: if (reply == null) "对方未响应" else "对方拒绝"
                if (trackProgress) {
                    _transfer.value = _transfer.value?.copy(failed = true, phase = reason)
                }
                return reason
            }

            // 3) 逐个流式发送
            for (i in entries.indices) {
                if (trackProgress) _transfer.value = _transfer.value?.copy(currentIndex = i, phase = "发送中")
                var sent = 0L
                var lastEmit = 0L
                var sinceFlush = 0L

                openStream(i).use { inp ->
                    val buf = ByteArray(BtProtocol.CHUNK_SIZE)
                    while (true) {
                        if (cancelled) throw IllegalStateException("用户取消")
                        val want = buf.size
                        var off = 0
                        while (off < want) {
                            val n = inp.read(buf, off, want - off)
                            if (n < 0) break
                            off += n
                        }
                        if (off <= 0) break

                        if (off == buf.size) {
                            ch.sendData(buf)
                        } else {
                            ch.sendData(buf.copyOf(off))
                        }
                        sent += off
                        sinceFlush += off

                        if (sinceFlush >= FLUSH_EVERY) {
                            ch.flush()
                            sinceFlush = 0
                        }

                        if (trackProgress && sent - lastEmit > PROGRESS_STEP) {
                            lastEmit = sent
                            progress[i] = progress[i].copy(sent = sent)
                            _transfer.value = _transfer.value?.copy(files = progress.toList())
                        }
                    }
                }

                ch.flush()
                ch.sendText(
                    BtProtocol.Type.DONE,
                    LsJsonBt.encodeToString(BtDoneFile.serializer(), BtDoneFile(entries[i].id, sent)),
                )
                waitForDoneAck(ch, DONE_ACK_TIMEOUT_MS)
                onDone(i + 1)

                if (trackProgress) {
                    progress[i] = progress[i].copy(sent = sent, done = true)
                    _transfer.value = _transfer.value?.copy(files = progress.toList())
                }
            }

            if (trackProgress) {
                _transfer.value = _transfer.value?.copy(done = true, phase = "发送完成")
            }
            BtController.note("发送完成")
            return null
        } catch (e: Exception) {
            if (trackProgress) markSendFailed(e)
            return e.message ?: e.javaClass.simpleName
        } finally {
            busy.set(false)
        }
    }

    /**
     * 发送出异常（含用户取消）时，把状态收尾。
     *
     * # failed 必须是 true，取消也不例外
     *
     * `BluetoothUi.BtTransferDialog` 靠这个判断弹窗能不能收尾：
     *
     *     val settled = t.done || t.failed
     *     onDismissRequest = { if (settled) onDismiss() }
     *     按钮：if (settled) "好" else "取消"
     *
     * 曾经写成 `failed = !isCancel`，本意是「取消不算失败」，结果
     * settled 为 false —— 弹窗**卡死在「正在发送」**，点外面不响应、
     * 按钮还是「取消」，用户只能杀 App。
     *
     * 区分「取消」和「真失败」用 phase 文案表达（标题会显示「已取消」），
     * 不用 failed 这个布尔。
     *
     * `internal` 是为了让单测能直接验这条 —— 走完整 `sendFiles` 需要
     * Android ContentResolver，JVM 上跑不了。
     */
    internal fun markSendFailed(e: Exception) {
        val msg = e.message ?: e.javaClass.simpleName
        val isCancel = cancelled || msg == "用户取消"

        BtController.note(
            if (isCancel) "发送已取消" else "发送异常：${e.javaClass.simpleName} $msg"
        )
        _transfer.value = _transfer.value?.copy(
            failed = true,
            phase = if (isCancel) "已取消" else "发送失败：$msg",
        )
    }

    /**
     * 等对方的 [BtProtocol.Type.DONE_ACK]，最多 [timeoutMs]。
     *
     * 期间收到 CANCEL / ERROR 立即报错；超时也报错（文件可能不完整）。
     *
     * 其它帧（比如 DATA、HELLO）直接忽略 —— 发送阶段不该出现，但不能因此中断。
     *
     * `internal` 是为了让单测能直接验这条逻辑：完整走一遍 `sendFiles`
     * 需要 Android 的 ContentResolver 去读文件，JVM 上跑不了。
     */
    internal fun waitForDoneAck(ch: BtChannel, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cancelled) throw IllegalStateException("用户取消")

            // 用短超时轮询，好让 cancelled 能被及时看到
            val f = pollFrame(minOf(200L, deadline - System.currentTimeMillis())) ?: if (linkDead.get()) error("连接提前断开") else continue
            when (f.type) {
                BtProtocol.Type.DONE_ACK -> return
                BtProtocol.Type.CANCEL -> throw IllegalStateException("对方取消")
                BtProtocol.Type.ERROR -> throw IllegalStateException(f.text())
                else -> Log.d(TAG, "等 DONE_ACK 时忽略 ${BtProtocol.typeName(f.type)}")
            }
        }
        throw IllegalStateException("未收到对方确认，文件可能不完整")
    }

    /** 等对方对 OFFER 的答复，从帧队列取。 */
    internal fun waitForAccept(timeoutMs: Long = ACCEPT_TIMEOUT_MS): BtAccept? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val left = deadline - System.nanoTime()
            if (left <= 0) return null
            val f = pollFrame((left + 999_999L) / 1_000_000L) ?: return null
            when (f.type) {
                BtProtocol.Type.ACCEPT -> return LsJsonBt.decodeFromString(BtAccept.serializer(), f.text())
                BtProtocol.Type.CANCEL -> error("对方取消")
                BtProtocol.Type.ERROR -> error(f.text())
                else -> Log.d(TAG, "等答复时忽略 ${BtProtocol.typeName(f.type)}")
            }
        }
    }

    private fun failure(msg: String) = BtTransfer(
        direction = BtTransfer.Direction.SEND,
        peerAlias = peerAlias,
        files = emptyList(),
        phase = msg,
        failed = true,
    )

    // ---------------------------------------------------------------- 杂项

    fun clearTransfer() {
        _transfer.value = null
    }

    fun cancel() {
        // 先置标志，让接收/发送循环在下一个检查点退出
        cancelled = true
        runCatching { channel?.sendText(BtProtocol.Type.CANCEL, "") }
        BtController.note("用户取消传输")

        // ★ 必须清空帧队列。
        //
        // 取消的时候，电脑已经发过来一批 DATA 帧堆在 frames 里，接收线程
        // 退出后没人消费。下一轮传输开始时，receiveFiles 会把这些**上一轮
        // 的残留**当成新数据写进去，症状是：
        //   实收 359206 > 声明 291886  -> 「字节数不符」失败
        // 多出来的正是上一轮没读完的那部分。
        val dropped = drainFrames()
        if (dropped > 0) BtController.note("丢弃 $dropped 个残留帧")

        _transfer.value = _transfer.value?.copy(failed = true, phase = "已取消")
    }

    /** 清空帧队列，返回丢掉的数量。 */
    private fun drainFrames(): Int {
        var n = 0
        while (frames.poll() != null) n++
        return n
    }

    /**
     * 文件名清洗。规则与 [com.lsdlite.receive.ReceiveServer.sanitize] 一致：
     * 对端给的 fileName 完全不可信，`"../../databases/x"` 拼进真实路径
     * 就是任意文件写入。
     */
    internal fun sanitize(name: String): String {
        val parts = name.replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { it.replace(':', '_').replace('\u0000', '_') }
        if (parts.isEmpty()) return "received.bin"
        return parts.joinToString("/")
    }

    /** 仅供单测：注入一条假通道并起 reader。 */
    internal fun attachForTest(ch: BtChannel) {
        // ★ 每次注入前把上一轮的状态彻底清干净。
        //
        // BtEngine 是 object 单例，这些东西会跨测试用例残留：
        //   - cancelled：上个用例调了 cancel()，下个用例一进 waitForDoneAck
        //     就抛「用户取消」
        //   - linkDead：上个用例的管道关掉后，readLoop 退出会置 true，
        //     下个用例的 pollFrame 一看 linkDead 就返回 null，永远等不到帧
        //   - frames：残留帧会被当成这一轮的
        //   - busy：上个用例没走完 finally 的话会一直 true
        cancelled = false
        linkDead.set(false)
        frames.clear()
        busy.set(false)
        peerAlias = "测试电脑"
        _transfer.value = null
        _incoming.value = null
        _linkInfo.value = ""

        onChannelReady(ch, "测试电脑")
    }

    /**
     * 仅供单测：重置取消标记。
     *
     * 单测直接调 [waitForDoneAck] 时没有 `sendFiles` 开头那次重置，
     * 需要自己清一下，否则用例之间会互相污染。
     */
    internal fun resetCancelForTest() {
        cancelled = false
    }

    /**
     * 仅供单测：造一个「进行中」的传输状态。
     *
     * 用来验证 [cancel] 对这个状态的改写。真实流程里这个状态由
     * [sendFiles] / [receiveFiles] 建立，但那条路需要 Android 的
     * ContentResolver / Saver，JVM 单测跑不了。
     */
    internal fun seedTransferForTest() {
        _transfer.value = BtTransfer(
            direction = BtTransfer.Direction.SEND,
            peerAlias = "测试电脑",
            files = listOf(BtFileProgress("a.bin", 1000L)),
            phase = "正在发送",
        )
    }

    /** 仅供单测：等链路关闭。 */
    internal fun awaitLinkDead(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (linkDead.get()) return true
            Thread.sleep(5)
        }
        return linkDead.get()
    }
}
