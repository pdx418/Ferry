package com.lsdlite.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.lsdlite.MainViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.NetworkInterface

internal data class RemoteNetworkState(
    val handle: Long = 0L,
    val mobile: Boolean = false,
    val online: Boolean = false,
    val addresses: Set<String> = emptySet(),
    val vpn: Boolean = false,
    val interfaceName: String? = null,
    // Only local equality is needed. Never forward gateway or prefix data.
    val routes: Set<Int>? = null,
) {
    fun linkChangedSince(previous: RemoteNetworkState?): Boolean =
        previous != null && previous.copy(routes = routes) != this

    fun routeChangedSince(previous: RemoteNetworkState?): Boolean =
        previous?.routes != null && routes != null && previous.routes != routes && !linkChangedSince(previous)
}

// 只复用局域网的虚拟网卡和特殊地址判定。远程直连仍保留移动数据和 IPv6。
internal fun remoteExcludedIps(
    adapters: List<Pair<String, String>>,
    vpnName: String? = null,
    vpnAddresses: Set<String> = emptySet(),
): Set<String> {
    val vpnIps = vpnAddresses.mapTo(hashSetOf()) { it.substringBefore('/').substringBefore('%') }
    val excluded = vpnIps.toMutableSet()
    val usable = mutableSetOf<String>()
    for ((name, address) in adapters) {
        val ip = address.substringBefore('%')
        if (name == vpnName || MainViewModel.isVirtualInterfaceName(name) || MainViewModel.isVirtualOrProxyIp(ip)) {
            excluded.add(ip)
        } else if (vpnName != null || ip !in vpnIps) {
            usable.add(ip)
        }
    }
    return excluded - usable
}

internal fun RemoteNetworkState.excludedIps(): Set<String> {
    val adapters = runCatching {
        NetworkInterface.getNetworkInterfaces()?.asSequence()?.flatMap { nic ->
            nic.inetAddresses.asSequence().mapNotNull { addr -> addr.hostAddress?.let { nic.name to it } }
        }?.toList()
    }.getOrNull().orEmpty()
    return remoteExcludedIps(adapters, interfaceName.takeIf { vpn }, if (vpn) addresses else emptySet())
}

/** 只看系统当前选用的网络。VPN 未暴露物理网络时把计费连接按移动流量保护。 */
internal class RemoteNetwork(context: Context) : ConnectivityManager.NetworkCallback() {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    val signal = MutableStateFlow(RemoteNetworkState())
    private var registered = false

    @Synchronized
    fun start() {
        val cm = manager ?: return
        if (registered) return
        signal.value = RemoteNetworkState()
        cm.registerDefaultNetworkCallback(this)
        registered = true
        cm.activeNetwork?.let { net ->
            onAvailable(net)
            cm.getNetworkCapabilities(net)?.let { onCapabilitiesChanged(net, it) }
            cm.getLinkProperties(net)?.let { onLinkPropertiesChanged(net, it) }
        }
    }

    @Synchronized
    fun stop() {
        if (registered) runCatching { manager?.unregisterNetworkCallback(this) }
        registered = false
        signal.value = RemoteNetworkState()
    }

    @Synchronized override fun onAvailable(network: Network) {
        if (network.networkHandle != signal.value.handle) {
            // 新默认网络的能力尚未到达时先暂停，避免把切网后的首批数据误记为 Wi-Fi。
            signal.value = RemoteNetworkState(handle = network.networkHandle)
        }
    }

    @Synchronized override fun onLost(network: Network) {
        if (signal.value.handle == network.networkHandle) signal.value = RemoteNetworkState()
    }

    @Synchronized override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        if (signal.value.handle != network.networkHandle) return
        signal.value = signal.value.copy(
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            mobile = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        )
    }

    @Synchronized override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
        if (signal.value.handle != network.networkHandle) return
        signal.value = signal.value.copy(
            interfaceName = properties.interfaceName,
            addresses = properties.linkAddresses.mapTo(hashSetOf()) { it.toString() },
            routes = properties.routes.asSequence()
                .filter { it.destination.prefixLength <= 1 }
                .mapTo(hashSetOf()) { java.util.Objects.hash(it.destination, it.gateway, it.`interface`) },
        )
    }
}
