package com.lsdlite.remote

import androidx.annotation.Keep
import androidx.annotation.WorkerThread
import com.lsdlite.Recipient
import com.lsdlite.model.Device
import com.lsdlite.model.LEGACY_SHARED_FINGERPRINT
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.Locale

/** JNI 参数包含临时部署凭证和密钥。任何分支都不得记录参数、响应或解码异常原文。 */
@Keep
internal object FerryNative {
    init { System.loadLibrary("ferry_remote") }
    @JvmStatic external fun call(request: ByteArray): ByteArray
}

internal class RemoteFailure(message: String) : Exception(message)

internal val remoteJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

/** 清理私有副本前必须拿到完整清单，不能把缺失或类型错误的字段当作空清单。 */
internal fun parseRemoteState(value: JsonElement, known: Map<String, RemoteTask> = emptyMap()): RemoteState {
    val objectValue = value as? JsonObject
    if (objectValue == null || objectValue["tasks"] !is JsonArray || objectValue["links"] !is JsonArray ||
        objectValue["peers"] !is JsonArray || (objectValue["deployed"] as? JsonPrimitive)?.booleanOrNull == null) {
        throw RemoteFailure("远程任务清单不完整，已保留原有副本")
    }
    val raw = objectValue.getValue("tasks").jsonArray
    val state = remoteJson.decodeFromJsonElement<RemoteState>(objectValue)
    val tasks = state.tasks.mapIndexed { index, task ->
        val data = raw[index].jsonObject
        when {
            data["files"] is JsonArray -> task
            // 旧版组件没有 fileSet，兼容其无附件的纯文字任务。
            "files" !in data && task.fileSet.isEmpty() && task.kind.isRealtimeText() -> task
            "files" !in data && task.fileSet.isNotEmpty() -> {
                val source = known[task.id]?.takeIf {
                    it.fileSet == task.fileSet && it.peer == task.peer && it.direction == task.direction &&
                        it.kind == task.kind && it.clientId == task.clientId
                } ?: throw RemoteFailure("远程文件清单已变化，请重新读取")
                task.copy(files = source.files)
            }
            else -> throw RemoteFailure("远程文件清单不完整，已保留原有副本")
        }
    }
    return state.copy(tasks = tasks)
}

internal class RemoteProtocol(private val invoke: (ByteArray) -> ByteArray = { FerryNative.call(it) }) {
    /** 只引用本次请求携带的上一帧，不读取后续轮询结果。并发快照和重启不会共用可变缓存。 */
    @WorkerThread
    fun state(previous: RemoteState): RemoteState {
        val known = previous.tasks.filter { it.files.size >= 32 && it.fileSet.isNotBlank() }.associateBy { it.id }
        if (known.isEmpty()) return parseRemoteState(call("state"))
        val result = call("state") {
            putJsonObject("knownFiles") { known.forEach { (id, task) -> put(id, task.fileSet) } }
        }
        return try {
            parseRemoteState(result, known)
        } catch (_: RemoteFailure) {
            // 不匹配则只请求一次完整清单。结果仍不完整时交给轮询层保留旧状态。
            parseRemoteState(call("state"))
        }
    }

    @WorkerThread
    fun call(op: String, payload: JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val request = buildJsonObject { put("op", op); payload() }.toString().encodeToByteArray()
        val result = try {
            invoke(request)
        } catch (_: LinkageError) {
            throw RemoteFailure("此安装包缺少适配本机的远程组件，请检查安装包")
        } finally {
            request.fill(0)
        }
        try {
            val response = remoteJson.parseToJsonElement(result.decodeToString()).jsonObject
            if (response["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                throw RemoteFailure(response["error"]?.jsonPrimitive?.contentOrNull?.take(300)
                    ?.takeIf { it.isNotBlank() } ?: "远程操作失败，请重试")
            }
            return response["data"] ?: JsonNull
        } catch (e: RemoteFailure) {
            throw e
        } catch (_: Exception) {
            throw RemoteFailure("无法读取远程组件的响应，请检查版本")
        } finally {
            result.fill(0)
        }
    }
}

@WorkerThread
internal fun RemoteProtocol.verifyEmqx(host: String, user: String, password: String) {
    if (host.isBlank() || user.isBlank() || password.isBlank()) {
        throw RemoteFailure("请填写连接地址、客户端用户名和密码")
    }
    try {
        call("configureEmqx") {
            put("host", host.trim())
            put("user", user.trim())
            put("password", password)
        }
    } catch (e: RemoteFailure) {
        val message = e.message.orEmpty()
        if (password in message || user.trim() in message) {
            throw RemoteFailure("验证未通过，请核对国内线路和客户端认证")
        }
        throw e
    }
}

internal const val GB = 1_000_000_000L
internal const val MAX_TEXT_BYTES = 64 * 1024
internal val validId = Regex("[A-Za-z0-9_-]{1,100}")
private val validPrefix = Regex("[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?")
internal fun validDomainPrefix(prefix: String) = validPrefix.matches(prefix)
internal fun parseTrafficLimit(value: String) = value.toIntOrNull()?.takeIf { it in 1..10000 }?.times(GB)
internal fun trafficSize(bytes: Long): String {
    val amount = bytes.coerceAtLeast(0L)
    val (unit, size) = when {
        amount >= GB -> "GB" to GB
        amount >= 1_000_000 -> "MB" to 1_000_000L
        amount >= 1000 -> "KB" to 1000L
        else -> return "$amount B"
    }
    return String.format(Locale.ROOT, "%.2f", amount.toDouble() / size).trimEnd('0').trimEnd('.') + " " + unit
}
internal fun String.isRealtimeImage() = this == "realtimeImage" || this == "clipboardImage"
internal fun String.isRealtimeText() = this in setOf("text", "realtimeText", "clipboardText")
internal fun remoteChannel(route: String) = when (route) {
    "direct" -> "远程直连"
    "relay" -> "加密中转"
    else -> "远程互传"
}

internal fun retryClientId(messageId: String): String =
    ("retry-" + messageId).also { require(it.matches(validId) && messageId.isNotEmpty()) }

internal val RemoteTask.retryOf: String? get() = clientId.takeIf {
    sending && chat && it.startsWith("retry-") && it.length > 6 && it.matches(validId)
}?.removePrefix("retry-")

internal data class RetryStatus(val hint: String, val resume: String? = null)

/** 原气泡重试不等同于新发。原任务尚在时，仅允许同一代绑定恢复已失败的任务。 */
internal fun RemoteState.retryStatus(messageId: String, originalKey: String?, requestedKey: String?): RetryStatus? {
    val job = tasks.firstOrNull { it.retryOf == messageId }
        ?: tasks.firstOrNull { it.sending && it.chat && "remote-" + it.id == messageId } ?: return null
    return when (job.phase) {
        "done" -> RetryStatus("这条消息已送达")
        "failed" -> if (requestedKey != null && originalKey == requestedKey && find(requestedKey)?.let { it.id == job.peer && (job.line.isEmpty() || it.line == job.line) } == true) {
            RetryStatus("正在恢复原任务", job.id)
        } else RetryStatus("原任务仍可恢复，如需改发，请先在远程传输中取消原任务")
        "paused" -> RetryStatus("原任务已暂停，请在远程传输中继续")
        "cancelled", "rejected" -> RetryStatus("原任务已结束，请在远程传输中确认完成后再试")
        else -> RetryStatus("原任务正在传输 · " + (job.progress * 100).toInt() + "%，请查看远程传输")
    }
}

@Serializable
data class RemotePeer(
    val id: String,
    val binding: String = "",
    val name: String = "",
    val fingerprint: String = "",
    val online: Boolean = false,
    val owner: Boolean = false,
    val emqx: Boolean = false,
    val emqxOnly: Boolean = false,
    val cloudOnline: Boolean? = null,
    val emqxOnline: Boolean? = null,
    val emqxPaired: Boolean = false,
    val line: String = "",
    val personal: Boolean = false,
    val inherited: Boolean = false,
) {
    val bindingKey get() = "remote:$id:$binding"
    val key get() = if (line.isEmpty()) bindingKey else "$bindingKey:$line"
    val channel get() = when (line) {
        "cloud" -> if (personal) "个人自建直连" else "Cloudflare 直连"
        "emqx" -> "EMQX 直连"
        else -> "远程互传"
    }
    val displayName get() = name.ifBlank { "设备 · " + id.takeLast(6) }
    val verified get() = id.matches(validId) && binding.matches(validId)
    val recipient get() = Recipient(key, displayName, personal = personal)

    /** 只合并扫码绑定时交换的独立 TLS 指纹，名称、地址或旧共享证书都不能授权自动发送。 */
    fun matches(device: Device) = line.isEmpty() && verified && device.isHttps && !device.hasSharedIdentity &&
        fingerprint.length == 64 && fingerprint.all { it in "0123456789abcdefABCDEF" } &&
        !LEGACY_SHARED_FINGERPRINT.equals(fingerprint, true) && fingerprint.equals(device.fingerprint, true)
}

@Serializable
data class RemoteMember(
    val id: String,
    val name: String = "",
    val online: Boolean = false,
) {
    val displayName get() = name.ifBlank { "设备 · " + id.takeLast(6) }
}

@Serializable
data class RemotePair(
    val role: String = "",
    val phase: String = "",
    val code: String = "",
    val digits: String = "",
    val name: String = "",
    val expires: Long = 0,
    val error: String = "",
    val emqx: Boolean = false,
)

@Serializable
data class RemoteFile(
    val name: String,
    val size: Long = 0L,
    val mime: String = "",
    val sha256: String = "",
    val path: String = "",
    val duplicate: Boolean = false,
)

@Serializable
data class RemoteTask(
    val id: String,
    val clientId: String = "",
    val peer: String = "",
    val name: String = "",
    val direction: String = "",
    val kind: String = "",
    val phase: String = "",
    val text: String = "",
    val textSize: Long = 0L,
    val route: String = "",
    val reason: String = "",
    val error: String = "",
    val total: Long = 0,
    val done: Long = 0,
    val speed: Long = 0,
    val skipped: Long = 0,
    val created: Long = 0,
    val files: List<RemoteFile> = emptyList(),
    val fileSet: String = "",
    val mapping: String = "",
    val line: String = "",
    val personal: Boolean = false,
) {
    val sending get() = direction == "send"
    val terminal get() = phase in setOf("done", "rejected", "cancelled")
    val chat get() = kind.isRealtimeText() || kind.isRealtimeImage()
    val immediate get() = chat && kind != "text"
    val channel get(): String {
        val name = when (line) {
            "emqx" -> "EMQX"
            "cloud" -> if (personal) "个人自建" else "Cloudflare"
            else -> return remoteChannel(route)
        }
        val prefix = if (personal && line == "cloud") name else "$name "
        return when (route) {
            "direct" -> prefix + "直连"
            "relay" -> prefix + "加密中转"
            else -> name
        }
    }
    val progress get() = when {
        phase == "done" -> 1f
        total <= 0L -> 0f
        else -> (done.toDouble() / total).coerceIn(0.0, 1.0).toFloat()
    }
}

@Serializable
data class RemoteLink(
    val id: String,
    val clientId: String = "",
    val url: String = "",
    val pin: String = "",
    val name: String = "",
    val size: Long = 0,
    val path: String = "",
    val expires: Long = 0,
    val left: Int = 0,
    val times: Int = 0,
    val state: String = "",
    val error: String = "",
    val reason: String = "",
    val done: Long = 0,
    val route: String = "",
    val retainSource: Boolean = false,
) {
    val terminal get() = !retainSource && state in setOf("expired", "revoked", "empty", "failed")
    fun available(now: Long, domain: String): Boolean {
        if (state !in setOf("ready", "downloading") || left <= 0 || expires <= now) return false
        if (id.length != 22 || !validId.matches(id) || !domain.matches(Regex("[a-zA-Z0-9.-]+"))) return false
        val prefix = "https://$domain/s/$id#"
        return url.startsWith(prefix) && url.length == prefix.length + 43 && validId.matches(url.removePrefix(prefix))
    }
}

@Serializable
data class RemoteState(
    val deployed: Boolean = false,
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val domain: String = "",
    val id: String = "",
    val owner: Boolean = false,
    val allowRelay: Boolean = false,
    val allowMobile: Boolean = false,
    val mobile: Boolean = false,
    val online: Boolean = false,
    val usage: Long = 0L,
    val limit: Long = 5 * GB,
    val directBytes: Long = 0L,
    val mobileBytes: Long = 0L,
    val month: String = "",
    val error: String = "",
    val deployStep: String = "",
    val tokenUrl: String = "",
    val workersTokenUrl: String = "",
    val peers: List<RemotePeer> = emptyList(),
    val otherMembers: List<RemoteMember> = emptyList(),
    val pair: RemotePair? = null,
    val tasks: List<RemoteTask> = emptyList(),
    val links: List<RemoteLink> = emptyList(),
    val emqxOnly: Boolean = false,
    val cloudConnected: Boolean = connected && !emqxOnly,
    val cloudError: String = "",
    val emqxHost: String = "",
    val emqxConnected: Boolean = false,
    val emqxPort: Int = 0,
    val emqxChecking: Boolean = false,
    val emqxError: String = "",
    val emqxRelay: Boolean = false,
    val emqxUsage: Long = 0,
    val emqxLimit: Long = 250_000_000L,
    val emqxPaused: Boolean = false,
    val cloudPaused: Boolean = false,
    val personal: Boolean = false,
    val cloudId: String = if (emqxOnly) "" else id,
    val emqxId: String = if (emqxHost.isBlank()) "" else id,
    val cloudPair: RemotePair? = null,
    val emqxPair: RemotePair? = null,
) {
    fun pairing(domestic: Boolean) = (if (domestic) emqxPair else cloudPair)
        ?: pair?.takeIf { it.emqx == domestic }

    val targets get() = peers.filter { it.verified }.flatMap { p ->
        if (p.line == "emqx") listOf(p.copy(online = emqxAvailable && p.emqxOnline == true))
        else if (p.line == "cloud") listOf(p.copy(personal = personal, online = cloudAvailable && p.cloudOnline == true))
        else if (p.emqxOnline == null && p.cloudOnline == null) listOf(p) else buildList {
            if (!emqxOnly && !p.emqxOnly) add(p.copy(line = "cloud", personal = personal, online = cloudAvailable && p.cloudOnline == true))
            if (p.emqxOnly || p.emqxPaired || p.emqxOnline == true) {
                add(p.copy(line = "emqx", online = emqxAvailable && p.emqxOnline == true))
            }
        }
    }.distinctBy { it.key }
    val active get() = deployed && enabled
    val cloudAvailable get() = active && online && connected && cloudConnected && !emqxOnly
    val emqxAvailable get() = active && online && connected && emqxConnected
    val emqxStatus get() = when {
        emqxHost.isBlank() -> "用自己的 EMQX 中国站服务配对和直连"
        !enabled || emqxPaused -> "已暂停"
        !online -> "等待网络恢复"
        emqxAvailable -> "已连接 · " + (if (emqxPort == 8084) "WSS 8084" else "TLS 8883") + if (emqxRelay) " · 中转需确认" else " · 仅直连"
        emqxError.isNotBlank() -> emqxError
        else -> "正在连接 EMQX"
    }
    val domesticInvite get() = pair?.emqx ?: (emqxOnly || (!cloudAvailable && emqxAvailable))
    val inviteCommand get() = if (domesticInvite) "inviteEmqx" else "invite"
    private val serviceName get() = if (personal) "个人自建" else "Cloudflare"
    val monthlyLimits get() = "EMQX ${trafficSize(emqxLimit)} · $serviceName ${trafficSize(limit)} / 月"
    val trafficSummary: String
        get() {
            val domestic = "EMQX 本月估算 ${trafficSize(emqxUsage)} / ${trafficSize(emqxLimit)}"
            val cloud = "$serviceName 本月中转 ${trafficSize(usage)} / ${trafficSize(limit)}"
            return when {
                emqxOnly -> domestic
                !deployed -> monthlyLimits
                emqxHost.isBlank() && !emqxConnected -> cloud
                else -> "$domestic\n$cloud"
            }
        }
    val members: List<RemoteMember> get() = if (!owner) emptyList() else otherMembers.filter { member ->
        member.id.matches(validId) && member.id != id && peers.none { !it.emqxOnly && it.line != "emqx" && it.id == member.id }
    }.distinctBy { it.id }
    val emqxRatio get() = (emqxUsage.toDouble() / emqxLimit.coerceAtLeast(1L)).coerceIn(0.0, 1.0).toFloat()
    val ratio get() = (usage.toDouble() / limit.coerceAtLeast(1L)).coerceIn(0.0, 1.0).toFloat()
    fun find(key: String) = targets.firstOrNull { it.key == key }
        ?: peers.firstOrNull { it.verified && !it.inherited && it.bindingKey == key }
    fun taskPeer(task: RemoteTask) = if (task.line.isEmpty()) {
        peers.firstOrNull { it.verified && !it.inherited && it.id == task.peer }
    } else targets.firstOrNull { it.id == task.peer && it.line == task.line }
    fun ready(peer: RemotePeer) = active && online && connected && find(peer.key)?.online == true
    val status get() = when {
        !deployed -> "未开启"
        !enabled -> "已暂停"
        !online -> "等待网络"
        emqxAvailable && !cloudAvailable -> "国内线路可用"
        connected -> "已连接"
        else -> "未连接"
    }
}

@Serializable
internal data class RemoteZone(val id: String, val name: String, val accountId: String, val accountName: String = "")

@Serializable
internal data class RemoteZones(val zones: List<RemoteZone>, override val expiresOn: String? = null) : DeploymentOptions
