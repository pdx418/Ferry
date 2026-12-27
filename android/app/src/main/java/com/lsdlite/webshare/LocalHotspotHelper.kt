package com.lsdlite.webshare

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AndroidHotspotSession(
    val ssid: String,
    val passphrase: String,
    val gatewayIp: String,
    val isLocalHotspot: Boolean,
    private val reservation: WifiManager.LocalOnlyHotspotReservation? = null,
) {
    fun close() {
        runCatching { reservation?.close() }
    }
}

object LocalHotspotHelper {

    fun requiredPermissions(): Array<String> = hotspotPermissions(Build.VERSION.SDK_INT)

    internal fun hotspotPermissions(sdk: Int): Array<String> = when {
        sdk >= 33 -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        sdk >= 31 -> arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun hasPermissions(context: Context): Boolean =
        requiredPermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    /** Escapes special characters in Wi-Fi QR fields per ZXing / iOS / Android spec. */
    fun escapeWifiQrField(input: String): String =
        input.replace(Regex("""([\\;,:"])""")) { "\\${it.groupValues[1]}" }

    fun buildWifiQrPayload(ssid: String, passphrase: String): String =
        "WIFI:T:WPA;S:${escapeWifiQrField(ssid)};P:${escapeWifiQrField(passphrase)};H:false;;"

    fun formatPassphraseForDisplay(passphrase: String): String =
        if (passphrase.length == 8) "${passphrase.substring(0, 4)} ${passphrase.substring(4)}" else passphrase

    @SuppressLint("MissingPermission")
    suspend fun startLocalOnlyHotspot(context: Context): AndroidHotspotSession {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val reservation = suspendCancellableCoroutine<WifiManager.LocalOnlyHotspotReservation> { cont ->
            val handler = Handler(Looper.getMainLooper())
            try {
                wifi.startLocalOnlyHotspot(
                    object : WifiManager.LocalOnlyHotspotCallback() {
                        override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                            if (cont.isActive) {
                                cont.resume(res)
                            } else {
                                runCatching { res.close() }
                            }
                        }

                        override fun onStopped() {
                            // Managed by caller
                        }

                        override fun onFailed(reason: Int) {
                            if (cont.isActive) {
                                val msg = when (reason) {
                                    ERROR_NO_CHANNEL -> "当前无线信道不可用"
                                    ERROR_INCOMPATIBLE_MODE -> "系统已开启个人热点或 Wi-Fi 冲突，请先关闭系统热点或点「改用局域网」"
                                    ERROR_TETHERING_DISALLOWED -> "系统限制开启临时热点"
                                    else -> "启动临时热点失败（错误码 $reason）"
                                }
                                cont.resumeWithException(IllegalStateException(msg))
                            }
                        }
                    },
                    handler,
                )
            } catch (e: SecurityException) {
                if (cont.isActive) {
                    cont.resumeWithException(IllegalStateException("缺少附近 Wi-Fi 设备权限，请授权后重试"))
                }
            } catch (e: Exception) {
                if (cont.isActive) {
                    cont.resumeWithException(IllegalStateException(e.message ?: "无法启动临时热点"))
                }
            }
        }

        val (ssid, passphrase) = extractCredentials(reservation)
        val ip = pollHotspotIp() ?: findBestLanIp() ?: "192.168.43.1"

        return AndroidHotspotSession(
            ssid = ssid,
            passphrase = passphrase,
            gatewayIp = ip,
            isLocalHotspot = true,
            reservation = reservation,
        )
    }

    @Suppress("DEPRECATION")
    private fun extractCredentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String, String> {
        if (Build.VERSION.SDK_INT >= 30) {
            val cfg = res.softApConfiguration
            val rawSsid = if (Build.VERSION.SDK_INT >= 33) {
                cfg.wifiSsid?.bytes?.toString(Charsets.UTF_8) ?: cfg.ssid.orEmpty()
            } else {
                cfg.ssid.orEmpty()
            }
            val cleanSsid = rawSsid.trim().removeSurrounding("\"")
            val pass = cfg.passphrase.orEmpty()
            return cleanSsid to pass
        }
        val old = res.wifiConfiguration
        val ssid = old?.SSID.orEmpty().trim().removeSurrounding("\"")
        val pass = old?.preSharedKey.orEmpty().trim().removeSurrounding("\"")
        return ssid to pass
    }

    private suspend fun pollHotspotIp(): String? = withContext(Dispatchers.IO) {
        repeat(15) {
            findHotspotIpOnce()?.let { return@withContext it }
            delay(250)
        }
        null
    }

    private fun findHotspotIpOnce(): String? {
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
        var fallback: String? = null
        for (iface in ifaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val name = iface.name.lowercase()
            val isAp = name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan1") ||
                name.startsWith("wlan2") || name.startsWith("p2p")
            for (addr in iface.inetAddresses.toList()) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("192.168.43.") || ip.startsWith("192.168.49.")) {
                        return ip
                    }
                    if (isAp && (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172."))) {
                        fallback = ip
                    }
                }
            }
        }
        return fallback
    }

    fun findBestLanIp(): String? {
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
        var secondary: String? = null
        for (iface in ifaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val name = iface.name.lowercase()
            if (name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("dummy")) {
                continue
            }
            for (addr in iface.inetAddresses.toList()) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                        return ip
                    }
                    if (secondary == null && (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172."))) {
                        secondary = ip
                    }
                }
            }
        }
        return secondary
    }
}
