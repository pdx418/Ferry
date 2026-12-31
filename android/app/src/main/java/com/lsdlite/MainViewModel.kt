package com.lsdlite

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lsdlite.bt.BtController
import com.lsdlite.bt.BtEngine
import com.lsdlite.bt.BtIncoming
import com.lsdlite.bt.BtLinkState
import com.lsdlite.bt.BtTransfer
import com.lsdlite.crypto.Identity
import com.lsdlite.mime.MimeTypes
import com.lsdlite.model.Device
import com.lsdlite.model.Favorite
import com.lsdlite.model.PickedFile
import com.lsdlite.model.MessageSource
import com.lsdlite.model.StagedFile
import com.lsdlite.net.Discovery
import com.lsdlite.net.HttpTransport
import com.lsdlite.net.LocalSendClient
import com.lsdlite.net.LsException
import com.lsdlite.picker.FileCollector
import com.lsdlite.migration.MigrationController
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.FileDto
import com.lsdlite.protocol.Proto
import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.realtime.RealtimeMessage
import com.lsdlite.realtime.PrivateText
import com.lsdlite.realtime.RealtimeStore
import com.lsdlite.realtime.RealtimeType
import com.lsdlite.receive.ClipboardIncoming
import com.lsdlite.receive.IncomingRequest
import com.lsdlite.receive.ReceiveProgress
import com.lsdlite.receive.ReceiveServer
import com.lsdlite.receive.ReceiveService
import com.lsdlite.receive.Saver
import com.lsdlite.remote.RemoteController
import com.lsdlite.remote.RemoteFailure
import com.lsdlite.remote.RemoteLocal
import com.lsdlite.remote.RemotePeer
import com.lsdlite.remote.RemoteState
import com.lsdlite.remote.newClientId
import com.lsdlite.remote.remoteHint
import com.lsdlite.remote.retryClientId
import com.lsdlite.remote.retryStatus
import com.lsdlite.staging.StagedAdd
import com.lsdlite.staging.StagingStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import javax.net.ssl.SSLException

/**
 * 一次传输的进度快照。
 *
 * 多文件时 [sent] / [total] 是**所有文件合起来**的累计字节数，
 * [currentIndex] 只用于显示「第 3 / 共 12 个」。
 */
data class TransferState(
    val targetAlias: String,
    val fileName: String,
    val sent: Long,
    val total: Long,
    val phase: String,
    val currentIndex: Int = 1,
    val fileCount: Int = 1,
    val skipped: Int = 0,
    val done: Boolean = false,
    val failed: Boolean = false,
) {
    val fraction: Float get() = if (total <= 0) 0f else (sent.toFloat() / total).coerceIn(0f, 1f)
    val hasMany: Boolean get() = fileCount > 1

    fun accepted(count: Int, bytes: Long) = copy(
        fileCount = count, total = bytes, skipped = fileCount - count,
    )

    val summary: String get() = "已发送 $fileCount 项至 $targetAlias" +
        if (skipped > 0) "，对方跳过 $skipped 项" else ""
}

internal fun withoutRemovedCopies(files: List<PickedFile>, removed: Set<String>): List<PickedFile> =
    if (removed.isEmpty()) files else files.filterNot { it.uri.scheme == "file" && it.uri.path in removed }

data class RealtimeCopyFeedback(val messageId: String, val success: Boolean)

data class UiState(
    val alias: String = "",
    val localIp: String = "",
    val fingerprint: String = "",
    val devices: List<Device> = emptyList(),
    val scanning: Boolean = false,
    /** 待发送的文件队列。 */
    val files: List<PickedFile> = emptyList(),
    /** 正在展开文件夹（枚举几千个文件时会花一点时间）。 */
    val collecting: Boolean = false,
    val transfer: TransferState? = null,
    val message: String? = null,
    val busy: Boolean = false,
    /** 接收服务是否在跑。 */
    val receiving: Boolean = false,
    /** 别的设备发来的、等我们点接受/拒绝的请求。 */
    val incoming: IncomingRequest? = null,
    /** 正在接收的进度。 */
    val receive: ReceiveProgress? = null,
    /** 设置项。 */
    val autoAccept: Boolean = false,
    val autoStartReceive: Boolean = true,
    val saveLabel: String = "",
    val customSaveDir: Boolean = false,
    /** 记住的常用电脑。在线匹配需同时核对地址与独立指纹。 */
    val outbox: OutboxState = OutboxState(),
    val readyKeys: Set<String> = emptySet(),
    val outgoingId: String? = null,
    val approvedRetryIds: Set<String> = emptySet(),
    val favorites: List<Favorite> = emptyList(),
    /** 中转站里的文件，跨重启保留。 */
    val staged: List<StagedFile> = emptyList(),
    /** 蓝牙通道状态（开关、是否连上电脑、已配对电脑）。 */
    val btLink: BtLinkState = BtLinkState(),
    /** 蓝牙传输进度。 */
    val btTransfer: BtTransfer? = null,
    /** 别人通过蓝牙发来的、等确认的请求。 */
    val btIncoming: BtIncoming? = null,
    /** 蓝牙链路的关键事件，用于在界面上排障（release 构建里 logcat 抓不到）。 */
    val btDiagnostics: List<String> = emptyList(),
    /** 收到的纯文字剪贴板（直弹框展示，不存成文件）。 */
    val clipboardIncoming: ClipboardIncoming? = null,
    /** 「实时」对话流记录、未读数、顶部提醒条与自动复制开关。 */
    val realtimeMessages: List<RealtimeMessage> = emptyList(),
    val realtimeUnread: Int = 0,
    val realtimeToast: RealtimeMessage? = null,
    val realtimeAutoCopy: Boolean = false,
    val realtimeUseDefaultDir: Boolean = false,
    val realtimeSaveLabel: String = "",
    val realtimeCustomSaveDir: Boolean = false,
    /** 本次运行期间在「实时」页手动选中的目标 key（仅存内存，退出杀后台重开后重置为自动优先局域网）。 */
    val realtimeManualTargetKey: String? = null,
    val realtimeCopyFeedback: RealtimeCopyFeedback? = null,
    val remote: RemoteState = RemoteState(),
    val remoteLocal: RemoteLocal = RemoteLocal(),
) {
    val totalBytes: Long get() = files.sumOf { it.size }
    val isEmptySelection: Boolean get() = files.isEmpty()
    val stagedBytes: Long get() = staged.sumOf { it.size }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    internal val pinPrompt = ReceivePinPrompt()
    val realtimeDraft = com.lsdlite.ui.RealtimeDraft()
    private val identity = Identity.get(app)
    private val client = LocalSendClient(identity, app.applicationContext)
    private val outbox = Outbox(java.io.File(app.noBackupFilesDir, "outbox"))
    private val discovery: Discovery
    private val settings = SettingsStore(app)
    private val refreshFromService: () -> Unit = { refreshLan("服务心跳") }
    // 设备更新统一回到主线程。用递增序号区分同一毫秒内的确认与超时。
    private val deviceLastSeen = mutableMapOf<String, Long>()
    private var observation = 0L
    private var networkGeneration = 0L
    private var scanJob: Job? = null
    private var scanSeq: Long = 0L
    private var networkChangeJob: Job? = null
    private var lastVpnActive: Boolean? = null
    private var autoStartReceiveChecked: Boolean = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val _state = MutableStateFlow(
        UiState(
            alias = settings.alias,
            localIp = localIpv4(),
            fingerprint = identity.fingerprint.take(8),
            autoAccept = settings.autoAccept,
            autoStartReceive = settings.autoStartReceive,
            saveLabel = settings.saveLocationLabel(),
            customSaveDir = settings.saveTreeUri != null,
            favorites = settings.favorites,
            realtimeAutoCopy = settings.realtimeAutoCopy,
            realtimeUseDefaultDir = settings.realtimeUseDefaultDir,
            realtimeSaveLabel = settings.realtimeSaveLocationLabel(),
            realtimeCustomSaveDir = settings.realtimeSaveTreeUri != null,
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()
    internal val remote = RemoteController(app, viewModelScope, settings, outbox, identity.fingerprint, ::showMessage)
    // 引擎接受重试到下一帧快照之间，也不能再次点击或切到另一条通道重发。
    private val submittedRetries = mutableMapOf<String, String>()
    internal val migration = MigrationController(app, viewModelScope, settings) {
        _state.update { it.copy(favorites = settings.favorites) }
    }

    private val multicastLock: WifiManager.MulticastLock? = runCatching {
        val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // Android 默认会过滤组播包，不开锁就收不到公告。
        wifi.createMulticastLock("lsdlite").apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    init {
        client.alias = _state.value.alias
        discovery = Discovery(
            selfFingerprint = identity.fingerprint,
            onAnnouncement = { msg, ip -> onAnnouncement(msg.alias, ip, msg.port, msg.protocol, msg.fingerprint, msg.deviceType, msg.deviceModel, msg.version, msg.download) },
            onError = { err -> _state.update { it.copy(message = err) } },
        )
        startScan()
        mirrorReceive()
        mirrorStaging()
        mirrorBluetooth()
        mirrorRealtime()
        viewModelScope.launch {
            remote.state.collect { data ->
                submittedRetries.entries.removeAll { (_, task) -> !data.deployed || data.tasks.any { it.id == task } }
                _state.update { it.copy(remote = data) }
            }
        }
        viewModelScope.launch { remote.local.collect { data -> _state.update { it.copy(remoteLocal = data) } } }
        remote.start()
        watchOutbox()
        LanHeartbeat.attach(refreshFromService)
        registerNetworkCallback()
    }

    /** 把「实时」对话流状态镜像进 UiState。 */
    private fun mirrorRealtime() {
        RealtimeStore.init(getApplication())
        viewModelScope.launch {
            RealtimeStore.messages.collect { list -> _state.update { it.copy(realtimeMessages = list) } }
        }
        viewModelScope.launch {
            RealtimeStore.unread.collect { n -> _state.update { it.copy(realtimeUnread = n) } }
        }
        viewModelScope.launch {
            RealtimeStore.toast.collect { t -> _state.update { it.copy(realtimeToast = t) } }
        }
    }

    fun setViewingRealtime(viewing: Boolean) {
        RealtimeStore.setViewingRealtime(viewing)
    }

    fun setRealtimeManualTarget(key: String?) {
        _state.update { it.copy(realtimeManualTargetKey = key) }
    }

    /** 仅在进入页面且没有候选设备时触发一次完整发现。 */
    fun probeRealtimeChannelQuietly() {
        val current = _state.value
        if (!current.scanning && current.devices.isEmpty()) {
            runLanScan(manual = false, restartMulticast = false, includeSubnet = true)
        }
    }

    /** 仅在实时页可见时复查已知地址。保留暂时离线的地址，恢复接收即可重新出现。 */
    suspend fun watchRealtimeDevices() {
        val known = mutableMapOf<String, Device>()
        while (true) {
            val current = _state.value
            if (scanJob?.isActive != true && current.localIp != "未联网") {
                val generation = networkGeneration
                val online = current.devices.associateBy { it.fingerprint }
                known.putAll(online)
                coroutineScope {
                    known.values.map { dev ->
                        async {
                            val lastSeen = deviceLastSeen[dev.fingerprint]
                            suspend fun matches() = withContext(Dispatchers.IO) {
                                val info = runCatching { client.info(dev, 600, 800) }.getOrNull()
                                info != null && info.fingerprint.ifBlank { dev.fingerprint } == dev.fingerprint
                            }
                            var alive = matches()
                            if (!alive && dev.fingerprint in online) {
                                delay(200)
                                alive = matches()
                            }
                            // 扫描或新公告已更新地址时，迟到的旧探测结果不再生效。
                            if (scanJob?.isActive == true || generation != networkGeneration ||
                                deviceLastSeen[dev.fingerprint] != lastSeen) return@async
                            if (alive) {
                                if (dev.fingerprint !in online) addOrUpdate(dev)
                            } else {
                                _state.update { state ->
                                    state.copy(devices = state.devices.filterNot { it.key == dev.key })
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            delay(3_000)
        }
    }

    fun dismissRealtimeToast() {
        RealtimeStore.dismissToast()
    }

    fun setRealtimeAutoCopy(enabled: Boolean) {
        settings.realtimeAutoCopy = enabled
        _state.update { it.copy(realtimeAutoCopy = enabled) }
    }

    fun setRealtimeUseDefaultDir(enabled: Boolean) {
        settings.realtimeUseDefaultDir = enabled
        _state.update { it.copy(realtimeUseDefaultDir = enabled) }
    }

    fun setRealtimeSaveTree(uri: Uri?) {
        if (uri != null) {
            runCatching {
                getApplication<Application>().contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.onFailure { android.util.Log.w("LsSave", "持久化实时目录授权失败：" + it.message) }
        }
        settings.realtimeSaveTreeUri = uri?.toString()
        _state.update {
            it.copy(
                realtimeSaveLabel = settings.realtimeSaveLocationLabel(),
                realtimeCustomSaveDir = settings.realtimeSaveTreeUri != null,
            )
        }
    }

    private fun queryUriDisplayName(uri: Uri, fallback: String): String {
        val ctx = getApplication<Application>()
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
                } else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }

    fun saveRealtimeMarkdownToDefault(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val stamp = java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
            val name = TextShareHelper.suggestMarkdownFileName(body, stamp)
            val saver = Saver.createForTree(ctx, settings.realtimeSaveTreeUri, settings)
            runCatching {
                saver.open(name, "text/markdown").use { out ->
                    out.write(body.toByteArray(Charsets.UTF_8))
                }
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "已存至 ${saver.label}/$name") }
                }
            }.onFailure { e ->
                runCatching { saver.abort(name) }
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "保存失败：${e.message ?: e.javaClass.simpleName}") }
                }
            }
        }
    }

    fun saveRealtimeMarkdownToUri(text: String, targetUri: Uri) {
        val body = text.trim()
        if (body.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val name = queryUriDisplayName(targetUri, "note.md")
            runCatching {
                ctx.contentResolver.openOutputStream(targetUri)?.use { out ->
                    out.write(body.toByteArray(Charsets.UTF_8))
                } ?: error("无法写入所选位置")
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "已保存：$name") }
                }
            }.onFailure { e ->
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "保存失败：${e.message ?: e.javaClass.simpleName}") }
                }
            }
        }
    }

    fun saveRealtimeImageToUri(msg: RealtimeMessage, targetUri: Uri) {
        val path = msg.imagePath ?: return
        val src = java.io.File(path)
        if (!src.exists()) {
            _state.update { it.copy(message = "图片文件不存在") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val name = queryUriDisplayName(targetUri, msg.imageName ?: src.name)
            runCatching {
                ctx.contentResolver.openOutputStream(targetUri)?.use { out ->
                    src.inputStream().buffered(64 * 1024).use { inp -> inp.copyTo(out) }
                } ?: error("无法写入所选位置")
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "已保存：$name") }
                }
            }.onFailure { e ->
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "保存失败：${e.message ?: e.javaClass.simpleName}") }
                }
            }
        }
    }

    fun deleteRealtimeMessage(id: String) {
        RealtimeStore.deleteMessage(id)
    }

    fun clearRealtimeMessages() {
        RealtimeStore.clearAll()
    }

    private var copyFeedbackJob: Job? = null

    fun copyRealtimeMessage(msg: RealtimeMessage) {
        copyFeedbackJob?.cancel()
        _state.update { it.copy(realtimeCopyFeedback = null) }
        copyFeedbackJob = viewModelScope.launch {
            val ok = RealtimeStore.copyForUser(getApplication(), msg)
            val feedback = RealtimeCopyFeedback(msg.id, ok)
            val notice = when {
                !ok && msg.type == RealtimeType.IMAGE -> "未能复制图片，请重试或选择「分享图片」"
                !ok -> "复制失败"
                msg.type == RealtimeType.IMAGE -> "已复制图片到剪贴板"
                else -> "已复制到剪贴板"
            }
            _state.update { it.copy(realtimeCopyFeedback = feedback, message = notice) }
            delay(1400)
            _state.update { it.copy(realtimeCopyFeedback = null) }
        }
    }

    fun saveRealtimeImageToDownloads(msg: RealtimeMessage) {
        val path = msg.imagePath ?: return
        val src = java.io.File(path)
        if (!src.exists()) {
            _state.update { it.copy(message = "图片文件不存在") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val ext = src.extension.ifBlank { "png" }
            val mime = TextShareHelper.imageMimeFromExt(ext)
            val display = msg.imageName?.takeIf { it.isNotBlank() } ?: "Ferry-${System.currentTimeMillis()}.$ext"
            val saver = Saver.createForTree(ctx, settings.realtimeSaveTreeUri, settings)
            runCatching {
                saver.open(display, mime).use { out ->
                    src.inputStream().buffered(64 * 1024).use { inp -> inp.copyTo(out) }
                }
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "已存至 ${saver.label}/$display") }
                }
            }.onFailure { e ->
                runCatching { saver.abort(display) }
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "保存失败：${e.message ?: e.javaClass.simpleName}") }
                }
            }
        }
    }

    fun sendRealtimeImageToDevice(uri: Uri, displayName: String, caption: String, device: Device) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val mime = ctx.contentResolver.getType(uri)
            val ext = TextShareHelper.imageExtFromMimeOrName(mime, displayName)
            val stored = RealtimeStore.createImageTargetFile(ctx, ext)
            val copyResult = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { inp ->
                    stored.outputStream().buffered(64 * 1024).use { out -> inp.copyTo(out) }
                } ?: error("无法读取所选图片")
            }
            if (copyResult.isFailure) {
                runCatching { stored.delete() }
                withContext(Dispatchers.Main) {
                    _state.update {
                        it.copy(
                            busy = false,
                            message = "无法读取所选图片：${copyResult.exceptionOrNull()?.message ?: "未知错误"}",
                        )
                    }
                }
                return@launch
            }
            val err = if (stored.length() > TextShareHelper.MAX_REALTIME_IMAGE_BYTES) {
                "图片超过 20 MB 上限，请改用「选文件」发送"
            } else {
                runCatching { pinPrompt.send(device.alias) { pin -> clientFor(Recipient.lan(device)).sendRealtimeImage(device, stored, ext, caption, pin) } }
                    .exceptionOrNull()
                    ?.let { it.message ?: it.javaClass.simpleName }
            }
            withContext(Dispatchers.Main) {
                RealtimeStore.addOutgoingImage(
                    device.alias, "Wi-Fi", stored, displayName, caption,
                    failed = err != null, errorMessage = err, targetKey = "wifi:" + device.key,
                )
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun sameBtPeer(key: String): Boolean {
        val link = BtController.link.value
        return BtController.canSend() && key == "bt:" + link.peerAddress.ifBlank { link.peerName }
    }

    fun sendRealtimeImageToBluetooth(uri: Uri, displayName: String, caption: String, peerName: String, expected: String? = null) {
        val btKey = expected ?: ("bt:" + _state.value.btLink.peerAddress.ifBlank { peerName })
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val mime = ctx.contentResolver.getType(uri)
            val ext = TextShareHelper.imageExtFromMimeOrName(mime, displayName)
            val stored = RealtimeStore.createImageTargetFile(ctx, ext)
            val copyResult = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { inp ->
                    stored.outputStream().buffered(64 * 1024).use { out -> inp.copyTo(out) }
                } ?: error("无法读取所选图片")
            }
            if (copyResult.isFailure) {
                runCatching { stored.delete() }
                withContext(Dispatchers.Main) {
                    _state.update {
                        it.copy(
                            busy = false,
                            message = "无法读取所选图片：${copyResult.exceptionOrNull()?.message ?: "未知错误"}",
                        )
                    }
                }
                return@launch
            }
            val err = if (!sameBtPeer(btKey)) {
                "蓝牙还没连上电脑"
            } else {
                runCatching { BtEngine.sendRealtimeImage(ctx, stored, ext, caption, btKey) }
                    .getOrElse { it.message ?: it.javaClass.simpleName }
            }
            withContext(Dispatchers.Main) {
                RealtimeStore.addOutgoingImage(
                    peerName, "蓝牙", stored, displayName, caption,
                    failed = err != null, errorMessage = err, targetKey = btKey,
                )
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun resendRealtimeMessage(msg: RealtimeMessage, device: Device?, btPeerName: String?, expectedBt: String? = null) {
        if (msg.failed) {
            if (_state.value.busy || handlePreviousRetry(msg, null)) return
            val key = device?.let { "wifi:" + it.key } ?: expectedBt ?:
                ("bt:" + _state.value.btLink.peerAddress.ifBlank { btPeerName.orEmpty() })
            fun record(err: String?) {
                RealtimeStore.updateMessageStatus(
                    msg.id, failed = err != null, errorMessage = err,
                    peerAlias = device?.alias ?: btPeerName,
                    channel = if (device != null) "Wi-Fi" else "蓝牙", targetKey = key,
                )
                _state.update { it.copy(busy = false) }
            }
            if (msg.type == RealtimeType.IMAGE) {
                val path = msg.imagePath ?: return
                val file = java.io.File(path)
                if (!file.exists()) {
                    RealtimeStore.updateMessageStatus(msg.id, failed = true, errorMessage = "本地图片副本已丢失")
                    return
                }
                val ext = TextShareHelper.imageExtFromMimeOrName(null, msg.imageName ?: file.name)
                _state.update { it.copy(busy = true) }
                viewModelScope.launch(Dispatchers.IO) {
                    val ctx = getApplication<Application>()
                    val err = when {
                        file.length() > TextShareHelper.MAX_REALTIME_IMAGE_BYTES ->
                            "图片超过 20 MB 上限，请改用「选文件」发送"
                        device != null ->
                            runCatching { pinPrompt.send(device.alias) { pin -> clientFor(Recipient.lan(device)).sendRealtimeImage(device, file, ext, msg.text, pin) } }
                                .exceptionOrNull()
                                ?.let { it.message ?: it.javaClass.simpleName }
                        btPeerName != null ->
                            if (!sameBtPeer(key)) "蓝牙连接已变化"
                            else runCatching { BtEngine.sendRealtimeImage(ctx, file, ext, msg.text, key) }
                                .getOrElse { it.message ?: it.javaClass.simpleName }
                        else -> "当前没有在线设备"
                    }
                    withContext(Dispatchers.Main) { record(err) }
                }
            } else {
                val body = msg.text.trim()
                if (body.isEmpty()) return
                _state.update { it.copy(busy = true) }
                viewModelScope.launch(Dispatchers.IO) {
                    val err = when {
                        device != null ->
                            runCatching { pinPrompt.send(device.alias) { pin -> clientFor(Recipient.lan(device)).sendClipboard(device, body, pin) } }
                                .exceptionOrNull()
                                ?.let { it.message ?: it.javaClass.simpleName }
                        btPeerName != null ->
                            if (!sameBtPeer(key)) "蓝牙连接已变化"
                            else BtEngine.sendClipboard(getApplication(), body, key)
                        else -> "当前没有在线设备"
                    }
                    withContext(Dispatchers.Main) { record(err) }
                }
            }
            return
        }

        if (msg.type == RealtimeType.IMAGE) {
            val path = msg.imagePath ?: return
            val file = java.io.File(path)
            if (!file.exists()) {
                _state.update { it.copy(message = "本地图片副本已丢失") }
                return
            }
            val uri = Uri.fromFile(file)
            if (device != null) {
                sendRealtimeImageToDevice(uri, msg.imageName ?: file.name, msg.text, device)
            } else if (btPeerName != null) {
                sendRealtimeImageToBluetooth(uri, msg.imageName ?: file.name, msg.text, btPeerName, expectedBt)
            }
        } else {
            if (device != null) sendClipboardToDevice(msg.text, device)
            else if (btPeerName != null) sendClipboardToBluetooth(msg.text, expectedBt)
        }
    }

    /** 把蓝牙模块的三个状态流搬进 UiState，并按持久化开关默认开启蓝牙通道。 */
    private fun mirrorBluetooth() {
        BtController.init(getApplication(), autoEnable = settings.bluetoothEnabled)
        viewModelScope.launch {
            BtController.link.collect { l -> _state.update { it.copy(btLink = l) } }
        }
        viewModelScope.launch {
            BtEngine.transfer.collect { t -> _state.update { it.copy(btTransfer = t) } }
        }
        viewModelScope.launch {
            BtEngine.incoming.collect { i -> _state.update { it.copy(btIncoming = i) } }
        }
        viewModelScope.launch {
            BtController.diagnostics.collect { d -> _state.update { it.copy(btDiagnostics = d) } }
        }
    }

    // ---------- 蓝牙 ----------

    fun enableBluetooth() {
        settings.bluetoothEnabled = true
        BtController.enable()
    }

    fun disableBluetooth() {
        settings.bluetoothEnabled = false
        BtController.disable()
    }

    fun shouldRequestReceiveNotifications() = settings.autoStartReceive && !settings.notificationPrompted

    fun markNotificationsPrompted() {
        settings.notificationPrompted = true
    }

    fun shouldAutoRequestBtPermission(): Boolean =
        settings.bluetoothEnabled &&
            !settings.btAutoPrompted &&
            _state.value.btLink.supported &&
            !BtController.hasConnectPermission()

    fun markBtPermissionAutoPrompted() {
        settings.btAutoPrompted = true
    }

    fun onBtPermissionDenied() {
        settings.btAutoPrompted = true
        BtController.onPermissionDenied()
    }

    fun onAppResumed() {
        LanHeartbeat.attach(refreshFromService)
        BtController.syncOnResume(settings.bluetoothEnabled)
        refreshLan("回到前台")
    }

    suspend fun watchForegroundLan() {
        ReceiveServer.running.collectLatest { receiving ->
            if (!receiving) LanHeartbeat.everyMinute { refreshLan("前台心跳") }
        }
    }

    private fun refreshLan(reason: String) {
        val ipChanged = localIpv4() != _state.value.localIp
        if (!ipChanged && scanJob?.isActive == true) return
        runLanScan(manual = false, restartMulticast = ipChanged, includeSubnet = false, reason = reason)
    }

    fun disconnectBluetooth() {
        BtController.disconnect()
    }

    fun refreshBluetooth() {
        BtController.refreshPaired()
    }

    fun acceptBtIncoming() {
        BtEngine.decideIncoming(true)
    }

    fun rejectBtIncoming() {
        BtEngine.decideIncoming(false)
    }

    fun clearBtTransfer() {
        BtEngine.clearTransfer()
    }

    fun cancelBtTransfer() {
        BtEngine.cancel()
    }

    /**
     * 把当前待发队列通过蓝牙发出去。
     *
     * 前置判断用 `BtController.canSend()`（问的是真实 channel），
     * **不是** `_state.value.btLink.connected`（界面镜像，可能滞后）。
     *
     * 用错的那个看过什么现象：界面显示「已连接」，点发送却立刻
     * 「还没连上电脑」；或者反过来，镜像说已连接、实际 channel 已经没了，
     * 于是把一条本来能用的链路也一起拆掉。
     */
    fun sendViaBluetooth(expected: String? = null) {
        val all = _state.value.files
        if (all.isEmpty()) {
            _state.update { it.copy(message = "先选文件或剪贴板") }
            return
        }
        if (!BtController.canSend()) {
            _state.update { it.copy(message = "蓝牙还没连上电脑") }
            return
        }
        val link = BtController.link.value
        if (expected != null && expected != "bt:" + link.peerAddress) {
            showMessage("蓝牙设备已改变，请重新选择")
            return
        }
        startBatch(Recipient("bt:" + link.peerAddress, link.peerName), all)
    }

    /** 中转站的状态住在单例里（分享进来的文件和发送队列都要能看到它）。 */
    private fun mirrorStaging() {
        viewModelScope.launch {
            StagingStore.items.collect { list ->
                val available = list.mapTo(HashSet()) { it.path }
                _state.update { state ->
                    val removed = state.staged.filterNot { it.path in available }.mapTo(HashSet()) { it.path }
                    state.copy(staged = list, files = withoutRemovedCopies(state.files, removed))
                }
            }
        }
        StagingStore.load(getApplication())
    }

    /** 把接收服务里的状态搬到 UiState，界面只读 UiState 一处。 */
    private fun mirrorReceive() {
        viewModelScope.launch {
            ReceiveServer.running.collect { running ->
                // 公告即「我能收文件」。接收服务关掉后必须立刻停止公告，
                // 否则对方设备列表里会留一个点发送就失联的幽灵。
                discovery.announceProtocol = if (running) "https" else null
                if (running) discovery.announceNow(_state.value.alias)
                _state.update { it.copy(receiving = running) }
            }
        }
        viewModelScope.launch {
            ReceiveServer.incoming.collect { req ->
                _state.update { it.copy(incoming = req) }
            }
        }
        viewModelScope.launch {
            ReceiveServer.progress.collect { p ->
                _state.update { it.copy(receive = p) }
            }
        }
        viewModelScope.launch {
            ReceiveServer.clipboardIncoming.collect { clip ->
                _state.update { it.copy(clipboardIncoming = clip) }
            }
        }
    }

    fun startScan() {
        runLanScan(
            manual = false,
            restartMulticast = false,
            includeSubnet = true,
        )
    }

    fun rescan() {
        // 刷新物理网卡 IP，重建组播并并发探测常用电脑 + 当前局域网 /24，
        // 结束后仅平滑移除已离线设备，避免列表先闪空。
        runLanScan(
            manual = true,
            restartMulticast = true,
            includeSubnet = true,
        )
    }

    private fun runLanScan(
        manual: Boolean,
        restartMulticast: Boolean,
        includeSubnet: Boolean,
        reason: String = if (manual) "手动扫描" else "网络扫描",
    ) {
        scanJob?.cancel()
        val current = _state.value
        val currentIp = localIpv4()
        val rebind = restartMulticast || currentIp != current.localIp
        if (rebind) networkGeneration++
        val mySeq = ++scanSeq
        if (currentIp == "未联网") {
            discovery.stop()
            deviceLastSeen.clear()
            _state.update { it.copy(localIp = currentIp, devices = emptyList(), scanning = false) }
            Log.i(LanHeartbeat.TAG, "$reason 无局域网 已移除=${current.devices.size}")
            return
        }
        _state.update { it.copy(localIp = currentIp, scanning = manual || includeSubnet) }
        if (rebind) {
            discovery.restart(viewModelScope, current.alias)
        } else {
            discovery.start(viewModelScope, current.alias)
            discovery.announceNow(current.alias)
        }

        val before = deviceLastSeen.toMap()
        scanJob = viewModelScope.launch {
            try {
                val recent = withContext(Dispatchers.IO) {
                    runCatching { outbox.load() }
                    outbox.state.value.recent
                }
                val targets = LanHeartbeat.targets(current.devices, recent, current.favorites)
                val knownIps = targets.mapTo(hashSetOf()) { it.ip }
                val subnetHosts = if (includeSubnet) {
                    subnetHostsFor(currentIp).filterNot { it in knownIps }
                } else emptyList()
                coroutineScope {
                    val knownSem = Semaphore(8)
                    val checks = targets.map { peer ->
                        async {
                            knownSem.withPermit {
                                val result = if (peer.fingerprint.isBlank()) {
                                    probeDevice(peer.ip, peer.port, 1200, 1500).getOrNull()
                                } else {
                                    LanHeartbeat.check(
                                        peer, clientFor(Recipient.lan(peer)), identity.fingerprint,
                                        receiving = ReceiveServer.running.value,
                                        retry = current.devices.any { it.key == peer.key },
                                    )
                                }
                                if (result != null) addOrUpdate(result)
                            }
                        }
                    }
                    val subnetJob = async {
                        val sem = Semaphore(48)
                        subnetHosts.map { hostIp ->
                            async {
                                sem.withPermit {
                                    probeDevice(
                                        ip = hostIp, port = Proto.DEFAULT_PORT,
                                        connectTimeoutMs = 450, readTimeoutMs = 750, fastSubnetMode = true,
                                    ).onSuccess { dev -> addOrUpdate(dev) }
                                }
                            }
                        }.awaitAll()
                    }
                    checks.awaitAll()
                    // 先移除已失联的设备，不等整个网段完成。期间刚确认过的设备不能被旧结果覆盖。
                    val stale = LanHeartbeat.staleKeys(current.devices, before, deviceLastSeen)
                    if (stale.isNotEmpty()) {
                        _state.update { state -> state.copy(devices = state.devices.filterNot { it.key in stale }) }
                    }
                    subnetJob.await()
                    Log.i(LanHeartbeat.TAG, "$reason 检查=${targets.size} 在线=${_state.value.devices.size} 已移除=${stale.size}")
                }
            } finally {
                if (scanSeq == mySeq) _state.update { it.copy(scanning = false) }
            }
        }
    }

    /** 监听 Android 网络切换（切 Wi-Fi / 热点 / 开关 VPN），自动刷新 IP 并重绑组播。 */
    private fun registerNetworkCallback() {
        val cm = getApplication<Application>()
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkRefresh()
            override fun onLost(network: Network) = scheduleNetworkRefresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                scheduleNetworkRefresh()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                scheduleNetworkRefresh()
        }
        val req = NetworkRequest.Builder().build()
        runCatching {
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        }
    }

    @Suppress("DEPRECATION")
    private fun isVpnActive(): Boolean {
        val cm = getApplication<Application>()
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return runCatching {
            cm.allNetworks?.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            } == true
        }.getOrDefault(false)
    }

    private fun scheduleNetworkRefresh() {
        viewModelScope.launch {
            networkChangeJob?.cancel()
            networkChangeJob = launch { refreshAfterNetworkChange() }
        }
    }

    private suspend fun refreshAfterNetworkChange() {
        delay(650)
        val prevIp = _state.value.localIp
        val nextIp = localIpv4()
        val prevVpn = lastVpnActive
        val nextVpn = isVpnActive()
        lastVpnActive = nextVpn
        val changed = nextIp != prevIp || (prevVpn != null && prevVpn != nextVpn)
        if (changed) {
            runLanScan(
                manual = false,
                restartMulticast = true,
                includeSubnet = true,
            )
        }
    }

    /**
     * 按地址握手，返回能用的设备。
     *
     * 官方 LocalSend 默认开 HTTPS，老版本或手动关过的是 HTTP，所以两个都试一遍。
     * 在 `/24` 子网并发扫描（[fastSubnetMode]）下，仅当 HTTPS 抛出 [SSLException]
     * （端口确实开着但在说纯 HTTP）才回退 HTTP，避免对空 IP 付出双倍超时。
     */
    private suspend fun probeDevice(
        ip: String,
        port: Int,
        connectTimeoutMs: Int = 2500,
        readTimeoutMs: Int = 3500,
        fastSubnetMode: Boolean = false,
    ): Result<Device> =
        withContext(Dispatchers.IO) {
            val schemes = listOf("https", "http")
            for (scheme in schemes) {
                val probe = Device(
                    alias = ip,
                    ip = ip,
                    port = port,
                    protocol = scheme,
                    fingerprint = "manual-$scheme-$ip:$port",
                )
                val attempt = runCatching {
                    client.info(
                        probe,
                        connectTimeoutMs = connectTimeoutMs,
                        readTimeoutMs = readTimeoutMs,
                    )
                }
                val info = attempt.getOrNull()
                if (info != null) {
                    val fp = info.fingerprint.ifBlank { probe.fingerprint }
                    if (fp == identity.fingerprint) {
                        return@withContext Result.failure(LsException("忽略本机"))
                    }
                    return@withContext Result.success(
                        probe.copy(
                            alias = info.alias.ifBlank { ip },
                            fingerprint = fp,
                            deviceType = info.deviceType,
                            deviceModel = info.deviceModel,
                            version = info.version,
                            download = info.download,
                            registered = true,
                        )
                    )
                }
                if (fastSubnetMode && scheme == "https") {
                    val err = attempt.exceptionOrNull()
                    if (err !is SSLException) {
                        break
                    }
                }
            }
            Result.failure(LsException("https / http 都连不上 $ip:$port"))
        }

    /** 手动添加一台设备：支持 "192.168.1.5" 或 "192.168.1.5:53317"。 */
    fun addManually(input: String) {
        val text = input.trim()
        if (text.isEmpty()) return
        val parts = text.split(":")
        val ip = parts[0].trim()
        val port = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: com.lsdlite.protocol.Proto.DEFAULT_PORT
        if (ip.isEmpty()) return

        _state.update { it.copy(busy = true, message = "正在连接 $ip:$port …") }
        viewModelScope.launch {
            probeDevice(ip, port)
                .onSuccess { device ->
                    addOrUpdate(device)
                    advertiseTo(device)
                    _state.update { it.copy(busy = false, message = "已连接 " + device.alias) }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(busy = false, message = "连不上 $ip:$port — " + (e.message ?: "未知错误"))
                    }
                }
        }
    }

    private fun onAnnouncement(
        alias: String,
        ip: String,
        port: Int,
        protocol: String,
        fingerprint: String,
        deviceType: String?,
        deviceModel: String?,
        version: String,
        download: Boolean,
    ) {
        val device = Device(
            alias = alias,
            ip = ip,
            port = port,
            protocol = protocol,
            fingerprint = fingerprint,
            deviceType = deviceType,
            deviceModel = deviceModel,
            version = version,
            download = download,
            registered = true,
        )
        viewModelScope.launch {
            if (_state.value.localIp == "未联网") return@launch
            val generation = networkGeneration
            val confirmed = LanHeartbeat.check(
                device, clientFor(Recipient.lan(device)), identity.fingerprint,
                receiving = ReceiveServer.running.value, retry = false,
            )
            if (generation == networkGeneration && confirmed != null) addOrUpdate(confirmed)
        }
    }

    private fun advertiseTo(device: Device) {
        if (!ReceiveServer.running.value || !device.isHttps || !HttpTransport.isPrivateLanIpv4(device.ip)) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { clientFor(Recipient.lan(device)).register(device) }
        }
    }

    private fun addOrUpdate(device: Device) {
        deviceLastSeen[device.fingerprint] = ++observation
        _state.update { s ->
            val list = s.devices.toMutableList()
            val idx = list.indexOfFirst { it.fingerprint == device.fingerprint }
            if (idx >= 0) {
                // 同一台设备换了 IP 也要更新，所以按 key 覆盖整条。
                list[idx] = device
            } else {
                list += device
            }
            s.copy(devices = list.sortedBy { it.alias.lowercase() })
        }
        // 每次认出一台设备都顺手校正一遍记住的那条：电脑改名、换 IP 都在这里跟上。
        syncFavorite(device)
        val peer = Recipient.lan(device)
        if (device.fingerprint.isNotBlank() && peer !in outbox.state.value.recent) {
            outboxAction {
                outbox.change { box ->
                    box.copy(recent = (listOf(peer) + box.recent.filterNot { it.key == peer.key }).take(20))
                }
            }
        }
    }

    // ---------- 选文件 ----------

    /** 单个文件：加进队列（保留已有队列，方便连续挑几个）。 */
    fun addFile(uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch(Dispatchers.IO) {
            val file = FileCollector.fromSingle(getApplication(), uri)
            withContext(Dispatchers.Main) {
                if (file == null) {
                    _state.update { it.copy(message = "读不到这个文件的名字") }
                } else {
                    _state.update { it.copy(files = it.files + file) }
                }
            }
        }
    }

    /**
     * 整个文件夹：递归展开后**追加**进队列。
     *
     * 以前这里是整批替换（`files = files`），后果是：先挑好 3 个文件、再点
     * 「选择文件夹」，那 3 个文件会无声无息消失——界面上只有一句「已加入 N
     * 个文件」，看着一切正常。静默丢用户已经选好的东西是最不能接受的一类
     * bug，所以改成和 [addFile] 一致的追加语义。
     */
    fun addFolder(treeUri: Uri?) {
        if (treeUri == null) return
        _state.update { it.copy(collecting = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val files = runCatching { FileCollector.fromTree(getApplication(), treeUri) }
                .getOrElse { emptyList() }
            withContext(Dispatchers.Main) {
                if (files.isEmpty()) {
                    _state.update { it.copy(collecting = false, message = "这个文件夹里没有文件") }
                } else {
                    _state.update { s ->
                        s.copy(
                            collecting = false,
                            files = s.files + files,
                            message = "已加入 " + files.size + " 个文件",
                        )
                    }
                }
            }
        }
    }

    /**
     * 一次挑多个文件（系统选择器多选）。全部读完名字后**一次性**追加进队列，
     * 再回调 [onAdded]——「先点电脑、后选文件」的流程靠这个回调在选完后自动发送，
     * 逐个 [addFile] 的话第一个文件进队列时就会触发发送，后面几个就漏了。
     */
    fun addFiles(uris: List<Uri>, onAdded: (() -> Unit)? = null) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val picked = uris.mapNotNull { FileCollector.fromSingle(getApplication(), it) }
            withContext(Dispatchers.Main) {
                val failed = uris.size - picked.size
                _state.update {
                    it.copy(
                        files = it.files + picked,
                        message = if (failed > 0) "有 $failed 个文件读不到名字，已跳过" else it.message,
                    )
                }
                if (picked.isNotEmpty()) onAdded?.invoke()
            }
        }
    }

    /**
     * 「发文本」：把一段文字/Markdown 自动存成 `.md` 文件放进待发队列。
     *
     * 走标准文件通道（preview 为空），无论 WiFi 还是蓝牙，接收端都会落地成真实 `.md` 文档。
     */
    fun addText(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        if (PrivateText.detected(body)) return showMessage(PrivateText.QUEUE_HINT)
        viewModelScope.launch(Dispatchers.IO) {
            val dir = java.io.File(getApplication<Application>().cacheDir, "text-share").apply { mkdirs() }
            val stamp = java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
            val baseName = TextShareHelper.suggestMarkdownFileName(body, stamp)
            val f = uniqueFile(dir, baseName)
            f.writeText(body, Charsets.UTF_8)
            val picked = PickedFile(uri = Uri.fromFile(f), size = f.length(), relativeName = f.name)
            withContext(Dispatchers.Main) {
                _state.update { it.copy(files = it.files + picked, message = "已存为 ${f.name} 并加入待发") }
            }
        }
    }

    private fun uniqueFile(dir: java.io.File, name: String): java.io.File {
        var cand = java.io.File(dir, name)
        if (!cand.exists()) return cand
        val stem = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "")
        var idx = 1
        while (cand.exists()) {
            val nextName = if (ext.isEmpty()) "$stem ($idx)" else "$stem ($idx).$ext"
            cand = java.io.File(dir, nextName)
            idx++
        }
        return cand
    }

    /** 把纯文字剪贴板放进待发队列（覆盖旧的剪贴板条目，但不丢已有文件）。 */
    fun addClipboardToQueue(text: String, source: MessageSource = MessageSource.CLIPBOARD) {
        val body = text.trim()
        if (PrivateText.detected(body)) return showMessage(PrivateText.QUEUE_HINT)
        if (body.isEmpty()) {
            _state.update { it.copy(message = "剪贴板里没有文字内容") }
            return
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        val item = PickedFile(
            uri = Uri.parse("clipboard://${UUID.randomUUID()}"),
            size = bytes.size.toLong(),
            relativeName = TextShareHelper.CLIPBOARD_MARKER_FILENAME,
            clipboardText = body,
            textSource = source,
        )
        _state.update { s ->
            val kept = s.files.filter { it.clipboardText == null }
            s.copy(files = listOf(item) + kept, message = item.displayName + "已加入待发，请选择设备")
        }
    }

    fun sendClipboardToDevice(text: String, device: Device) {
        val body = text.trim()
        if (body.isEmpty()) return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val err = runCatching { pinPrompt.send(device.alias) { pin -> clientFor(Recipient.lan(device)).sendClipboard(device, body, pin) } }
                .exceptionOrNull()
                ?.let { it.message ?: it.javaClass.simpleName }
            withContext(Dispatchers.Main) {
                RealtimeStore.addOutgoingText(
                    device.alias, "Wi-Fi", body, failed = err != null, errorMessage = err, targetKey = "wifi:" + device.key,
                )
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun sendClipboardToFavorite(text: String, fav: Favorite) {
        val body = text.trim()
        if (body.isEmpty() || _state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            probeFavorite(fav)
                .onSuccess { device ->
                    addOrUpdate(device)
                    _state.update { it.copy(busy = false) }
                    sendClipboardToDevice(body, device)
                }
                .onFailure { e ->
                    RealtimeStore.addOutgoingText(
                        fav.label,
                        "Wi-Fi",
                        body,
                        failed = true,
                        errorMessage = "连不上 ${fav.label} 的 ${fav.address} — ${e.message ?: "未知错误"}",
                    )
                    _state.update { it.copy(busy = false) }
                }
        }
    }

    fun sendClipboardToBluetooth(text: String, expected: String? = null) {
        val body = text.trim()
        if (body.isEmpty()) return
        if (_state.value.busy) return
        val link = _state.value.btLink
        val peerName = link.peerName.ifBlank { "蓝牙电脑" }
        val btKey = expected ?: ("bt:" + link.peerAddress.ifBlank { peerName })
        if (!BtController.canSend()) {
            RealtimeStore.addOutgoingText(peerName, "蓝牙", body, failed = true, errorMessage = "蓝牙还没连上电脑", targetKey = btKey)
            return
        }
        _state.update { it.copy(busy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val err = if (!sameBtPeer(btKey)) "蓝牙连接已变化" else BtEngine.sendClipboard(getApplication(), body, btKey)
            withContext(Dispatchers.Main) {
                RealtimeStore.addOutgoingText(
                    peerName, "蓝牙", body, failed = err != null, errorMessage = err, targetKey = btKey,
                )
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun dismissClipboardIncoming() {
        ReceiveServer.clearClipboard()
    }

    fun saveClipboardAsMd(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val stamp = java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
            val name = TextShareHelper.suggestMarkdownFileName(body, stamp)
            val saver = Saver.create(ctx, settings)
            runCatching {
                saver.open(name, "text/markdown").use { out ->
                    out.write(body.toByteArray(Charsets.UTF_8))
                }
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    ReceiveServer.clearClipboard()
                    _state.update { it.copy(message = "已存为 $name") }
                }
            }.onFailure { e ->
                runCatching { saver.abort(name) }
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(message = "保存失败：${e.message ?: e.javaClass.simpleName}") }
                }
            }
        }
    }

    fun removeFile(file: PickedFile) {
        _state.update { s -> s.copy(files = s.files.filterNot { it.uri == file.uri }) }
    }

    fun clearFiles() {
        _state.update { it.copy(files = emptyList()) }
    }

    // ---------- 发送 ----------

    /**
     * 把队列里的所有文件发给某台设备。
     *
     * 关键设计：**整批只调用一次 prepare-upload**，一次把全部 FileDto 递上去，
     * 一次性拿到所有文件的 token，然后逐个 upload。反过来（每个文件各来一次
     * prepare-upload）会让对方每传一个文件就弹一次「接收 / 拒绝」对话框 —
     * 传 200 张照片就要点 200 次接受。
     */
    fun send(device: Device) {
        sendFiles(_state.value.files, device)
    }

    /** 设备发现可能滞后。仅在尚未发送任何正文之前，允许从不可达的 LAN 改走已确认的远程通道。 */
    internal fun withPairedRoute(peer: RemotePeer, device: Device, deliver: (Device?) -> Unit) {
        if (_state.value.busy) return
        if (remote.state.value.find(peer.key)?.matches(device) != true) return showMessage("原设备绑定已变化")
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val lan = try {
                withContext(Dispatchers.IO) { verified(Recipient.lan(device))?.device() }
            } finally {
                _state.update { it.copy(busy = false) }
            }
            val current = remote.state.value.find(peer.key)
            if (current == null || lan != null && !current.matches(lan)) {
                showMessage("设备绑定已变化，请重新选择")
            } else deliver(lan)
        }
    }

    internal fun sendPairedLocal(peer: RemotePeer, device: Device, snapshot: List<PickedFile>, saved: () -> Unit) {
        withPairedRoute(peer, device) { lan ->
            if (lan != null) sendFiles(snapshot, lan) else sendRemote(peer, snapshot, saved = saved)
        }
    }

    internal fun sendStagedByBluetooth(file: StagedFile, expected: String) {
        if (!sameBtPeer(expected)) return showMessage("蓝牙连接已变化，请重新选择")
        startBatch(Recipient(expected, _state.value.btLink.peerName), StagingStore.toPickedFiles(listOf(file)))
    }

    /** 把中转站里挑中的几个文件发出去。中转站本身不清空，回头还能再发。 */
    fun sendStaged(selected: List<StagedFile>, device: Device) {
        if (selected.isEmpty()) {
            _state.update { it.copy(message = "中转站里没选中文件") }
            return
        }
        sendFiles(StagingStore.toPickedFiles(selected), device)
    }

    private fun sendFiles(allFiles: List<PickedFile>, device: Device) {
        if (allFiles.isEmpty()) {
            _state.update { it.copy(message = "先选文件或文件夹") }
            return
        }
        val clipItem = allFiles.firstOrNull { it.clipboardText != null }
        val files = allFiles.filter { it.clipboardText == null }
        if (files.isEmpty() && clipItem?.clipboardText != null) {
            sendClipboardToDevice(clipItem.clipboardText, device)
            return
        }
        if (_state.value.busy) return
        // ★ 用 `< 0` 而不是 `<= 0`：0 字节是合法文件。
        //
        // 空文本、`.gitkeep`、空的 .json / .md 都存在，用户会真的发它们。
        // 原来写 `<= 0` 会把这类文件当成「读不到大小」拦下来，
        // 提示「先移除它」—— 空文件永远发不出去。
        //
        // 只有拿不到大小（`openInputStream` 失败、uri 失效）才会是负数。
        val bad = files.firstOrNull { it.size < 0 }
        if (bad != null) {
            _state.update { it.copy(message = "${bad.displayName} 读不到大小，先移除它") }
            return
        }
        startBatch(Recipient.lan(device), allFiles)
    }

    private suspend fun uploadBatch(
        device: Device, files: List<PickedFile>, client: LocalSendClient, automatic: Boolean, checkpoint: (List<PickedFile>) -> Unit,
    ) {
        val totalBytes = files.sumOf { it.size }
        val call = HttpTransport.TransferCall()
        activeCall = call

        _state.update {
            it.copy(
                busy = true,
                message = null,
                transfer = TransferState(
                    targetAlias = device.alias,
                    fileName = if (files.size == 1) files[0].displayName else "${files.size} 个文件",
                    sent = 0,
                    total = totalBytes,
                    phase = "等待对方接受…",
                    currentIndex = 1,
                    fileCount = files.size,
                ),
            )
        }

        var sessionId: String? = null
        try {
            val resolver = getApplication<Application>().contentResolver
            // 每个文件一个 id，prepare-upload 与 upload 都靠它对应。
            val ids = files.map { UUID.randomUUID().toString() }
            val dtos = files.mapIndexed { i, f ->
                ids[i] to FileDto(
                    id = ids[i],
                    fileName = f.relativeName,
                    size = f.size,
                    // 中转站的文件是 file:// URI，resolver.getType() 对它一律返回
                    // null，所以还得按扩展名兜一层，否则照片会以 octet-stream 发出去。
                    fileType = MimeTypes.resolve(resolver.getType(f.uri), f.relativeName),
                )
            }.toMap()

            val prepared = pinPrompt.send(device.alias, automatic) { pin ->
                client.prepareUpload(device, dtos, pin, call)
            }
            sessionId = prepared.sessionId
            if (call.cancelled) throw LsException(CANCELLED)

            // 对方可以只勾选部分文件，进度和完成数都按实际接受的文件计算。
            val sendable = files.mapIndexedNotNull { i, f ->
                prepared.files[ids[i]]?.let { token -> Triple(f, ids[i], token) }
            }
            if (sendable.isEmpty()) throw LsException("对方未接收文件", declined = true)

            val accepted = sendable.map { it.first }
            checkpoint(accepted)
            val acceptedBytes = sendable.sumOf { it.first.size }
            _state.update { state ->
                state.copy(transfer = state.transfer?.accepted(sendable.size, acceptedBytes))
            }
            var sentBefore = 0L
            sendable.forEachIndexed { index, item ->
                if (call.cancelled) throw LsException(CANCELLED)
                val file = item.first
                val id = item.second
                val token = item.third
                withContext(Dispatchers.Main) {
                    _state.update { s ->
                        s.transfer?.copy(
                            currentIndex = index + 1,
                            fileName = file.displayName,
                            phase = "传输中",
                        )?.let { t -> s.copy(transfer = t) } ?: s
                    }
                }
                resolver.openInputStream(file.uri)?.use { input ->
                    var lastEmit = 0L
                    val base = sentBefore
                    client.upload(
                        device = device,
                        sessionId = prepared.sessionId,
                        fileId = id,
                        token = token,
                        size = file.size,
                        source = input,
                        call = call,
                        onProgress = { sent ->
                            // 取消：从写循环里抛出去，HttpTransport 的 finally 会断开连接。
                            if (call.cancelled) throw LsException(CANCELLED)
                            // 别把每一块都丢进协程，256KB 一次足够。
                            if (sent - lastEmit > 256 * 1024 || sent == file.size) {
                                lastEmit = sent
                                val overall = base + sent
                                viewModelScope.launch(Dispatchers.Main) {
                                    _state.update { s ->
                                        if (activeCall !== call) return@update s
                                        s.transfer?.copy(sent = overall)?.let { t -> s.copy(transfer = t) } ?: s
                                    }
                                }
                            }
                        },
                    )
                } ?: throw LsException("无法打开 ${file.displayName}")
                sentBefore += file.size
                checkpoint(accepted.subList(index + 1, accepted.size))
            }

            withContext(Dispatchers.Main) {
                _state.update {
                    it.copy(
                        message = it.transfer?.summary,
                        transfer = it.transfer?.copy(
                            sent = sentBefore,
                            done = true,
                            phase = "已完成",
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            sessionId?.let { id -> viewModelScope.launch(Dispatchers.IO) { client.cancel(device, id) } }
            _state.update { it.copy(transfer = it.transfer?.copy(failed = true, phase = if (call.cancelled) CANCELLED else "失败")) }
            if (call.cancelled) throw LsException("已取消发送", declined = true)
            throw e
        } finally {
            activeCall = null
        }
    }

    private fun outboxAction(action: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching(action).onFailure { showMessage("待发送操作失败：${it.message}") }
        }
    }

    fun setAutomatic(to: Recipient, enabled: Boolean) = outboxAction {
        if (enabled && to.remote && remote.state.value.find(to.key) == null) {
            showMessage("原设备已解绑，请重新选择")
            return@outboxAction
        }
        outbox.change { old ->
            val others = old.automatic.filterNot { it.key == to.key }
            old.copy(automatic = if (enabled && to.canAuto) others + to else others)
        }
    }

    fun revoke(job: Outgoing) {
        if (_state.value.busy || job !in outbox.state.value.jobs) return
        setApprovedRetries(approvedRetries.filterNot { it.id == job.id })
        if (job.remoteId.isNotBlank() && remote.state.value.tasks.any { it.id == job.remoteId && !it.terminal }) {
            remote.action("cancel", job.remoteId)
            return
        }
        _state.update { it.copy(busy = true) }
        outboxAction {
            try { outbox.replace(job.id, null) } finally { _state.update { it.copy(busy = false) } }
        }
    }

    fun enqueue(to: Recipient, files: List<PickedFile>, text: String, image: Boolean, saved: () -> Unit,
                source: MessageSource = MessageSource.REALTIME) {
        if (_state.value.busy) return
        if (PrivateText.detected(text) || files.any { PrivateText.detected(it.clipboardText.orEmpty()) }) {
            return showMessage(PrivateText.QUEUE_HINT)
        }
        if (to.remote && remote.state.value.find(to.key) == null) {
            showMessage("原设备已解绑，请重新选择")
            return
        }
        if (to.remote && (files.firstOrNull { it.clipboardText != null }?.clipboardText ?: text)
                .encodeToByteArray().size > com.lsdlite.remote.MAX_TEXT_BYTES) {
            showMessage("远程文字超过 64 KB，请改用 Markdown 文件")
            return
        }
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val ctx = getApplication<Application>()
                    val ext = if (!image) "" else TextShareHelper.imageExtFromMimeOrName(
                        ctx.contentResolver.getType(files.single().uri), files.single().displayName)
                    val clip = files.firstOrNull { it.clipboardText != null }
                    outbox.enqueue(ctx, to, files.filter { it.clipboardText == null },
                        clip?.clipboardText ?: text, ext, source = clip?.textSource ?: source)
                }
            }
            _state.update { it.copy(busy = false, message = result.exceptionOrNull()?.let { e -> "暂存失败：${e.message}" }
                ?: "已加入待发送 · ${to.name}") }
            if (result.isSuccess) saved()
        }
    }

    private fun clientFor(to: Recipient) = to.tlsPin?.let { pin ->
        LocalSendClient(identity, getApplication(), pin).also { it.alias = _state.value.alias }
    } ?: client

    private fun verified(to: Recipient): Recipient? {
        if (to.bt) return to.takeIf { sameBtPeer(it.key) }
        if (to.remote) {
            if (!remote.local.value.ready) return null
            val s = remote.state.value
            val peer = s.find(to.key) ?: return null
            val lan = _state.value.devices.firstOrNull(peer::matches)
            val route = lan?.let { verified(Recipient.lan(it)) }
            val current = remote.state.value
            if (route != null && current.find(to.key)?.matches(route.device()) == true) return route
            return to.takeIf { current.ready(peer) }
        }
        val original = to.device()
        // 旧身份不能用于跨地址寻找同一台设备。用户仍可在原地址手动确认发送。
        val candidate = _state.value.devices.firstOrNull {
            !it.hasSharedIdentity && it.fingerprint == original.fingerprint && it.isHttps == to.https
        }
            ?.let { to.copy(ip = it.ip, port = it.port) } ?: to
        val info = runCatching { clientFor(candidate).info(candidate.device(), 800, 1200) }.getOrNull()
        return candidate.takeIf { info != null && info.fingerprint.isNotBlank() && info.fingerprint == candidate.device().fingerprint }
    }

    private var readyRoutes = emptyMap<String, Recipient>()
    // 仅主线程持有。关闭进程后确认失效，和按设备开启的长期自动发送授权互相独立。
    private var approvedRetries = emptyList<Outgoing>()

    private fun setApprovedRetries(jobs: List<Outgoing>) {
        if (approvedRetries == jobs) return
        approvedRetries = jobs
        _state.update { it.copy(approvedRetryIds = jobs.mapTo(hashSetOf()) { job -> job.id }) }
    }

    fun retryFailed(snapshot: List<Outgoing>) {
        if (approvedRetries.isNotEmpty()) return
        val selected = snapshot.associateBy { it.id }
        val current = outbox.state.value.batchCandidates(remote.state.value).filter {
            it.id != state.value.outgoingId && it == selected[it.id] && (!it.to.remote || remote.local.value.ready)
        }
        if (current.isEmpty()) return showMessage("待发送状态已变化，请重新选择")
        setApprovedRetries(current)
        showMessage("已确认重试 ${current.size} 项，原设备上线后依次发送")
    }

    fun stopRetryBatch() {
        setApprovedRetries(emptyList())
        showMessage("已停止后续重试，正在发送的任务不受影响")
    }

    private fun watchOutbox() {
        viewModelScope.launch {
            outbox.state.collect { box -> _state.update { it.copy(outbox = box) } }
        }
        outboxAction { outbox.load() }
        viewModelScope.launch {
            var notified = emptySet<String>()
            var noticeVisible = false
            while (true) {
                val jobs = outbox.state.value.jobs
                if (jobs.isNotEmpty()) {
                    val routes = withContext(Dispatchers.IO) {
                        coroutineScope {
                            val limit = Semaphore(4)
                            jobs.map { it.to }.distinctBy { it.key }.map { to ->
                                async { limit.withPermit { verified(to)?.let { to.key to it } } }
                            }.awaitAll().filterNotNull().toMap()
                        }
                    }
                    readyRoutes = routes
                    val online = routes.keys
                    val box = outbox.state.value
                    val ready = box.jobs.filter { it.to.key in online && !it.restricted && it.id !in state.value.approvedRetryIds &&
                        (it.error.isNotEmpty() || (it.remoteId.isBlank() && !box.auto(it.to))) }
                    val fresh = ready.firstOrNull { it.id !in notified && it.id != _state.value.outgoingId }
                    _state.update { it.copy(readyKeys = online) }
                    if (!_state.value.busy) {
                        notified = ready.mapTo(hashSetOf()) { it.id }
                        if (fresh != null) {
                            showMessage("${fresh.to.name} 已上线，点「传文件 → 待发送」确认发送")
                            com.lsdlite.receive.ReceiveService.notifyOutbox(getApplication(), true)
                        } else if (ready.isEmpty() && noticeVisible) {
                            com.lsdlite.receive.ReceiveService.notifyOutbox(getApplication(), false)
                        }
                        noticeVisible = ready.isNotEmpty()
                        val service = remote.state.value
                        val allowed = if (service.mobile && !service.allowMobile) {
                            routes.filterValues { !it.remote }.keys
                        } else online
                        if (approvedRetries.isNotEmpty()) {
                            val local = remote.local.value
                            val occupied = local.action.isNotBlank() || local.preparing.isNotBlank() ||
                                state.value.outgoingId != null || state.value.transfer?.let { !it.done && !it.failed } == true ||
                                state.value.btTransfer?.let { !it.done && !it.failed } == true ||
                                box.jobs.any { active -> active.remoteId.isNotBlank() && active.error.isBlank() &&
                                    service.tasks.none { it.id == active.remoteId } }
                            val step = box.retryStep(approvedRetries, service, allowed, occupied, local.ready)
                            setApprovedRetries(step.pending)
                            if (step.next != null) sendQueued(step.next)
                            else if (!step.occupied) box.ready(allowed)?.let { sendQueued(it, automatic = true) }
                        } else box.ready(allowed)?.let { sendQueued(it, automatic = true) }
                    }
                } else {
                    if (noticeVisible) com.lsdlite.receive.ReceiveService.notifyOutbox(getApplication(), false)
                    noticeVisible = false
                    notified = emptySet()
                    readyRoutes = emptyMap()
                    setApprovedRetries(emptyList())
                    if (_state.value.readyKeys.isNotEmpty()) _state.update { it.copy(readyKeys = emptySet()) }
                }
                delay(4000)
            }
        }
    }

    fun sendQueued(job: Outgoing, automatic: Boolean = false) {
        if (state.value.busy || job !in outbox.state.value.jobs || job.id in state.value.approvedRetryIds) return
        if (job.restricted) return showMessage(PrivateText.QUEUE_HINT)
        if (job.to.remote) {
            if (!remote.local.value.ready) {
                if (!automatic) showMessage("远程服务尚未就绪")
                return
            }
            if (job.remoteId.isNotBlank()) {
                if (!automatic && job.resumable(remote.state.value)) remote.action("resume", job.remoteId)
                else if (!automatic) showMessage("原任务状态已变化，请查看远程传输")
                return
            }
            val s = remote.state.value
            val peer = s.find(job.to.key) ?: return showMessage("设备已解绑，待发送已锁定")
            val route = readyRoutes[job.to.key]
            if (route != null && !route.remote && peer.matches(route.device())) {
                startBatch(route, emptyList(), job, automatic)
            } else {
                if (automatic && s.mobile && !s.allowMobile) return
                sendRemote(peer, emptyList(), job.text, job.imageExt.isNotEmpty(), job, automatic)
            }
            return
        }
        startBatch(job.to, emptyList(), job, automatic)
    }

    /** 私有副本交接成功后才清空所选内容，避免慢文件覆盖刚收到的分享或用户新草稿。 */
    internal fun sendRemote(
        peer: RemotePeer, files: List<PickedFile>, body: String = "", image: Boolean = false,
        job: Outgoing? = null, automatic: Boolean = false, source: MessageSource = MessageSource.REALTIME,
        retryOf: String? = null,
        saved: () -> Unit = {},
    ) {
        if (state.value.busy) return
        val to = peer.recipient
        val service = remote.state.value
        if (service.find(to.key) == null) return showMessage("绑定已变化，请重新选择设备")
        if (job == null && retryOf == null && !service.ready(peer)) {
            enqueue(to, files, body, image, saved, source)
            return
        }
        _state.update { it.copy(busy = true, outgoingId = job?.id) }
        viewModelScope.launch {
            try {
                val submitted = withContext(Dispatchers.IO) {
                    if (job != null) {
                        val box = outbox.state.value
                        if (job !in box.jobs || (automatic && !box.auto(to))) return@withContext null
                        val pending = remote.state.value.tasks.firstOrNull { it.clientId == "out-" + job.id && it.sending }
                        if (pending != null) return@withContext null
                    }
                    val picked = job?.let(outbox::picked) ?: files.filter { it.clipboardText == null }
                    val clip = files.firstOrNull { it.clipboardText != null }
                    val text = clip?.clipboardText ?: body
                    val client = job?.let { "out-" + it.id } ?: retryOf?.let(::retryClientId) ?: newClientId()
                    val id = remote.send(to, picked, text, image, client,
                        job?.source ?: clip?.textSource ?: source)
                    if (job != null) outbox.change { old -> old.copy(jobs = old.jobs.map {
                        if (it == job) it.copy(error = "", remoteId = id, review = false) else it
                    }) }
                    id
                } ?: return@launch
                if (retryOf != null && remote.state.value.tasks.none { it.id == submitted } &&
                    RealtimeStore.messages.value.any { it.id == retryOf && it.failed }) {
                    submittedRetries[retryOf] = submitted
                }
                saved()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.remoteHint("准备远程发送失败，请检查设备和文件")
                if (job != null) outboxAction {
                    outbox.change { old -> old.copy(jobs = old.jobs.map {
                        if (it == job && it.remoteId.isEmpty()) it.copy(error = reason, review = false) else it
                    }) }
                }
                showMessage(reason)
            } finally {
                _state.update { it.copy(busy = false, outgoingId = null) }
            }
        }
    }

    private fun handlePreviousRetry(message: RealtimeMessage, requestedKey: String?): Boolean {
        val current = RealtimeStore.messages.value.firstOrNull { it.id == message.id }
        val previous = remote.state.value.retryStatus(message.id, current?.targetKey, requestedKey)
        when {
            current == null -> showMessage("原消息已移除")
            !current.failed -> showMessage("这条消息已送达")
            !remote.local.value.ready && current.targetKey?.startsWith("remote:") == true ->
                showMessage("正在核对原远程任务，请稍后再试")
            previous?.resume != null -> remote.action("resume", previous.resume)
            previous != null -> showMessage(previous.hint)
            message.id in submittedRetries -> showMessage("原任务已提交，请查看远程传输")
            else -> return false
        }
        return true
    }

    internal fun resendRemote(peer: RemotePeer, message: RealtimeMessage, lan: Device? = null) {
        if (state.value.busy || (message.failed && handlePreviousRetry(message, peer.key))) return
        if (remote.state.value.find(peer.key) == null) return showMessage("原设备绑定已变化")
        if (lan != null) {
            withPairedRoute(peer, lan) { verified ->
                if (verified != null) resendRealtimeMessage(message, verified, null)
                else resendRemote(peer, message)
            }
            return
        }
        val files = if (message.type == RealtimeType.IMAGE) {
            val image = message.imagePath?.let { java.io.File(it) }?.takeIf { it.isFile }
                ?: return showMessage("本地图片副本已丢失")
            listOf(PickedFile(Uri.fromFile(image), message.imageSize, message.imageName ?: image.name))
        } else emptyList()
        sendRemote(peer, files, message.text, files.isNotEmpty(), retryOf = message.id.takeIf { message.failed })
    }

    private fun startBatch(
        target: Recipient, selected: List<PickedFile>, job: Outgoing? = null, automatic: Boolean = false,
    ) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, outgoingId = job?.id, message = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            var pending = selected.filter { it.clipboardText == null }
            val text = job?.text ?: selected.firstOrNull { it.clipboardText != null }?.clipboardText.orEmpty()
            var current: Outgoing? = null
            var declined = false
            try {
                val to = if (job == null) target else verified(target) ?: error("原设备未上线")
                val sender = clientFor(to)
                if (job != null) {
                    val box = outbox.state.value
                    if (job !in box.jobs || (automatic && !box.auto(job.to))) return@launch
                    if (job.to.remote && remote.state.value.find(job.to.key)?.matches(to.device()) != true) {
                        throw RemoteFailure("设备绑定已变化，已停止发送")
                    }
                    val marked = job.copy(error = "上次传输中断，请确认后重试", review = true)
                    outbox.replace(job.id, marked)
                    current = marked
                    pending = outbox.picked(marked)
                }
                fun checkpoint(rest: List<PickedFile>) {
                    pending = rest
                    val active = current ?: return
                    val ids = rest.mapTo(hashSetOf()) { it.uri.lastPathSegment }
                    val next = active.copy(files = active.files.filter { it.id in ids })
                    current = next
                    outbox.replace(active.id, next.takeIf { rest.isNotEmpty() || text.isNotBlank() })
                }
                val device = to.device()
                val key = if (to.bt) to.key else "wifi:" + device.key
                if (to.bt) check(sameBtPeer(to.key)) { "蓝牙连接已变化" }
                if (job != null && job.imageExt.isNotEmpty()) {
                    val source = outbox.blob(job.files.single())
                    val stored = RealtimeStore.createImageTargetFile(ctx, job.imageExt)
                    try {
                        source.copyTo(stored, overwrite = true)
                        if (to.bt) BtEngine.sendRealtimeImage(ctx, stored, job.imageExt, text, to.key)?.let { error(it) }
                        else pinPrompt.send(device.alias, automatic) { pin -> sender.sendRealtimeImage(device, stored, job.imageExt, text, pin) }
                    } catch (e: Exception) {
                        stored.delete()
                        throw e
                    }
                    outbox.replace(job.id, null)
                    RealtimeStore.addOutgoingImage(to.name, to.channel, stored, job.files.single().name, text, targetKey = key)
                } else {
                    val initial = pending
                    if (initial.isNotEmpty()) {
                        if (to.bt) {
                            BtEngine.sendFiles(ctx, initial, onDone = { checkpoint(initial.subList(it, initial.size)) },
                                onDecline = { declined = true }, expected = to.key)?.let { error(it) }
                        } else uploadBatch(device, initial, sender, automatic, ::checkpoint)
                    }
                    if (text.isNotBlank()) {
                        if (to.bt) BtEngine.sendClipboard(ctx, text, to.key)?.let { error(it) }
                        else pinPrompt.send(device.alias, automatic) { pin -> sender.sendClipboard(device, text, pin) }
                        if (job != null) outbox.replace(job.id, null)
                        RealtimeStore.addOutgoingText(to.name, to.channel, text, targetKey = key)
                    }
                }
                if (job != null || to.bt) showMessage("已发送至 ${to.name}")
            } catch (e: Exception) {
                val reason = e.message ?: "传输中断"
                val skip = declined || (e as? LsException)?.declined == true || reason == "用户取消"
                val retention = runCatching {
                    if (job != null) {
                        current?.let { outbox.replace(it.id, if (skip) null else it.copy(error = reason, review = false)) }
                    } else if (!skip && (pending.isNotEmpty() || text.isNotBlank())) {
                        outbox.enqueue(ctx, target, pending, text, "", reason)
                    }
                }
                showMessage(when {
                    retention.isFailure -> "$reason · 无法保存重试副本：${retention.exceptionOrNull()?.message}"
                    skip || (job != null && current == null) -> reason
                    else -> "$reason · 可在待发送中重试"
                })
            } finally {
                _state.update { it.copy(busy = false, outgoingId = null) }
            }
        }
    }

    @Volatile private var activeCall: HttpTransport.TransferCall? = null

    fun cancelTransfer() {
        if (_state.value.transfer?.let { !it.done && !it.failed } != true) return
        val connection = activeCall?.cancel()
        pinPrompt.request.value?.answer(null)
        _state.update { s -> s.copy(transfer = s.transfer?.copy(phase = "正在取消…")) }
        if (connection != null) viewModelScope.launch(Dispatchers.IO) { runCatching { connection.disconnect() } }
    }

    fun clearTransfer() {
        _state.update { it.copy(transfer = null) }
    }

    fun showMessage(msg: String?) {
        _state.update { it.copy(message = msg) }
    }

    // ---------- 接收 ----------

    fun startReceiving(silent: Boolean = false) {
        // 接收一开就要对外公告「我在」，而公告得有组播 socket。这边先确保组播在跑
        // （start 是幂等的，已经在跑会直接返回）。
        discovery.start(viewModelScope, _state.value.alias)
        val started = runCatching {
            ReceiveService.start(getApplication())
            true
        }.getOrDefault(false)
        // 服务是异步起来的，状态由 ReceiveServer.running 回流，这里不用改 UiState。
        if (!silent && started) {
            _state.update { it.copy(message = "接收已开启，端口 " + Proto.DEFAULT_PORT) }
        }
    }

    /** 每次冷启动进入前台时检查一次：若开启了「启动默认开启局域网接收」，静默拉起接收服务。 */
    fun maybeAutoStartReceiving() {
        if (autoStartReceiveChecked) return
        autoStartReceiveChecked = true
        if (settings.autoStartReceive && !ReceiveServer.running.value) {
            startReceiving(silent = true)
        }
    }

    fun stopReceiving() {
        ReceiveService.stop(getApplication())
        _state.update { it.copy(message = "接收已关闭") }
    }

    fun acceptIncoming() {
        ReceiveServer.decide(true)
    }

    fun rejectIncoming() {
        ReceiveServer.decide(false)
    }

    fun clearReceive() {
        ReceiveServer.clearProgress()
    }

    // ---------- 常用电脑 ----------

    /** 按地址保存。同一台电脑的多个网络地址可以分别保留。 */
    fun rememberFavorite(device: Device) {
        if (device.hasSharedIdentity) {
            showMessage("对方使用旧版共享身份，请先更新对方的 Ferry，再重新记住设备")
            return
        }
        val label = device.alias.ifBlank { device.ip }
        val entry = Favorite(label = label, ip = device.ip, port = device.port, fingerprint = device.fingerprint)
        // 只在地址与身份都匹配时保留原来的自定义名称。
        val existing = settings.favorites.firstOrNull {
            it.ip == entry.ip && it.port == entry.port
        }
        val finalEntry = if (existing != null && existing.custom &&
            (existing.fingerprint.isBlank() || existing.matches(device))) {
            entry.copy(label = existing.label, custom = true)
        } else {
            entry
        }
        val next = settings.favorites.filterNot { old ->
            old.ip == entry.ip && old.port == entry.port
        } + finalEntry
        settings.favorites = next
        _state.update { it.copy(favorites = next, message = "已记住 $label") }
    }

    private fun syncFavorite(device: Device) {
        val current = settings.favorites
        val next = current.map { fav ->
            if (!fav.custom && fav.matches(device) && device.alias.isNotBlank()) {
                fav.copy(label = device.alias)
            } else fav
        }
        if (next == current) return
        settings.favorites = next
        _state.update { it.copy(favorites = next) }
    }

    private suspend fun probeFavorite(fav: Favorite): Result<Device> =
        probeDevice(fav.ip, fav.port).mapCatching { device ->
            check(fav.matches(device)) { "设备身份已变化或未确认，请核对后重新记住这台电脑" }
            device
        }

    /**
     * 删掉所有「当前不在线」的常用电脑。
     *
     * 记住多台之后，离线的那些会一直堆在列表里（校园网换 IP 很常见），
     * 一台台点删除太烦。这个按钮一把清掉，在线的保留。
     *
     * 「在线」需要地址和设备身份都匹配。
     */
    fun forgetOfflineFavorites() {
        val online = _state.value.devices
        val keep = settings.favorites.filter { fav ->
            online.any(fav::matches)
        }
        val removed = settings.favorites.size - keep.size
        if (removed <= 0) {
            _state.update { it.copy(message = "没有离线的常用电脑") }
            return
        }
        settings.favorites = keep
        _state.update { it.copy(favorites = keep, message = "已清掉 " + removed + " 台离线的") }
    }

    /**
     * 给一台常用电脑改名字。
     *
     * 只改 label 并置 custom=true，地址/指纹不动 —— 改名字不该影响它连哪台机器。
     *
     * 为什么按「地址」定位而不是按 label：同一台电脑可能有多行（不同网络
     * 下 IP 不同），用户想重命名的是**某一行**，不是所有同名行。
     *
     * @param newLabel 空字符串表示「恢复自动命名」：把 custom 置回 false，
     *                 下次连接时会自动跟随对方的设备名更新。
     */
    fun renameFavorite(fav: Favorite, newLabel: String) {
        val trimmed = newLabel.trim()
        val next = settings.favorites.map { old ->
            if (old.ip != fav.ip || old.port != fav.port) {
                old
            } else if (trimmed.isEmpty()) {
                // 空白 = 恢复默认。label 先留着，下次连接时被 device.alias 覆盖。
                old.copy(custom = false)
            } else {
                old.copy(label = trimmed, custom = true)
            }
        }
        settings.favorites = next
        val msg = if (trimmed.isEmpty()) "已恢复自动命名" else "已重命名为 $trimmed"
        _state.update { it.copy(favorites = next, message = msg) }
    }

    fun forgetFavorite(fav: Favorite) {
        val next = settings.favorites.filterNot { it.address == fav.address && it.label == fav.label }
        settings.favorites = next
        _state.update { it.copy(favorites = next, message = "已忘记 " + fav.label) }
    }

    /**
     * 点常用的那台电脑：直接按记下的地址重新握手。
     *
     * 走的是和手动输 IP 完全一样的探测流程（https 优先、失败退回 http），
     * 因为记住的地址可能已经过期——电脑重启换了 IP 就扑空，扑空就明确告诉用户，
     * 别让它悄悄失败。
     */
    fun connectFavorite(fav: Favorite) {
        _state.update { it.copy(busy = true, message = "正在连接 " + fav.label + " …") }
        viewModelScope.launch {
            probeFavorite(fav)
                .onSuccess { device ->
                    addOrUpdate(device)
                    advertiseTo(device)
                    _state.update {
                        it.copy(busy = false, message = "已连接 " + device.alias)
                    }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            busy = false,
                            message = "连不上 " + fav.label + " 的 " + fav.address + " — " +
                                (e.message ?: "未知错误"),
                        )
                    }
                }
        }
    }

    /**
     * 直接发给一台常用电脑：先握手拿到 Device（记住的地址可能已经过期），再发。
     *
     * 注意 busy 必须先放开再调 sendFiles——sendFiles 开头就是 if (busy) return，
     * 这里握手期间占着 busy，不放开的话会自己把自己挡掉，表现成「点了没反应」。
     */
    fun sendFilesToFavorite(files: List<PickedFile>, fav: Favorite) {
        if (files.isEmpty()) return
        _state.update { it.copy(busy = true, message = "正在连接 " + fav.label + " …") }
        viewModelScope.launch {
            probeFavorite(fav)
                .onSuccess { device ->
                    addOrUpdate(device)
                    _state.update { it.copy(busy = false) }
                    sendFiles(files, device)
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            busy = false,
                            message = "连不上 " + fav.label + " 的 " + fav.address + " — " +
                                (e.message ?: "未知错误"),
                        )
                    }
                }
        }
    }

    /** 中转站里挑中的文件直接发给一台常用电脑。 */
    fun sendStagedToFavorite(selected: List<StagedFile>, fav: Favorite) {
        if (selected.isEmpty()) {
            _state.update { it.copy(message = "中转站里没选中文件") }
            return
        }
        sendFilesToFavorite(StagingStore.toPickedFiles(selected), fav)
    }

    // ---------- 中转站 ----------

    /** 系统分享面板送来的文件。 */
    fun addToStaging(uris: List<Uri>) {
        if (uris.isEmpty()) {
            _state.update { it.copy(message = "没有收到文件") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { StagingStore.addUris(getApplication(), uris) }
                .getOrElse { e ->
                    withContext(Dispatchers.Main) {
                        _state.update { it.copy(message = "放进中转站失败：" + (e.message ?: "")) }
                    }
                    return@launch
                }
            withContext(Dispatchers.Main) {
                _state.update { it.copy(message = stagedMessage(result.added, result.failed)) }
            }
        }
    }

    private fun stagedMessage(added: Int, failed: Int): String = when {
        added > 0 && failed > 0 -> "已放进中转站：" + added + " 个文件，" + failed + " 个失败"
        added > 0 -> "已放进中转站：" + added + " 个文件"
        failed > 0 -> "没能放进中转站，全部失败"
        else -> "这些文件已经在中转站里了"
    }

    /** 把当前待发队列整批倒进中转站。 */
    fun stageQueue() {
        val files = _state.value.files
        if (files.isEmpty()) {
            _state.update { it.copy(message = "队列里没东西") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { StagingStore.addAll(getApplication(), files) }
                .getOrDefault(StagedAdd(0, 0))
            withContext(Dispatchers.Main) {
                _state.update { it.copy(message = stagedMessage(result.added, result.failed)) }
            }
        }
    }

    /** 中转站里挑中的文件发给一台已发现的设备。 */
    fun sendStagedTo(selected: List<StagedFile>, device: Device) {
        if (selected.isEmpty()) {
            _state.update { it.copy(message = "中转站里没选中文件") }
            return
        }
        sendFiles(StagingStore.toPickedFiles(selected), device)
    }

    /** 把整个中转站倒进待发队列，走常规的「选设备发送」流程。 */
    fun stageToQueue() {
        val staged = _state.value.staged
        if (staged.isEmpty()) {
            _state.update { it.copy(message = "中转站是空的") }
            return
        }
        // 追加而不是替换：已经选好的待发文件不能被中转站「挤掉」（同 addFolder 的教训）。
        // 已在队列里的同一个副本不重复加。
        _state.update { s ->
            val have = s.files.map { it.uri }.toHashSet()
            val incoming = StagingStore.toPickedFiles(staged).filter { it.uri !in have }
            s.copy(
                files = s.files + incoming,
                message = "已把 " + incoming.size + " 个文件放进待发队列",
            )
        }
    }

    fun removeStaged(file: StagedFile) {
        viewModelScope.launch(Dispatchers.IO) {
            StagingStore.remove(getApplication(), file.path)
        }
    }

    fun clearStaging() {
        viewModelScope.launch(Dispatchers.IO) {
            StagingStore.clear(getApplication())
            withContext(Dispatchers.Main) {
                _state.update { it.copy(message = "中转站已清空") }
            }
        }
    }

    // ---------- 设置 ----------

    fun setAlias(value: String) {
        settings.alias = value
        val alias = settings.alias
        remote.identity(alias)
        client.alias = alias
        _state.update { it.copy(alias = alias) }
        // 改名后重新公告一次，别人列表里的名字才会跟着变。接收端每次应答
        // /info 都现读 SettingsStore，不用单独通知。
        discovery.announceNow(alias)
    }

    fun setAutoAccept(value: Boolean) {
        settings.autoAccept = value
        _state.update { it.copy(autoAccept = value) }
    }

    fun setAutoStartReceive(value: Boolean) {
        settings.autoStartReceive = value
        _state.update { it.copy(autoStartReceive = value) }
        if (value && !ReceiveServer.running.value) {
            startReceiving(silent = true)
        }
    }

    fun setSaveTree(uri: Uri?) {
        if (uri != null) {
            // 这个授权默认只在本次进程内有效，重启后 TreeSaver 会因无权限静默回退到
            // MediaStore，用户以为换了目录其实没换。必须显式持久化。
            runCatching {
                getApplication<Application>().contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.onFailure { android.util.Log.w("LsSave", "持久化目录授权失败：" + it.message) }
        }
        settings.saveTreeUri = uri?.toString()
        _state.update {
            it.copy(
                saveLabel = settings.saveLocationLabel(),
                customSaveDir = settings.saveTreeUri != null,
                realtimeSaveLabel = settings.realtimeSaveLocationLabel(),
            )
        }
    }

    fun refreshSettings() {
        _state.update {
            it.copy(
                alias = settings.alias,
                autoAccept = settings.autoAccept,
                autoStartReceive = settings.autoStartReceive,
                saveLabel = settings.saveLocationLabel(),
                customSaveDir = settings.saveTreeUri != null,
                realtimeUseDefaultDir = settings.realtimeUseDefaultDir,
                realtimeSaveLabel = settings.realtimeSaveLocationLabel(),
                realtimeCustomSaveDir = settings.realtimeSaveTreeUri != null,
            )
        }
    }

    /** 最后一个界面和接收服务都退出后，才释放共享的传输资源。 */
    override fun onCleared() {
        migration.dismiss()
        LanHeartbeat.detach(refreshFromService)
        scanJob?.cancel()
        networkChangeJob?.cancel()
        networkCallback?.let { cb ->
            runCatching {
                val cm = getApplication<Application>()
                    .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
        discovery.stop()
        BtController.shutdown()
        runCatching { multicastLock?.release() }
        super.onCleared()
    }

    companion object {
        /** 用户主动取消发送时 TransferState.phase 的值，界面据此显示「已取消」而不是「失败」。 */
        const val CANCELLED = "已取消"

        private val VIRTUAL_IFACE_PREFIXES = listOf(
            "tun", "tap", "ppp", "wg", "utun", "clash", "meta", "tailscale", "zerotier", "dummy", "lo",
        )

        private val CELLULAR_IFACE_PREFIXES = listOf(
            "rmnet", "ccmni", "pdp", "wwan", "clat", "seth_lte", "v4-rmnet",
        )

        private val PREFERRED_LAN_IFACE_PREFIXES = listOf(
            "wlan", "eth", "rndis", "usb", "ncm", "swlan", "ap",
        )

        internal fun isVirtualOrProxyIp(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            return a == 127 || (a == 169 && b == 254) || (a == 198 && (b == 18 || b == 19))
        }

        internal fun isVirtualInterfaceName(name: String): Boolean {
            val lower = name.trim().lowercase()
            if (lower.isEmpty()) return false
            return VIRTUAL_IFACE_PREFIXES.any { prefix ->
                lower == prefix || lower.startsWith(prefix) && (lower.length == prefix.length || !lower[prefix.length].isLetter())
            }
        }

        internal fun isCellularInterfaceName(name: String): Boolean {
            val lower = name.trim().lowercase()
            if (lower.isEmpty()) return false
            return CELLULAR_IFACE_PREFIXES.any { lower.startsWith(it) }
        }

        internal fun selectPhysicalIpv4(candidates: List<Pair<String, String>>): String? {
            if (candidates.isEmpty()) return null
            val physical = candidates.filter { (iface, ip) ->
                !isVirtualInterfaceName(iface) && !isVirtualOrProxyIp(ip)
            }
            if (physical.isNotEmpty()) {
                // 优先局域网与 USB/热点共享网卡（Wi-Fi、以太网、rndis0/usb/ncm、热点），
                // 避免 USB 网络共享时误选蜂窝移动数据网卡 rmnet_data*。
                val preferred = physical.firstOrNull { (iface, _) ->
                    val l = iface.lowercase()
                    PREFERRED_LAN_IFACE_PREFIXES.any { l.startsWith(it) }
                }
                if (preferred != null) return preferred.second
                val nonCellular = physical.firstOrNull { (iface, _) -> !isCellularInterfaceName(iface) }
                return (nonCellular ?: physical.first()).second
            }
            return candidates.firstOrNull { (_, ip) -> !isVirtualOrProxyIp(ip) }?.second
                ?: candidates.first().second
        }

        /** 生成同网段 `/24` 候选主机 IP（`.1..254`，排除本机与虚拟/代理网段）。 */
        internal fun subnetHostsFor(localIp: String): List<String> {
            val trimmed = localIp.trim()
            if (isVirtualOrProxyIp(trimmed)) return emptyList()
            val parts = trimmed.split('.')
            if (parts.size != 4) return emptyList()
            val a = parts[0].toIntOrNull() ?: return emptyList()
            val b = parts[1].toIntOrNull() ?: return emptyList()
            val c = parts[2].toIntOrNull() ?: return emptyList()
            val self = parts[3].toIntOrNull() ?: return emptyList()
            if (a !in 1..254 || b !in 0..255 || c !in 0..255 || self !in 0..255) return emptyList()
            val prefix = "$a.$b.$c."
            val hosts = ArrayList<String>(253)
            for (h in 1..254) {
                if (h != self) hosts += "$prefix$h"
            }
            return hosts
        }

        /** 取本机物理网卡 IPv4（自动过滤 VPN/TUN 虚拟网卡），用来告诉用户「本机地址」，也方便别人反连。 */
        fun localIpv4(): String {
            return runCatching {
                val candidates = NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { iface ->
                        val ifaceName = iface.name.orEmpty()
                        iface.inetAddresses.toList()
                            .filterIsInstance<Inet4Address>()
                            .filter { !it.isLoopbackAddress }
                            .mapNotNull { addr -> addr.hostAddress?.let { ifaceName to it } }
                    }
                selectPhysicalIpv4(candidates.filterNot { (name, ip) ->
                    isCellularInterfaceName(name) || isVirtualInterfaceName(name) || isVirtualOrProxyIp(ip)
                })
            }.getOrNull() ?: "未联网"
        }
    }
}
