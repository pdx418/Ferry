package com.lsdlite.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal fun isFerryHealth(content: String) = runCatching {
    val value = remoteJson.parseToJsonElement(content).jsonObject
    value["service"]?.jsonPrimitive?.content == "ferry" && value["version"]?.jsonPrimitive?.intOrNull == 1 &&
        !value["instance"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
}.getOrDefault(false)

/** 检测不携带 Token 或任何登录凭据。只接受当前绑定域名的系统 HTTPS 验证结果。 */
internal suspend fun checkRemoteService(
    domain: String,
    connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
): List<Pair<String, String>> = withContext(Dispatchers.IO) {
    var dns = "未验证"
    var tls = "未验证"
    var service = "未连接"
    var connection: HttpsURLConnection? = null
    try {
        val endpoint = URI("https", null, domain, -1, "/v1/health", null, null)
        require(endpoint.host == domain)
        val request = connect(endpoint)
        connection = request
        request.setRequestProperty("User-Agent", "Ferry/0.6.0")
        request.instanceFollowRedirects = false
        request.connectTimeout = 5000
        request.readTimeout = 5000
        request.useCaches = false
        request.connect()
        dns = "可用"
        tls = "可用"
        if (request.responseCode == 200) {
            val data = ByteArrayOutputStream()
            request.inputStream.use { input -> input.copyRemote(data, 4096L) }
            service = if (isFerryHealth(data.toString("UTF-8"))) "可用" else "响应不匹配"
        } else service = "HTTP " + request.responseCode
    } catch (_: UnknownHostException) {
        dns = "解析失败"
    } catch (_: SSLException) {
        dns = "可用"
        tls = "证书或握手异常"
    } catch (_: Exception) {
        service = "连接失败"
    } finally {
        connection?.disconnect()
    }
    listOf("域名解析" to dns, "HTTPS 证书" to tls, "私人服务" to service)
}
