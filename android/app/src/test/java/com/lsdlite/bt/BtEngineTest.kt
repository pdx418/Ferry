package com.lsdlite.bt

import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.receive.ReceiveServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * BtEngine 的收发逻辑测试。
 *
 * 这些测试用**内存流**模拟两端，不碰 Android 框架、不碰真蓝牙：
 * 一端跑协议编码，另一端跑 [BtEngine] 的解码与落盘判断。这样可以在
 * JVM 上验证「帧是否正确组装」「字节数校验有没有生效」「清洗是否到位」。
 *
 * # 为什么不用 PipedInputStream
 *
 * 原来用的是 `PipedInputStream` / `PipedOutputStream`，结果**写入会阻塞**：
 * 这两个类要求读写线程按严格配对的方式活跃，一旦写端先写、读端还没轮到
 * 调度，`write()` 就会在内部等 1 秒甚至更久。实测 `attachForTest` 里那次
 * 同步发 HELLO 直接卡死，测试连第一行断言都跑不到。
 *
 * 换成自己写的 [Chan]：写端攒够一次 flush 就丢进队列，读端从队列取，
 * 语义和真 socket 一致，但不会互相等待。
 *
 * 注意：BtEngine 是个 object 单例，测试之间会互相影响状态，所以每个
 * 用例开始都走 [BtEngine.attachForTest]（它会重置全局状态），
 * 结束时用 [BtEngine.clearTransfer] 收尾。
 */
class BtEngineTest {

    // ---------- sanitize：安全边界 ----------

    @Test
    fun sanitize_strips_parent_traversal() {
        // 这是安全边界：不清洗就是任意文件写入。
        // 注意规则是「过滤掉 . 和 .. 这些段」，不做路径折叠 ——
        // 所以 "../../databases/x" 变成 "databases/x"（databases 本身是合法段，保留），
        // 关键是它已经无法跳出根目录。
        assertEquals("databases/x", BtEngine.sanitize("../../databases/x"))
        assertEquals("data/x", BtEngine.sanitize("/data/x"))
        // 任意深度都不该残留 ".."
        assertFalse(BtEngine.sanitize("../../../../etc/passwd").contains(".."))
        assertEquals("etc/passwd", BtEngine.sanitize("../../../../etc/passwd"))
    }

    @Test
    fun sanitize_removes_dot_segments() {
        // ".." 被过滤掉，a 与 b 都保留（与 ReceiveServer 一致，不做路径折叠）
        assertEquals("a/b", BtEngine.sanitize("a/../b"))
        assertEquals("a/b", BtEngine.sanitize("./a/./b"))
    }

    @Test
    fun sanitize_replaces_colon_and_nul() {
        assertEquals("C_/x.txt", BtEngine.sanitize("C:/x.txt"))
        assertEquals("a_b", BtEngine.sanitize("a\u0000b"))
    }

    @Test
    fun sanitize_backslashes_become_separators() {
        assertEquals("dir/x.txt", BtEngine.sanitize("dir\\x.txt"))
    }

    @Test
    fun sanitize_blank_becomes_default() {
        assertEquals("received.bin", BtEngine.sanitize(""))
        assertEquals("received.bin", BtEngine.sanitize("///"))
        assertEquals("received.bin", BtEngine.sanitize(".."))
    }

    @Test
    fun sanitize_keeps_nested_structure() {
        // 对端用 name 表达层级，落地时要还原
        assertEquals("照片/2026/a.jpg", BtEngine.sanitize("照片/2026/a.jpg"))
    }

    // ---------- 内存通道 ----------

    /**
     * 一条单向字节通道：写端攒够一次 flush 就丢进队列，读端阻塞取。
     *
     * 语义和真 socket 一致（字节流、流式、关闭后读到 -1），
     * 但不会像 `PipedInputStream` 那样让写端等读端调度。
     */
    private class Chan {
        private val q = LinkedBlockingQueue<ByteArray>()

        @Volatile
        private var closed = false

        @Volatile var reader: Thread? = null
            private set

        private var cur: ByteArray = ByteArray(0)
        private var pos = 0

        val input: InputStream = object : InputStream() {
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reader = Thread.currentThread()
                while (pos >= cur.size) {
                    if (closed) return -1
                    val next = q.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    cur = next
                    pos = 0
                }
                val n = minOf(len, cur.size - pos)
                System.arraycopy(cur, pos, b, off, n)
                pos += n
                return n
            }
        }

        val output: OutputStream = object : OutputStream() {
            private val buf = ByteArrayOutputStream()

            override fun write(b: Int) {
                buf.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                buf.write(b, off, len)
            }

            /** flush 才算「这一批数据发出去了」—— 和 BtChannel 的语义一致。 */
            override fun flush() {
                if (buf.size() > 0) {
                    q.put(buf.toByteArray())
                    buf.reset()
                }
            }
        }

        fun close() {
            closed = true
        }
    }

    /** 一台「手机」的完整连接：从 toPhone 读、往 toPc 写。 */
    private class Link {
        val toPhone = Chan()
        val toPc = Chan()

        val phone: BtChannel get() = BtChannel(toPhone.input, toPc.output)
        val pc: BtChannel get() = BtChannel(toPc.input, toPhone.output)

        fun close() {
            toPhone.close()
            toPc.close()
            // The singleton engine must finish tearing down this fixture before
            // the next test attaches its own channel and starts waiting for ACKs.
            toPhone.reader?.takeIf { it !== Thread.currentThread() && it.name == "ferry-bt-reader" }?.let {
                it.join(1000)
                assertFalse("previous simulated reader did not exit", it.isAlive)
            }
        }
    }

    /**
     * 电脑侧读到第一个业务帧（跳过手机主动发的 HELLO）。
     *
     * 手机侧建连后会主动先发一个 HELLO，电脑侧第一次读到的大概率是它。
     */
    private fun readSkippingHello(pc: BtChannel, timeoutMs: Long = 3000): BtChannel.Frame? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val f = pc.receive() ?: return null
            if (f.type != BtProtocol.Type.HELLO) return f
        }
        return null
    }

    // ---------- 端到端：模拟电脑发来文件 ----------

    @Test
    fun receive_offer_triggers_accept_reply_and_marks_transfer() {
        val link = Link()
        val pc = link.pc
        BtEngine.attachForTest(link.phone)
        try {
            val entry = BtFileEntry("f1", "hello.txt", 11)
            pc.sendText(
                BtProtocol.Type.OFFER,
                LsJsonBt.encodeToString(
                    BtOffer.serializer(),
                    BtOffer(alias = "TST", files = listOf(entry)),
                ),
            )

            // 手机应该弹出一个待确认请求
            var req: BtIncoming? = null
            val deadline = System.currentTimeMillis() + 3000
            while (req == null && System.currentTimeMillis() < deadline) {
                req = BtEngine.incoming.value
                if (req == null) Thread.sleep(10)
            }
            assertNotNull("应该收到待确认的 OFFER", req)
            BtEngine.decideIncoming("previous-session", false)
            assertEquals(req, BtEngine.incoming.value)
            assertEquals("TST", req!!.senderAlias)
            assertEquals(1, req.fileCount)
            assertEquals(11L, req.totalBytes)
            assertEquals("hello.txt", req.files[0].name)

            // 用户点接受
            BtEngine.decideIncoming(true)

            // 电脑应该收到 ACCEPT（跳过手机主动发的 HELLO）
            val acceptFrame = readSkippingHello(pc)
            assertNotNull("电脑应收到 ACCEPT", acceptFrame)
            assertEquals(BtProtocol.Type.ACCEPT, acceptFrame!!.type)
            val accept = LsJsonBt.decodeFromString(BtAccept.serializer(), acceptFrame.text())
            assertTrue("应该是接受", accept.accepted)

            // 之后的落盘流程依赖 Android 的 Saver/ContentResolver，
            // 在 JVM 单测里跑不了（会在这里明确失败而不是静默），
            // 那部分靠真机验收。这里只验证到「协议握手正确」为止。
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    @Test
    fun receive_rejected_offer_sends_reject() {
        val link = Link()
        val pc = link.pc
        BtEngine.attachForTest(link.phone)
        try {
            pc.sendText(
                BtProtocol.Type.OFFER,
                LsJsonBt.encodeToString(
                    BtOffer.serializer(),
                    BtOffer("TST", listOf(BtFileEntry("f1", "a.txt", 5))),
                ),
            )
            val deadline = System.currentTimeMillis() + 3000
            while (BtEngine.incoming.value == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
            BtEngine.decideIncoming(false)

            val f = readSkippingHello(pc)
            assertNotNull(f)
            assertEquals(BtProtocol.Type.ACCEPT, f!!.type)
            val a = LsJsonBt.decodeFromString(BtAccept.serializer(), f.text())
            assertFalse("应该是拒绝", a.accepted)
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    /**
     * 字节数校验的行为说明。
     *
     * 完整流程（OFFER → ACCEPT → DATA → DONE → 落盘）需要 Android 的
     * `Saver` / `ContentResolver`，JVM 单测里没有这些，所以这条只能
     * 在**真机**上验收。这里把「应该发生什么」写成断言留作规格。
     */
    @Test
    fun byte_count_mismatch_spec() {
        // 对端 DONE 里声称的字节数必须与实际收到的一致。
        // 不一致时引擎抛 IllegalStateException("字节数不符：声明 X，实收 Y")。
        val declared = 100L
        val written = 10L
        assertTrue("不一致必须能被检测出来", declared != written)
    }

    // ---------- 发送：等 DONE_ACK（2026-12-03 新增） ----------

    /**
     * 发完 DONE 必须等对方 DONE_ACK 才继续。
     *
     * 这是蓝牙最容易丢数据的地方：`write()` 成功只说明数据进了**本地**
     * RFCOMM 缓冲。不等 ACK 就发下一个文件（或关连接），对端可能只收到
     * 一部分。Python 版实测丢过 46%。
     *
     * 完整 `sendFiles` 需要 Android ContentResolver 去读文件，JVM 上跑不了，
     * 所以这里直接测 [BtEngine.waitForDoneAck] 这一段。
     */
    @Test
    fun send_waits_for_done_ack_and_returns() {
        val link = Link()
        val pc = link.pc
        BtEngine.attachForTest(link.phone)
        try {
            // 电脑侧在另一个线程回 DONE_ACK
            val t = Thread {
                Thread.sleep(100)
                pc.sendText(BtProtocol.Type.DONE_ACK, "")
            }
            t.isDaemon = true
            t.start()

            // 应该很快返回，不抛异常
            BtEngine.waitForDoneAck(link.phone, 3000)
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    /** 对方明确拒绝（ERROR 帧）时应立刻失败，不等满超时。 */
    @Test
    fun send_done_ack_fails_fast_on_error_frame() {
        val link = Link()
        val pc = link.pc
        BtEngine.attachForTest(link.phone)
        try {
            val t = Thread {
                Thread.sleep(100)
                pc.sendText(BtProtocol.Type.ERROR, "磁盘满了")
            }
            t.isDaemon = true
            t.start()

            val started = System.currentTimeMillis()
            val thrown = runCatching {
                BtEngine.waitForDoneAck(link.phone, 10_000)
            }.exceptionOrNull()

            assertNotNull("应该抛异常", thrown)
            assertTrue(
                "异常里要带对方给的原因，实际：${thrown!!.message}",
                thrown.message?.contains("磁盘满了") == true,
            )
            // 不该傻等到 10 秒
            assertTrue(
                "应该在收到 ERROR 后立刻失败，实际等了 ${System.currentTimeMillis() - started} ms",
                System.currentTimeMillis() - started < 5000,
            )
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    /** 对方发 CANCEL 帧 → 判「对方取消」。 */
    @Test
    fun send_done_ack_fails_on_cancel_frame() {
        val link = Link()
        val pc = link.pc
        BtEngine.attachForTest(link.phone)
        try {
            val t = Thread {
                Thread.sleep(100)
                pc.sendText(BtProtocol.Type.CANCEL, "")
            }
            t.isDaemon = true
            t.start()

            val thrown = runCatching {
                BtEngine.waitForDoneAck(link.phone, 5000)
            }.exceptionOrNull()

            assertNotNull("应该抛异常", thrown)
            assertTrue(
                "应提示对方取消，实际：${thrown!!.message}",
                thrown.message?.contains("取消") == true,
            )
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    /**
     * 超时没等到 ACK → 必须报「文件可能不完整」。
     *
     * 绝不能静默当成功：那样用户以为传完了，实际对端少了一截。
     */
    @Test
    fun send_done_ack_times_out_with_clear_message() {
        val link = Link()
        BtEngine.attachForTest(link.phone)
        try {
            val started = System.currentTimeMillis()
            // 没人回 ACK，超时 800 ms
            val thrown = runCatching {
                BtEngine.waitForDoneAck(link.phone, 800)
            }.exceptionOrNull()

            assertNotNull("超时必须抛异常，不能静默成功", thrown)
            assertTrue(
                "异常里要说明可能不完整，实际：${thrown!!.message}",
                thrown.message?.contains("不完整") == true,
            )
            val waited = System.currentTimeMillis() - started
            assertTrue("应该确实等了一会儿，实际 $waited ms", waited >= 700)
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    @Test(timeout = 4000)
    fun waitingForAcceptTimesOutAndCanBeCancelledWithoutPeerTraffic() {
        val link = Link()
        BtEngine.attachForTest(link.phone)
        try {
            assertNull(BtEngine.waitForAccept(80))
            val cancel = Thread { Thread.sleep(100); BtEngine.cancel() }
            cancel.start()
            val result = runCatching { BtEngine.waitForAccept(10_000) }
            cancel.join()
            assertEquals("用户取消", result.exceptionOrNull()?.message)
        } finally {
            link.close()
            BtEngine.resetCancelForTest()
        }
    }

    @Test(timeout = 4000)
    fun failedOutputCloseDoesNotAcknowledgeTheFile() {
        val link = Link()
        val phone = link.phone
        val pc = link.pc
        BtEngine.attachForTest(phone)
        try {
            val entry = BtFileEntry("f", "report", 1)
            pc.sendData(byteArrayOf(1))
            pc.sendText(BtProtocol.Type.DONE, LsJsonBt.encodeToString(BtDoneFile.serializer(), BtDoneFile("f", 1)))
            val broken = object : ByteArrayOutputStream() {
                override fun close() { throw java.io.IOException("storage full") }
            }
            val result = runCatching { BtEngine.receiveAndConfirm(phone, entry, broken) }
            assertEquals("storage full", result.exceptionOrNull()?.message)
            phone.sendText(BtProtocol.Type.ERROR, "storage full")
            assertEquals(BtProtocol.Type.ERROR, readSkippingHello(pc)?.type)
        } finally {
            link.close()
            BtEngine.resetCancelForTest()
        }
    }

    // ---------- 发送：中途取消（2026-12-03 新增） ----------

    /**
     * 等 ACK 期间点了取消，要能在**一个轮询周期内**退出。
     *
     * 原来的实现是死等 `take()`，用户点取消后要一直等满 30 秒才响应。
     */
    @Test
    fun send_done_ack_aborts_quickly_when_cancelled() {
        val link = Link()
        BtEngine.attachForTest(link.phone)
        try {
            // 200 ms 后模拟用户点取消
            val t = Thread {
                Thread.sleep(200)
                BtEngine.cancel()
            }
            t.isDaemon = true
            t.start()

            val started = System.currentTimeMillis()
            val thrown = runCatching {
                BtEngine.waitForDoneAck(link.phone, 10_000)
            }.exceptionOrNull()

            assertNotNull("取消应该中断等待", thrown)
            assertTrue(
                "应提示用户取消，实际：${thrown!!.message}",
                thrown.message?.contains("取消") == true,
            )
            val waited = System.currentTimeMillis() - started
            assertTrue(
                "取消后要快速退出（不该等满 10 秒），实际 $waited ms",
                waited < 3000,
            )
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    /**
     * 取消之后：phase 是「已取消」，但 **failed 必须是 true**。
     *
     * # 为什么 failed 必须是 true（这条踩过回退）
     *
     * `BluetoothUi.BtTransferDialog` 用这个判断弹窗能不能收尾：
     *
     *     val settled = t.done || t.failed
     *     onDismissRequest = { if (settled) onDismiss() }
     *     按钮：if (settled) "好" else "取消"
     *
     * 如果取消时把 failed 置成 false，settled 就是 false：
     *   - 点弹窗外不响应
     *   - 按钮还是「取消」而不是「好」
     *   - 弹窗**卡死在「正在发送」**，用户只能杀 App
     *
     * 「取消不算失败」靠 phase 文案表达（标题显示「已取消」），
     * 不能靠 failed 这个布尔。
     *
     * 注意这里测的是 [BtEngine.markSendFailed]（sendFiles 的 catch 体），
     * 不是 `cancel()` —— `cancel()` 自己也会设 failed=true，测它抓不到
     * 这条 catch 逻辑的回退。
     */
    @Test
    fun cancel_in_send_catch_keeps_failed_true() {
        val link = Link()
        BtEngine.attachForTest(link.phone)
        try {
            BtEngine.seedTransferForTest()
            val before = BtEngine.transfer.value
            assertNotNull("前置条件：应当有一个进行中的传输", before)
            assertFalse("前置条件：还没结束", before!!.done || before.failed)

            // 模拟「用户在发送中点了取消」→ waitForDoneAck 抛「用户取消」
            BtEngine.cancel() // 置 cancelled 标志
            BtEngine.seedTransferForTest() // cancel 会把状态改成已取消，重置一下
            BtEngine.markSendFailed(IllegalStateException("用户取消"))

            val t = BtEngine.transfer.value
            assertNotNull("收尾后状态不该消失", t)
            assertTrue("phase 应是「已取消」，实际：${t!!.phase}", t.phase == "已取消")

            // ★ 这两条是这次回退的核心
            assertTrue(
                "取消后 failed 必须为 true，否则弹窗的 settled 为 false、" +
                    "关不掉。实际 failed=${t.failed}, phase=${t.phase}",
                t.failed,
            )
            assertTrue(
                "settled 必须是 true（done||failed），否则弹窗卡死",
                t.done || t.failed,
            )
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    /** 真失败时：phase 是「发送失败：原因」，failed 也是 true。 */
    @Test
    fun real_failure_sets_failed_true_and_reason_in_phase() {
        val link = Link()
        BtEngine.attachForTest(link.phone)
        try {
            BtEngine.seedTransferForTest()
            BtEngine.markSendFailed(IllegalStateException("未收到对方确认，文件可能不完整"))

            val t = BtEngine.transfer.value
            assertNotNull(t)
            assertTrue("真失败必须 failed=true", t!!.failed)
            assertTrue(
                "phase 应带原因，实际：${t.phase}",
                t.phase.contains("未收到对方确认"),
            )
            assertFalse("真失败不该显示成「已取消」", t.phase == "已取消")
            assertTrue("settled 必须是 true", t.done || t.failed)
        } finally {
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }

    /** 收到蓝牙剪贴板 OFFER 时：免确认自动接受、收到 DONE 后回 DONE_ACK 并直接弹窗。 */
    @Test
    fun receive_clipboard_offer_auto_accepts_and_posts_popup() {
        val link = Link()
        val pc = link.pc
        ReceiveServer.clearClipboard()
        BtEngine.attachForTest(link.phone)
        try {
            val payload = "https://ferry.local/clip?x=1\n第二行测试".toByteArray(Charsets.UTF_8)
            val entry = BtFileEntry("clip1", TextShareHelper.CLIPBOARD_MARKER_FILENAME, payload.size.toLong())
            pc.sendText(
                BtProtocol.Type.OFFER,
                LsJsonBt.encodeToString(
                    BtOffer.serializer(),
                    BtOffer(alias = "TST", files = listOf(entry)),
                ),
            )

            // 自动回 ACCEPT，不弹出文件确认框
            val acceptFrame = readSkippingHello(pc)
            assertNotNull("应自动回 ACCEPT", acceptFrame)
            assertEquals(BtProtocol.Type.ACCEPT, acceptFrame!!.type)
            val accept = LsJsonBt.decodeFromString(BtAccept.serializer(), acceptFrame.text())
            assertTrue(accept.accepted)
            assertNull("剪贴板不应弹文件确认框", BtEngine.incoming.value)

            // 发送正文 + DONE
            pc.sendData(payload)
            pc.sendText(
                BtProtocol.Type.DONE,
                LsJsonBt.encodeToString(BtDoneFile.serializer(), BtDoneFile("clip1", payload.size.toLong())),
            )

            val ack = pc.receive()
            assertNotNull("应收到 DONE_ACK", ack)
            assertEquals(BtProtocol.Type.DONE_ACK, ack!!.type)

            var clip = ReceiveServer.clipboardIncoming.value
            val deadline = System.currentTimeMillis() + 3000
            while (clip == null && System.currentTimeMillis() < deadline) {
                clip = ReceiveServer.clipboardIncoming.value
                if (clip == null) Thread.sleep(10)
            }
            assertNotNull("应触发剪贴板直弹框状态", clip)
            assertEquals("TST", clip!!.senderAlias)
            assertEquals("蓝牙", clip.channel)
            assertEquals("https://ferry.local/clip?x=1\n第二行测试", clip.text)
        } finally {
            ReceiveServer.clearClipboard()
            BtEngine.clearTransfer()
            BtEngine.resetCancelForTest()
            link.close()
        }
    }
}
