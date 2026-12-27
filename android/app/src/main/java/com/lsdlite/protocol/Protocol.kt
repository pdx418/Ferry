package com.lsdlite.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** LocalSend 协议常量（v2.2）。 */
object Proto {
    const val VERSION = "2.2"

    /** IPv4 组播组，LocalSend 固定用 224.0.0.167。 */
    const val MULTICAST_IPV4 = "224.0.0.167"

    /** IPv6 组播组，LocalSend 的扩展。 */
    const val MULTICAST_IPV6 = "ff12::fd3a:e420"

    /** 组播端口与 HTTP 服务默认端口相同。 */
    const val DEFAULT_PORT = 53317

    /** 公告连发三次，避免单个数据包丢失。 */
    val ANNOUNCE_DELAYS_MS = longArrayOf(100L, 500L, 2000L)

    const val PATH_INFO = "/api/localsend/v2/info"
    const val PATH_REGISTER = "/api/localsend/v2/register"
    const val PATH_PREPARE_UPLOAD = "/api/localsend/v2/prepare-upload"
    const val PATH_UPLOAD = "/api/localsend/v2/upload"
    const val PATH_CANCEL = "/api/localsend/v2/cancel"
}

val LsJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    isLenient = true
}

/**
 * 组播公告。设备通过 UDP 广播自己的存在，收到的一方不通过 UDP 回应，
 * 而是向该 IP 发一个 HTTP register 请求。
 */
@Serializable
data class MulticastMessage(
    val alias: String,
    val version: String = Proto.VERSION,
    val deviceModel: String? = null,
    val deviceType: String? = null,
    val fingerprint: String,
    val port: Int = Proto.DEFAULT_PORT,
    val protocol: String = "http",
    val download: Boolean = false,
)

/** register / info 的响应体。 */
@Serializable
data class InfoResponse(
    val alias: String = "",
    val version: String = "",
    val deviceModel: String? = null,
    val deviceType: String? = null,
    val fingerprint: String = "",
    val download: Boolean = false,
)

/** 发送方在 register / prepare-upload 里描述自己。 */
@Serializable
data class RegisterInfo(
    val alias: String,
    val version: String = Proto.VERSION,
    val deviceModel: String? = null,
    val deviceType: String? = null,
    val fingerprint: String,
    val port: Int = Proto.DEFAULT_PORT,
    val protocol: String = "http",
    val download: Boolean = false,
)

@Serializable
data class FileMetadata(
    val modified: String? = null,
    val accessed: String? = null,
)

@Serializable
data class FileDto(
    val id: String,
    val fileName: String,
    val size: Long,
    val fileType: String = "application/octet-stream",
    val sha256: String? = null,
    val preview: String? = null,
    val metadata: FileMetadata? = null,
)

@Serializable
data class PrepareUploadRequest(
    val info: RegisterInfo,
    val files: Map<String, FileDto>,
)

@Serializable
data class PrepareUploadResponse(
    val sessionId: String,
    val files: Map<String, String> = emptyMap(),
)

@Serializable
data class ErrorResponse(val message: String = "")
