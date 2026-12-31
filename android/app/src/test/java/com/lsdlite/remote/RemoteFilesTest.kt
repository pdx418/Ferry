package com.lsdlite.remote

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.lsdlite.Outbox
import com.lsdlite.OutboxState
import com.lsdlite.batchCandidates
import com.lsdlite.UiState
import com.lsdlite.model.Device
import com.lsdlite.model.Favorite
import com.lsdlite.model.PickedFile
import com.lsdlite.model.MessageSource
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.realtime.HostFileProviderPaths
import com.lsdlite.realtime.RealtimeDirection
import com.lsdlite.realtime.RealtimeMessage
import com.lsdlite.realtime.RealtimeStore
import com.lsdlite.realtime.RealtimeType
import com.lsdlite.receive.ReceiveHistory
import com.lsdlite.recipients
import com.lsdlite.ui.SendTarget
import com.lsdlite.ui.buildTargets
import com.lsdlite.ui.invitationQr
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], instrumentedPackages = ["androidx.core.content"], shadows = [HostFileProviderPaths::class])
class RemoteFilesTest {
    private lateinit var ctx: Context
    private lateinit var settings: SettingsStore
    private lateinit var storage: RemoteFiles
    private val peer = RemotePeer("owner", "binding-1", "笔记本", "af".repeat(32), online = true)
    private val service = RemoteState(deployed = true, enabled = true, online = true, connected = true,
        id = "phone", peers = listOf(peer))
    private val authority get() = ctx.packageName + ".fileprovider"

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        val info = ctx.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        val provider = FileProvider().also { it.attachInfo(ctx, info) }
        ShadowContentResolver.registerProviderInternal(authority, provider)
        // 模拟系统拒绝 MediaStore 写入，走应用在受限 ROM 上的真实 FileSaver + FileProvider 路径。
        val unavailable = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        unavailable.attachInfo(ctx, null)
        ShadowContentResolver.registerProviderInternal("media", unavailable)
        settings = SettingsStore(ctx).also { it.realtimeAutoCopy = false }
        RealtimeStore.init(ctx)
        // clearAll 按产品约定保留收藏。Robolectric 同一测试进程会复用仓库单例。
        RealtimeStore.messages.value.filter { it.starred }.forEach { RealtimeStore.toggleStar(it.id) }
        RealtimeStore.clearAll()
        ReceiveHistory.remove(ctx)
        storage = RemoteFiles(ctx, settings)
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun entry(name: String, text: String): RemoteFile {
        val src = File(storage.engine.apply { mkdirs() }, newClientId()).apply { writeText(text) }
        return RemoteFile(name, src.length(), "text/plain", sha(src.readBytes()), src.absolutePath)
    }

    private fun offer(id: String, vararg files: RemoteFile) = RemoteTask(
        id = id, peer = peer.id, name = peer.name, direction = "receive", kind = "files",
        phase = "incoming", files = files.toList(), total = files.sumOf { it.size }, route = "direct",
    )

    private fun read(uri: String) = ctx.contentResolver.openInputStream(Uri.parse(uri))!!.use { it.readBytes() }
    private fun picked(file: File, name: String = file.name) =
        PickedFile(FileProvider.getUriForFile(ctx, authority, file), file.length(), name)

    @Test fun immutableOutgoingUriCopiesSurviveRestartAndOnlyOwnStaleCopiesAreRemoved() = runBlocking {
        val source = RealtimeStore.createImageTargetFile(ctx, "png").apply { writeText("before") }
        val input = picked(source, "相册/第一张.png")
        val first = storage.prepare("task-send", listOf(input), false).single().jsonObject
        val snapshot = File(first.getValue("path").jsonPrimitive.content)
        assertEquals("相册/第一张.png", first.getValue("name").jsonPrimitive.content)
        assertFalse(snapshot.toPath().startsWith(storage.engine.toPath()))
        source.writeText("change")
        assertEquals("before", snapshot.readText())
        val link = storage.prepare("task-link", listOf(input), false).single().jsonObject
        val shareFile = File(link.getValue("path").jsonPrimitive.content)
        val preserved = File(snapshot.parentFile, "other.txt").apply { writeText("keep") }
        val reopened = RemoteFiles(ctx, settings)
        reopened.recover(service.copy(tasks = listOf(RemoteTask("job", clientId = "task-send")),
            links = listOf(RemoteLink("link", clientId = "task-link"))))
        assertEquals("before", snapshot.readText())
        assertEquals("change", shareFile.readText())
        reopened.recover(service)
        assertFalse(snapshot.exists())
        assertFalse(shareFile.exists())
        assertEquals("keep", preserved.readText())
        assertEquals("change", source.readText())
    }

    @Test fun privateCredentialsAndMalformedPathsCannotBeSubmitted() {
        val secret = File(storage.root.apply { mkdirs() }, "master.sealed").apply { writeText("private") }
        val file = PickedFile(Uri.fromFile(secret), secret.length(), "照片.png")
        assertThrows(SecurityException::class.java) { runBlocking { storage.prepare("x", listOf(file), false) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { storage.prepare("../x", listOf(file), false) } }
        val item = entry("私人目录.txt", "private").copy(path = secret.absolutePath)
        val received = offer("job-auth", item).copy(phase = "received")
        assertThrows(RemoteFailure::class.java) { runBlocking { storage.publish(received, peer.key) } }
        assertTrue(ReceiveHistory.items.value.isEmpty())
        assertEquals("private", secret.readText())
    }

    @Test fun stagedFilesAndOutboxAreReadableButMetadataIsNotExposed() = runBlocking {
        val staged = File(File(ctx.filesDir, "staging").apply { mkdirs() }, "item.blob").apply { writeText("staging") }
        val selected = PickedFile(Uri.fromFile(staged), staged.length(), "相册/海上.jpg")
        val outbox = Outbox(File(ctx.noBackupFilesDir, "outbox"))
        outbox.enqueue(ctx, peer.recipient, listOf(selected), "", "")
        val job = outbox.state.value.jobs.single()
        val source = storage.prepare("stage", listOf(selected), false).single().jsonObject
        val queued = storage.prepare("queue", outbox.picked(job), false).single().jsonObject
        outbox.replace(job.id, null)
        assertEquals("staging", File(source["path"]!!.jsonPrimitive.content).readText())
        assertEquals("staging", File(queued["path"]!!.jsonPrimitive.content).readText())
    }

    @Test fun receivedBatchResumesOnlyMissingFilesAndNeverDuplicatesHistoryOnRetry() = runBlocking {
        val one = entry("一个目录/一.txt", "hello")
        val two = entry("一个目录/二.txt", "second")
        val incoming = offer("batch", one, two)
        assertTrue(storage.existing(incoming, null).isEmpty())
        // 接收时已选择默认目录，之后更改设置不应改变本批操作的目标。
        settings.saveTreeUri = "content://unavailable/tree/no-access"
        val actual = incoming.copy(phase = "received")
        File(two.path).writeText("change")
        val failed = runCatching { storage.publish(actual, peer.key) }
        assertTrue(failed.exceptionOrNull() is RemoteFailure)
        val savedOne = ReceiveHistory.items.value.single().uri
        assertArrayEquals("hello".encodeToByteArray(), read(savedOne))
        // 文件已写完，进程在异步历史索引落盘前被回收。
        ReceiveHistory.remove(ctx)
        File(two.path).writeText("second")
        val reopened = RemoteFiles(ctx, settings)
        val saved = reopened.publish(actual, peer.key)
        assertEquals(2, saved.size)
        assertEquals(savedOne, saved.first())
        assertArrayEquals("second".encodeToByteArray(), read(saved[1]))
        assertEquals(saved, reopened.publish(actual, peer.key))
        assertEquals(2, ReceiveHistory.items.value.size)
        assertEquals(one.sha256, ReceiveHistory.items.value.first { it.uri == savedOne }.sha256)
        assertEquals(2, File(SettingsStore.fallbackDir(ctx), "一个目录").listFiles()!!.size)
        ReceiveHistory.remove(ctx)
        assertEquals(saved, reopened.publish(actual, peer.key))
        assertTrue(ReceiveHistory.items.value.isEmpty())
    }

    @Test fun verifiedDeduplicationSurvivesRenameAndFallsBackAfterContentChanges() = runBlocking {
        val first = entry("old.txt", "same bytes")
        val initial = offer("first", first)
        storage.existing(initial, null)
        val saved = storage.publish(initial.copy(phase = "received"), peer.key).single()
        val again = offer("next", first.copy(name = "new-name.txt"))
        val existing = storage.existing(again, null).single().jsonObject
        val copy = File(existing["path"]!!.jsonPrimitive.content)
        assertEquals("same bytes", copy.readText())
        val duplicate = again.copy(phase = "received", files = listOf(again.files.single().copy(
            duplicate = true, path = copy.absolutePath)))
        assertEquals(listOf(saved), storage.publish(duplicate, peer.key))
        assertTrue(ReceiveHistory.items.value.single().reused)
        val changed = File(SettingsStore.fallbackDir(ctx), "old.txt")
        changed.writeText("changed!!!")
        assertTrue(storage.existing(offer("third", first), null).isEmpty())
        assertEquals("changed!!!", changed.readText())
    }

    @Test fun historyCheckpointsIncludeAllFilesAcrossBatchBoundaries() = runBlocking {
        val files = List(67) { entry("文件夹/编号" + it + ".txt", "内容" + it) }
        val job = offer("checkpoint", *files.toTypedArray())
        storage.existing(job, null)
        val uris = storage.publish(job.copy(phase = "received"), peer.key)
        assertEquals(files.size, uris.distinct().size)
        val json = ctx.getSharedPreferences("received_files", Context.MODE_PRIVATE).getString("files", null)
        val rows = remoteJson.parseToJsonElement(requireNotNull(json)).jsonArray
        assertEquals(uris.asReversed(), rows.map { it.jsonObject.getValue("uri").jsonPrimitive.content })
        assertEquals("内容66", read(uris.last()).decodeToString())
    }

    @Test fun duplicateCandidateEditedDuringTransferDoesNotLoseTheNewFile() = runBlocking {
        val file = entry("hello.txt", "hello")
        val original = offer("previous", file)
        storage.existing(original, null)
        val previous = storage.publish(original.copy(phase = "received"), peer.key).single()
        val requested = offer("requested", file)
        val copy = storage.existing(requested, null).single().jsonObject["path"]!!.jsonPrimitive.content
        File(SettingsStore.fallbackDir(ctx), "hello.txt").writeText("world")
        val arrived = requested.copy(phase = "received", files = listOf(file.copy(duplicate = true, path = copy)))
        val saved = storage.publish(arrived, peer.key).single()
        assertNotEquals(previous, saved)
        assertArrayEquals("hello".encodeToByteArray(), read(saved))
        assertArrayEquals("world".encodeToByteArray(), read(previous))
    }

    @Test fun identicalEmptyFileFollowsNewFolderButStaysSingleInTheSameFolder() = runBlocking {
        val first = entry("相册/一月/空文件.txt", "")
        val initial = offer("empty1", first)
        storage.existing(initial, null)
        val january = storage.publish(initial.copy(phase = "received"), peer.key).single()
        suspend fun reuse(id: String): String {
            val second = first.copy(name = "相册/二月/空文件.txt")
            val task = offer(id, second)
            val copy = storage.existing(task, null).single().jsonObject["path"]!!.jsonPrimitive.content
            val received = task.copy(phase = "received", files = listOf(second.copy(path = copy, duplicate = true)))
            return storage.publish(received, peer.key).single()
        }
        val february = reuse("empty2")
        assertNotEquals(january, february)
        assertEquals(february, reuse("empty3"))
        assertTrue(File(SettingsStore.fallbackDir(ctx), "相册/一月/空文件.txt").isFile)
        assertEquals(1, File(SettingsStore.fallbackDir(ctx), "相册/二月").listFiles()!!.size)
        assertEquals(2, ReceiveHistory.items.value.size)
        assertTrue(ReceiveHistory.items.value.first().reused)
    }

    @Test fun storageProviderTreeIdAndRelativeDirectoryAllMatterForReuse() {
        val a = "content://one.documents/tree/primary%3Ashare"
        val b = "content://two.documents/tree/primary%3Ashare"
        val c = "content://one.documents/tree/usb%3Ashare"
        val key = ReceiveHistory.destinationKey(a, "相册/a.jpg")
        assertEquals(key, ReceiveHistory.destinationKey(a, "相册/新名称.jpg"))
        assertNotEquals(key, ReceiveHistory.destinationKey(b, "相册/a.jpg"))
        assertNotEquals(key, ReceiveHistory.destinationKey(c, "相册/a.jpg"))
        assertNotEquals(key, ReceiveHistory.destinationKey(a, "相册/新目录/a.jpg"))
        assertNotEquals(key, ReceiveHistory.destinationKey(null, "相册/a.jpg"))
    }

    @Test fun fullSizeRealtimeCacheIsPromotedToAnIndependentOrdinaryDownload() = runBlocking {
        val cache = RealtimeStore.createImageTargetFile(ctx, "png")
        val block = ByteArray(128 * 1024) { it.toByte() }
        val md = MessageDigest.getInstance("SHA-256")
        cache.outputStream().use { output -> repeat(160) { output.write(block); md.update(block) } }
        val digest = md.digest().joinToString("") { "%02x".format(it) }
        val raw = RemoteFile("图册/图片.png", cache.length(), "image/png", digest, cache.absolutePath, duplicate = true)
        val task = offer("image-to-file", raw).copy(phase = "received", kind = "image")
        val saved = storage.publish(task, peer.key).single()
        assertTrue(cache.delete())
        val copy = File(SettingsStore.fallbackDir(ctx), "图册/图片.png")
        assertTrue(copy.isFile)
        assertEquals(raw.size, copy.length())
        assertEquals(raw.size, ctx.contentResolver.openInputStream(Uri.parse(saved))!!.use {
            it.copyRemote(null, raw.size, digest)
        })
        assertTrue(ReceiveHistory.items.value.single().reused)
    }

    @Test fun mixedBatchKeepsTextAndRealtimeImagesUseDurableHistory() = runBlocking {
        val file = entry("a.txt", "demo")
        val batch = offer("mix", file)
        storage.existing(batch, null)
        val arrived = batch.copy(phase = "received", text = "配文", route = "relay")
        val outputs = storage.publish(arrived, peer.key)
        assertEquals(outputs, storage.publish(arrived, peer.key))
        assertEquals("配文", RealtimeStore.messages.value.single().text)
        assertEquals("加密中转", RealtimeStore.messages.value.single().channel)
        val input = File(file.path)
        val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        input.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val image = RemoteFile("照片.png", input.length(), "image/png", sha(input.readBytes()), input.absolutePath)
        val photo = offer("photo", image).copy(phase = "received", kind = "clipboardImage")
        val saved = storage.publish(photo, peer.key).single()
        assertNotEquals(image.path, saved)
        assertArrayEquals(input.readBytes(), File(saved).readBytes())
        assertEquals(listOf(saved), RemoteFiles(ctx, settings).publish(photo, peer.key))
        val message = RealtimeStore.messages.value.last()
        assertEquals("8 × 6", message.imageDims)
        assertEquals(RealtimeDirection.INCOMING, message.direction)
        assertEquals(peer.key, message.targetKey)
        assertEquals(2, RealtimeStore.messages.value.size)
        assertEquals(1, ReceiveHistory.items.value.size)
    }

    @Test fun resumedOutgoingRealtimeReplacesItsSingleFailedHistoryRow() = runBlocking {
        val source = RealtimeStore.createImageTargetFile(ctx, "png")
        val bitmap = Bitmap.createBitmap(3, 5, Bitmap.Config.ARGB_8888)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val item = storage.prepare("local", listOf(picked(source)), true).single().jsonObject
        val file = RemoteFile(source.name, source.length(), "image/png", sha(source.readBytes()), item["path"]!!.jsonPrimitive.content)
        val failed = offer("outgoing", file).copy(direction = "send", clientId = "local", phase = "failed",
            kind = "realtimeImage", text = "演示", error = "连接中断")
        storage.publish(failed, peer.key)
        assertTrue(RealtimeStore.messages.value.single().failed)
        storage.publish(failed.copy(phase = "done", error = ""), peer.key)
        storage.clearSources("local")
        val message = RealtimeStore.messages.value.single()
        assertFalse(message.failed)
        assertEquals("演示", message.text)
        assertEquals(RealtimeDirection.OUTGOING, message.direction)
        assertTrue(File(message.imagePath!!).isFile)
    }

    @Test fun pinnedDeviceReusesLocalRouteAndMismatchedFingerprintStaysSeparate() {
        val device = Device(peer.name, "192.168.1.20", 53317, "https", peer.fingerprint)
        val favorite = Favorite(device.alias, device.ip, device.port, device.fingerprint)
        val state = UiState(remote = service, devices = listOf(device), favorites = listOf(favorite))
        val matched = buildTargets(state).single() as SendTarget.Remote
        assertEquals(device, matched.lan)
        assertEquals(peer.recipient, state.recipients().single())
        val changed = state.copy(devices = listOf(device.copy(fingerprint = "ab".repeat(32))), favorites = emptyList())
        assertEquals(2, buildTargets(changed).size)
        assertNull(buildTargets(changed).filterIsInstance<SendTarget.Remote>().single().lan)
    }

    @Test fun retryFromLanUpdatesTheOriginalBubbleAndKeepsItsTimestampAndImage() = runBlocking {
        val picture = RealtimeStore.createImageTargetFile(ctx, "png")
        val bitmap = Bitmap.createBitmap(3, 5, Bitmap.Config.ARGB_8888)
        picture.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val old = requireNotNull(RealtimeStore.addOutgoingImage(peer.name, "Wi-Fi", picture, "照片.png",
            "配文", failed = true, errorMessage = "网络已断开", targetKey = "wifi:host"))
        RealtimeStore.toggleStar(old.id)
        val id = retryClientId(old.id)
        val submitted = storage.prepare(id, listOf(picked(picture)), true).single().jsonObject
        val file = RemoteFile("照片.png", picture.length(), "image/png", sha(picture.readBytes()),
            submitted.getValue("path").jsonPrimitive.content)
        val job = offer("lan-retry", file).copy(clientId = id, direction = "send", phase = "failed",
            kind = "realtimeImage", text = old.text, error = "对方暂时断开")
        storage.publish(job, peer.key)
        val pending = RealtimeStore.messages.value.single()
        assertTrue(pending.failed)
        assertEquals(peer.key, pending.targetKey)
        assertEquals(old.id, pending.id)
        val done = job.copy(phase = "done", error = "", route = "relay")
        storage.publish(done, peer.key)
        storage.clearSources(id)
        storage.publish(done, peer.key)
        val updated = RealtimeStore.messages.value.single()
        assertEquals(old.timestampMs, updated.timestampMs)
        assertEquals(old.id, updated.id)
        assertEquals(old.imagePath, updated.imagePath)
        assertTrue(updated.starred)
        assertFalse(updated.failed)
        assertNull(updated.errorMessage)
        assertEquals("加密中转", updated.channel)
        assertTrue(picture.isFile)
        assertEquals(1, RealtimeStore.imagesDir(ctx).listFiles()!!.size)
        RealtimeStore.deleteMessage(updated.id)
    }

    @Test fun successfulRemoteTextRetryCannotDuplicateOrResurrectDeletedMessages() = runBlocking {
        val local = requireNotNull(RealtimeStore.addOutgoingText("Mac", "Wi-Fi", "原消息", failed = true))
        val job = RemoteTask("remote-retry", clientId = retryClientId(local.id), peer = peer.id, name = peer.name,
            direction = "send", kind = "realtimeText", phase = "done", text = local.text, route = "direct")
        storage.publish(job, peer.key)
        val delivered = RealtimeStore.messages.value.single()
        assertEquals(local.id, delivered.id)
        assertEquals("远程直连", delivered.channel)
        assertEquals(peer.key, delivered.targetKey)
        assertFalse(delivered.failed)
        RealtimeStore.deleteMessage(local.id)
        storage.clearReceipt(job.id)
        storage.publish(job, peer.key)
        assertTrue(RealtimeStore.messages.value.isEmpty())
    }

    @Test fun invitationRoundTripsThroughRealEncoderAndDecoder() {
        checkQr("ferry.example.test")
        checkQr("ferry-b7c18.device-9482.workers.dev")
    }

    private fun checkQr(domain: String) {
        val code = "ferry://join/$domain/" + "h".repeat(22) + "/" + "i".repeat(22) +
            "/" + "K".repeat(43) + "/1234567890000"
        val original = invitationQr(code)
        val bmp = Bitmap.createScaledBitmap(original, original.width * 6, original.height * 6, false)
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bmp.width, bmp.height, pixels))))
        assertEquals(code, decoded.text)
        original.recycle()
        bmp.recycle()
    }

    @Test fun deploymentRejectsDuplicateStartsPersistsOnlyReminderAndReadsTheAssignedAddress() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wire = Json(remoteJson) { encodeDefaults = true }
        val snapshot = AtomicReference(RemoteState())
        val notifications = CopyOnWriteArrayList<String>()
        val operations = CopyOnWriteArrayList<String>()
        val secret = "cfut_testonly_123456"
        val address = "ferry-b7c18.device-9482.workers.dev"
        val protocol = RemoteProtocol { bytes ->
            val op = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject.getValue("op").jsonPrimitive.content
            operations.add(op)
            val result = when (op) {
                "init", "state" -> wire.encodeToJsonElement(snapshot.get())
                "deploy" -> {
                    if (operations.count { it == "deploy" } == 1) throw RemoteFailure("令牌失效 $secret")
                    snapshot.set(service.copy(domain = address, owner = true))
                    JsonNull
                }
                else -> JsonNull
            }
            buildJsonObject { put("ok", true); put("data", result) }.toString().encodeToByteArray()
        }
        val controller = RemoteController(ctx, scope, settings, Outbox(File(ctx.noBackupFilesDir, "outbox")),
            "cd".repeat(32), notifications::add, protocol) { "M".repeat(43) }
        val target = DeploymentTarget.Workers("personal")
        try {
            assertFalse(controller.deploy(secret, target, false))
            controller.start()
            withTimeout(10000) { controller.local.first { it.ready } }
            assertTrue(controller.deploy(secret, target, false))
            val failed = withTimeout(10000) { controller.local.first { !it.deploying && it.actionError.isNotBlank() } }
            assertFalse(failed.toString().contains(secret))
            assertTrue(failed.reminder)
            assertTrue(settings.remoteRevokeReminder)
            assertTrue(controller.deploy(secret, target, false))
            assertFalse(controller.deploy(secret, target, false))
            withTimeout(10000) { controller.local.first { !it.deploying } }
            assertEquals(address, controller.state.value.domain)
            assertFalse(controller.deploy(secret, target, false))
            assertEquals(2, operations.count { it == "deploy" })
            assertTrue(notifications.none { it.contains(secret) })
            assertFalse(ctx.getSharedPreferences("lsdlite", Context.MODE_PRIVATE).all.toString().contains(secret))
            controller.dismissReminder()
            assertFalse(settings.remoteRevokeReminder)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun secretsCannotReplaceClipboardAutomaticallyEvenWithMultipleWindows() {
        val first = Any()
        val second = Any()
        assertTrue(RealtimeStore.mayAutoCopy("普通消息"))
        assertFalse(RealtimeStore.mayAutoCopy("cfut_example"))
        assertFalse(RealtimeStore.mayAutoCopy("token cfat_example"))
        assertFalse(RealtimeStore.mayAutoCopy("Ferry://join/example.test/id/secret"))
        assertFalse(RealtimeStore.mayAutoCopy("https://transfer.example.test/s/" + "j".repeat(22) + "#" + "K".repeat(43)))
        try {
            RealtimeStore.protectClipboard(first, true)
            RealtimeStore.protectClipboard(second, true)
            assertFalse(RealtimeStore.mayAutoCopy("普通消息"))
            RealtimeStore.protectClipboard(second, false)
            assertFalse(RealtimeStore.mayAutoCopy("普通消息"))
        } finally {
            RealtimeStore.protectClipboard(first, false)
            RealtimeStore.protectClipboard(second, false)
        }
        assertTrue(RealtimeStore.mayAutoCopy("普通消息"))
    }

    @Test fun newSensitiveTextCannotEnterOutboxAndOldPlaintextIsScrubbedWithoutLosingAttachments() {
        val root = File(ctx.noBackupFilesDir, "privacy-queue")
        val box = Outbox(root)
        val index = File(root, "tasks.json")
        val secret = "cfat_test_value"
        val source = RealtimeStore.createImageTargetFile(ctx, "png").apply { writeText("文件仍在") }
        val file = picked(source)
        assertThrows(IllegalArgumentException::class.java) {
            box.enqueue(ctx, peer.recipient, listOf(file), secret, "", source = MessageSource.TYPED)
        }
        assertThrows(IllegalArgumentException::class.java) {
            box.enqueue(ctx, peer.recipient, listOf(file.copy(clipboardText = secret)), "", "")
        }
        assertFalse(index.exists())
        assertTrue(root.listFiles().orEmpty().isEmpty())
        box.enqueue(ctx, peer.recipient, listOf(file), "普通文本", "")
        val old = box.state.value.jobs.single().copy(text = secret)
        val prior = OutboxState(jobs = listOf(old), automatic = listOf(peer.recipient))
        index.writeText(Json.encodeToString(prior))
        val restored = Outbox(root).apply { load() }
        val state = restored.state.value
        val blocked = state.jobs.single()
        assertTrue(blocked.restricted && blocked.text.isEmpty())
        assertFalse(index.readText().contains(secret))
        assertNull(state.ready(setOf(peer.key)))
        assertTrue(state.batchCandidates(service).isEmpty())
        assertEquals("文件仍在", restored.blob(blocked.files.single()).readText())
        assertTrue(Outbox(root).apply { load() }.state.value.jobs.single().restricted)
        restored.replace(blocked.id, null)
        assertFalse(restored.blob(blocked.files.single()).exists())
        assertEquals("文件仍在", source.readText())
        restored.enqueue(ctx, peer.recipient, emptyList(), "普通消息", "", error = "对方返回 cfut_serverError")
        assertFalse(index.readText().contains("cfut_serverError"))
        assertTrue(restored.state.value.jobs.single().review)
        assertTrue(restored.state.value.batchCandidates(service).isEmpty())
    }

    @Test fun realtimeAndMigrationKeepOrdinaryMessagesAndImagesButNeverPersistPrivateText() {
        val secret = "https://example.test/s/" + "i".repeat(22) + "#" + "K".repeat(43)
        val text = RealtimeMessage("secret", RealtimeDirection.INCOMING, peer.name, "远程直连",
            RealtimeType.TEXT, text = secret, starred = true)
        val normal = text.copy(id = "normal", text = "普通消息", starred = false, errorMessage = "cfut_privateError")
        val source = RealtimeStore.createImageTargetFile(ctx, "png").apply { writeText("附件") }
        val photo = text.copy(id = "photo", type = RealtimeType.IMAGE, imagePath = source.absolutePath,
            direction = RealtimeDirection.OUTGOING, text = "配文 ferry://join/example.test/invitation", starred = false)
        val history = listOf(normal, text, photo)
        try {
            history.forEach { RealtimeStore.commitRemote(ctx, it) }
            val json = File(ctx.filesDir, "realtime_history.json").readText()
            assertTrue(json.contains(normal.text))
            assertFalse(json.contains(secret))
            assertFalse(json.contains("cfut_privateError"))
            assertFalse(json.contains("ferry://join"))
            assertEquals(history, RealtimeStore.messages.value)
            val safe = listOf(normal.copy(errorMessage = null), photo.copy(text = ""))
            assertEquals(safe, RealtimeStore.forHistory(history))
            assertEquals(safe, remoteJson.decodeFromString<List<RealtimeMessage>>(json))
            assertEquals(0, RealtimeStore.importVerified(ctx, listOf(text.copy(id = "import")), emptyMap()))
            assertTrue(source.isFile)
        } finally {
            history.forEach { RealtimeStore.deleteMessage(it.id) }
        }
    }

    @Test fun privateTextIsLimitedToLiveDirectSubmissionsEvenIfNetworkDropsAfterConfirmation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val snapshot = AtomicReference(service)
        val accepted = CopyOnWriteArrayList<String>()
        val wire = Json(remoteJson) { encodeDefaults = true }
        val protocol = RemoteProtocol { bytes ->
            val request = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            val data = when (request.getValue("op").jsonPrimitive.content) {
                "init", "state" -> wire.encodeToJsonElement(snapshot.get())
                "send" -> {
                    accepted.add(request.getValue("clientId").jsonPrimitive.content)
                    JsonPrimitive("sent")
                }
                else -> JsonNull
            }
            buildJsonObject { put("ok", true); put("data", data) }.toString().encodeToByteArray()
        }
        val controller = RemoteController(ctx, scope, settings, Outbox(File(ctx.noBackupFilesDir, "privacy-outbox")),
            "cd".repeat(32), {}, protocol) { "M".repeat(43) }
        val secret = "ferry://join/example.test/id/secret"
        suspend fun submit(id: String, source: MessageSource = MessageSource.TYPED) =
            controller.send(peer.recipient, emptyList(), secret, false, id, source)
        try {
            controller.start()
            withTimeout(10000) { controller.state.first { it.ready(peer) } }
            assertTrue(runCatching { submit("out-job") }.exceptionOrNull() is RemoteFailure)
            assertTrue(runCatching { submit("clip", MessageSource.CLIPBOARD) }.exceptionOrNull() is RemoteFailure)
            assertEquals("sent", submit("explicit"))
            snapshot.set(service.copy(connected = false))
            assertTrue(runCatching { submit("late") }.exceptionOrNull() is RemoteFailure)
            assertEquals(listOf("explicit"), accepted)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun sendingAndRecoveryPreserveAllSevenKinds() {
        val empty = JsonArray(emptyList())
        val image = buildJsonObject { put("mime", "image/png") }
        val file = buildJsonObject { put("mime", "application/octet-stream") }
        val photo = JsonArray(listOf(image))
        assertEquals("files", outboundKind(JsonArray(listOf(file, image)), false, MessageSource.TYPED))
        assertEquals("image", outboundKind(photo, false, MessageSource.REALTIME))
        assertEquals("text", outboundKind(empty, false, MessageSource.TYPED))
        assertEquals("clipboardText", outboundKind(empty, false, MessageSource.CLIPBOARD))
        assertEquals("realtimeText", outboundKind(empty, false, MessageSource.REALTIME))
        assertEquals("clipboardImage", outboundKind(photo, true, MessageSource.CLIPBOARD))
        assertEquals("realtimeImage", outboundKind(photo, true, MessageSource.REALTIME))
        val root = File(ctx.noBackupFilesDir, "outbox")
        Outbox(root).enqueue(ctx, peer.recipient, emptyList(), "文字", "", source = MessageSource.TYPED)
        val restored = Outbox(root).apply { load() }
        assertEquals(MessageSource.TYPED, restored.state.value.jobs.single().source)
    }

    @Test fun controllerReportsNetworkBeforeAcceptAndSavesOnlyAfterDurableHistory() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val incoming = RemoteTask("incoming-test", peer = peer.id, name = peer.name, direction = "receive",
            phase = "incoming", kind = "realtimeText", textSize = 3, total = 3)
        val snapshot = AtomicReference(service.copy(tasks = listOf(incoming)))
        val log = CopyOnWriteArrayList<String>()
        val error = AtomicReference<String?>(null)
        val wire = Json(remoteJson) { encodeDefaults = true }
        val protocol = RemoteProtocol { bytes ->
            val request = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            val op = request["op"]!!.jsonPrimitive.content
            log.add(op)
            val data = when (op) {
                "init", "state" -> wire.encodeToJsonElement(snapshot.get())
                "accept" -> {
                    if ("network" !in log) error.set("缺少网络快照")
                    snapshot.set(service.copy(tasks = listOf(incoming.copy(phase = "received", text = "好"))))
                    JsonNull
                }
                "saved" -> {
                    if (RealtimeStore.messages.value.singleOrNull()?.text != "好") error.set("回执早于历史写入")
                    if (request["paths"]!!.jsonArray.isNotEmpty()) error.set("纯文字不应包含落盘路径")
                    snapshot.set(service.copy(tasks = listOf(incoming.copy(phase = "done"))))
                    JsonNull
                }
                "dismiss" -> { snapshot.set(service); JsonNull }
                else -> JsonNull
            }
            buildJsonObject { put("ok", true); put("data", data) }.toString().encodeToByteArray()
        }
        val controller = RemoteController(ctx, scope, settings, Outbox(File(ctx.noBackupFilesDir, "outbox")),
            "cd".repeat(32), { error.set(it) }, protocol) { "M".repeat(43) }
        try {
            controller.start()
            withTimeout(10000) { controller.state.first { it.deployed && it.tasks.isEmpty() } }
            assertNull(error.get())
            assertTrue(log.indexOf("network") < log.indexOf("accept"))
            assertTrue(log.indexOf("accept") < log.indexOf("saved"))
            assertTrue(log.indexOf("saved") < log.indexOf("dismiss"))
            assertEquals(1, log.count { it == "saved" })
            assertEquals("好", RealtimeStore.messages.value.single().text)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun oldWifiCallbacksCannotResumeAMeteredConnectionAsUnmetered() {
        val monitor = RemoteNetwork(ctx)
        val wifi = ShadowNetwork.newInstance(101)
        val cellular = ShadowNetwork.newInstance(102)
        val unmetered = ShadowNetworkCapabilities.newInstance()
        shadowOf(unmetered).apply {
            addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }
        val mobile = ShadowNetworkCapabilities.newInstance()
        shadowOf(mobile).apply {
            addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        monitor.onAvailable(wifi)
        monitor.onCapabilitiesChanged(wifi, unmetered)
        assertTrue(monitor.signal.value.online)
        assertFalse(monitor.signal.value.mobile)
        monitor.onAvailable(cellular)
        monitor.onCapabilitiesChanged(wifi, unmetered)
        assertFalse(monitor.signal.value.online)
        monitor.onCapabilitiesChanged(cellular, mobile)
        monitor.onLost(wifi)
        assertTrue(monitor.signal.value.online)
        assertTrue(monitor.signal.value.mobile)
        monitor.onLost(cellular)
        assertFalse(monitor.signal.value.online)
        monitor.onAvailable(wifi)
        monitor.onCapabilitiesChanged(wifi, unmetered)
        monitor.stop()
        monitor.onCapabilitiesChanged(wifi, unmetered)
        assertEquals(RemoteNetworkState(), monitor.signal.value)
    }

    @Test fun lateShareResumeKeepsItsSourceAndAnAcceptedRetryNeverReadsItsSourceAgain() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wire = Json(remoteJson) { encodeDefaults = true }
        val input = picked(RealtimeStore.createImageTargetFile(ctx, "png").apply { writeText("original") })
        val shareSource = File(storage.prepare("share-id", listOf(input), false).single().jsonObject["path"]!!.jsonPrimitive.content)
        val link = RemoteLink("web", clientId = "share-id", state = "empty", retainSource = true)
        val retry = RemoteTask("retry", clientId = retryClientId("bubble"), direction = "send", peer = peer.id,
            kind = "realtimeImage", phase = "waiting")
        val current = AtomicReference(service.copy(links = listOf(link), tasks = listOf(retry)))
        val operations = CopyOnWriteArrayList<String>()
        val protocol = RemoteProtocol { bytes ->
            val op = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject["op"]!!.jsonPrimitive.content
            operations.add(op)
            val data = if (op in setOf("init", "state")) wire.encodeToJsonElement(current.get()) else JsonNull
            buildJsonObject { put("ok", true); put("data", data) }.toString().encodeToByteArray()
        }
        val controller = RemoteController(ctx, scope, settings, Outbox(File(ctx.noBackupFilesDir, "outbox")),
            "cd".repeat(32), {}, protocol) { "M".repeat(43) }
        try {
            controller.start()
            withTimeout(10000) { controller.local.first { it.ready } }
            assertTrue(shareSource.isFile)
            val unreachable = PickedFile(Uri.parse("content://missing/no-grant"), 500, "gone.png")
            val id = controller.send(peer.recipient, listOf(unreachable), "", true, retry.clientId)
            assertEquals(retry.id, id)
            assertFalse("send" in operations)
            assertTrue(shareSource.isFile)
            current.set(current.get().copy(links = listOf(link.copy(retainSource = false))))
            controller.visible(this, true)
            withTimeout(10000) { while (shareSource.exists()) delay(15) }
            assertFalse(shareSource.exists())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }
}
