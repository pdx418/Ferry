package com.lsdlite

import android.net.Uri
import com.lsdlite.bt.BtFileEntry
import com.lsdlite.bt.BtIncoming
import com.lsdlite.bt.BtReceiveAction
import com.lsdlite.crypto.Identity
import com.lsdlite.crypto.testIdentity
import com.lsdlite.model.PickedFile
import com.lsdlite.net.HttpTransport
import com.lsdlite.net.LsException
import com.lsdlite.receive.IncomingFile
import com.lsdlite.receive.IncomingRequest
import com.lsdlite.receive.ClipboardIncoming
import com.lsdlite.receive.ReceiveService
import com.lsdlite.realtime.PrivateText
import com.lsdlite.receive.ReceiveBatch
import com.lsdlite.receive.ReceiveServer
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransferRegressionTest {
    // 桌面 JVM 没有系统 AndroidKeyStore，测试进程单独注入临时身份。
    private fun useTestIdentity() = ReflectionHelpers.setStaticField(Identity::class.java, "cached", testIdentity())

    @After fun clearCachedIdentity() = ReflectionHelpers.setStaticField(Identity::class.java, "cached", null)

    @Test fun androidIdentityUsesOneStableAliasAndSupportsBackgroundTls() {
        val spec = Identity.keySpec()
        assertEquals("ferry.lan.v1", spec.keystoreAlias)
        assertEquals(spec.keystoreAlias, Identity.keySpec().keystoreAlias)
        assertEquals("secp256r1", (spec.algorithmParameterSpec as java.security.spec.ECGenParameterSpec).name)
        assertFalse(spec.isUserAuthenticationRequired)
        assertTrue(spec.digests.contains(android.security.keystore.KeyProperties.DIGEST_NONE))
        assertTrue(spec.digests.contains(android.security.keystore.KeyProperties.DIGEST_SHA256))
        assertTrue(spec.purposes and android.security.keystore.KeyProperties.PURPOSE_SIGN != 0)
    }

    @Test fun bluetoothOffersHaveIndependentNotificationActionsAndExpiry() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val notifications = ctx.getSystemService(android.app.NotificationManager::class.java)
        val first = BtIncoming("first", "PC", listOf(BtFileEntry("1", "doc.txt", 7)))
        val second = first.copy(sessionId = "next", senderAlias = "cfat_hidden",
            files = listOf(BtFileEntry("2", "ferry://join/example.test/secret", 5)))
        try {
            BtReceiveAction.show(ctx, first, 120_000L)
            BtReceiveAction.show(ctx, second, 120_000L)
            val entries = notifications.activeNotifications.associateBy { it.tag }
            val a = entries.getValue("first").notification
            val b = entries.getValue("next").notification
            assertEquals("doc.txt", a.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
            assertEquals("文件名已隐藏", b.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
            assertFalse(b.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString().contains("cfat_hidden"))
            assertEquals(120_000L, a.timeoutAfter)
            assertEquals(listOf("拒绝", "接受"), a.actions.map { it.title.toString() })
            assertNotEquals(a.actions[0].actionIntent, a.actions[1].actionIntent)
            assertNotEquals(a.actions[1].actionIntent, b.actions[1].actionIntent)
            BtReceiveAction.dismiss(ctx, "first")
            assertTrue(notifications.activeNotifications.any { it.tag == "next" })
            assertFalse(notifications.activeNotifications.any { it.tag == "first" })
        } finally {
            BtReceiveAction.dismiss(ctx, "first")
            BtReceiveAction.dismiss(ctx, "next")
        }
    }

    @Test fun systemNotificationChecksEntireRealtimeMessageBeforeTruncationAndKeepsOrdinaryPreview() {
        val service = org.robolectric.Robolectric.buildService(ReceiveService::class.java).create()
        val app = service.get()
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        fun preview(message: String, channel: String = "Wi-Fi"): String {
            val clip = ClipboardIncoming("id", "电脑", channel, message)
            ReflectionHelpers.callInstanceMethod<Any?>(app, "postClipboard",
                ReflectionHelpers.ClassParameter.from(ClipboardIncoming::class.java, clip))
            val notification = manager.activeNotifications.single { it.id == 1003 }.notification
            assertEquals("来自 电脑 的实时消息（${channel}）",
                notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
            return notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        }
        try {
            assertEquals("第一行 第二行", preview("  第一行\n 第二行  "))
            assertEquals("普通".repeat(40), preview("普通".repeat(50)))
            assertEquals(PrivateText.HIDDEN_PREVIEW, preview("a".repeat(77) + "cfut_test"))
            assertEquals(PrivateText.HIDDEN_PREVIEW, preview("配文 ferry://join/test", "蓝牙"))
            assertEquals(PrivateText.HIDDEN_PREVIEW, preview("https://example.test/s/" + "b".repeat(22) + "#key"))
        } finally {
            manager.cancel(1003)
            service.destroy()
        }
    }

    @Test fun realPrepareRequestPromptsOn401AndEncodesThePinOnlyOnRetry() {
        useTestIdentity()
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val client = com.lsdlite.net.LocalSendClient(com.lsdlite.crypto.Identity.get(ctx))
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val peer = com.lsdlite.model.Device("电脑", "127.0.0.1", server.localPort, "http", "a")
            val responder = FutureTask {
                listOf("401 Unauthorized", "204 No Content").map { code ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val path = reader.readLine().split(" ")[1]
                        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
                        val length = headers.toList().first { it.startsWith("Content-Length:", true) }
                            .substringAfter(':').trim().toInt()
                        repeat(length) { check(reader.read() != -1) }
                        socket.getOutputStream().write(
                            "HTTP/1.1 $code\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()
                        )
                        path
                    }
                }
            }
            Thread(responder, "pin-test-server").start()
            val required = runCatching { client.sendClipboard(peer, "sample") }.exceptionOrNull()
            assertTrue(required is com.lsdlite.net.ReceivePinRequired)
            client.sendClipboard(peer, "sample", "09&A")
            val requests = responder.get(5, TimeUnit.SECONDS)
            assertTrue(requests[0].endsWith("/prepare-upload"))
            assertEquals(requests[0] + "?pin=09%26A", requests[1])
        }
    }

    @Test fun twoActivitiesAndTheReceiveServiceShareOneOutboxAcrossExitAndReturn() {
        useTestIdentity()
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val first = Any()
        val share = Any()
        val service = Any()
        val reopened = Any()
        try {
            val shared = TransferRuntime.acquire(first, app)
            assertSame(shared, TransferRuntime.acquire(share, app))
            assertSame(shared, TransferRuntime.acquire(service, app))
            shared.realtimeDraft.appendShared("第一段")
            TransferRuntime.release(first)
            TransferRuntime.release(share)
            val restored = TransferRuntime.acquire(reopened, app)
            assertSame(shared, restored)
            assertEquals("第一段", restored.realtimeDraft.text)
        } finally {
            listOf(first, share, service, reopened).forEach(TransferRuntime::release)
        }
    }

    @Test fun sharedTextIsAppendedWithoutDroppingTheExistingImageOrSending() {
        val draft = com.lsdlite.ui.RealtimeDraft()
        draft.text = "草稿"
        val picture = com.lsdlite.ui.RealtimeDraftImage(Uri.parse("content://test/draft"), "draft.png", 123)
        draft.image = picture
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND)
            .putExtra(android.content.Intent.EXTRA_TEXT, "https://example.test")
        draft.appendShared(MainActivity.sharedText(intent))
        assertEquals("草稿\nhttps://example.test", draft.text)
        assertSame(picture, draft.image)
        val other = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            clipData = android.content.ClipData.newPlainText("text", "附言")
        }
        assertEquals("附言", MainActivity.sharedText(other))
    }

    @Test fun completingAParallelUploadCannotEraseAnEarlierFailure() {
        val files = listOf("a", "b").map { IncomingFile(it, it, 1, "text/plain") }
        val batch = ReceiveBatch(IncomingRequest("test", "peer", null, files))
        assertTrue(batch.begin(files[0], 0))
        assertTrue(batch.begin(files[1], 0))
        batch.fail("保存失败", files[0], 0)
        batch.end(files[0], 100)
        assertFalse(batch.complete(files[1], 1))
        batch.end(files[1], 120)
        assertTrue(batch.latest!!.failed)
        assertEquals("保存失败", batch.latest!!.phase)
        assertEquals(listOf("b"), batch.latest!!.doneFiles)
        assertFalse(batch.begin(files[1], 1))
        assertTrue(batch.begin(files[0], 1))
        assertTrue(batch.complete(files[0], 2))
        assertFalse(batch.latest!!.failed)
        assertTrue(batch.latest!!.done)
    }

    @Test fun batchTimesOutOnlyBetweenFilesAndKeepsTheCompletedItems() {
        val files = listOf("one", "two").map { IncomingFile(it, it, 1, "text/plain") }
        val first = ReceiveBatch(IncomingRequest("a", "A", null, files))
        val second = ReceiveBatch(IncomingRequest("b", "B", null, files.take(1)))
        first.arm(0)
        assertTrue(first.begin(files[0], 0))
        assertFalse(first.expired(121_000))
        assertFalse(first.complete(files[0], 1))
        first.end(files[0], 122_000)
        assertFalse(first.expired(181_999))
        assertTrue(first.expired(182_000))
        first.fail("超时")
        assertTrue(first.latest!!.failed)
        assertEquals(listOf("one"), first.latest!!.doneFiles)
        assertTrue(second.begin(files[0], 0))
        assertTrue(second.latest!!.doneFiles.isEmpty())
        assertTrue(second.complete(files[0], 1))
        assertEquals(1, second.latest!!.doneFiles.size)
        assertFalse(second.latest!!.failed)
    }

    @Test fun concurrentUploadsKeepIndependentProgressAndWaitForAllActiveFiles() {
        val files = listOf("a", "b", "c").map { IncomingFile(it, it, 100, "image/jpeg") }
        val batch = ReceiveBatch(IncomingRequest("s", "电脑", null, files))
        assertTrue(batch.begin(files[1], 0))
        assertTrue(batch.begin(files[2], 0))
        assertFalse(batch.begin(files[2], 0))
        assertFalse(batch.complete(files[1], 100))
        batch.end(files[1], 1)
        assertFalse(batch.expired(90_000))
        assertTrue(batch.begin(files[0], 100))
        assertFalse(batch.complete(files[0], 200))
        assertTrue(batch.complete(files[2], 300))
        assertEquals(setOf("a", "b", "c"), batch.latest!!.doneFiles.toSet())
        assertTrue(batch.latest!!.done)
    }

    @Test fun favoriteRequiresOriginalDeviceEvenAtTheSameAddress() {
        val fav = com.lsdlite.model.Favorite("宿舍", "172.25.3.2", 53317, "a", true)
        val pc = com.lsdlite.model.Device("新名字", fav.ip, fav.port, "https", "a")
        assertTrue(fav.matches(pc))
        assertFalse(fav.matches(pc.copy(fingerprint = "b")))
        assertFalse(fav.matches(pc.copy(ip = "172.25.3.3")))
        assertFalse(fav.copy(fingerprint = "").matches(pc))
        val targets = com.lsdlite.ui.buildTargets(UiState(
            devices = listOf(pc.copy(fingerprint = "b")), favorites = listOf(fav),
        ))
        assertTrue(targets.any { it is com.lsdlite.ui.SendTarget.Lan })
        assertNull(targets.filterIsInstance<com.lsdlite.ui.SendTarget.Fav>().single().online)
    }

    @Test fun stagingKeepsSameSizedEditsAndEliminatesExactDuplicates() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = com.lsdlite.staging.StagingStore
        val src = java.io.File(ctx.filesDir, "report.txt")
        val file = PickedFile(Uri.fromFile(src), 65538, "report.txt")
        src.writeText("x".repeat(65536) + "85")
        assertEquals(1, store.addAll(ctx, listOf(file, file)).added)
        src.writeText("x".repeat(65536) + "95")
        assertEquals(1, store.addAll(ctx, listOf(file)).added)
        assertEquals(0, store.addAll(ctx, listOf(file)).added)
        assertEquals(setOf("85", "95"), store.items.value.map { java.io.File(it.path).readText().takeLast(2) }.toSet())
    }

    @Test fun outboxKeepsPrivateCopiesAndOnlyAutoSendsToTheChosenPeer() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = java.io.File(ctx.filesDir, "outbox")
        val box = Outbox(root)
        val to = Recipient("bt:A", "电脑")
        val files = listOf("a", "b", "c").map {
            val src = java.io.File(ctx.filesDir, it).apply { writeText(it) }
            PickedFile(Uri.fromFile(src), 1, "dir/$it")
        }
        box.enqueue(ctx, to, files, "", "")
        val batch = box.state.value.jobs.single()
        assertNull(box.state.value.ready(setOf(to.key)))
        box.change { it.copy(automatic = listOf(to)) }
        assertNull(box.state.value.ready(setOf("bt:B")))
        assertEquals(batch, box.state.value.ready(setOf(to.key)))
        box.replace(batch.id, batch.copy(files = batch.files.takeLast(1), error = "中断"))
        val restored = Outbox(root).also { it.load() }
        assertNull(restored.state.value.ready(setOf(to.key)))
        val remaining = restored.state.value.jobs.single()
        assertEquals("dir/c", restored.picked(remaining).single().relativeName)
        assertFalse(box.blob(batch.files.first()).exists())
        assertEquals("c", box.blob(remaining.files.single()).readText())
        restored.replace(batch.id, null)
        assertFalse(box.blob(remaining.files.single()).exists())
        assertTrue(java.io.File(ctx.filesDir, "c").exists())
    }

    @Test fun receivedFilesUseRealLocationsAndClearingOnlyDropsMetadata() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val history = com.lsdlite.receive.ReceiveHistory
        val file = java.io.File(ctx.filesDir, "saved.txt").apply { writeText("test") }
        val entry = com.lsdlite.receive.ReceivedFile(file.toURI().toString(), "saved.txt", "下载", 4, "A", "Wi-Fi", 1)
        history.add(ctx, entry)
        history.add(ctx, entry.copy(channel = "蓝牙"))
        assertEquals("蓝牙", history.items.value.single().channel)
        history.remove(ctx)
        assertTrue(history.items.value.isEmpty())
        assertEquals("test", file.readText())
    }

    @Test fun partialAcceptanceCountsOnlyAcceptedFiles() {
        val offered = TransferState("电脑", "10 个文件", 0, 100, "等待", fileCount = 10)
        val received = offered.accepted(3, 18)
        assertEquals(18L, received.total)
        assertEquals("已发送 3 项至 电脑，对方跳过 7 项", received.summary)
        assertEquals("已发送 10 项至 电脑", offered.accepted(10, 100).summary)
    }

    @Test fun removedCopiesDoNotDropOtherFilesWithTheSameName() {
        val staged = PickedFile(Uri.parse("file:///stage/1"), 12, "a.jpg")
        val other = staged.copy(uri = Uri.parse("content://album/1"))
        val kept = staged.copy(uri = Uri.parse("file:///stage/2"))
        val files = listOf(staged, other, kept)
        assertEquals(listOf(other, kept), withoutRemovedCopies(files, setOf("/stage/1")))
        assertEquals(listOf(other), withoutRemovedCopies(files, setOf("/stage/1", "/stage/2")))
    }

    @Test fun cancelOnlyDisconnectsTheCurrentBatch() {
        val first = HttpTransport.TransferCall()
        val next = HttpTransport.TransferCall()
        val conn = URL("http://127.0.0.1/").openConnection() as HttpURLConnection
        first.attach(conn)
        assertSame(conn, first.cancel())
        assertThrows(LsException::class.java) { first.attach(conn) }
        next.attach(conn)
        next.detach(conn)
        assertFalse(next.cancelled)
        assertNull(next.cancel())
    }

    @Test fun cancellingSenderReleasesPendingDecision() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { client ->
                server.accept().use { socket ->
                    val answer = FutureTask { ReceiveServer.awaitDecision(socket, socket.getInputStream(), CountDownLatch(1)) }
                    Thread(answer).start()
                    client.shutdownOutput()
                    assertFalse(answer.get(2, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test fun receiverCanAcceptAfterSeveralPolls() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use {
                server.accept().use { socket ->
                    val latch = CountDownLatch(1)
                    val answer = FutureTask { ReceiveServer.awaitDecision(socket, socket.getInputStream(), latch) }
                    Thread(answer).start()
                    Thread.sleep(550)
                    latch.countDown()
                    assertTrue(answer.get(2, TimeUnit.SECONDS))
                }
            }
        }
    }
}
