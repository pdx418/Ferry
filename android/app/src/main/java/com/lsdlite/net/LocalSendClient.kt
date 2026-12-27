package com.lsdlite.net

import android.content.Context
import com.lsdlite.crypto.Identity
import com.lsdlite.model.Device
import com.lsdlite.protocol.ErrorResponse
import com.lsdlite.protocol.FileDto
import com.lsdlite.protocol.InfoResponse
import com.lsdlite.protocol.LsJson
import com.lsdlite.protocol.PrepareUploadRequest
import com.lsdlite.protocol.PrepareUploadResponse
import com.lsdlite.protocol.Proto
import com.lsdlite.protocol.RegisterInfo
import com.lsdlite.protocol.TextShareHelper
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID

/**
 * LocalSend v2.2 的发送端。
 *
 * 一次传输的握手流程：
 * 1. POST /register 告诉对方「我在，我的端口是多少」，换取对方的 alias；
 * 2. POST /prepare-upload 递上文件清单，对方在电脑上弹出接收提示，
 *    同意后返回 sessionId 和每个文件的 token；
 * 3. POST /upload?sessionId&fileId&token 逐个把文件字节推过去。
 */
class LocalSendClient(
    private val identity: Identity,
    context: Context? = null,
    expected: String? = null,
) {

    private val transport = HttpTransport(identity, context, expected)

    private fun baseUrl(device: Device): String {
        val scheme = if (device.isHttps) "https" else "http"
        return "$scheme://${device.ip}:${device.port}"
    }

    private fun myInfo(): RegisterInfo = RegisterInfo(
        alias = alias ?: "Ferry",
        version = Proto.VERSION,
        deviceModel = "Android",
        deviceType = "mobile",
        fingerprint = identity.fingerprint,
        port = Proto.DEFAULT_PORT,
        // 对端会拿这个 port/protocol 反过来连我们，必须和 ReceiveServer 实际
        // 监听的 TLS 端口保持一致，否则别人发不进来。
        protocol = "https",
        download = false,
    )

    /** 本机对外的名字，由调用方设置。 */
    var alias: String? = null

    /** 向对方发送 register，确认在线并拿到它的信息。 */
    fun register(device: Device): InfoResponse {
        val res = transport.postJson(
            "${baseUrl(device)}${Proto.PATH_REGISTER}", LsJson.encodeToString(myInfo()),
            connectTimeoutMs = 1200, readTimeoutMs = 1500,
        )
        if (!res.isSuccess) {
            throw LsException("register 失败：${describe(res)}")
        }
        return LsJson.decodeFromString<InfoResponse>(res.body)
    }

    /** 试探对方是否在线（不带 body 的 info 接口更容易被防火墙放行）。 */
    fun info(
        device: Device,
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 4000,
    ): InfoResponse {
        val res = transport.get(
            "${baseUrl(device)}${Proto.PATH_INFO}",
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )
        if (!res.isSuccess) throw LsException("info 失败：${describe(res)}")
        return LsJson.decodeFromString<InfoResponse>(res.body)
    }

    /** 第一阶段：递文件清单，等待对方确认。 */
    fun prepareUpload(
        device: Device, files: Map<String, FileDto>, pin: String? = null,
        call: HttpTransport.TransferCall? = null,
    ): PrepareUploadResponse {
        val res = postPrepare(device, files, pin, call)
        if (res.code == 204) throw LsException("对方没有接受任何文件", declined = true)
        if (!res.isSuccess) throw LsException("对方拒绝或出错：${describe(res)}", declined = res.code in setOf(204, 403))
        return LsJson.decodeFromString<PrepareUploadResponse>(res.body)
    }

    /**
     * 发送纯文字剪贴板：走 LocalSend 文本消息通道（preview + 204）。
     *
     * 对端（新版 Ferry / 官方 LocalSend）直接读 `preview` 弹窗并回 HTTP 204，
     * 不落盘、不走 `/upload`；若对方返回 200 并附带 token，也顺便把字节传过去以防对方等待。
     */
    fun sendClipboard(device: Device, text: String, pin: String? = null) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val id = UUID.randomUUID().toString()
        val dto = FileDto(
            id = id,
            fileName = TextShareHelper.CLIPBOARD_MARKER_FILENAME,
            size = bytes.size.toLong(),
            fileType = "text/plain",
            preview = text,
        )
        val res = postPrepare(device, mapOf(id to dto), pin)
        if (res.code == 204) return
        if (!res.isSuccess) throw LsException("对方拒绝或出错：${describe(res)}", declined = res.code in setOf(204, 403))
        if (res.body.isBlank()) return
        val prepared = LsJson.decodeFromString<PrepareUploadResponse>(res.body)
        val token = prepared.files[id] ?: return
        upload(device, prepared.sessionId, id, token, bytes.size.toLong(), ByteArrayInputStream(bytes))
    }

    /** 发送「实时」图片消息（可选附带文字配文在 preview 里，对端直入私有实时目录）。 */
    fun sendRealtimeImage(
        device: Device,
        imageFile: java.io.File,
        ext: String,
        caption: String = "",
        pin: String? = null,
    ) {
        val id = UUID.randomUUID().toString()
        val mime = TextShareHelper.imageMimeFromExt(ext)
        val dto = FileDto(
            id = id,
            fileName = TextShareHelper.realtimeImageFileName(ext),
            size = imageFile.length(),
            fileType = mime,
            preview = caption.trim().ifBlank { null },
        )
        val res = postPrepare(device, mapOf(id to dto), pin)
        if (res.code == 204) return
        if (!res.isSuccess) throw LsException("对方拒绝或出错：${describe(res)}", declined = res.code in setOf(204, 403))
        val prepared = LsJson.decodeFromString<PrepareUploadResponse>(res.body)
        val token = prepared.files[id] ?: throw LsException("对方没有接受图片")
        imageFile.inputStream().buffered(64 * 1024).use { inp ->
            upload(device, prepared.sessionId, id, token, imageFile.length(), inp)
        }
    }

    private fun postPrepare(
        device: Device, files: Map<String, FileDto>, pin: String?,
        call: HttpTransport.TransferCall? = null,
    ): HttpTransport.Response {
        var url = "${baseUrl(device)}${Proto.PATH_PREPARE_UPLOAD}"
        if (!pin.isNullOrBlank()) url += "?pin=${urlEnc(pin)}"
        val payload = PrepareUploadRequest(info = myInfo(), files = files)
        // 对方要人工点「接受」，读超时给足。
        return transport.postJson(
            url,
            LsJson.encodeToString(payload),
            connectTimeoutMs = 5000,
            readTimeoutMs = 180_000,
            call = call,
        ).also {
            if (it.code == 401) throw ReceivePinRequired()
        }
    }

    /** 第二阶段：推送一个文件的字节流。 */
    fun upload(
        device: Device,
        sessionId: String,
        fileId: String,
        token: String,
        size: Long,
        source: InputStream,
        call: HttpTransport.TransferCall? = null,
        onProgress: (Long) -> Unit = {},
    ) {
        val url = "${baseUrl(device)}${Proto.PATH_UPLOAD}" +
            "?sessionId=${urlEnc(sessionId)}&fileId=${urlEnc(fileId)}&token=${urlEnc(token)}"
        val res = transport.postStream(
            url = url,
            size = size,
            source = source,
            readTimeoutMs = 300_000,
            call = call,
            onProgress = onProgress,
        )
        if (!res.isSuccess) throw LsException("上传失败：${describe(res)}")
    }

    fun cancel(device: Device, sessionId: String) {
        runCatching {
            transport.postEmpty("${baseUrl(device)}${Proto.PATH_CANCEL}?sessionId=${urlEnc(sessionId)}")
        }
    }

    private fun describe(res: HttpTransport.Response): String {
        val body = res.body.trim()
        if (body.startsWith("{")) {
            runCatching { LsJson.decodeFromString<ErrorResponse>(body) }
                .getOrNull()?.message?.takeIf { it.isNotBlank() }
                ?.let { return "HTTP ${res.code} · $it" }
        }
        return if (body.isBlank()) "HTTP ${res.code}" else "HTTP ${res.code} · ${body.take(200)}"
    }

    private fun urlEnc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}

internal class ReceivePinRequired : Exception("对方需要接收 PIN")

class LsException(message: String, val declined: Boolean = false) : Exception(message)
