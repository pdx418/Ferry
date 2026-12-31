package com.lsdlite.remote

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import com.lsdlite.mime.MimeTypes
import com.lsdlite.model.PickedFile
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.realtime.RealtimeDirection
import com.lsdlite.realtime.RealtimeMessage
import com.lsdlite.realtime.RealtimeStore
import com.lsdlite.realtime.RealtimeType
import com.lsdlite.receive.ReceiveHistory
import com.lsdlite.receive.ReceivedFile
import com.lsdlite.receive.ReceiveServer
import com.lsdlite.receive.Saver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID

private const val BUFFER = 128 * 1024
private val digestPattern = Regex("[a-f0-9]{64}")
private val reservedName = Regex("CON|NUL|PRN|AUX|CONIN[$]|CONOUT[$]|COM[0-9]|LPT[0-9]", RegexOption.IGNORE_CASE)

internal fun relativeRemoteName(name: String): String {
    val safe = name.replace('\\', '/')
    require(safe.isNotBlank() && safe.encodeToByteArray().size <= 4096 && safe.none {
        it.isISOControl() || it in ":?*\"|<>" || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    })
    require(safe.split('/').all { part ->
        part.isNotBlank() && !part.endsWith(' ') && !part.endsWith('.') && part.encodeToByteArray().size <= 255 &&
            !reservedName.matches(part.substringBefore('.').trimEnd())
    })
    return safe
}

internal fun newClientId() = UUID.randomUUID().toString()

internal suspend fun InputStream.copyRemote(
    output: OutputStream?, limit: Long, expected: String = "", progress: (Long) -> Unit = {},
): Long {
    val context = currentCoroutineContext()
    val digest = if (expected.isNotBlank()) MessageDigest.getInstance("SHA-256") else null
    val buffer = ByteArray(BUFFER)
    var count = 0L
    while (true) {
        context.ensureActive()
        val n = read(buffer)
        if (n < 0) break
        if (n == 0) continue
        if (n > limit - count) throw RemoteFailure("文件已变化或超过允许的大小")
        output?.write(buffer, 0, n)
        digest?.update(buffer, 0, n)
        count += n
        progress(count)
    }
    if (digest != null) {
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected) throw RemoteFailure("文件内容已变化，请重新核对")
    }
    return count
}

@Serializable
private data class Receipt(
    val destination: String? = null,
    val candidates: Map<Int, String> = emptyMap(),
    val recorded: String = "",
    val image: String? = null,
)

/**
 * Rust 只接触可跨进程重开的普通文件。系统分享、SAF、相册临时 URI 在用户确认时取私有快照。
 * 引擎自己管理 engine 子目录，本类只管理 sources 和 delivery 下本机创建的文件。
 */
internal class RemoteFiles(private val context: Context, private val settings: SettingsStore) {
    val root = File(context.noBackupFilesDir, "ferry-remote")
    val engine = File(root, "engine")
    private val sourceRoot = File(root, "sources")
    private val receiptRoot = File(root, "delivery")

    private fun dir(parent: File, id: String): File {
        require(validId.matches(id))
        return File(parent, id).also {
            check(it.canonicalFile.parentFile == parent.canonicalFile)
        }
    }

    private fun receiptFile(id: String) = File(dir(receiptRoot, id), "receipt.json")
    private fun receipt(id: String): Receipt {
        val file = receiptFile(id)
        return if (file.isFile) remoteJson.decodeFromString(file.readText()) else Receipt()
    }

    private fun checkpoint(id: String, entry: Receipt) {
        receiptFile(id).writeAtomically(remoteJson.encodeToString(entry).encodeToByteArray())
    }

    fun changeDestination(id: String, tree: String) {
        checkpoint(id, receipt(id).copy(destination = tree))
    }

    // 分开追加每个输出，避免每完成一项都重写两万个 URI。半条记录会被忽略。
    private fun journal(id: String) = File(dir(receiptRoot, id), "outputs.jsonl")
    private fun outputs(id: String): Map<Int, String> {
        val file = journal(id)
        if (!file.isFile) return emptyMap()
        val result = mutableMapOf<Int, String>()
        file.forEachLine { line ->
            if (line.isNotBlank()) {
                val item = runCatching { remoteJson.parseToJsonElement(line).jsonObject }.getOrNull()
                val index = item?.get("i")?.jsonPrimitive?.intOrNull
                val uri = item?.get("uri")?.jsonPrimitive?.contentOrNull
                if (index != null && uri != null) result[index] = uri
            }
        }
        return result
    }

    private fun recordTarget(id: String, index: Int, target: String) {
        val line = buildJsonObject { put("i", index); put("uri", target) }
        val file = journal(id)
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { stream ->
            stream.write(("\n" + line.toString() + "\n").encodeToByteArray())
            stream.fd.sync()
        }
    }

    fun clearSources(clientId: String) = removeCopies(sourceRoot, clientId)
    fun clearReceipt(id: String) = removeCopies(receiptRoot, id)

    private fun removeCopies(parent: File, id: String) {
        if (!id.matches(validId)) return
        val folder = dir(parent, id)
        folder.listFiles()?.filter { it.name == "receipt.json" || it.name == "outputs.jsonl" ||
            it.name.matches(Regex("[0-9]+[.](blob|candidate)")) ||
            (it.name.startsWith("ferry-") && it.name.endsWith(".tmp"))
        }?.forEach { it.delete() }
        folder.delete()
    }

    /** 仅在引擎完成启动并拿到完整任务清单后执行，避免与尚未登记的入队操作竞态。 */
    fun recover(state: RemoteState) {
        val clients = (state.tasks.map { it.clientId } + state.links.map { it.clientId }).toSet()
        val ids = state.tasks.mapTo(hashSetOf()) { it.id }
        sourceRoot.listFiles()?.filter { it.isDirectory && it.name !in clients }?.forEach { clearSources(it.name) }
        receiptRoot.listFiles()?.filter { it.isDirectory && it.name !in ids }?.forEach { clearReceipt(it.name) }
    }

    suspend fun prepare(
        clientId: String, files: List<PickedFile>, image: Boolean, progress: (String) -> Unit = {},
    ): JsonArray {
        require(!image || files.size == 1)
        if (files.isEmpty()) return JsonArray(emptyList())
        if (files.size > 20_000) throw RemoteFailure("单次最多发送 20000 个文件，请分批发送")
        val names = try { files.map { relativeRemoteName(it.relativeName) } } catch (_: IllegalArgumentException) {
            throw RemoteFailure("文件名或文件夹路径不受支持，请重命名后重试")
        }
        if (names.distinctBy { it.lowercase() }.size != names.size) {
            throw RemoteFailure("同一目录存在重名文件，请改名后重试")
        }
        val folder = dir(sourceRoot, clientId)
        check(folder.mkdirs() || folder.isDirectory)
        var updateAt = 0L
        val entries = files.mapIndexed { index, picked ->
            currentCoroutineContext().ensureActive()
            when (picked.uri.scheme) {
                "content" -> require(!picked.uri.authority.isNullOrBlank())
                "file" -> {
                    // 外部输入不得借用 Ferry 的权限将凭据、设置、历史索引等私有文件发出。
                    val parent = File(requireNotNull(picked.uri.path)).canonicalFile.parentFile
                    val permitted = listOf(File(context.cacheDir, "text-share"), File(context.filesDir, "staging"),
                        RealtimeStore.imagesDir(context), File(context.noBackupFilesDir, "outbox"))
                    if (permitted.none { it.canonicalFile == parent }) throw SecurityException()
                }
                else -> throw SecurityException()
            }
            val name = names[index]
            val dest = File(folder, "$index.blob")
            val limit = if (image) TextShareHelper.MAX_REALTIME_IMAGE_BYTES else Long.MAX_VALUE
            if (picked.size > limit) throw RemoteFailure("图片超过 20 MB，请改用「选文件」发送")
            val now = System.nanoTime()
            if (index == 0 || now >= updateAt || index == files.lastIndex) {
                progress("正在准备 " + (index + 1) + " / " + files.size + " · " + picked.displayName)
                updateAt = now + 150_000_000L
            }
            if (!dest.isFile) {
                val temp = File.createTempFile("ferry-", ".tmp", folder)
                try {
                    val bytes = context.contentResolver.openInputStream(picked.uri)?.use { input ->
                        FileOutputStream(temp).use { output ->
                            input.copyRemote(output, limit) { count ->
                                val tick = System.nanoTime()
                                if (tick >= updateAt) {
                                    val size = if (picked.size > 0L) " / " + trafficSize(picked.size) else ""
                                    progress("正在准备 " + (index + 1) + " / " + files.size + " · " + trafficSize(count) + size)
                                    updateAt = tick + 250_000_000L
                                }
                            }.also { output.fd.sync() }
                        }
                    } ?: throw RemoteFailure("无法打开所选文件，请重新选择")
                    if (picked.size >= 0 && picked.size != bytes) throw RemoteFailure("源文件已变化，请重新选择")
                    if (image && bytes == 0L) throw RemoteFailure("图片为空，无法发送")
                    check(temp.renameTo(dest))
                } finally {
                    temp.delete()
                }
            }
            val mime = runCatching { context.contentResolver.getType(picked.uri) }.getOrNull()
                ?: MimeTypes.guess(name) ?: MimeTypes.FALLBACK
            buildJsonObject { put("path", dest.absolutePath); put("name", name); put("mime", mime) }
        }
        return JsonArray(entries)
    }

    private fun candidate(id: String, index: Int) = File(dir(receiptRoot, id), "$index.candidate")

    private suspend fun verifiedUri(raw: String, item: RemoteFile, output: File? = null): Boolean {
        if (!item.sha256.matches(digestPattern) || item.size < 0L) return false
        val uri = raw.toUri()
        if (uri.scheme != "content") return false
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val count = if (output == null) input.copyRemote(null, item.size, item.sha256)
                else FileOutputStream(output).use { out -> input.copyRemote(out, item.size, item.sha256) }
                count == item.size
            } == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun sameDestination(previous: ReceivedFile, tree: String?, path: String, key: String): Boolean {
        if (previous.imported || previous.destinationKey.isNotBlank() && previous.destinationKey != key) return false
        val uri = previous.uri.toUri()
        if (uri.scheme != "content") return false
        val directory = Saver.split(path).first
        if (tree != null) {
            val expected = tree.toUri()
            if (uri.authority != expected.authority || !DocumentsContract.isTreeUri(uri) ||
                DocumentsContract.getTreeDocumentId(uri) != DocumentsContract.getTreeDocumentId(expected)) return false
            return previous.destinationKey.isNotEmpty() || previous.folder ==
                listOf(settings.decodeTreeLabel(tree), directory).filter { it.isNotBlank() }.joinToString("/")
        }
        if (uri.authority == context.packageName + ".fileprovider") {
            // 实时图片与导出缓存随时可能清理，绝不能作为普通下载文件的永久去向。
            val normalized = uri.path.orEmpty().replace('\\', '/').trimStart('/')
            return normalized.startsWith("received/") &&
                normalized.removePrefix("received/").substringBeforeLast('/', "") == directory
        }
        if (Build.VERSION.SDK_INT < 29 || uri.authority != MediaStore.AUTHORITY) return false
        // 系统下载项可能已被用户移动。再检查一次当前相对位置。
        val expected = listOf(android.os.Environment.DIRECTORY_DOWNLOADS, SettingsStore.DEFAULT_SUBDIR, directory)
            .filter { it.isNotBlank() }.joinToString("/")
        return runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
                ?.use { it.moveToFirst() && it.getString(0)?.trimEnd('/') == expected } == true
        }.getOrDefault(false)
    }

    /** 只读取曾由 Ferry 亲自接收、仍有权限的候选；重读完整内容再由原生引擎独立核验。 */
    suspend fun existing(task: RemoteTask, destination: String?): JsonArray {
        validateIncoming(task)
        if (task.chat) return JsonArray(emptyList())
        ReceiveHistory.load(context)
        val history = ReceiveHistory.items.value.filterNot { it.imported }.groupBy { it.size }
        val result = mutableListOf<JsonElement>()
        val saved = mutableMapOf<Int, String>()
        val folder = dir(receiptRoot, task.id)
        check(folder.mkdirs() || folder.isDirectory)
        for ((index, item) in task.files.withIndex()) {
            currentCoroutineContext().ensureActive()
            val temp = candidate(task.id, index)
            val possible = history[item.size].orEmpty().filter {
                it.sha256 == item.sha256 || (it.sha256.isEmpty() && it.name == item.name.substringAfterLast('/'))
            }
            if (possible.isEmpty()) continue
            val location = ReceiveHistory.destinationKey(destination, ReceiveServer.sanitize(relativeRemoteName(item.name)))
            for (previous in possible.sortedByDescending { it.destinationKey == location }) {
                if (verifiedUri(previous.uri, item, temp)) {
                    saved[index] = previous.uri
                    result += buildJsonObject { put("index", index); put("path", temp.absolutePath) }
                    break
                }
                temp.delete()
            }
        }
        checkpoint(task.id, Receipt(destination = destination, candidates = saved))
        return JsonArray(result)
    }

    private fun checkedFile(task: RemoteTask, item: RemoteFile): File {
        val file = File(item.path).canonicalFile
        val allowed = if (task.sending) {
            file.parentFile == dir(sourceRoot, task.clientId).canonicalFile
        } else {
            file.toPath().startsWith(engine.canonicalFile.toPath()) ||
                (item.duplicate && (file.parentFile == dir(receiptRoot, task.id).canonicalFile ||
                    file.parentFile == RealtimeStore.imagesDir(context).canonicalFile))
        }
        if (!allowed || !file.isFile || file.length() != item.size) {
            throw RemoteFailure("接收副本不可用，请检查文件后重试")
        }
        return file
    }

    private suspend fun saveFile(task: RemoteTask, index: Int, entry: Receipt): String {
        val item = task.files[index]
        val path = ReceiveServer.sanitize(relativeRemoteName(item.name))
        val previous = entry.candidates[index]?.let { raw -> ReceiveHistory.items.value.firstOrNull { it.uri == raw } }
        if (item.duplicate && previous != null &&
            sameDestination(previous, entry.destination, path, ReceiveHistory.destinationKey(entry.destination, path)) &&
            verifiedUri(previous.uri, item)) {
            recordTarget(task.id, index, previous.uri)
            ReceiveHistory.add(context, previous.copy(from = task.name, channel = task.channel,
                time = System.currentTimeMillis(), sha256 = item.sha256, reused = true), defer = true)
            return previous.uri
        }
        val source = checkedFile(task, item)
        val saver = Saver.forAcceptedTree(context, entry.destination)
        try {
            saver.open(path, item.mime).use { output ->
                val target = saver.savedUri ?: throw RemoteFailure("接收目录未返回保存结果，请检查设备存储")
                recordTarget(task.id, index, target.toString())
                source.inputStream().use { input ->
                    check(input.copyRemote(output, item.size, item.sha256) == item.size)
                }
            }
        } catch (e: Exception) {
            runCatching { saver.abort(path) }
            throw e
        }
        val target = saver.savedUri ?: throw RemoteFailure("接收目录未返回保存结果，请检查设备存储")
        ReceiveHistory.recordSaved(context, target, saver.label, path, item.size, task.name, task.channel, item.sha256,
            entry.destination, item.duplicate, defer = true)
        return target.toString()
    }

    private fun restoreIndex(raw: String, task: RemoteTask, item: RemoteFile) {
        if (ReceiveHistory.items.value.any { it.uri == raw && it.sha256 == item.sha256 }) return
        val uri = raw.toUri()
        if (Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY) {
            val resolver = context.contentResolver
            val pending = MediaStore.MediaColumns.IS_PENDING
            // 写完后若进程未能执行 close()，先补发 MediaStore 的完成标记。
            val unpublished = resolver.query(uri, arrayOf(pending), null, null, null)
                ?.use { it.moveToFirst() && it.getInt(0) != 0 } == true
            if (unpublished) check(resolver.update(uri, ContentValues().apply { put(pending, 0) }, null, null) > 0)
        }
        val path = ReceiveServer.sanitize(relativeRemoteName(item.name))
        ReceiveHistory.recordSaved(context, uri, "下载/" + SettingsStore.DEFAULT_SUBDIR, path, item.size,
            task.name, task.channel, item.sha256, null, item.duplicate, defer = true)
    }

    /** 每个已完成的文件单独记回执。后续文件失败、进程重启或 saved 调用失败时可继续。 */
    suspend fun publish(task: RemoteTask, targetKey: String?): List<String> {
        if (!task.sending) validateIncoming(task)
        var entry = receipt(task.id)
        val saved = mutableListOf<String>()
        if (!task.sending && !task.chat) {
            ReceiveHistory.load(context)
            val previous = outputs(task.id)
            // 每个文件先写独立回执，历史索引每 64 个文件合并写一次。避免大文件夹反复序列化 500 条历史。
            try {
                for (index in task.files.indices) {
                    val prior = previous[index]
                    val item = task.files[index]
                    saved += if (prior != null && verifiedUri(prior, item)) {
                        if (entry.recorded != task.phase) restoreIndex(prior, task, item)
                        prior
                    } else saveFile(task, index, entry)
                    if ((index + 1) % 64 == 0 && index != task.files.lastIndex) ReceiveHistory.flush(context)
                }
            } catch (e: Exception) {
                runCatching { ReceiveHistory.flush(context) }
                throw e
            }
            ReceiveHistory.flush(context)
        }
        if (entry.recorded == task.phase) return saved + listOfNotNull(entry.image)
        if (task.chat || (task.text.isNotBlank() && task.phase != "failed")) {
            val image = publishChat(task, targetKey)
            if (!task.sending && image != null) entry = entry.copy(image = image)
        }
        checkpoint(task.id, entry.copy(recorded = task.phase))
        return saved + listOfNotNull(entry.image)
    }

    private suspend fun publishChat(task: RemoteTask, targetKey: String?): String? {
        task.retryOf?.let { originalId ->
            // LAN 或蓝牙失败后改走远程，只更新原气泡。保留原时间、星标和图片，不复活已删除的记录。
            val previous = RealtimeStore.messages.value.firstOrNull {
                it.id == originalId && it.direction == RealtimeDirection.OUTGOING && it.failed
            } ?: return null
            RealtimeStore.commitRemote(context, previous.copy(
                channel = task.channel, targetKey = targetKey, peerAlias = task.name.ifBlank { previous.peerAlias },
                failed = task.phase == "failed", errorMessage = task.error.takeIf { task.phase == "failed" },
            ), existingOnly = true)
            return previous.imagePath
        }
        val id = "remote-" + task.id
        val previous = RealtimeStore.messages.value.firstOrNull { it.id == id }
        if (previous != null && !previous.failed) return previous.imagePath
        val item = if (task.kind.isRealtimeImage()) task.files.single() else null
        val stored = item?.let {
            require(it.size in 1..TextShareHelper.MAX_REALTIME_IMAGE_BYTES)
            val ext = TextShareHelper.imageExtFromMimeOrName(it.mime, it.name)
            val dest = File(RealtimeStore.imagesDir(context), "$id.$ext")
            val source = checkedFile(task, it)
            if (source != dest) {
                val temp = File.createTempFile("ferry-", ".tmp", dest.parentFile)
                try {
                    source.inputStream().use { input ->
                        temp.outputStream().use { output -> check(input.copyRemote(output, it.size, it.sha256) == it.size) }
                    }
                    Files.move(temp.toPath(), dest.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    temp.delete()
                }
            }
            dest
        }
        val message = RealtimeMessage(
            id = id,
            direction = if (task.sending) RealtimeDirection.OUTGOING else RealtimeDirection.INCOMING,
            peerAlias = task.name.ifBlank { "已绑定设备" },
            channel = task.channel,
            type = if (stored != null) RealtimeType.IMAGE else RealtimeType.TEXT,
            text = task.text,
            imagePath = stored?.absolutePath,
            imageName = item?.name?.substringAfterLast('/'),
            imageSize = item?.size ?: 0L,
            imageDims = stored?.let(RealtimeStore::probeImageDims),
            targetKey = targetKey,
            failed = task.phase == "failed",
            errorMessage = task.error.takeIf { task.phase == "failed" },
        )
        RealtimeStore.commitRemote(context, message)
        return stored?.absolutePath
    }
}

internal fun validateIncoming(task: RemoteTask) {
    require(task.id.matches(validId) && task.direction == "receive")
    require(task.text.encodeToByteArray().size <= MAX_TEXT_BYTES && task.textSize in 0..MAX_TEXT_BYTES.toLong())
    require(task.files.size <= 20_000 &&
        task.files.all { it.size >= 0 && it.sha256.matches(digestPattern) && relativeRemoteName(it.name).isNotBlank() })
    when {
        // incoming 只带文字长度，正文要在接受后才送达。
        task.kind.isRealtimeText() -> require(task.files.isEmpty() &&
            if (task.phase == "incoming") task.total in 1..MAX_TEXT_BYTES.toLong() else task.text.isNotBlank())
        task.kind.isRealtimeImage() -> require(task.files.single().size in 1..TextShareHelper.MAX_REALTIME_IMAGE_BYTES)
        task.kind == "image" -> require(task.files.size == 1)
        else -> require(task.kind == "files" && task.files.isNotEmpty())
    }
}
