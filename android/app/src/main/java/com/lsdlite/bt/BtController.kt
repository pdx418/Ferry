package com.lsdlite.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 蓝牙开关与链路状态，供界面显示。 */
data class BtLinkState(
    val supported: Boolean = true,
    /** 用户有没有打开「蓝牙传输」这个总开关（不是系统蓝牙开关）。 */
    val enabled: Boolean = false,
    val adapterOn: Boolean = false,
    val listening: Boolean = false,
    val connected: Boolean = false,
    val peerName: String = "",
    val status: String = "",
    /** 已配对的电脑。 */
    val pairedComputers: List<BtPairedDevice> = emptyList(),
    val peerAddress: String = "",
) {
    val canSend: Boolean get() = connected
}

/** 一台已配对的电脑。 */
data class BtPairedDevice(
    val name: String,
    val address: String,
)

/**
 * 蓝牙模块的对外门面：管权限、管适配器、管连接生命周期。
 *
 * 和 [BtEngine]（只管收发数据）分开，是因为这两件事的失败模式完全不同：
 * 这边会失败在“没有权限”“蓝牙关着”“设备没配对”，那边才关心字节流。
 */
object BtController {

    private const val TAG = "FerryBt"

    private val _link = MutableStateFlow(BtLinkState())
    val link: StateFlow<BtLinkState> = _link.asStateFlow()
    private var appContext: Context? = null
    private var adapter: BluetoothAdapter? = null
    private var server: BtServer? = null
    private var desiredEnabled = false
    private var adapterReceiverRegistered = false

    fun init(context: Context, autoEnable: Boolean = false) {
        val ctx = context.applicationContext
        appContext = ctx
        BtEngine.attach(ctx)

        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val ad = mgr?.adapter
        adapter = ad

        val supported = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
        if (autoEnable) {
            desiredEnabled = true
        }
        _link.update {
            it.copy(
                supported = supported && ad != null,
                adapterOn = runCatching { ad?.isEnabled == true }.getOrDefault(false),
                status = if (!supported) "这台设备不支持蓝牙" else it.status,
            )
        }
        if (supported && ad != null) {
            ensureAdapterReceiver(ctx)
        }
        refreshPaired()
        if (autoEnable) {
            enable()
        }
    }

    private fun ensureAdapterReceiver(ctx: Context) {
        if (adapterReceiverRegistered) return
        adapterReceiverRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                        server?.stop()
                        server = null
                        _link.update {
                            it.copy(
                                enabled = desiredEnabled,
                                adapterOn = false,
                                listening = false,
                                connected = false,
                                peerName = "",
                                peerAddress = "",
                                pairedComputers = emptyList(),
                                status = if (desiredEnabled) "系统蓝牙未开启，打开后自动监听" else "系统蓝牙没打开",
                            )
                        }
                        BtEngine.onChannelClosed("系统蓝牙已关闭")
                    }
                    BluetoothAdapter.STATE_ON -> {
                        refreshPaired()
                        if (desiredEnabled) {
                            enable()
                        }
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            ctx,
            receiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /** 重新读取系统蓝牙开关状态与已配对设备。 */
    @SuppressLint("MissingPermission")
    fun refreshPaired() {
        val ad = adapter ?: return
        val on = runCatching { ad.isEnabled }.getOrDefault(false)
        val paired = if (on && hasConnectPermission()) {
            BtServer.pairedDevices(ad)
                .filter { BtServer.isComputer(it) }
                .map { BtPairedDevice(BtServer.nameOf(it), it.address) }
                .sortedBy { it.name.lowercase() }
        } else {
            emptyList()
        }
        _link.update {
            it.copy(
                adapterOn = on,
                pairedComputers = paired,
                status = when {
                    !on -> if (desiredEnabled) "系统蓝牙未开启，打开后自动监听" else "系统蓝牙没打开"
                    paired.isEmpty() && !it.connected -> "还没有配对过电脑。去系统设置 → 蓝牙里配对"
                    else -> it.status
                },
            )
        }
    }

    /** 有没有 BLUETOOTH_CONNECT（Android 12+ 需要运行时授权）。 */
    fun hasConnectPermission(): Boolean {
        val ctx = appContext ?: return false
        // Android 11 及以下不需要这个权限，装完就能用。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** 需要申请哪些蓝牙权限（给 Compose 的 launcher 用）。 */
    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                android.Manifest.permission.BLUETOOTH_CONNECT,
                android.Manifest.permission.BLUETOOTH_SCAN,
            )
        } else {
            emptyArray()
        }

    /**
     * 诊断用的最近几条事件，直接显示在界面上。
     *
     * 为什么不用 logcat：release 构建里 `Log.d` 经常被系统过滤掉，实测
     * `logcat --pid=<Ferry>` 一条输出都没有。出问题的时候完全黑盒。
     * 这几个状态点足够定位「连上了但没数据」这类问题。
     */
    private val _diagnostics = MutableStateFlow<List<String>>(emptyList())
    val diagnostics: StateFlow<List<String>> = _diagnostics.asStateFlow()

    internal fun note(msg: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        // 用 update 而不是 read-modify-write：note 会被 accept 线程、
        // reader 线程、IO 线程同时调，非原子写会丢诊断行。
        _diagnostics.update { (it + "$stamp $msg").takeLast(6) }
    }

    /**
     * 打开「蓝牙传输」总开关：开始监听等待电脑连入。
     *
     * 注意这里只管**手机侧监听**。电脑要主动连过来（方案就是这么定的：
     * 手机当服务端，避开 Windows 那边服务端不可用的问题）。
     */
    fun enable() {
        val ctx = appContext ?: return
        desiredEnabled = true
        val ad = adapter
        if (ad == null) {
            desiredEnabled = false
            _link.update { it.copy(enabled = false, listening = false, status = "这台设备没有蓝牙适配器") }
            return
        }
        if (!hasConnectPermission()) {
            _link.update { it.copy(enabled = false, listening = false, status = "缺少蓝牙权限，开启时将申请授权") }
            return
        }
        if (!runCatching { ad.isEnabled }.getOrDefault(false)) {
            _link.update { it.copy(enabled = true, adapterOn = false, listening = false, status = "系统蓝牙未开启，打开后自动监听") }
            return
        }

        if (server == null) {
            server = BtServer(
                adapter = ad,
                aliasProvider = { com.lsdlite.prefs.SettingsStore(ctx).alias },
                listener = object : BtServer.Listener {
                    override fun onConnected(
                        device: android.bluetooth.BluetoothDevice,
                        channel: BtChannel,
                    ) {
                        val name = BtServer.nameOf(device)
                        note("accept 成功：$name")
                        _link.update { it.copy(
                            connected = true,
                            peerName = name,
                            peerAddress = device.address,
                            status = "已连接 $name",
                        ) }
                        BtEngine.onChannelReady(channel, name)
                    }

                    override fun onDisconnected(reason: String) {
                        note("断开：$reason")
                        _link.update { it.copy(
                            listening = server?.isRunning == true,
                            connected = false,
                            peerName = "",
                            peerAddress = "",
                            status = reason,
                        ) }
                        BtEngine.onChannelClosed(reason)
                    }

                    override fun onStatus(text: String) {
                        note("状态：$text")
                        _link.update { it.copy(status = text) }
                    }
                },
            )
        }

        server?.startListening()
        _link.update { it.copy(enabled = true, adapterOn = true, listening = server?.isRunning == true) }
        refreshPaired()
    }

    /** App 回到前台时检查：若开关保持开启且权限/适配器就绪，自动补齐监听并刷新配对列表。 */
    fun syncOnResume(defaultEnabled: Boolean) {
        if (appContext == null) return
        if (defaultEnabled) {
            desiredEnabled = true
        }
        refreshPaired()
        val adapterOn = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        if (desiredEnabled && adapterOn && hasConnectPermission() && server?.isRunning != true) {
            enable()
        } else if (!desiredEnabled && _link.value.enabled) {
            disable()
        }
    }

    /** 运行时权限被拒时，收敛界面状态以免开关与实际状态不一致。 */
    fun onPermissionDenied() {
        _link.update { it.copy(enabled = false, listening = false, status = "未授予蓝牙权限，可在「通道」页重新开启") }
    }

    /** 关掉总开关：停止监听、断开连接。 */
    fun disable() {
        desiredEnabled = false
        server?.stop()
        server = null
        _link.update { it.copy(
            enabled = false,
            listening = false,
            connected = false,
            peerName = "",
            peerAddress = "",
            status = "",
        ) }
        BtEngine.onChannelClosed("已关闭蓝牙传输")
        refreshPaired()
    }

    /** 主动断开当前连接（保留监听，等下一次连入）。 */
    fun disconnect() {
        server?.disconnect()
        _link.update { it.copy(connected = false, peerName = "", peerAddress = "", status = "等待电脑连入…") }
        BtEngine.onChannelClosed("已断开")
    }

    /**
     * 现在能不能真的发东西。
     *
     * 判断依据是 [BtEngine] 手里的真实 channel，不是界面镜像的
     * `_link.value.connected`。
     *
     * 为什么这么改：`_link` 是给界面看的，可能因为线程竞态、Activity 重建、
     * 或 reader 线程先一步退出而滞后。拿它当发文件的前置条件，会出现
     * 「界面显示已连接、点发送却立刻失败」—— 用户完全看不懂，
     * 而且旧的失败路径还会把一条本来活着的链路一起拆掉。
     *
     * channel 是真正干活的句柄，它非 null 且链路没死才发得出去。
     */
    fun canSend(): Boolean = BtEngine.isLinkAlive()

    /**
     * 引擎那边链路断了，把界面的「已连接」也收回去。
     *
     * 由 [BtEngine.shutdownLink] 调用。没这一步的话，界面会一直显示
     * 「已连接 示例电脑」，但底下早就断了 —— 用户点发送永远失败还找不到原因。
     *
     * ★ 还要通知 BtServer 清掉 connected 标志，否则它的 accept 循环会
     * 一直以为「已经有连接在跑」，把后续所有新连接都拒掉。
     *
     * 注意不要在这里再调 BtEngine.onChannelClosed，那会形成互相回调。
     */
    internal fun onEngineClosed(reason: String) {
        // 先让 server 允许下一次 accept（不管界面状态要不要改）
        server?.onClientGone()

        val wasConnected = _link.value.connected
        note("链路断开：$reason（界面原先 connected=$wasConnected）")

        // ★ 不能在这里提前 return。
        //
        // 曾经写成 `if (!_link.value.connected) return`，想法是「界面本来就没
        // 显示已连接，不用改」。但那样有个致命后果：如果 _link 因为竞态已经
        // 是 false、而 BtServer.connected 还是 true，界面就会永远停在
        // 一个中间状态 —— 既不是「已连接」也不是「已就绪」，用户点发送
        // 拿不到正确判断。
        //
        // 改成无条件收敛到「未连接」：这次调用本来就是「链路没了」，
        // 把状态写确定总比留着旧值好。幂等，重复调用无害。
        _link.update { it.copy(
            connected = false,
            peerName = "",
            peerAddress = "",
            status = if (it.enabled) "等待电脑连入…" else reason,
        ) }
    }

    /**
     * ViewModel 被回收时调用。
     *
     * ★ 这里**不能**停监听。
     *
     * 原来的实现是 server?.stop()，导致：用户在传输中点取消、
     * 或者只是切后台被系统回收 Activity -> ViewModel.onCleared()
     * -> 监听被关 -> RFCOMM 的 STATE_LISTENING 变 DISCONNECTED
     * -> 之后再也连不上（电脑端报 WSA 10049）。
     *
     * 实测：取消一次传输后就必须重开蓝牙开关才能再连，很难用。
     *
     * 正确做法：进程还活着、用户也没关开关时，监听就该继续挂着。
     * 真正的停止只发生在用户手动关掉「蓝牙传输」开关（disable()）。
     */
    fun shutdown() {
        // 只断开当前连接，监听保持
        BtEngine.onChannelClosed("界面已回收")
    }
}
