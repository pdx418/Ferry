package com.lsdlite.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.lsdlite.crypto.Identity
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Proxy
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * 一个最小的 HTTP 客户端，http / https 都能打。
 *
 * 不用 OkHttp 是为了少一个依赖：这里只需要发 JSON、收 JSON、发一个字节流。
 * https 时出示 [Identity] 的自签名客户端证书，并接受对端自签名证书
 * （官方 LocalSend 的信任模型就是指纹固定，见 Identity 的注释）。
 *
 * HttpURLConnection 不实现 Closeable，所以每个方法用 try/finally 收尾。
 */
class HttpTransport(
    private val identity: Identity,
    private val context: Context? = null,
    private val expected: String? = null,
) {

    class Response(val code: Int, val body: String) {
        val isSuccess: Boolean get() = code in 200..299

        fun errorMessage(): String {
            if (body.isBlank()) return "HTTP $code"
            return body.take(300)
        }
    }

    /** 一批传输独占一个对象，取消不能误断下一批的连接。 */
    class TransferCall {
        private val current = java.util.concurrent.atomic.AtomicReference<HttpURLConnection?>()
        @Volatile var cancelled = false
            private set

        internal fun attach(connection: HttpURLConnection) {
            current.set(connection)
            if (cancelled) throw LsException("已取消")
        }

        internal fun detach(connection: HttpURLConnection) {
            current.compareAndSet(connection, null)
        }

        fun cancel(): HttpURLConnection? {
            cancelled = true
            return current.getAndSet(null)
        }
    }

    /** 发一个 JSON body，返回响应。 */
    fun postJson(
        url: String,
        json: String,
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 20_000,
        call: TransferCall? = null,
    ): Response {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val conn = open(url, connectTimeoutMs, readTimeoutMs, "POST", "application/json; charset=utf-8")
        try {
            call?.attach(conn)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            return readResponse(conn)
        } finally {
            call?.detach(conn)
            conn.disconnect()
        }
    }

    /** 发一个空 POST（cancel 之类的接口）。 */
    fun postEmpty(url: String, connectTimeoutMs: Int = 5000, readTimeoutMs: Int = 10_000): Response {
        val conn = open(url, connectTimeoutMs, readTimeoutMs, "POST", null)
        try {
            conn.setFixedLengthStreamingMode(0)
            conn.outputStream.use { }
            return readResponse(conn)
        } finally {
            conn.disconnect()
        }
    }

    fun get(url: String, connectTimeoutMs: Int = 5000, readTimeoutMs: Int = 10_000): Response {
        val conn = open(url, connectTimeoutMs, readTimeoutMs, "GET", null)
        try {
            return readResponse(conn)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 上传一个文件。长度事先已知，用流式模式避免把整个文件读进内存。
     * [onProgress] 收到已发送字节数。
     */
    fun postStream(
        url: String,
        size: Long,
        source: InputStream,
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 120_000,
        call: TransferCall? = null,
        onProgress: (Long) -> Unit = {},
    ): Response {
        val conn = open(url, connectTimeoutMs, readTimeoutMs, "POST", "application/octet-stream")
        try {
            call?.attach(conn)
            conn.setFixedLengthStreamingMode(size)
            conn.outputStream.use { out ->
                val buf = ByteArray(64 * 1024)
                var sent = 0L
                while (true) {
                    val n = source.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    onProgress(sent)
                }
                out.flush()
            }
            return readResponse(conn)
        } finally {
            call?.detach(conn)
            conn.disconnect()
        }
    }

    private fun open(
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        method: String,
        contentType: String?,
    ): HttpURLConnection {
        val parsed = URL(url)
        val conn = openDirectConnection(parsed)
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept", "*/*")
        if (contentType != null) conn.setRequestProperty("Content-Type", contentType)
        conn.doInput = true
        if (method != "GET") conn.doOutput = true
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = identity.sslContext(expected).socketFactory
            // 对端证书是自签名的，且 IP 不在 SAN 里；身份校验靠指纹而非主机名。
            conn.setHostnameVerifier { _, _ -> true }
        }
        // 这里绝不能调 conn.connect()：连接一旦建立，调用方之后的
        // setFixedLengthStreamingMode(...) 就会抛 "Already connected"。
        // 连接交给 outputStream / inputStream 隐式触发。
        return conn
    }

    /**
     * 局域网直连：始终绕过系统 HTTP/SOCKS 代理（`Proxy.NO_PROXY`），
     * 当手机开启 VPN 且目标属于局域网私网 IP 时，优先绑定物理 Wi-Fi / 以太网
     * [Network] 打开连接，避免被 `tun0` 路由截走。
     */
    private fun openDirectConnection(parsed: URL): HttpURLConnection {
        val lanNet = findDirectLanNetwork(parsed.host)
        if (lanNet != null) {
            val direct = runCatching {
                lanNet.openConnection(parsed, Proxy.NO_PROXY) as HttpURLConnection
            }.getOrNull()
            if (direct != null) return direct
        }
        return parsed.openConnection(Proxy.NO_PROXY) as HttpURLConnection
    }

    @Suppress("DEPRECATION")
    private fun findDirectLanNetwork(host: String): Network? {
        val ctx = context ?: return null
        if (!isPrivateLanIpv4(host)) return null
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val networks = cm.allNetworks ?: return null
            var vpnActive = false
            var sameSubnetNet: Network? = null
            var fallbackWifiNet: Network? = null
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpnActive = true
                    continue
                }
                val isLanTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (!isLanTransport) continue
                if (fallbackWifiNet == null) fallbackWifiNet = net

                val props = cm.getLinkProperties(net) ?: continue
                val matched = props.linkAddresses.any { la ->
                    val addr = la.address
                    addr is Inet4Address &&
                        !addr.isLoopbackAddress &&
                        addr.hostAddress?.let { sameSubnet(it, host, la.prefixLength) } == true
                }
                if (matched) {
                    sameSubnetNet = net
                    break
                }
            }
            when {
                sameSubnetNet != null -> sameSubnetNet
                vpnActive -> fallbackWifiNet
                else -> null
            }
        }.getOrNull()
    }

    private fun readResponse(conn: HttpURLConnection): Response {
        val stream: InputStream? = try {
            conn.inputStream
        } catch (_: Exception) {
            conn.errorStream
        }
        val body = stream?.use { readAll(it) } ?: ""
        return Response(conn.responseCode, body)
    }

    private fun readAll(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    companion object {
        internal fun parseIpv4Int(ip: String): Int? {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            var result = 0
            for (p in parts) {
                val n = p.toIntOrNull() ?: return null
                if (n !in 0..255) return null
                result = (result shl 8) or n
            }
            return result
        }

        /** RFC1918 私网局域网段（10/8、172.16/12、192.168/16）。 */
        internal fun isPrivateLanIpv4(host: String): Boolean {
            val parts = host.trim().split('.')
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            val c = parts[2].toIntOrNull() ?: return false
            val d = parts[3].toIntOrNull() ?: return false
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }

        internal fun sameSubnet(ipA: String, ipB: String, prefixLength: Int): Boolean {
            if (prefixLength !in 1..32) return false
            val a = parseIpv4Int(ipA) ?: return false
            val b = parseIpv4Int(ipB) ?: return false
            val mask = if (prefixLength == 32) -1 else (-1 shl (32 - prefixLength))
            return (a and mask) == (b and mask)
        }
    }
}
