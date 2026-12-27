package com.lsdlite

import android.content.Context
import android.util.Log
import com.lsdlite.crypto.Identity
import com.lsdlite.model.Device
import com.lsdlite.model.Favorite
import com.lsdlite.net.Discovery
import com.lsdlite.net.HttpTransport
import com.lsdlite.net.LocalSendClient
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.InfoResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

internal object LanHeartbeat {
    const val INTERVAL_MS = 60_000L
    const val TAG = "FerryLan"

    // 生命周期回调和服务定时器均在主线程。分享入口可能叠开多个界面，
    // 只通知最后显示的一个，旧界面恢复时再自行刷新。
    private var current: (() -> Unit)? = null

    fun attach(refresh: () -> Unit) {
        current = refresh
    }

    fun detach(refresh: () -> Unit) {
        if (current === refresh) current = null
    }

    fun refreshCurrent(): Boolean {
        val refresh = current ?: return false
        refresh()
        return true
    }

    suspend fun everyMinute(tick: suspend () -> Unit) {
        var wait = INTERVAL_MS
        while (true) {
            delay(wait)
            val started = System.nanoTime()
            tick()
            val elapsed = (System.nanoTime() - started) / 1_000_000
            wait = if (elapsed < INTERVAL_MS) INTERVAL_MS - elapsed else INTERVAL_MS
        }
    }

    // 先用当前地址，再用最近成功连接的地址。跨网段的电脑不靠广播也能找回。
    fun targets(online: List<Device>, recent: List<Recipient>, favorites: List<Favorite>): List<Device> =
        buildList {
            addAll(online)
            recent.filterNot { it.bt }.forEach { add(it.device()) }
            favorites.forEach { add(Device(it.label, it.ip, it.port, "https", it.fingerprint)) }
        }.filter { HttpTransport.isPrivateLanIpv4(it.ip) && it.port in 1..65535 }
            .distinctBy { it.ip to it.port }

    fun staleKeys(online: List<Device>, before: Map<String, Long>, latest: Map<String, Long>): Set<String> =
        online.filter { before[it.fingerprint] == latest[it.fingerprint] }.mapTo(hashSetOf()) { it.key }

    fun confirmed(peer: Device, info: InfoResponse, self: String): Device? {
        val fingerprint = info.fingerprint.ifBlank { peer.fingerprint }
        if (fingerprint.isBlank() || fingerprint == self) return null
        if (peer.fingerprint.isNotBlank() && peer.fingerprint != fingerprint) return null
        return peer.copy(
            fingerprint = fingerprint,
            alias = info.alias.ifBlank { peer.alias },
            deviceType = info.deviceType ?: peer.deviceType,
            deviceModel = info.deviceModel ?: peer.deviceModel,
            version = info.version.ifBlank { peer.version },
            download = info.download,
            registered = true,
        )
    }

    // 开启接收时，一次登记既能验证对端，又能让对端发现手机。仅支持 info 的接收端仍可用。
    suspend fun check(
        peer: Device, client: LocalSendClient, self: String, receiving: Boolean, retry: Boolean,
    ): Device? = withContext(Dispatchers.IO) {
        val register = receiving && peer.isHttps && peer.fingerprint.isNotBlank()
        val info = runCatching {
            if (register) client.register(peer) else client.info(peer, 1200, 1500)
        }.getOrNull() ?: run {
            if (!register && !retry) return@withContext null
            if (retry) delay(200)
            runCatching { client.info(peer, 1000, 1200) }.getOrNull() ?: return@withContext null
        }
        confirmed(peer, info, self)
    }

    // 服务与前台共用一个节拍。界面已退出时，服务仍可通知已确认的电脑。
    suspend fun serviceTick(context: Context) {
        if (refreshCurrent()) return
        withContext(Dispatchers.IO) {
            val ip = MainViewModel.localIpv4()
            if (ip == "未联网") return@withContext
            val settings = SettingsStore(context)
            val identity = Identity.get(context)
            val alias = settings.alias
            runCatching {
                Discovery(identity.fingerprint, { _, _ -> }).apply {
                    announceProtocol = "https"
                    announceFromService(alias, ip)
                }
            }.onFailure { Log.w(TAG, "服务组播失败", it) }
            val recent = runCatching { Outbox(File(context.noBackupFilesDir, "outbox")).readRecent() }
                .getOrDefault(emptyList())
            val peers = targets(emptyList(), recent, settings.favorites)
            val limit = Semaphore(8)
            val results = peers.map { peer ->
                async {
                    limit.withPermit {
                        val pin = Recipient.lan(peer).tlsPin
                        val client = LocalSendClient(identity, context, pin).also { it.alias = alias }
                        check(peer, client, identity.fingerprint, receiving = true, retry = false)
                    }
                }
            }.awaitAll()
            Log.i(TAG, "服务心跳 检查=${peers.size} 在线=${results.count { it != null }}")
        }
    }
}
