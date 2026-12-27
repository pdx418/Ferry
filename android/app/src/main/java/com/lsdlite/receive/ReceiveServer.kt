package com.lsdlite.receive

import android.content.Context
import android.util.Log
import com.lsdlite.crypto.Identity
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.ErrorResponse
import com.lsdlite.protocol.FileDto
import com.lsdlite.protocol.InfoResponse
import com.lsdlite.protocol.LsJson
import com.lsdlite.protocol.PrepareUploadRequest
import com.lsdlite.protocol.PrepareUploadResponse
import com.lsdlite.protocol.Proto
import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.realtime.RealtimeStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/** 收到的一次发送请求，等用户点接受或拒绝。 */
data class IncomingRequest(
    val sessionId: String,
    val senderAlias: String,
    val senderModel: String?,
    val files: List<IncomingFile>,
) {
    val totalBytes: Long get() = files.sumOf { it.size }
    val fileCount: Int get() = files.size
}

data class IncomingFile(
    val fileId: String,
    val fileName: String,
    val size: Long,
    val mimeType: String,
)

/** 收到一条纯文字剪贴板内容（直弹框展示，不存盘）。 */
data class ClipboardIncoming(
    val sessionId: String,
    val senderAlias: String,
    val channel: String,
    val text: String,
)

/** 接收进度快照。 */
data class ReceiveProgress(
    val senderAlias: String,
    val fileName: String,
    val currentIndex: Int,
    val fileCount: Int,
    val received: Long,
    val total: Long,
    val phase: String,
    val doneFiles: List<String> = emptyList(),
    val done: Boolean = false,
    val failed: Boolean = false,
    val sessionId: String = "",
) {
    val fraction: Float get() = if (total <= 0) 0f else (received.toFloat() / total).coerceIn(0f, 1f)
}

/** 只在两次上传之间计时。正在传输的文件由连接本身的读超时保护。 */
internal class ReceiveBatch(val request: IncomingRequest) {
    private val active = mutableSetOf<String>()
    private var idleSince: Long? = null
    private val saved = linkedMapOf<String, String>()
    private val failures = mutableMapOf<String, String>()
    var latest: ReceiveProgress? = null
        private set

    fun arm(now: Long) { idleSince = now }

    fun begin(file: IncomingFile, received: Long, visible: Boolean = true): Boolean {
        if (file.fileId in saved || !active.add(file.fileId)) return false
        if (!visible) return true
        failures.remove(file.fileId)
        latest = ReceiveProgress(
            senderAlias = request.senderAlias, fileName = file.fileName,
            currentIndex = request.files.indexOf(file) + 1, fileCount = request.fileCount,
            received = received, total = request.totalBytes, phase = "接收中",
            doneFiles = saved.values.toList(), sessionId = request.sessionId,
        )
        return true
    }

    fun end(file: IncomingFile, now: Long) {
        active.remove(file.fileId)
        arm(now)
    }

    fun expired(now: Long): Boolean =
        active.isEmpty() && idleSince?.let { now - it >= 60_000L } == true

    fun progress(bytes: Long) {
        latest = latest?.copy(received = bytes)
    }

    fun complete(file: IncomingFile, bytes: Long): Boolean {
        saved[file.fileId] = file.fileName
        val done = saved.size == request.fileCount
        val failure = failures.values.firstOrNull()
        latest = latest?.copy(
            received = bytes, doneFiles = saved.values.toList(), done = done,
            failed = failure != null, phase = failure ?: if (done) "已完成" else "接收中",
        )
        return done
    }

    fun fail(reason: String, file: IncomingFile? = null, received: Long? = null) {
        if (file != null) failures[file.fileId] = reason
        latest = latest?.let { it.copy(failed = true, phase = reason, received = received ?: it.received) }
    }
}

/**
 * LocalSend v2.2 的**接收端**。监听 TCP 53317（TLS），实现官方客户端会调用的
 * 那几个路由，把文件流式写进存储。
 *
 * 做成 object 单例：前台服务负责生命周期，界面直接读它的 StateFlow。这样
 * 服务被杀掉重启时，界面不需要重新绑定即可拿到最新状态。
 *
 * 线程模型：一个 accept 线程 + 一个缓存线程池，每条连接一个线程，连接用完即关。
 * 家用局域网并发只有个位数，不值得引入 Netty。
 */
object ReceiveServer {

    private const val TAG = "FerryRecv"

    private const val IO_BUFFER = 64 * 1024
    private const val PROGRESS_STEP = 256 * 1024L

    /**
     * JSON 类请求体的大小上限（4 MB）。
     *
     * 这些接口（info / register / prepare-upload 等）的 body 都是几百字节的
     * JSON。原来的 `readBody` 直接 `ByteArray(length.toInt())` —— 对端只要
     * 发一个 `Content-Length: 2000000000`（约 2 GB），我们就会当场申请 2 GB
     * 内存然后 OOM 崩掉。这里设个上限，超了就拒绝。
     *
     * 4 MB 足够容纳任何合法请求（prepare-upload 的清单即使几千个文件也就
     * 几百 KB），同时远小于会打爆内存的量级。
     */
    private const val MAX_JSON_BODY = 4 * 1024 * 1024

    private val _incoming = MutableStateFlow<IncomingRequest?>(null)
    /** 等待用户确认的请求；界面上弹一个对话框。 */
    val incoming: StateFlow<IncomingRequest?> = _incoming.asStateFlow()

    private val _progress = MutableStateFlow<ReceiveProgress?>(null)
    val progress: StateFlow<ReceiveProgress?> = _progress.asStateFlow()

    private val _clipboardIncoming = MutableStateFlow<ClipboardIncoming?>(null)
    val clipboardIncoming: StateFlow<ClipboardIncoming?> = _clipboardIncoming.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private var serverSocket: ServerSocket? = null
    private var acceptor: Thread? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "lsdlite-http").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var identity: Identity? = null

    /** sessionId → 会话。上传阶段靠它校验 token。 */
    private val sessions = ConcurrentHashMap<String, Session>()

    private class Session(val request: IncomingRequest) {
        val latch = CountDownLatch(1)
        @Volatile
        var accepted = false
        val tokens = ConcurrentHashMap<String, String>()
        val batch = ReceiveBatch(request)
        /** 整个会话已收到的字节数（多文件并发上传时共享，用于算总进度）。 */
        val bytes = AtomicLong(0L)
        /** prepare-upload 递上来的原始 FileDto，upload 阶段用来比对 sha256。 */
        @Volatile
        var dtos: Map<String, FileDto> = emptyMap()
        /** true 表示这是「实时」通道自动接收的图片，直接存私有目录，不弹确认框也不进下载目录。 */
        @Volatile
        var isRealtimeImage = false
    }

    // ---------------------------------------------------------------- 生命周期

    @Synchronized
    fun start(context: Context) {
        if (_running.value) return
        val ctx = context.applicationContext
        appContext = ctx
        val socket = try {
            val id = Identity.get(ctx)
            identity = id
            createTlsSocket(id.sslContext())
        } catch (e: Exception) {
            // 建不出 TLS 就别硬撑，接收功能整体不可用，但发送不受影响。
            _running.value = false
            return
        }
        serverSocket = socket
        _running.value = true

        acceptor = Thread({
            while (_running.value) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                pool.execute { serve(client) }
            }
        }, "lsdlite-accept").apply { isDaemon = true; start() }
    }

    private fun createTlsSocket(ssl: SSLContext): ServerSocket {
        val raw = ssl.serverSocketFactory.createServerSocket() as SSLServerSocket
        // 不强制客户端证书：对方（官方客户端）自带证书我们照收，不带也放行；
        // 真正的身份判断在应用层用指纹完成。
        raw.wantClientAuth = false
        raw.needClientAuth = false
        raw.reuseAddress = true
        raw.bind(InetSocketAddress(Proto.DEFAULT_PORT), 32)
        return raw
    }

    @Synchronized
    fun stop() {
        _running.value = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptor = null
        sessions.values.forEach { it.latch.countDown() }
        sessions.clear()
        _incoming.value = null
        _progress.value = null
        _clipboardIncoming.value = null
    }

    /** 兼容桌面端 `FileType.text`（`"text"`）、标准 MIME（`"text/plain"`）及实时剪贴板保留文件名。 */
    internal fun isRealtimeTextRequest(fileType: String, fileName: String, preview: String?): Boolean {
        if (preview.isNullOrBlank()) return false
        return fileType.equals("text", ignoreCase = true) ||
            fileType.startsWith("text/", ignoreCase = true) ||
            fileName == TextShareHelper.CLIPBOARD_MARKER_FILENAME
    }

    /** 收到来自局域网或蓝牙的「实时」消息时触发通知，并按需写入 [RealtimeStore]。 */
    fun postClipboard(senderAlias: String, channel: String, text: String, recordToStore: Boolean = true) {
        if (text.isBlank()) return
        val alias = senderAlias.ifBlank { "未知设备" }
        if (recordToStore) {
            appContext?.let {
                RealtimeStore.init(it)
                RealtimeStore.addIncomingText(alias, channel, text)
            }
        }
        _clipboardIncoming.value = ClipboardIncoming(
            sessionId = UUID.randomUUID().toString(),
            senderAlias = alias,
            channel = channel,
            text = text,
        )
    }

    fun clearClipboard(sessionId: String? = null) {
        _clipboardIncoming.update { cur ->
            if (sessionId == null || cur?.sessionId == sessionId) null else cur
        }
    }

    // ---------------------------------------------------------------- 用户决策

    /** 界面上点了「接受」或「拒绝」。 */
    fun decide(accept: Boolean) {
        _incoming.value?.let { decide(it.sessionId, accept) }
    }

    @Synchronized
    internal fun decide(id: String, accept: Boolean) {
        val req = _incoming.value?.takeIf { it.sessionId == id } ?: return
        val session = sessions[id] ?: return
        session.accepted = accept
        _incoming.compareAndSet(req, null)
        session.latch.countDown()
    }

    @Synchronized
    fun clearProgress() {
        if (_progress.value?.let { it.done || it.failed } == true) _progress.value = null
    }

    // 只从本批次发布快照。其他批次完成时不覆盖正在显示的进度。
    private fun publish(session: Session) {
        val current = _progress.value
        if (current != null && !current.failed && !current.done && current.sessionId != session.request.sessionId) return
        val next = session.batch.latest ?: return
        _progress.value = if (next.failed || next.done) {
            sessions.values.asSequence().mapNotNull { it.batch.latest }.firstOrNull { !it.failed && !it.done } ?: next
        } else next
    }

    @Synchronized
    private fun updateBatch(session: Session, change: ReceiveBatch.() -> Unit) {
        if (sessions[session.request.sessionId] !== session) return
        session.batch.change()
        publish(session)
    }

    @Synchronized
    private fun abortSession(id: String, reason: String) {
        val session = sessions.remove(id) ?: return
        session.latch.countDown()
        _incoming.update { if (it?.sessionId == id) null else it }
        if (session.batch.latest?.failed != true) {
            session.batch.fail(reason)
            publish(session)
        }
    }

    @Synchronized
    internal fun expireIdle(now: Long = android.os.SystemClock.elapsedRealtime()) {
        for ((id, session) in sessions) {
            if (session.batch.expired(now)) abortSession(id, "等待下一份文件超时，已保存的文件仍可使用")
        }
    }

    fun portText(): String = ":" + Proto.DEFAULT_PORT

    // ---------------------------------------------------------------- 连接处理

    private fun serve(socket: Socket) {
        // output 提到 try 外面，这样 catch 里也能回 413。
        var output: OutputStream? = null
        try {
            socket.soTimeout = 60_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), IO_BUFFER)
            val out = BufferedOutputStream(socket.getOutputStream(), IO_BUFFER)
            output = out

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1]
            val headers = readHeaders(input)

            val qIdx = rawPath.indexOf('?')
            val path = if (qIdx >= 0) rawPath.substring(0, qIdx) else rawPath
            val query = if (qIdx >= 0) parseQuery(rawPath.substring(qIdx + 1)) else emptyMap()

            when {
                method == "GET" && path == Proto.PATH_INFO -> {
                    writeJson(out, 200, LsJson.encodeToString(infoResponse()))
                }
                method == "POST" && path == Proto.PATH_REGISTER -> {
                    // 对方主动登记，body 里是它的信息；我们只回自己的信息。
                    // body 读掉就行，chunked 也得读，否则残留字节会被当成下一个请求。
                    readBodyAny(input, headers)
                    writeJson(out, 200, LsJson.encodeToString(infoResponse()))
                }
                method == "POST" && path == Proto.PATH_PREPARE_UPLOAD -> {
                    val body = readBodyAny(input, headers)
                    handlePrepare(socket, input, out, body)
                }
                method == "POST" && path == Proto.PATH_UPLOAD -> {
                    val len = headers["content-length"]?.toLongOrNull() ?: -1
                    // 官方 Rust 端用 reqwest::Body::wrap_stream 发流式 body，长度未知时
                    // 走 Transfer-Encoding: chunked，不带 Content-Length。只认 Content-Length
                    // 会让新版官方客户端 100% 被拒（400 Missing Content-Length）。
                    val chunked = headers["transfer-encoding"]
                        ?.contains("chunked", ignoreCase = true) == true
                    handleUpload(input, out, query, len, chunked)
                }
                method == "POST" && path == Proto.PATH_CANCEL -> {
                    query["sessionId"]?.let { abortSession(it, "已取消") }
                    writeJson(out, 200, "{}")
                }
                else -> writeJson(out, 404, LsJson.encodeToString(ErrorResponse("Not found")))
            }
            runCatching { out.flush() }
        } catch (e: PayloadTooLargeException) {
            // ★ 413 必须单独接。
            //
            // 原来的 `catch (_: Exception)` 会把超限请求当成「对端中断」
            // 一声不吭地吞掉 —— 客户端收不到任何响应，只能一直等到超时。
            // 明确回 413，对方才知道是自己发太大了。
            Log.w(TAG, "请求体超限：${e.message}")
            runCatching {
                output?.let {
                    writeJson(it, 413, LsJson.encodeToString(ErrorResponse("Payload too large")))
                    it.flush()
                }
            }
        } catch (_: Exception) {
            // 对端中断很常见（用户点取消、切 WiFi），不值得记日志。
        } finally {
            runCatching { socket.close() }
        }
    }

    /**
     * 请求体超过 [MAX_JSON_BODY]。
     *
     * 用独立异常类型而不是 IllegalArgumentException，是为了在
     * [serve] 里能被单独 catch 出来、回 413 而不是笼统的 500。
     */
    private class PayloadTooLargeException(message: String) : Exception(message)

    private fun infoResponse(): InfoResponse {
        val ctx = appContext
        val store = ctx?.let { SettingsStore(it) }
        return InfoResponse(
            alias = store?.alias ?: SettingsStore.defaultAlias(),
            version = Proto.VERSION,
            deviceModel = "Android",
            deviceType = "mobile",
            fingerprint = identity?.fingerprint ?: "",
            download = false,
        )
    }

    // ---------------------------------------------------------------- prepare-upload

    private fun handlePrepare(socket: Socket, input: InputStream, output: OutputStream, body: ByteArray) {
        val req = runCatching { LsJson.decodeFromString<PrepareUploadRequest>(body.decodeToString()) }
            .getOrElse {
                writeJson(output, 400, LsJson.encodeToString(ErrorResponse("Bad request")))
                return
            }
        if (req.files.isEmpty()) {
            writeJson(output, 400, LsJson.encodeToString(ErrorResponse("No files provided")))
            return
        }

        // 同时只允许一条待确认请求。已经接受的批次可以并行上传。
        val busy = sessions.values.any { !it.accepted && it.latch.count > 0 }
        if (busy) {
            writeJson(output, 409, LsJson.encodeToString(ErrorResponse("Blocked by another session")))
            return
        }

        // 纯文字消息 / 剪贴板直达（单个 text 或 text/* 或 __ferry_clip__.txt 且带 preview）：
        // 注意 LocalSend / Ferry 桌面端会把 FileType.text 序列化为 "text"（不带斜杠），
        // 必须同时匹配 "text" 与 "text/*"，直接写入「实时」流并回 204，不落盘下载目录。
        if (req.files.size == 1) {
            val only = req.files.values.first()
            if (isRealtimeTextRequest(only.fileType, only.fileName, only.preview)) {
                postClipboard(
                    senderAlias = req.info.alias.ifBlank { "未知设备" },
                    channel = "Wi-Fi",
                    text = only.preview!!,
                )
                writeNoContent(output)
                return
            }
        }

        val sessionId = UUID.randomUUID().toString()
        val files = req.files.values.map {
            IncomingFile(
                fileId = it.id,
                fileName = sanitize(it.fileName),
                size = it.size,
                mimeType = it.fileType,
            )
        }
        val request = IncomingRequest(
            sessionId = sessionId,
            senderAlias = req.info.alias.ifBlank { "未知设备" },
            senderModel = req.info.deviceModel,
            files = files,
        )
        val session = Session(request)
        for (f in req.files.values) session.tokens[f.id] = UUID.randomUUID().toString()
        // 记下原始 FileDto，上传完拿 sha256 校验完整性。
        session.dtos = req.files.values.associateBy { it.id }
        sessions[sessionId] = session

        // 实时图片直达（单个 __ferry_clip_img__.* 且在安全上限内）：免确认自动存入私有目录。
        val isRealtimeImage = req.files.size == 1 && run {
            val only = req.files.values.first()
            TextShareHelper.isRealtimeImageFileName(only.fileName) &&
                only.size in 1L..TextShareHelper.MAX_REALTIME_IMAGE_BYTES
        }
        if (isRealtimeImage) {
            session.isRealtimeImage = true
            session.accepted = true
        } else {
            val store = appContext?.let { SettingsStore(it) }
            val auto = store?.autoAccept == true

            if (auto) {
                session.accepted = true
            } else {
                if (!_incoming.compareAndSet(null, request)) {
                    sessions.remove(sessionId)
                    writeJson(output, 409, LsJson.encodeToString(ErrorResponse("Blocked by another session")))
                    return
                }
                // prepare 请求体已读完，取消等待时电脑会关闭这条连接，还没有 sessionId。
                val decided = try {
                    awaitDecision(socket, input, session.latch)
                } finally {
                    _incoming.update { if (it?.sessionId == sessionId) null else it }
                }
                if (!decided || !session.accepted || sessions[sessionId] !== session) {
                    sessions.remove(sessionId)
                    writeJson(output, 403, LsJson.encodeToString(ErrorResponse("Rejected")))
                    return
                }
            }
        }

        synchronized(this) { session.batch.arm(android.os.SystemClock.elapsedRealtime()) }
        val tokens = session.tokens.toMap()
        val resp = PrepareUploadResponse(sessionId = sessionId, files = tokens)
        try {
            writeJson(output, 200, LsJson.encodeToString(resp))
        } catch (e: java.io.IOException) {
            sessions.remove(sessionId)
            throw e
        }
    }

    internal fun awaitDecision(socket: Socket, input: InputStream, latch: CountDownLatch): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        return try {
            socket.soTimeout = 250
            while (latch.count != 0L && System.nanoTime() < deadline) {
                try {
                    // 本服务每条连接只收一个请求。EOF 表示发送方已取消或离线。
                    if (input.read() == -1) return false
                } catch (_: java.net.SocketTimeoutException) {
                    // 尚未断开，继续等待本机的接受/拒绝。
                }
            }
            latch.count == 0L
        } catch (_: java.io.IOException) {
            false
        }
    }

    // ---------------------------------------------------------------- upload

    private fun handleUpload(
        input: InputStream,
        output: OutputStream,
        query: Map<String, String>,
        contentLength: Long,
        chunked: Boolean,
    ) {
        val sessionId = query["sessionId"]
        val fileId = query["fileId"]
        val token = query["token"]
        val session = sessionId?.let { sessions[it] }
        if (session == null || fileId == null || token == null ||
            session.tokens[fileId] != token
        ) {
            writeJson(output, 401, LsJson.encodeToString(ErrorResponse("Invalid token")))
            return
        }
        val file = session.request.files.firstOrNull { it.fileId == fileId }
        if (file == null) {
            writeJson(output, 400, LsJson.encodeToString(ErrorResponse("Unknown file")))
            return
        }
        // 有 Content-Length 就按长度读，没有就只接受 chunked。两者都没有说明对面
        // 既没给长度也不是流式，无法判断文件何时结束，只能拒绝。
        //
        // ★ 用 `< 0` 而不是 `<= 0`：Content-Length: 0 是**合法**的，
        // 表示一个 0 字节文件（空文本、.gitkeep、空 .json 之类）。
        // 原来写 `<= 0` 会把这种文件当成「缺长度」直接 400 拒掉，
        // 用户发一个空文件永远失败。
        if (!chunked && contentLength < 0) {
            writeJson(output, 400, LsJson.encodeToString(ErrorResponse("Missing Content-Length")))
            return
        }

        val ctx = appContext ?: run {
            writeJson(output, 500, LsJson.encodeToString(ErrorResponse("Server not ready")))
            return
        }
        val started = synchronized(this) {
            val ok = sessions[session.request.sessionId] === session && session.batch.begin(file, session.bytes.get(), visible = !session.isRealtimeImage)
            if (ok && !session.isRealtimeImage) publish(session)
            ok
        }
        if (!started) {
            writeJson(output, 409, LsJson.encodeToString(ErrorResponse("Upload no longer pending")))
            return
        }
        try {
            if (session.isRealtimeImage) {
                handleRealtimeImageUpload(ctx, session, file, input, output, contentLength, chunked)
            } else {
                receiveFile(ctx, session, file, input, output, contentLength, chunked)
            }
        } finally {
            synchronized(this) { session.batch.end(file, android.os.SystemClock.elapsedRealtime()) }
        }
    }

    private fun receiveFile(
        ctx: Context, session: Session, file: IncomingFile, input: InputStream, output: OutputStream,
        contentLength: Long, chunked: Boolean,
    ) {
        val fileId = file.fileId
        val saver = Saver.create(ctx, SettingsStore(ctx))
        val sink = session.bytes
        val expectedSha = session.dtos[fileId]?.sha256?.takeIf { it.isNotBlank() }
        val digest = expectedSha?.let { MessageDigest.getInstance("SHA-256") }
        var lastEmit = 0L
        var written = 0L

        // chunked 的分块头形如 "1a2f\r\n"，十六进制；0 表示体结束，后面还可能跟 trailer。
        var fixedRemaining = contentLength
        var chunkRemaining = 0L
        var bodyEnded = false

        /** 读到下一个 block 的可用长度；返回 false 表示 body 正常结束。 */
        fun advance(): Boolean {
            if (!chunked) {
                if (fixedRemaining <= 0) return false
                return true
            }
            while (chunkRemaining == 0L) {
                // 这里读不到块头是连接断了，不是正常结束，必须抛出去让调用方标记失败。
                val line = readLine(input) ?: throw IllegalStateException("连接提前断开")
                val size = line.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw IllegalStateException("分块头格式错误")
                if (size == 0L) {
                    // 读掉 trailer，官方客户端不发 trailer，但协议允许。
                    while (true) {
                        val t = readLine(input) ?: break
                        if (t.isEmpty()) break
                    }
                    return false
                }
                chunkRemaining = size
            }
            return true
        }

        try {
            saver.open(file.fileName, file.mimeType).use { out ->
                val buffer = ByteArray(IO_BUFFER)
                while (advance()) {
                    val avail = if (chunked) chunkRemaining else fixedRemaining
                    val want = minOf(buffer.size.toLong(), avail).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read < 0) throw IllegalStateException("连接提前断开")
                    check(sessions[session.request.sessionId] === session) { "已取消" }
                    out.write(buffer, 0, read)
                    digest?.update(buffer, 0, read)
                    written += read
                    if (chunked) {
                        chunkRemaining -= read
                        // 每个 chunk 的数据后面跟一个 CRLF，必须吃掉，否则会被当成下一块的头。
                        if (chunkRemaining == 0L) readLine(input)
                    } else {
                        fixedRemaining -= read
                    }
                    val now = sink.addAndGet(read.toLong())
                    if (now - lastEmit > PROGRESS_STEP) {
                        lastEmit = now
                        updateBatch(session) { progress(sink.get()) }
                    }
                }
                out.flush()
                bodyEnded = true
            }
        } catch (e: Exception) {
            sink.addAndGet(-written)
            updateBatch(session) { fail("接收失败：" + (e.message ?: "写入出错"), file, sink.get()) }
            // ★ 失败必须删掉半截文件。
            //
            // 不删的后果实测过：取消一次后手机里留下 142 KB 的
            // `cancel-test.png`；下次重传同名的只能叫 `xxx(1)`，
            // 用户会看到一堆 `(1)` `(2)` 的残件，还占空间。
            runCatching { saver.abort(file.fileName) }
                .onFailure { Log.w(TAG, "清理未完成文件失败：${it.message}") }
            writeJson(output, 500, LsJson.encodeToString(ErrorResponse("Write failed")))
            return
        }
        if (!bodyEnded) {
            sink.addAndGet(-written)
            updateBatch(session) { fail("接收失败：数据不完整", file, sink.get()) }
            // 同上：读到一半对端断了，文件内容不完整，必须清掉
            runCatching { saver.abort(file.fileName) }
                .onFailure { Log.w(TAG, "清理未完成文件失败：${it.message}") }
            writeJson(output, 500, LsJson.encodeToString(ErrorResponse("Write failed")))
            return
        }

        if (expectedSha != null && digest != null) {
            val actual = digest.digest().joinToString("") { "%02X".format(it) }
            if (!actual.equals(expectedSha, ignoreCase = true)) {
                sink.addAndGet(-written)
                updateBatch(session) { fail("校验和不符", file, sink.get()) }
                // ★ 校验不符说明内容和发送方声明的不一样，这个文件是坏的。
                //
                // 留着它比删掉更危险：用户会以为传成功了、打开发现打不开，
                // 而且这个坏文件还占着原名，重传只能变成 `xxx(1)`。
                runCatching { saver.abort(file.fileName) }
                    .onFailure { Log.w(TAG, "清理校验失败文件失败：${it.message}") }
                writeJson(output, 422, LsJson.encodeToString(ErrorResponse("Checksum mismatch")))
                return
            }
        }

        ReceiveHistory.record(ctx, saver, file.fileName, written, session.request.senderAlias, "Wi-Fi")
        updateBatch(session) {
            if (complete(file, sink.get())) sessions.remove(session.request.sessionId, session)
        }
        writeJson(output, 200, "")
    }

    /** 接收「实时」图片消息到 App 私有目录，避免弹出普通接收确认框或污染下载目录。 */
    private fun handleRealtimeImageUpload(
        ctx: Context,
        session: Session,
        file: IncomingFile,
        input: InputStream,
        output: OutputStream,
        contentLength: Long,
        chunked: Boolean,
    ) {
        val ext = TextShareHelper.imageExtFromMimeOrName(file.mimeType, file.fileName)
        RealtimeStore.init(ctx)
        val target = RealtimeStore.createImageTargetFile(ctx, ext)
        val dto = session.dtos[file.fileId]
        val expectedSha = dto?.sha256?.takeIf { it.isNotBlank() }
        val digest = expectedSha?.let { MessageDigest.getInstance("SHA-256") }

        var fixedRemaining = contentLength
        var chunkRemaining = 0L
        var bodyEnded = false
        var written = 0L

        fun advance(): Boolean {
            if (!chunked) return fixedRemaining > 0
            while (chunkRemaining == 0L) {
                val line = readLine(input) ?: throw IllegalStateException("连接提前断开")
                val size = line.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw IllegalStateException("分块头格式错误")
                if (size == 0L) {
                    while (true) {
                        val t = readLine(input) ?: break
                        if (t.isEmpty()) break
                    }
                    return false
                }
                chunkRemaining = size
            }
            return true
        }

        try {
            target.outputStream().buffered(IO_BUFFER).use { out ->
                val buffer = ByteArray(IO_BUFFER)
                while (advance()) {
                    val avail = if (chunked) chunkRemaining else fixedRemaining
                    val want = minOf(buffer.size.toLong(), avail).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read < 0) throw IllegalStateException("连接提前断开")
                    if (written + read > TextShareHelper.MAX_REALTIME_IMAGE_BYTES) {
                        throw IllegalStateException("实时图片超过大小上限")
                    }
                    check(sessions[session.request.sessionId] === session) { "已取消" }
                    out.write(buffer, 0, read)
                    digest?.update(buffer, 0, read)
                    written += read
                    if (chunked) {
                        chunkRemaining -= read
                        if (chunkRemaining == 0L) readLine(input)
                    } else {
                        fixedRemaining -= read
                    }
                }
                out.flush()
                bodyEnded = true
            }
        } catch (_: Exception) {
            runCatching { target.delete() }
            sessions.remove(session.request.sessionId)
            writeJson(output, 500, LsJson.encodeToString(ErrorResponse("Write failed")))
            return
        }

        if (!bodyEnded) {
            runCatching { target.delete() }
            sessions.remove(session.request.sessionId)
            writeJson(output, 500, LsJson.encodeToString(ErrorResponse("Write failed")))
            return
        }

        if (expectedSha != null && digest != null) {
            val actual = digest.digest().joinToString("") { "%02X".format(it) }
            if (!actual.equals(expectedSha, ignoreCase = true)) {
                runCatching { target.delete() }
                sessions.remove(session.request.sessionId)
                writeJson(output, 422, LsJson.encodeToString(ErrorResponse("Checksum mismatch")))
                return
            }
        }

        val caption = dto?.preview?.trim().orEmpty()
        RealtimeStore.addIncomingImage(
            senderAlias = session.request.senderAlias,
            channel = "Wi-Fi",
            imageFile = target,
            caption = caption,
        )
        postClipboard(
            senderAlias = session.request.senderAlias,
            channel = "Wi-Fi",
            text = caption.ifBlank { "[图片]" },
            recordToStore = false,
        )
        sessions.remove(session.request.sessionId)
        writeJson(output, 200, "")
    }

    // ---------------------------------------------------------------- HTTP 小工具

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\r'.code) {
                val next = input.read()
                if (next == '\n'.code || next < 0) return sb.toString()
                sb.append('\r')
                sb.append(next.toChar())
            } else if (b == '\n'.code) {
                return sb.toString()
            } else {
                sb.append(b.toChar())
            }
        }
    }

    private fun readHeaders(input: InputStream): Map<String, String> {
        val map = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }

    private fun isChunked(headers: Map<String, String>): Boolean =
        headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true

    /**
     * 按 Content-Length 或 chunked 读完整 body。json 接口的 body 都很小，直接进内存。
     *
     * @throws PayloadTooLargeException 超过 [MAX_JSON_BODY]，调用方要回 413。
     */
    private fun readBodyAny(input: InputStream, headers: Map<String, String>): ByteArray {
        if (!isChunked(headers)) {
            val len = headers["content-length"]?.toLongOrNull() ?: 0
            // ★ 先看长度再分配内存。
            //
            // 不检查的话，一个 `Content-Length: 2000000000` 的请求会让
            // ByteArray(2000000000) 当场抛 OutOfMemoryError —— 那是个 Error
            // 不是 Exception，我们外面的 catch (e: Exception) 兜不住，
            // 整个线程会挂掉。必须在分配之前拦住。
            if (len > MAX_JSON_BODY) {
                throw PayloadTooLargeException("请求体过大：$len 字节（上限 $MAX_JSON_BODY）")
            }
            return readBody(input, len)
        }
        val out = java.io.ByteArrayOutputStream()
        var chunkRemaining = 0L
        var total = 0L
        while (true) {
            while (chunkRemaining == 0L) {
                val line = readLine(input) ?: return out.toByteArray()
                val size = line.substringBefore(';').trim().toLongOrNull(16)
                    ?: return out.toByteArray()
                if (size == 0L) {
                    // 吃掉 trailer
                    while (true) {
                        val t = readLine(input) ?: break
                        if (t.isEmpty()) break
                    }
                    return out.toByteArray()
                }
                chunkRemaining = size
            }
            val buf = ByteArray(minOf(IO_BUFFER.toLong(), chunkRemaining).toInt())
            val read = input.read(buf, 0, buf.size)
            if (read < 0) return out.toByteArray()
            total += read
            // ★ chunked 没有 Content-Length 可以先看，只能边读边算。
            // 每块都检查，超了立刻停 —— 不能等读完了再说。
            if (total > MAX_JSON_BODY) {
                throw PayloadTooLargeException("请求体过大：已读 $total 字节（上限 $MAX_JSON_BODY）")
            }
            out.write(buf, 0, read)
            chunkRemaining -= read
            if (chunkRemaining == 0L) readLine(input)
        }
    }

    private fun readBody(input: InputStream, length: Long): ByteArray {
        if (length <= 0) return ByteArray(0)
        // 双保险：readBodyAny 已经查过，但这个方法也可能被别处直接调
        if (length > MAX_JSON_BODY) {
            throw PayloadTooLargeException("请求体过大：$length 字节（上限 $MAX_JSON_BODY）")
        }
        val bytes = ByteArray(length.toInt())
        var off = 0
        while (off < bytes.size) {
            val read = input.read(bytes, off, bytes.size - off)
            if (read < 0) break
            off += read
        }
        return bytes
    }

    private fun skip(input: InputStream, length: Long) {
        if (length <= 0) return
        var remaining = length
        val buffer = ByteArray(8 * 1024)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            remaining -= read
        }
    }

    private fun writeNoContent(output: OutputStream) {
        val head = "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeJson(output: OutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
            .append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
            .append("Content-Type: application/json\r\n")
            .append("Content-Length: ").append(bytes.size).append("\r\n")
            .append("Connection: close\r\n\r\n")
            .toString()
        output.write(head.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        // 请求体超过 MAX_JSON_BODY。没有这一行的话会落到 else 分支，
        // 状态行变成 "HTTP/1.1 413 Internal Server Error" —— 状态码对、
        // 但原因短语自相矛盾，排查时容易看懵。
        413 -> "Payload Too Large"
        422 -> "Unprocessable Entity"
        else -> "Internal Server Error"
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            if (idx < 0) {
                map[URLDecoder.decode(pair, "UTF-8")] = ""
            } else {
                map[URLDecoder.decode(pair.substring(0, idx), "UTF-8")] =
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return map
    }

    /**
     * 清洗对方给的文件名。
     *
     * 必须做：fileName 完全由对端控制，["../../databases/x", "/data/x"] 这种
     * 路径一旦被拼进真实路径就是任意文件写入。规则：去掉根、去掉 ., .., 空段，
     * 不允许冒号（Windows 盘符 / NTFS 数据流）。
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
}
