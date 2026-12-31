package com.lsdlite.remote

import androidx.annotation.WorkerThread
import com.lsdlite.realtime.PrivateText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Locale

internal enum class DeploymentMode {
    WORKERS, CUSTOM;

    fun tokenUrl(state: RemoteState) = if (this == WORKERS) state.workersTokenUrl else state.tokenUrl
}

@Serializable
internal data class RemoteAccount(val id: String, val name: String = "")

@Serializable
internal data class RemoteAccounts(
    val accounts: List<RemoteAccount>,
    override val expiresOn: String? = null,
    val networkWarning: Boolean = false,
) : DeploymentOptions

internal sealed interface DeploymentOptions {
    val expiresOn: String?
}

internal fun DeploymentOptions.checkExpiry(now: Instant = Instant.now()) {
    val raw = expiresOn?.takeIf { it.isNotBlank() } ?: return
    val expiry = try {
        Instant.parse(raw)
    } catch (_: DateTimeParseException) {
        throw RemoteFailure("无法确认 Token 到期时间，请重新验证。")
    }
    if (!expiry.isAfter(now)) throw RemoteFailure("部署 Token 已过期，请创建新的 Token。")
}

internal fun DeploymentOptions.validate(mode: DeploymentMode) {
    when (this) {
        is RemoteAccounts -> {
            require(mode == DeploymentMode.WORKERS)
            if (accounts.isEmpty()) throw RemoteFailure("没有可用账号，请检查 Token 的账号范围和 Workers 权限。")
            require(accounts.all { it.id.isNotBlank() } && accounts.distinctBy { it.id }.size == accounts.size)
        }
        is RemoteZones -> {
            require(mode == DeploymentMode.CUSTOM)
            if (zones.isEmpty()) throw RemoteFailure("未找到已授权的可用域名。没有域名可切换到「免费地址」，已有域名请核对接入状态和授权范围。")
            require(zones.all { it.id.isNotBlank() && it.accountId.isNotBlank() && it.name.isNotBlank() } &&
                zones.distinctBy { it.id }.size == zones.size)
        }
    }
    checkExpiry()
}

/** Token 只作为本次调用的入参，不能进入可打印的目标对象或任何持久化状态。 */
internal sealed interface DeploymentTarget {
    data class Workers(val accountId: String) : DeploymentTarget
    data class Custom(val zone: RemoteZone, val domain: String) : DeploymentTarget
}

private val domainLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

/** 只允许所选域名下的单级子域名。绝不截短用户输入或自动改用另一个域名。 */
internal fun serviceDomain(zone: RemoteZone, input: String): String? {
    val suffix = zone.name.lowercase(Locale.ROOT)
    if ('.' !in suffix || suffix.split('.').any { !domainLabel.matches(it) }) return null
    val trimmed = input.trim()
    if (trimmed.length > 253 + "https://".length + "./".length || trimmed.any { it.code !in 33..126 }) return null
    val raw = trimmed.lowercase(Locale.ROOT)
    val host = raw.removePrefix("https://").removeSuffix("/").removeSuffix(".")
    val prefix = when {
        host.endsWith(".$suffix") -> host.removeSuffix(".$suffix")
        raw == host -> host
        else -> return null
    }
    if (!validDomainPrefix(prefix) || prefix.length + 1 + suffix.length > 253) return null
    return "$prefix.$suffix"
}

internal fun Throwable.deploymentHint(token: String, fallback: String): String =
    (this as? RemoteFailure)?.message?.takeIf {
        // 原生异常可能已被限制长度，部分回显也不能进入界面状态。
        it.isNotBlank() && token.take(8) !in it && token.takeLast(8) !in it && !PrivateText.detected(it)
    } ?: fallback

@WorkerThread
internal fun RemoteProtocol.deploymentOptions(mode: DeploymentMode, token: String): DeploymentOptions = when (mode) {
    DeploymentMode.WORKERS -> remoteJson.decodeFromJsonElement<RemoteAccounts>(call("accounts") { put("token", token) })
    DeploymentMode.CUSTOM -> remoteJson.decodeFromJsonElement<RemoteZones>(call("zones") { put("token", token) })
}

@WorkerThread
internal fun RemoteProtocol.createService(token: String, target: DeploymentTarget, allowRelay: Boolean) {
    call("deploy") {
        put("token", token)
        put("allowRelay", allowRelay)
        when (target) {
            is DeploymentTarget.Workers -> {
                put("mode", "workers")
                put("accountId", target.accountId)
            }
            is DeploymentTarget.Custom -> {
                require(serviceDomain(target.zone, target.domain) == target.domain)
                put("accountId", target.zone.accountId)
                put("zoneId", target.zone.id)
                put("domain", target.domain)
            }
        }
    }
}
