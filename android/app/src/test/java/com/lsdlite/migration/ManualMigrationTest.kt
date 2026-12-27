package com.lsdlite.migration

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.lsdlite.model.Favorite
import com.lsdlite.model.StagedFile
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.realtime.RealtimeDirection
import com.lsdlite.realtime.RealtimeMessage
import com.lsdlite.realtime.RealtimeStore
import com.lsdlite.realtime.RealtimeType
import com.lsdlite.receive.ReceiveHistory
import com.lsdlite.receive.ReceivedFile
import com.lsdlite.staging.StagingStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManualMigrationTest {
    private lateinit var context: Context
    private lateinit var settings: SettingsStore
    private val password = "Ferry-迁移-Test".toCharArray()

    private fun emptyStores() {
        RealtimeStore.messages.value.forEach { RealtimeStore.deleteMessage(it.id) }
        StagingStore.clear(context)
        ReceiveHistory.remove(context)
        settings.favorites = emptyList()
    }

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        settings = SettingsStore(context)
        RealtimeStore.init(context)
        emptyStores()
    }

    private fun stage(data: ByteArray) {
        val file = File.createTempFile("stage", ".bin", context.cacheDir).apply { writeBytes(data) }
        val record = StagedFile(file.absolutePath, "资料/图表.bin", data.size.toLong(), 3L)
        assertEquals(1, StagingStore.importVerified(context, listOf(record)))
    }

    private fun export(): ByteArray = ByteArrayOutputStream().also {
        ManualMigration.export(context, it, password)
    }.toByteArray()

    private fun restore(bytes: ByteArray) = ManualMigration.restore(context, bytes.inputStream(), password)
        .mergeBookmarks(settings)

    @Test fun migrateAllStoresAndReopenWithoutSharingTrust() {
        val image = RealtimeStore.createImageTargetFile(context, "png")
        image.outputStream().use {
            Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        val original = image.readBytes()
        val msg = RealtimeStore.addOutgoingImage("Notebook", "Wi-Fi", image, "样张.png",
            "独有测试说明", targetKey = "sender-identity")!!
        RealtimeStore.toggleStar(msg.id)
        RealtimeStore.addOutgoingText("Notebook", "Wi-Fi", "你好 🛳", true, "private diagnostic", "target-key")
        val content = ByteArray(930_001) { (it % 251).toByte() }
        stage(content)
        ReceiveHistory.add(context, ReceivedFile("content://old/example", "原文.pdf", "下载", 91, "Office", "LAN", 5))
        settings.favorites = listOf(Favorite("工作电脑", "192.0.2.1", 53317, "private-fingerprint", true))
        settings.alias = "Old"
        settings.autoAccept = true

        val bytes = export()
        assertFalse(bytes.decodeToString().contains("独有测试说明"))
        assertFalse(export().contentEquals(bytes))
        val checkDir = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val data = MigrationArchive.read(bytes.inputStream(), password, checkDir).first
            val json = Json.encodeToString(data)
            listOf("content://", "sender-identity", "private diagnostic", "target-key",
                "private-fingerprint", "imagePath", "autoAccept").forEach { assertFalse(json.contains(it)) }
        } finally {
            checkDir.deleteRecursively()
        }

        emptyStores()
        settings.alias = "New"
        settings.autoAccept = false
        val report = restore(bytes)
        assertEquals(MigrationReport(2, 1, 1, 1), report)
        assertEquals("New", settings.alias)
        assertFalse(settings.autoAccept)
        assertEquals(Favorite("工作电脑", "192.0.2.1", 53317, "", true), settings.favorites.single())
        val newMessage = RealtimeStore.messages.value.single { it.type == RealtimeType.IMAGE }
        assertTrue(newMessage.starred)
        assertNotEquals(image.absolutePath, newMessage.imagePath)
        assertArrayEquals(original, File(newMessage.imagePath!!).readBytes())
        assertNull(newMessage.targetKey)
        assertEquals(0, RealtimeStore.unread.value)
        assertTrue(ReceiveHistory.items.value.single().imported)
        assertEquals("原文.pdf", ReceiveHistory.items.value.single().name)
        StagingStore.load(context)
        assertArrayEquals(content, File(StagingStore.items.value.single().path).readBytes())
        assertTrue(File(context.filesDir, "realtime_history.json").readText().contains(newMessage.id))
        assertEquals(MigrationReport(0, 0, 0, 0, 5), restore(bytes))
        assertEquals(1, RealtimeStore.imagesDir(context).listFiles()!!.size)
        assertEquals(1, File(context.filesDir, "staging").listFiles()!!.size)
    }

    @Test fun wrongPasswordTruncationSubstitutionAndTrailingBytesCannotPartiallyImport() {
        stage(ByteArray(540_000) { 6 })
        RealtimeStore.addOutgoingText("Laptop", "LAN", "旧数据")
        val bytes = export()
        emptyStores()
        val local = RealtimeStore.addOutgoingText("Notebook", "LAN", "保留我")!!
        assertThrows(Exception::class.java) {
            ManualMigration.restore(context, bytes.inputStream(), "Other-Password".toCharArray())
        }
        for (bad in listOf(
            bytes.copyOf(25), bytes.copyOf(bytes.size - 1), bytes + 0.toByte(),
            bytes.clone().also { it[it.size - 32] = (it[it.size - 32].toInt() xor 1).toByte() },
        )) {
            assertThrows(Exception::class.java) { restore(bad) }
            assertEquals(listOf(local), RealtimeStore.messages.value)
            assertTrue(StagingStore.items.value.isEmpty())
            assertTrue(File(context.noBackupFilesDir, "ferry-restore").listFiles()!!.isEmpty())
        }
    }

    @Test fun localDevicesAndFilesWinButSameSizedEditsSurvive() {
        val device = Favorite("旧电脑", "192.0.2.55", 53317, "previous")
        settings.favorites = listOf(device)
        stage(byteArrayOf(10, 20))
        val bytes = export()
        emptyStores()
        stage(byteArrayOf(20, 10))
        val trusted = device.copy(label = "已确认", fingerprint = "current")
        settings.favorites = listOf(trusted)
        assertEquals(MigrationReport(0, 1, 0, 0, 1), restore(bytes))
        assertEquals(listOf(trusted), settings.favorites)
        assertEquals(2, StagingStore.items.value.size)
        assertEquals(0, restore(bytes).staged)
    }

    @Test fun fullHistoryKeepsLocalMessagesAndRestoresStars() {
        val now = System.currentTimeMillis()
        val local = List(RealtimeStore.MAX_ENTRIES) {
            RealtimeMessage("local-$it", RealtimeDirection.OUTGOING, "Local", "LAN",
                RealtimeType.TEXT, text = "Local", timestampMs = now + it)
        }
        RealtimeStore.importVerified(context, local, emptyMap())
        val old = local.first().copy(id = "old", text = "Old", timestampMs = now - 1)
        val star = old.copy(id = "star", starred = true)
        assertEquals(1, RealtimeStore.importVerified(context, listOf(old, star), emptyMap()))
        assertEquals(listOf(star) + local, RealtimeStore.messages.value)
    }

    @Test fun rejectForeignPathsPrivilegedUrisAndInjectedFavoriteFields() {
        val base = MigrationData(emptyList(), emptyList(), emptyList(), emptyList())
        val bad = listOf(
            base.copy(staged = listOf(Stage("../bad", 1, 1))),
            base.copy(received = listOf(ReceivedFile("content://other", "file", "dir", 1, "a", "b", 1))),
            base.copy(bookmarks = listOf(Bookmark("label\tforged", "192.0.2.1", 53317, true))),
        )
        for (value in bad) assertThrows(IllegalArgumentException::class.java) { value.validate() }
    }

    @Test fun aPrivateFileOutsideTheImageDirectoryIsNeverExported() {
        val other = File(context.cacheDir, "unrelated").apply { writeText("local") }
        val msg = RealtimeStore.addOutgoingImage("Example", "LAN", other, "unrelated.png")!!
        assertThrows(IllegalStateException::class.java) { export() }
        assertTrue(other.exists())
        RealtimeStore.deleteMessage(msg.id)
    }
}
