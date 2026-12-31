package com.lsdlite.migration

import android.content.Context
import com.lsdlite.model.Favorite
import com.lsdlite.model.StagedFile
import com.lsdlite.net.HttpTransport
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.realtime.RealtimeMessage
import com.lsdlite.realtime.RealtimeStore
import com.lsdlite.realtime.RealtimeType
import com.lsdlite.receive.ReceiveHistory
import com.lsdlite.receive.ReceivedFile
import com.lsdlite.staging.StagingStore
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable internal data class Stage(val name: String, val size: Long, val addedAt: Long)
@Serializable internal data class Bookmark(val label: String, val ip: String, val port: Int, val custom: Boolean)

@Serializable
internal data class MigrationData(
    val messages: List<RealtimeMessage>,
    val staged: List<Stage>,
    val received: List<ReceivedFile>,
    val bookmarks: List<Bookmark>,
) {
    fun sizes(): List<Long> = messages.filter { it.type == RealtimeType.IMAGE }.map { it.imageSize } +
        staged.map { it.size }

    fun validate() {
        require(messages.distinctBy { it.id }.size == messages.size)
        messages.forEach {
            require(it.id.isNotBlank() && it.imagePath == null && it.targetKey == null && it.errorMessage == null)
            if (it.type == RealtimeType.IMAGE) {
                require(it.imageSize > 0 && it.imageName?.none { c -> c in "/\\\u0000" } != false)
            } else require(it.text.isNotBlank() && it.imageSize == 0L)
        }
        staged.forEach {
            require(it.size > 0 && it.name.none { c -> c in "\\\r\n\t\u0000" })
            require(it.name.split('/').all { part -> part.isNotBlank() && part != "." && part != ".." })
        }
        val recordId = Regex("ferry-history:[0-9a-f]{64}")
        require(received.all { recordId.matches(it.uri) })
        bookmarks.forEach {
            require(it.label.none { c -> c in "\r\n\t\u0000" } && it.port in 1..65535)
            require(it.ip.none(Char::isWhitespace) && HttpTransport.parseIpv4Int(it.ip) != null)
        }
    }
}

internal data class MigrationReport(
    val messages: Int, val staged: Int, val received: Int, val bookmarks: Int, val skipped: Int = 0,
) {
    fun describe() = "实时 $messages 条，中转站 $staged 个文件，接收记录 $received 条，常用电脑 $bookmarks 台。" +
        if (skipped > 0) "\n跳过 $skipped 项重复或超出本机容量的记录，保留了本机原有内容。" else ""
}

internal data class VerifiedImport(val report: MigrationReport, val bookmarks: List<Bookmark>) {
    // Run on the same thread as the settings UI. Never import automatic trust or overwrite a local device.
    fun mergeBookmarks(settings: SettingsStore): MigrationReport {
        val local = settings.favorites
        val addresses = local.mapTo(hashSetOf()) { it.ip to it.port }
        val new = bookmarks.filter { addresses.add(it.ip to it.port) }
            .map { Favorite(it.label, it.ip, it.port, fingerprint = "", custom = it.custom) }
        if (new.isNotEmpty()) settings.favorites = local + new
        return report.copy(bookmarks = new.size, skipped = report.skipped + bookmarks.size - new.size)
    }
}

/** The archive contains an allowlist of data, never a dump of the app directory or preferences. */
internal object ManualMigration {
    private fun source(path: String, root: File): File {
        val file = File(path).canonicalFile
        check(file.parentFile == root.canonicalFile && file.isFile && file.length() > 0)
        return file
    }

    @Synchronized fun export(ctx: Context, output: OutputStream, password: CharArray): MigrationReport {
        RealtimeStore.init(ctx)
        ReceiveHistory.load(ctx)
        val files = mutableListOf<File>()
        val messages = RealtimeStore.forHistory(RealtimeStore.messages.value).map { message ->
            val clean = message.copy(imagePath = null, targetKey = null, errorMessage = null)
            if (message.type == RealtimeType.TEXT) clean else {
                val image = source(checkNotNull(message.imagePath), RealtimeStore.imagesDir(ctx))
                files.add(image)
                clean.copy(imageSize = image.length(), imageName = message.imageName?.substringAfterLast('/')
                    ?.substringAfterLast('\\'))
            }
        }
        val staged = StagingStore.items.value.map {
            val file = source(it.path, File(ctx.filesDir, "staging"))
            files.add(file)
            Stage(it.relativeName.replace('\\', '/'), file.length(), it.addedAt)
        }
        val records = ReceiveHistory.items.value.map(ReceivedFile::forMigration)
        val bookmarks = SettingsStore(ctx).favorites.map { Bookmark(it.label, it.ip, it.port, it.custom) }
        val data = MigrationData(messages, staged, records, bookmarks)
        MigrationArchive.write(output, password, data, files)
        return MigrationReport(messages.size, staged.size, records.size, bookmarks.size)
    }

    @Synchronized fun restore(ctx: Context, input: InputStream, password: CharArray): VerifiedImport {
        val parent = File(ctx.noBackupFilesDir, "ferry-restore")
        check(parent.isDirectory || parent.mkdir())
        // A process killed by the OS cannot execute finally. Restore is serialized above.
        parent.listFiles()?.filter { it.isDirectory && runCatching { UUID.fromString(it.name) }.isSuccess }
            ?.forEach { it.deleteRecursively() }
        val scratch = File(parent, UUID.randomUUID().toString())
        check(scratch.mkdir())
        try {
            val (data, files) = MigrationArchive.read(input, password, scratch)
            val attachments = files.iterator()
            val images = data.messages.filter { it.type == RealtimeType.IMAGE }
                .associate { it.id to attachments.next() }
            val staged = data.staged.map {
                StagedFile(attachments.next().absolutePath, it.name, it.size, it.addedAt)
            }
            RealtimeStore.init(ctx)
            val messagesAdded = RealtimeStore.importVerified(ctx, data.messages, images)
            val stagedAdded = StagingStore.importVerified(ctx, staged)
            val recordsAdded = ReceiveHistory.importVerified(ctx, data.received)
            val skipped = data.messages.size - messagesAdded + staged.size - stagedAdded +
                data.received.size - recordsAdded
            return VerifiedImport(
                MigrationReport(messagesAdded, stagedAdded, recordsAdded, 0, skipped), data.bookmarks
            )
        } finally {
            scratch.deleteRecursively()
        }
    }
}
