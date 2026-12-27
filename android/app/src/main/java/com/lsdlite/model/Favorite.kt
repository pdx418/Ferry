package com.lsdlite.model

/** 每个地址保留一条记录。同地址的设备换了身份后需要手动重新记住。 */
data class Favorite(
    val label: String,
    val ip: String,
    val port: Int,
    val fingerprint: String = "",
    /**
     * [label] 是用户自己起的名字吗？
     *
     * 为 true 时，[MainViewModel.syncFavorite] **不会**用探测到的设备名
     * 覆盖它 —— 用户改的名不该被后台同步冲掉。
     *
     * 为 false 表示 label 是自动填的（首次「记住」时取对方 alias），
     * 对方改名后自动跟着更新，这才是原来期望的行为。
     */
    val custom: Boolean = false,
) {
    fun matches(device: Device): Boolean =
        !device.hasSharedIdentity && ip == device.ip && port == device.port && fingerprint.isNotBlank() &&
            !fingerprint.startsWith("manual-") && fingerprint == device.fingerprint

    val address: String get() = ip + ":" + port
}
