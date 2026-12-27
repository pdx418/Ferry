package com.lsdlite.net

import android.util.Log
import com.lsdlite.MainViewModel
import com.lsdlite.protocol.LsJson
import com.lsdlite.protocol.MulticastMessage
import com.lsdlite.protocol.Proto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * UDP 组播发现。
 *
 * LocalSend 用 224.0.0.167:53317 做公告：每个设备把自己的信息打成一个 JSON
 * 报文发到这个组，连发三次（100ms / 500ms / 2000ms）防止丢包。收到公告的一方
 * 不用 UDP 回应，而是向发送方的 IP 发一个 HTTP register。
 */
class Discovery(
    private val selfFingerprint: String,
    private val onAnnouncement: (MulticastMessage, String) -> Unit,
    private val onError: (String) -> Unit = {},
) {
    private var socket: MulticastSocket? = null
    private var receiveJob: Job? = null
    private var announceJob: Job? = null
    private var activeScope: CoroutineScope? = null

    @Volatile
    private var activeInterfaces: List<NetworkInterface> = emptyList()

    @Volatile
    private var running = false

    /**
     * 广播里声明的接收协议；null 表示本机现在**没有**在监听，不要对外公告。
     *
     * 这一点很重要：公告等于「我能收文件，来连我」。如果接收服务没开却还在喊，
     * 对方设备列表里会出现我们，点发送却连不上，纯粹制造困惑。
     */
    @Volatile
    var announceProtocol: String? = null

    fun start(scope: CoroutineScope, alias: String) {
        if (running) return
        running = true
        activeScope = scope
        try {
            val group = InetAddress.getByName(Proto.MULTICAST_IPV4)
            val sock = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(Proto.DEFAULT_PORT))
                timeToLive = 4
            }
            activeInterfaces = joinGroupOnPhysicalInterfaces(sock, group)
            socket = sock
            Log.i(TAG, "组播已加入 ${Proto.MULTICAST_IPV4}:${Proto.DEFAULT_PORT}")

            receiveJob = scope.launch(Dispatchers.IO) { receiveLoop(sock) }
            announceJob = scope.launch(Dispatchers.IO) { announceLoop(sock, alias) }
        } catch (e: Exception) {
            running = false
            Log.e(TAG, "组播启动失败", e)
            onError("组播启动失败：${e.message}")
        }
    }

    /** 网络变化（切 Wi-Fi / 热点 / 开关 VPN）后重建组播 socket，确保绑定到最新物理网卡。 */
    fun restart(scope: CoroutineScope, alias: String) {
        stop()
        start(scope, alias)
    }

    fun stop() {
        running = false
        receiveJob?.cancel()
        announceJob?.cancel()
        receiveJob = null
        announceJob = null
        activeInterfaces = emptyList()
        runCatching { socket?.close() }
        socket = null
    }

    /** 手动再喊一嗓子，切到 IO 线程发送，避免在主线程触发 NetworkOnMainThreadException。 */
    fun announceNow(alias: String) {
        val sock = socket ?: return
        val scope = activeScope ?: return
        scope.launch(Dispatchers.IO) {
            val group = runCatching { InetAddress.getByName(Proto.MULTICAST_IPV4) }.getOrNull()
                ?: return@launch
            sendOnce(sock, group, alias)
        }
    }

    // 界面已销毁、只剩接收服务时，不再持有组播监听套接字。
    internal fun announceFromService(alias: String, localIp: String) {
        MulticastSocket().use { sock ->
            sock.timeToLive = 4
            sock.networkInterface = NetworkInterface.getByInetAddress(InetAddress.getByName(localIp)) ?: return
            sendOnce(sock, InetAddress.getByName(Proto.MULTICAST_IPV4), alias)
        }
    }

    private suspend fun announceLoop(sock: MulticastSocket, alias: String) {
        val group = InetAddress.getByName(Proto.MULTICAST_IPV4)
        for (delayMs in Proto.ANNOUNCE_DELAYS_MS) {
            if (!running) return
            delay(delayMs)
            sendOnce(sock, group, alias)
        }
    }

    private fun sendOnce(sock: MulticastSocket, group: InetAddress, alias: String) {
        val proto = announceProtocol ?: return
        runCatching {
            val msg = MulticastMessage(
                alias = alias,
                deviceModel = "Android",
                deviceType = "mobile",
                fingerprint = selfFingerprint,
                port = Proto.DEFAULT_PORT,
                // 必须和 ReceiveServer 实际监听的协议一致：我们只起了 TLS，
                // 这里写 http 会让对方拿明文去连 53317，握手直接失败。
                protocol = proto,
                download = false,
            )
            val bytes = LsJson.encodeToString(msg).toByteArray(Charsets.UTF_8)
            if (bytes.size > 1200) {
                Log.w(TAG, "公告超过 MTU，跳过该次发送")
                return
            }
            val ifaces = activeInterfaces
            if (ifaces.isNotEmpty()) {
                for (nif in ifaces) {
                    runCatching {
                        sock.networkInterface = nif
                        sock.send(DatagramPacket(bytes, bytes.size, group, Proto.DEFAULT_PORT))
                    }.onFailure {
                        Log.w(TAG, "经网卡 ${nif.name} 发公告失败：${it.message}")
                    }
                }
            } else {
                sock.send(DatagramPacket(bytes, bytes.size, group, Proto.DEFAULT_PORT))
            }
        }.onFailure { Log.w(TAG, "公告发送失败：${it.message}") }
    }

    private fun receiveLoop(sock: MulticastSocket) {
        val buf = ByteArray(65536)
        while (running && !sock.isClosed) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val msg = runCatching { LsJson.decodeFromString<MulticastMessage>(text) }.getOrNull() ?: continue
                if (msg.fingerprint == selfFingerprint) continue
                onAnnouncement(msg, packet.address.hostAddress ?: continue)
            } catch (e: Exception) {
                if (!running) return
                // 单个报文解析失败不该终止整个发现流程。
                Log.w(TAG, "接收组播报文出错：${e.message}")
            }
        }
    }

    /**
     * 优先只在物理局域网 IPv4 网卡上加入组播组（跳过 VPN / TUN 虚拟网卡，
     * 避免开启代理后组播包被 `tun0` 吞掉）。若物理网卡为空则安全回退。
     */
    private fun joinGroupOnPhysicalInterfaces(
        sock: MulticastSocket,
        group: InetAddress,
    ): List<NetworkInterface> {
        val target = InetSocketAddress(group, Proto.DEFAULT_PORT)
        val allCandidates = mutableListOf<NetworkInterface>()
        val physicalCandidates = mutableListOf<NetworkInterface>()
        val enum = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
        if (enum != null) {
            for (nif in enum) {
                if (!nif.isUp || nif.isLoopback) continue
                val ipv4s = nif.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                if (ipv4s.isEmpty()) continue
                allCandidates += nif
                val isVirtualOrCellular = MainViewModel.isVirtualInterfaceName(nif.name.orEmpty()) ||
                    MainViewModel.isCellularInterfaceName(nif.name.orEmpty()) ||
                    ipv4s.all { MainViewModel.isVirtualOrProxyIp(it) }
                if (!isVirtualOrCellular) {
                    physicalCandidates += nif
                }
            }
        }
        val chosen = if (physicalCandidates.isNotEmpty()) physicalCandidates else allCandidates
        val joinedList = mutableListOf<NetworkInterface>()
        for (nif in chosen) {
            val ok = runCatching { sock.joinGroup(target, nif); true }.getOrDefault(false)
            if (ok) joinedList += nif
        }
        if (joinedList.isEmpty()) {
            // 兜底：交给系统挑默认网卡。
            runCatching { sock.joinGroup(target, null) }
                .onFailure { Log.w(TAG, "加入组播组失败：${it.message}") }
        }
        Log.i(TAG, "在 ${joinedList.size} 张物理网卡上加入组播组（物理候选 ${physicalCandidates.size} / 总计 ${allCandidates.size}）")
        return joinedList
    }

    companion object {
        private const val TAG = "LsDiscovery"
    }
}
