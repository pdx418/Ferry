package com.lsdlite.model

// 已发行旧版共用证书的公开指纹。仍允许手动传输，但它不能唯一标识一台设备。
internal const val LEGACY_SHARED_FINGERPRINT = "0C1960524C8982C755DA8A93A2F667610B19F48294E6CAE99354E87DC2E087E3"

/** 网络上发现的一个 LocalSend 设备。 */
data class Device(
    val alias: String,
    val ip: String,
    val port: Int,
    val protocol: String,
    val fingerprint: String,
    val deviceType: String? = null,
    val deviceModel: String? = null,
    val version: String = "",
    val download: Boolean = false,
    /** 是否已经通过 HTTP register 确认在线。 */
    val registered: Boolean = false,
) {
    val key: String get() = "$fingerprint@$ip:$port"
    val isHttps: Boolean get() = protocol.equals("https", ignoreCase = true)
    val hasSharedIdentity: Boolean get() = LEGACY_SHARED_FINGERPRINT.equals(fingerprint, ignoreCase = true)
    val typeLabel: String
        get() = when (deviceType?.lowercase()) {
            "mobile" -> "手机"
            "desktop" -> "电脑"
            "web" -> "网页"
            "headless" -> "服务器"
            "server" -> "服务器"
            else -> "设备"
        }
}
