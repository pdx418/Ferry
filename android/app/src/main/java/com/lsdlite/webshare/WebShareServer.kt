package com.lsdlite.webshare

import android.content.Context
import android.util.Log
import com.lsdlite.model.PickedFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class WebPeerSession(
    val sessionId: String,
    val ip: String,
    val deviceInfo: String,
    val pending: Boolean,
)

@Serializable
private data class WebFileDto(
    val id: String,
    val fileName: String,
    val size: Long,
    val fileType: String = "application/octet-stream",
    val preview: String? = null,
)

@Serializable
private data class PrepareDownloadResp(
    val sessionId: String,
    val files: Map<String, WebFileDto>,
)

/**
 * Lightweight plain-HTTP server for Android Ferry "网页链接分享".
 * Listens on TCP 53318+ (does not collide with ReceiveServer TLS 53317)
 * and serves the exact Ferry Forest Sage `assets/web/download.html`.
 */
class WebShareServer(
    private val context: Context,
    files: List<PickedFile>,
    initialPin: String?,
    initialAutoAccept: Boolean = true,
) {
    private val tag = "FerryWebShare"
    private val json = Json { encodeDefaults = true }

    private val offeredFiles: Map<String, Pair<WebFileDto, PickedFile>> = buildMap {
        files.forEachIndexed { idx, f ->
            val id = "f$idx"
            val clip = f.clipboardText
            val actualSize = if (clip != null) clip.toByteArray(Charsets.UTF_8).size.toLong() else f.size
            val dto = WebFileDto(
                id = id,
                fileName = if (clip != null) "剪贴板文本.txt" else f.displayName,
                size = actualSize,
                fileType = if (clip != null) "text/plain" else "application/octet-stream",
                preview = clip,
            )
            put(id, dto to f)
        }
    }

    @Volatile
    var pin: String? = initialPin

    @Volatile
    var autoAccept: Boolean = initialAutoAccept

    private var serverSocket: ServerSocket? = null
    private var pool: ExecutorService? = null
    @Volatile
    private var running = false

    var port: Int = 53318
        private set

    private val approvedSessions = ConcurrentHashMap<String, Boolean>()
    private val pendingLatches = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicInteger>>()
    private val pinAttempts = ConcurrentHashMap<String, AtomicInteger>()

    private val _sessions = MutableStateFlow<List<WebPeerSession>>(emptyList())
    val sessions: StateFlow<List<WebPeerSession>> = _sessions.asStateFlow()

    private val downloadHtml: ByteArray by lazy {
        context.assets.open("web/download.html").use { it.readBytes() }
    }

    private val error403Html: ByteArray by lazy {
        context.assets.open("web/error-403.html").use { it.readBytes() }
    }

    private val i18nJsonBytes: ByteArray = (
        """{"waiting":"正在等待发送方放行…","enterPin":"请输入 4 位 PIN 码","invalidPin":"PIN 码不正确，请重试",""" +
            """"tooManyAttempts":"尝试次数过多，请稍后再试","rejected":"对方已拒绝下载请求","files":"可下载文件"}"""
        ).toByteArray(Charsets.UTF_8)

    fun start(): Int {
        if (running) return port
        var bound: ServerSocket? = null
        for (candidate in 53318..53328) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("0.0.0.0", candidate))
                bound = ss
                port = candidate
                break
            } catch (_: Exception) {
                // try next port
            }
        }
        val ss = bound ?: throw IllegalStateException("无法绑定网页快传端口（53318-53328）")
        serverSocket = ss
        running = true
        val exec = Executors.newCachedThreadPool()
        pool = exec

        exec.execute {
            while (running) {
                val client = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                exec.execute { handleClient(client) }
            }
        }
        return port
    }

    fun acceptSession(sessionId: String) {
        approvedSessions[sessionId] = true
        _sessions.update { list ->
            list.map { if (it.sessionId == sessionId) it.copy(pending = false) else it }
        }
        pendingLatches.remove(sessionId)?.let { (latch, decision) ->
            decision.set(1)
            latch.countDown()
        }
    }

    fun declineSession(sessionId: String) {
        approvedSessions.remove(sessionId)
        _sessions.update { list -> list.filterNot { it.sessionId == sessionId } }
        pendingLatches.remove(sessionId)?.let { (latch, decision) ->
            decision.set(-1)
            latch.countDown()
        }
    }

    fun stop() {
        running = false
        pendingLatches.values.forEach { (latch, decision) ->
            decision.set(-1)
            latch.countDown()
        }
        pendingLatches.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { pool?.shutdownNow() }
        pool = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())
            val reqLine = readLineAscii(input) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            val headers = HashMap<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()
            val peerIp = sock.inetAddress?.hostAddress ?: "unknown"
            val ua = headers["user-agent"]

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    sendBytes(output, 200, "OK", "text/html; charset=utf-8", downloadHtml)
                }
                method == "GET" && path == "/i18n.json" -> {
                    sendBytes(output, 200, "OK", "application/json; charset=utf-8", i18nJsonBytes)
                }
                method == "POST" && path == "/api/localsend/v2/prepare-download" -> {
                    handlePrepareDownload(output, peerIp, ua, query)
                }
                method == "GET" && path == "/api/localsend/v2/download" -> {
                    handleDownload(output, query)
                }
                else -> {
                    sendBytes(output, 403, "Forbidden", "text/html; charset=utf-8", error403Html)
                }
            }
        }
    }

    private fun handlePrepareDownload(
        output: OutputStream,
        peerIp: String,
        ua: String?,
        query: Map<String, String>,
    ) {
        val existingSid = query["sessionId"]
        if (existingSid != null && approvedSessions[existingSid] == true) {
            sendPrepareOk(output, existingSid)
            return
        }

        val requiredPin = pin?.takeIf { it.isNotEmpty() }
        if (requiredPin != null) {
            val attempts = pinAttempts.computeIfAbsent(peerIp) { AtomicInteger(0) }
            if (attempts.get() >= 5) {
                sendText(output, 429, "Too Many Requests", "Too many attempts")
                return
            }
            val provided = query["pin"]
            if (provided != requiredPin) {
                if (provided != null) attempts.incrementAndGet()
                sendText(output, 401, "Unauthorized", "Invalid PIN")
                return
            }
            attempts.set(0)
        }

        val sid = UUID.randomUUID().toString()
        val peer = WebPeerSession(
            sessionId = sid,
            ip = peerIp,
            deviceInfo = parseDeviceInfo(ua),
            pending = !autoAccept,
        )
        _sessions.update { it + peer }

        if (autoAccept) {
            approvedSessions[sid] = true
            sendPrepareOk(output, sid)
            return
        }

        val latch = CountDownLatch(1)
        val decision = AtomicInteger(0)
        pendingLatches[sid] = latch to decision
        val finished = latch.await(60, TimeUnit.SECONDS)
        pendingLatches.remove(sid)

        if (finished && decision.get() == 1) {
            sendPrepareOk(output, sid)
        } else {
            _sessions.update { list -> list.filterNot { it.sessionId == sid } }
            sendText(output, 403, "Forbidden", "Rejected")
        }
    }

    private fun sendPrepareOk(output: OutputStream, sid: String) {
        val dtoMap = offeredFiles.mapValues { it.value.first }
        val body = json.encodeToString(PrepareDownloadResp(sessionId = sid, files = dtoMap))
            .toByteArray(Charsets.UTF_8)
        sendBytes(output, 200, "OK", "application/json; charset=utf-8", body)
    }

    private fun handleDownload(output: OutputStream, query: Map<String, String>) {
        val sid = query["sessionId"]
        val fid = query["fileId"]
        if (sid == null || approvedSessions[sid] != true || fid == null) {
            sendText(output, 403, "Forbidden", "Invalid session")
            return
        }
        val entry = offeredFiles[fid]
        if (entry == null) {
            sendText(output, 404, "Not Found", "File not found")
            return
        }
        val (dto, picked) = entry
        val encodedName = URLEncoder.encode(dto.fileName, "UTF-8").replace("+", "%20")
        val asciiFallback = dto.fileName.replace(Regex("[^\\x20-\\x7E]"), "_").replace("\"", "_")

        val clip = picked.clipboardText
        if (clip != null) {
            val bytes = clip.toByteArray(Charsets.UTF_8)
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Content-Disposition: attachment; filename=\"$asciiFallback\"; filename*=UTF-8''$encodedName\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            output.write(bytes)
            output.flush()
            return
        }

        try {
            val stream = context.contentResolver.openInputStream(picked.uri)
                ?: throw IllegalStateException("无法打开文件流")
            stream.use { src ->
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    if (dto.size > 0) append("Content-Length: ${dto.size}\r\n")
                    append("Content-Disposition: attachment; filename=\"$asciiFallback\"; filename*=UTF-8''$encodedName\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(header.toByteArray(Charsets.ISO_8859_1))
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
                output.flush()
            }
        } catch (e: Exception) {
            Log.w(tag, "Download failed for ${dto.fileName}: ${e.message}")
        }
    }

    private fun sendBytes(output: OutputStream, code: Int, reason: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun sendText(output: OutputStream, code: Int, reason: String, msg: String) {
        sendBytes(output, code, reason, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (prev == '\r'.code && sb.isNotEmpty()) sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for (pair in qs.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
                val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
                out[k] = v
            }
        }
        return out
    }

    private fun parseDeviceInfo(ua: String?): String {
        if (ua.isNullOrBlank()) return "浏览器设备"
        val os = when {
            ua.contains("Windows", ignoreCase = true) -> "Windows"
            ua.contains("Mac OS", ignoreCase = true) -> "macOS"
            ua.contains("iPhone", ignoreCase = true) -> "iPhone"
            ua.contains("iPad", ignoreCase = true) -> "iPad"
            ua.contains("Android", ignoreCase = true) -> "Android"
            ua.contains("Linux", ignoreCase = true) -> "Linux"
            else -> "浏览器"
        }
        val browser = when {
            ua.contains("Edg/", ignoreCase = true) || ua.contains("EdgA/", ignoreCase = true) -> "Edge"
            ua.contains("Chrome/", ignoreCase = true) -> "Chrome"
            ua.contains("Safari/", ignoreCase = true) -> "Safari"
            ua.contains("Firefox/", ignoreCase = true) -> "Firefox"
            else -> ""
        }
        return if (browser.isNotEmpty()) "$browser ($os)" else os
    }
}
