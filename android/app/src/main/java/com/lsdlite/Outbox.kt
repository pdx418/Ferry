package com.lsdlite

import android.content.Context
import android.net.Uri
import com.lsdlite.model.Device
import com.lsdlite.model.LEGACY_SHARED_FINGERPRINT
import com.lsdlite.model.PickedFile
import com.lsdlite.model.MessageSource
import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.realtime.PrivateText
import com.lsdlite.remote.RemoteState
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
data class Recipient(val key: String, val name: String, val ip: String = "", val port: Int = 0, val https: Boolean = true,
                     val personal: Boolean = false) {
    val bt get() = key.startsWith("bt:")
    val remote get() = key.startsWith("remote:")
    val channel get() = when {
        remote && key.endsWith(":cloud") -> if (personal) "个人自建直连" else "Cloudflare 直连"
        remote && key.endsWith(":emqx") -> "EMQX 直连"
        remote -> "远程互传"
        bt -> "蓝牙"
        else -> "局域网"
    }
    internal val tlsPin get() = key.removePrefix("wifi:").takeIf {
        !bt && https && it.matches(Regex("[a-fA-F0-9]{64}"))
    }
    val canAuto get() = bt || key.matches(Regex("remote:[A-Za-z0-9_-]{1,100}:[A-Za-z0-9_-]{1,100}(?::cloud|:emqx)?")) ||
        (tlsPin?.equals(LEGACY_SHARED_FINGERPRINT, ignoreCase = true) == false)
    fun device() = Device(name, ip, port, if (https) "https" else "http", key.removePrefix("wifi:"))

    companion object {
        fun lan(d: Device) = Recipient("wifi:" + d.fingerprint, d.alias, d.ip, d.port, d.isHttps)
    }
}

fun UiState.recipients(): List<Recipient> = buildList {
    val bound = remote.peers.filter { it.verified && it.cloudOnline == null && it.emqxOnline == null }
    addAll(remote.targets.map { it.recipient })
    if (btLink.connected && btLink.peerAddress.isNotBlank()) add(Recipient("bt:" + btLink.peerAddress, btLink.peerName))
    devices.filter { dev -> dev.fingerprint.isNotBlank() && bound.none { it.matches(dev) } }.forEach { add(Recipient.lan(it)) }
    addAll(outbox.recent.filter { to -> when {
        to.remote -> remote.find(to.key) != null
        to.bt -> true
        else -> bound.none { it.matches(to.device()) }
    } })
    favorites.filter { it.fingerprint.isNotBlank() }.forEach { fav ->
        val to = Recipient("wifi:" + fav.fingerprint, fav.label, fav.ip, fav.port)
        if (bound.none { it.matches(to.device()) }) add(to)
    }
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
    val remoteId: String = "",
    val source: MessageSource = MessageSource.REALTIME,
    val removedSecret: Boolean = false,
    val review: Boolean = false,
) {
    val restricted get() = removedSecret || PrivateText.detected(text)
    internal fun safeError() = if (PrivateText.detected(error)) {
        copy(error = "错误详情含私密内容，请确认后重试", review = true)
    } else this
    val label get() = if (restricted) "已拦截私密内容" else if (files.isEmpty()) text else files.first().name +
        (if (files.size > 1) " 等 ${files.size} 个文件" else "") + (if (text.isBlank()) "" else " · $text")
}

@Serializable
data class OutboxState(
    val jobs: List<Outgoing> = emptyList(),
    val automatic: List<Recipient> = emptyList(),
    val recent: List<Recipient> = emptyList(),
) {
    fun auto(to: Recipient) = to.canAuto && automatic.any { it.key == to.key }
    fun ready(online: Set<String>) = jobs.firstOrNull {
        it.remoteId.isBlank() && it.error.isBlank() && it.to.key in online && auto(it.to) && !it.restricted && !it.review
    }

    /** 原设备解绑时保留未送达的私有副本，自动发送授权不转移给同名设备或下一次绑定。 */
    internal fun reconcileRemote(service: RemoteState, recovering: Boolean = false): OutboxState {
        if (jobs.none { it.to.remote } && automatic.none { it.remote }) return this
        val tasks = service.tasks.filter { it.sending && it.clientId.startsWith("out-") }
            .associateBy { it.clientId.removePrefix("out-") }
        return copy(
            automatic = automatic.filterNot { it.remote && service.find(it.key) == null },
            jobs = jobs.mapNotNull { job ->
                if (!job.to.remote || job.restricted) return@mapNotNull job
                val linked = tasks[job.id]?.takeIf { it.peer == job.to.key.substringAfter(':').substringBefore(':') }
                when {
                    linked?.phase == "done" -> null
                    service.find(job.to.key) == null -> job.copy(remoteId = "", error = "原设备已解绑", review = true)
                    linked?.terminal == true -> null
                    linked != null -> job.copy(remoteId = linked.id, review = false,
                        error = if (linked.phase == "failed") linked.error.ifBlank { "传输中断" } else "")
                    recovering && job.remoteId.isNotBlank() -> job.copy(remoteId = "", review = true,
                        error = "上次传输状态不明，请确认后重试")
                    else -> job
                }
            },
        )
    }
}

private val bluetoothAddress = Regex("bt:(?:[a-fA-F0-9]{2}:){5}[a-fA-F0-9]{2}")
// 旧版只存了一句错误说明。明确需要单项处理的旧记录也不能被一键放行。
private val manualRetry = Regex("请确认后重试|状态不明|已解绑|拒收|拒绝|暂停|取消|待确认|请手动重试")

/** 只在原任务确实失败、且本次绑定仍有效时允许恢复。 */
internal fun Outgoing.resumable(service: RemoteState): Boolean {
    val peer = service.find(to.key) ?: return false
    return remoteId.isNotBlank() && service.tasks.any {
        it.id == remoteId && it.sending && it.clientId == "out-" + id && it.peer == peer.id && it.phase == "failed"
    }
}

internal fun OutboxState.batchCandidates(service: RemoteState): List<Outgoing> = jobs.filter { job ->
    when {
        job.error.isBlank() || job.review || job.restricted || !job.to.canAuto -> false
        manualRetry.containsMatchIn(job.error) || (job.text.isBlank() && job.files.isEmpty()) -> false
        job.remoteId.isNotBlank() -> job.resumable(service)
        job.to.remote -> service.find(job.to.key) != null &&
            service.tasks.none { it.sending && it.clientId == "out-" + job.id }
        job.to.bt -> bluetoothAddress.matches(job.to.key)
        else -> true
    }
}

internal data class RetryStep(val pending: List<Outgoing>, val next: Outgoing? = null, val occupied: Boolean = false)

/** 批准只针对本次看到的失败快照。附件、绑定、状态一旦变化就失效，离线只等待原设备。 */
internal fun OutboxState.retryStep(
    approved: List<Outgoing>, service: RemoteState, available: Set<String>, occupied: Boolean,
    remoteReady: Boolean = true,
): RetryStep {
    val current = jobs.associateBy { it.id }
    val eligible = batchCandidates(service).mapTo(hashSetOf()) { it.id }
    val pending = approved.distinctBy { it.id }.filter {
        current[it.id] == it && (it.id in eligible || (!remoteReady && it.to.remote))
    }
    if (occupied || service.tasks.any { it.sending && !it.terminal && it.phase != "failed" && it.phase != "paused" }) {
        return RetryStep(pending, occupied = true)
    }
    val next = pending.firstOrNull { job ->
        job.to.key in available && (!job.to.remote || remoteReady) &&
            // 已经交给引擎的任务只能恢复原任务，即使同时发现了同设备的局域网地址也不能另发一份。
            (job.remoteId.isBlank() || ((!service.mobile || service.allowMobile) &&
                service.find(job.to.key)?.let { service.ready(it) } == true))
    } ?: return RetryStep(pending)
    return RetryStep(pending.filterNot { it.id == next.id }, next)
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
        val stored = readIndex()
        // 旧版可能已暂存了私密文字。去掉明文、阻止整单发出，保留用户文件供手动撤销。
        val safe = stored.copy(jobs = stored.jobs.map {
            if (PrivateText.detected(it.text)) it.copy(text = "", error = PrivateText.QUEUE_HINT,
                removedSecret = true) else it.safeError()
        })
        if (safe != stored) writeIndex(safe)
        data.value = safe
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
        val changed = update(previous)
        val next = if (changed === previous) previous else changed.copy(jobs = changed.jobs.map { it.safeError() })
        if (next == previous) return
        writeIndex(next)
        data.value = next
        val keep = next.jobs.flatMap { it.files }.mapTo(hashSetOf()) { it.id }
        previous.jobs.flatMap { it.files }.filterNot { it.id in keep }.forEach { blob(it).delete() }
    }

    private fun writeIndex(next: OutboxState) {
        check(next.jobs.none { PrivateText.detected(it.text) }) { PrivateText.QUEUE_HINT }
        val temp = File(root, "tasks.tmp")
        temp.outputStream().use {
            it.write(Json.encodeToString(next).toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), index.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun replace(id: String, next: Outgoing?) = change { old ->
        old.copy(jobs = old.jobs.mapNotNull { if (it.id == id) next else it })
    }

    fun enqueue(ctx: Context, to: Recipient, files: List<PickedFile>, text: String, imageExt: String, error: String = "",
                source: MessageSource = MessageSource.REALTIME) {
        load()
        require(to.key.substringAfter(':').isNotBlank()) { "设备缺少标识，请重新连接" }
        require(files.isNotEmpty() || text.isNotBlank())
        require(!PrivateText.detected(text) && files.none { PrivateText.detected(it.clipboardText.orEmpty()) }) {
            PrivateText.QUEUE_HINT
        }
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
            val job = Outgoing(UUID.randomUUID().toString(), to, copied.toList(), text, imageExt, error, source = source)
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
