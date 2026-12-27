package com.lsdlite

import android.content.Context
import android.net.Uri
import com.lsdlite.model.Device
import com.lsdlite.model.LEGACY_SHARED_FINGERPRINT
import com.lsdlite.model.PickedFile
import com.lsdlite.protocol.TextShareHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

@Serializable
data class Recipient(val key: String, val name: String, val ip: String = "", val port: Int = 0, val https: Boolean = true) {
    val bt get() = key.startsWith("bt:")
    val channel get() = if (bt) "蓝牙" else "Wi-Fi"
    internal val tlsPin get() = key.removePrefix("wifi:").takeIf {
        !bt && https && it.matches(Regex("[a-fA-F0-9]{64}"))
    }
    val canAuto get() = bt || (tlsPin?.equals(LEGACY_SHARED_FINGERPRINT, ignoreCase = true) == false)
    fun device() = Device(name, ip, port, if (https) "https" else "http", key.removePrefix("wifi:"))

    companion object {
        fun lan(d: Device) = Recipient("wifi:" + d.fingerprint, d.alias, d.ip, d.port, d.isHttps)
    }
}

fun UiState.recipients(): List<Recipient> = buildList {
    if (btLink.connected && btLink.peerAddress.isNotBlank()) add(Recipient("bt:" + btLink.peerAddress, btLink.peerName))
    devices.filter { it.fingerprint.isNotBlank() }.forEach { add(Recipient.lan(it)) }
    addAll(outbox.recent)
    favorites.filter { it.fingerprint.isNotBlank() }.forEach { add(Recipient("wifi:" + it.fingerprint, it.label, it.ip, it.port)) }
    btLink.pairedComputers.filter { it.address.isNotBlank() }.forEach { add(Recipient("bt:" + it.address, it.name)) }
}.distinctBy { it.key }

@Serializable
data class ParcelFile(val id: String, val name: String, val size: Long)

@Serializable
data class Outgoing(
    val id: String,
    val to: Recipient,
    val files: List<ParcelFile>,
    val text: String,
    val imageExt: String,
    val error: String = "",
) {
    val label get() = if (files.isEmpty()) text else files.first().name +
        (if (files.size > 1) " 等 ${files.size} 个文件" else "") + (if (text.isBlank()) "" else " · $text")
}

@Serializable
data class OutboxState(
    val jobs: List<Outgoing> = emptyList(),
    val automatic: List<Recipient> = emptyList(),
    val recent: List<Recipient> = emptyList(),
) {
    fun auto(to: Recipient) = to.canAuto && automatic.any { it.key == to.key }
    fun ready(online: Set<String>) = jobs.firstOrNull { it.error.isBlank() && it.to.key in online && auto(it.to) }
}

/** Only immutable, app-owned copies survive picker grants and process restarts. All mutations run on IO. */
internal class Outbox(private val root: File) {
    private val index = File(root, "tasks.json")
    private val data = MutableStateFlow(OutboxState())
    val state = data.asStateFlow()
    private var loaded = false

    // 接收服务独立运行时只读已保存的设备，不触碰待发任务和附件。
    fun readRecent(): List<Recipient> = readIndex().recent

    private fun readIndex() = if (index.exists()) Json.decodeFromString<OutboxState>(index.readText()) else OutboxState()

    @Synchronized fun load() {
        if (loaded) return
        root.mkdirs()
        data.value = readIndex()
        val keep = data.value.jobs.flatMap { it.files }.mapTo(hashSetOf()) { it.id }
        root.listFiles()?.filter { it.name.endsWith(".blob") && it.name !in keep }?.forEach { it.delete() }
        loaded = true
    }

    fun blob(entry: ParcelFile): File {
        require(entry.id.matches(Regex("[0-9a-f-]{36}[.]blob")))
        return File(root, entry.id)
    }

    @Synchronized fun change(update: (OutboxState) -> OutboxState) {
        load()
        val previous = data.value
        val next = update(previous)
        if (next == previous) return
        val temp = File(root, "tasks.tmp")
        temp.outputStream().use {
            it.write(Json.encodeToString(next).toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), index.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        data.value = next
        val keep = next.jobs.flatMap { it.files }.mapTo(hashSetOf()) { it.id }
        previous.jobs.flatMap { it.files }.filterNot { it.id in keep }.forEach { blob(it).delete() }
    }

    fun replace(id: String, next: Outgoing?) = change { old ->
        old.copy(jobs = old.jobs.mapNotNull { if (it.id == id) next else it })
    }

    fun enqueue(ctx: Context, to: Recipient, files: List<PickedFile>, text: String, imageExt: String, error: String = "") {
        load()
        require(to.key.substringAfter(':').isNotBlank()) { "设备缺少标识，请重新连接" }
        require(files.isNotEmpty() || text.isNotBlank())
        val copied = mutableListOf<ParcelFile>()
        try {
            for (file in files) {
                val entry = ParcelFile("${UUID.randomUUID()}.blob", file.relativeName, file.size)
                copied += entry
                val dest = blob(entry)
                ctx.contentResolver.openInputStream(file.uri)?.use { input ->
                    dest.outputStream().use { input.copyTo(it, 65536) }
                } ?: error("无法读取 ${file.displayName}")
                check(file.size < 0 || dest.length() == file.size) { "文件大小已变化" }
                if (imageExt.isNotBlank()) check(dest.length() in 1..TextShareHelper.MAX_REALTIME_IMAGE_BYTES) { "图片为空或超过 20 MB" }
                copied[copied.lastIndex] = entry.copy(size = dest.length())
            }
            val job = Outgoing(UUID.randomUUID().toString(), to, copied.toList(), text, imageExt, error)
            change { it.copy(jobs = it.jobs + job) }
        } catch (e: Exception) {
            copied.forEach { blob(it).delete() }
            throw e
        }
    }

    fun picked(job: Outgoing) = job.files.map {
        val file = blob(it)
        check(file.isFile && file.length() == it.size) { "待发送副本缺失，请重新选择文件" }
        PickedFile(Uri.fromFile(file), it.size, it.name)
    }
}
