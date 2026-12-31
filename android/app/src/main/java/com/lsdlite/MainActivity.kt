package com.lsdlite

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import com.lsdlite.ui.ferryChoice
import com.lsdlite.ui.ferrySlide
import com.lsdlite.ui.ferryReducedMotion
import com.lsdlite.ui.ferryInk
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.lsdlite.bt.BtController
import com.lsdlite.bt.BtIncomingDialog
import com.lsdlite.bt.BtTransfer
import com.lsdlite.bt.BtTransferDialog
import com.lsdlite.model.Favorite
import com.lsdlite.model.PickedFile
import com.lsdlite.model.MessageSource
import com.lsdlite.model.StagedFile
import com.lsdlite.staging.StagingStore
import com.lsdlite.receive.IncomingRequest
import com.lsdlite.receive.ReceiveProgress
import com.lsdlite.ui.AllPendingSheet
import com.lsdlite.ui.ChannelTab
import com.lsdlite.ui.RemotePage
import com.lsdlite.ui.RemoteConfirm
import com.lsdlite.ui.RealtimeDraftImage
import com.lsdlite.ui.RemotePanel
import com.lsdlite.ui.RemoteTasks
import com.lsdlite.ui.RemoteAction
import com.lsdlite.ui.RemoteSendDialog
import com.lsdlite.ui.FileSendRequest
import com.lsdlite.ui.label
import com.lsdlite.ui.available
import com.lsdlite.ui.recipient
import com.lsdlite.ui.line
import com.lsdlite.ui.RemoteReceivePrompt
import com.lsdlite.ui.RecentReceipts
import com.lsdlite.ui.StagedDestination
import com.lsdlite.ui.ReceiveHistorySheet
import com.lsdlite.ui.networkLabel
import com.lsdlite.ui.readDraftImageMeta
import com.lsdlite.remote.canAccept
import com.lsdlite.realtime.PrivateText
import com.lsdlite.ui.CircleIconButton
import com.lsdlite.ui.ClipboardReceiveSheet
import com.lsdlite.ui.ClipboardSendSheet
import com.lsdlite.ui.Ferry
import com.lsdlite.ui.FerryTheme
import com.lsdlite.ui.RealtimeIncomingToast
import com.lsdlite.ui.RealtimeTab
import com.lsdlite.ui.RelayTab
import com.lsdlite.ui.SendTab
import com.lsdlite.ui.SendTarget
import com.lsdlite.ui.SendTextSheet
import com.lsdlite.ui.SettingsSheet
import com.lsdlite.ui.rememberMigrationAction
import com.lsdlite.ui.StatusDot
import com.lsdlite.ui.buildTargets
import com.lsdlite.ui.humanSize
import com.lsdlite.webshare.WebShareScreen
import com.lsdlite.crypto.Identity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val lease: TransferLease by viewModels()
    private var sharedTab by mutableStateOf<HomeTab?>(null)
    private val pendingIntents = mutableListOf<Intent>()
    private var ready = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        intent?.let(pendingIntents::add)
        prepareIdentity()
    }

    private fun prepareIdentity() {
        lifecycleScope.launch {
            val available = withContext(Dispatchers.IO) {
                try {
                    Identity.get(applicationContext)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (!available) {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("暂时无法使用本机身份")
                    .setMessage("请解锁手机后重试。如果仍无法使用，请重启手机。无需清除应用数据。")
                    .setCancelable(false)
                    .setPositiveButton("重试") { _, _ -> prepareIdentity() }
                    .setNegativeButton("退出") { _, _ -> finish() }
                    .show()
                return@launch
            }
            showFerry()
        }
    }

    private fun showFerry() {
        val model = lease.model
        ready = true
        pendingIntents.forEach(::handleSharedIntent)
        pendingIntents.clear()
        setContent {
            // 深浅色：null = 跟随系统；用户点过顶栏按钮后记住选择。
            val prefs = remember { getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE) }
            var forced by remember {
                mutableStateOf(if (prefs.contains(KEY_DARK)) prefs.getBoolean(KEY_DARK, false) else null)
            }
            val dark = forced ?: isSystemInDarkTheme()
            val view = LocalView.current
            SideEffect {
                // 状态栏/导航栏图标颜色跟随 App 内的深浅色，而不是系统设置。
                val ctl = WindowCompat.getInsetsController(window, view)
                ctl.isAppearanceLightStatusBars = !dark
                ctl.isAppearanceLightNavigationBars = !dark
            }
            CompositionLocalProvider(LocalViewModelStoreOwner provides TransferRuntime) {
                FerryTheme(darkTheme = dark) {
                    AppScreen(
                        dark = dark,
                        onToggleDark = {
                            forced = !dark
                            prefs.edit().putBoolean(KEY_DARK, !dark).apply()
                        },
                        vm = model,
                        sharedTab = sharedTab,
                        onShareShown = { sharedTab = null },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (ready) handleSharedIntent(intent) else pendingIntents.add(intent)
    }

    private fun handleSharedIntent(intent: Intent?) {
        intent ?: return
        if (intent.action == com.lsdlite.receive.ReceiveService.ACTION_REMOTE) {
            if (!intent.getBooleanExtra(KEY_SHARED_HANDLED, false)) {
                intent.putExtra(KEY_SHARED_HANDLED, true)
                sharedTab = HomeTab.Send
            }
            return
        }
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        if (intent.getBooleanExtra(KEY_SHARED_HANDLED, false)) return
        val uris = linkedSetOf<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            androidx.core.content.IntentCompat.getParcelableArrayListExtra(
                intent, Intent.EXTRA_STREAM, Uri::class.java,
            )?.let { uris.addAll(it) }
        }
        if (uris.isEmpty()) streamOf(intent)?.let { uris.add(it) }
        val clip = intent.clipData
        if (uris.isEmpty() && clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        // 外部分享必须携带可授权的 content URI，不替外部应用读取 Ferry 自己的私有文件。
        uris.removeAll { it.scheme != "content" || it.authority == packageName + ".fileprovider" ||
            it.authority == packageName + ".qqdrag" }
        val text = sharedText(intent)
        if (uris.isEmpty() && text.isBlank()) return
        intent.putExtra(KEY_SHARED_HANDLED, true)
        sharedTab = if (uris.isNotEmpty()) {
            lease.model.addToStaging(uris.toList())
            if (text.isNotBlank()) lease.model.realtimeDraft.appendShared(text)
            HomeTab.Relay
        } else {
            lease.model.realtimeDraft.appendShared(text)
            HomeTab.Realtime
        }
    }

    private fun streamOf(intent: Intent): Uri? =
        androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)

    companion object {
        private const val KEY_SHARED_HANDLED = "lsdlite.sharedHandled"
        private const val UI_PREFS = "ferry_ui"
        private const val KEY_DARK = "dark"

        /** 有些应用只在 ClipData 里提供文字。 */
        internal fun sharedText(intent: Intent): String {
            val body = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
            if (body.isNotBlank()) return body
            val clip = intent.clipData ?: return ""
            return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).text?.toString() }
                .filter { it.isNotBlank() }.joinToString("\n")
        }
    }
}

/** 底部四个标签。 */
enum class HomeTab(val label: String, val icon: ImageVector) {
    Send("传文件", Icons.AutoMirrored.Outlined.Send),
    Realtime("实时", Icons.Outlined.ChatBubbleOutline),
    Relay("中转站", Icons.Outlined.Inbox),
    Channel("通道", Icons.Outlined.WifiTethering),
}

@Composable
internal fun FerryHomeScaffold(
    state: UiState,
    dark: Boolean,
    currentTab: HomeTab,
    remotePage: RemotePage?,
    snackbar: SnackbarHostState,
    onToggleReceive: () -> Unit,
    onToggleDark: () -> Unit,
    onSettings: () -> Unit,
    onSelect: (HomeTab) -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val c = Ferry.colors
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val toastExtraBottom = with(density) {
        (imeBottomPx - navBottomPx - 64.dp.roundToPx()).coerceAtLeast(0).toDp()
    } + if (currentTab == HomeTab.Realtime) 108.dp else 14.dp
    Scaffold(
        containerColor = c.bg,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, bottom = toastExtraBottom),
                contentAlignment = Alignment.Center,
            ) {
                SnackbarHost(snackbar) { data ->
                    FerryCapsuleToast(text = data.visuals.message)
                }
            }
        },
        topBar = {
            TopBar(
                state = state,
                dark = dark,
                onToggleReceive = onToggleReceive,
                onToggleDark = onToggleDark,
                onSettings = onSettings,
            )
        },
        bottomBar = {
            BottomNav(
                current = when (remotePage) {
                    null -> currentTab
                    RemotePage.SHARE, RemotePage.TASKS -> HomeTab.Send
                    else -> HomeTab.Channel
                },
                realtimeBadge = state.realtimeUnread,
                relayBadge = state.staged.size,
                onSelect = onSelect,
            )
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding),
        ) {
            content()
        }
    }
}

private class TabEntry(var tab: HomeTab) {
    var slide = Animatable(0f)
}

/** Keep only the new page. A second tap during entry inherits the current
 * offset and clock instead of restarting, stacking or delaying page changes. */
@Composable
internal fun FerryTabContent(currentTab: HomeTab, content: @Composable (HomeTab) -> Unit) {
    val entry = remember { TabEntry(currentTab) }
    val reduced = ferryReducedMotion()
    val slide = remember(currentTab, reduced) {
        when {
            reduced -> Animatable(0f)
            entry.tab == currentTab || entry.slide.value != 0f -> entry.slide
            else -> Animatable(if (currentTab.ordinal > entry.tab.ordinal) 1f / 12 else -1f / 12)
        }
    }
    SideEffect {
        entry.tab = currentTab
        entry.slide = slide
    }
    LaunchedEffect(slide) {
        if (slide.value != 0f) slide.animateTo(0f, tween(220))
    }
    Box(Modifier.fillMaxSize().clipToBounds()) {
        Box(Modifier.fillMaxSize().graphicsLayer { translationX = size.width * slide.value }) {
            key(currentTab) { content(currentTab) }
        }
    }
}

@Composable
private fun AppScreen(
    dark: Boolean,
    onToggleDark: () -> Unit,
    vm: MainViewModel,
    sharedTab: HomeTab?,
    onShareShown: () -> Unit,
) {
    val pinRequest by vm.pinPrompt.request.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val migrate = rememberMigrationAction(vm.migration)
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentTab by rememberSaveable { mutableStateOf(HomeTab.Send) }
    var showSettings by remember { mutableStateOf(false) }
    var manageQueue by remember { mutableStateOf(false) }
    var showSendText by remember { mutableStateOf(false) }
    var showAllPending by remember { mutableStateOf(false) }
    var showWebShare by remember { mutableStateOf(false) }
    var pendingLocalShare by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var stagedSelection by remember { mutableStateOf<StagedFile?>(null) }
    val sendPrefs = remember(context) { com.lsdlite.prefs.SettingsStore(context) }
    var fileRequest by remember { mutableStateOf<FileSendRequest?>(null) }
    var renameRoute by remember { mutableStateOf<SendTarget?>(null) }
    var renameVersion by remember { mutableIntStateOf(0) }
    var remoteStack by remember { mutableStateOf<List<RemotePage>>(emptyList()) }
    val remotePage = remoteStack.lastOrNull()
    var pendingClipboardText by remember { mutableStateOf<String?>(null) }
    var pendingSource by remember { mutableStateOf(MessageSource.CLIPBOARD) }
    var replaceImage by remember { mutableStateOf<RealtimeDraftImage?>(null) }
    var manualIpOpen by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current

    LaunchedEffect(Unit) {
        vm.maybeAutoStartReceiving()
    }

    var explainBefore by remember { mutableStateOf<RemotePage?>(null) }
    fun openRemote(page: RemotePage) {
        if (!sendPrefs.explainedRemote && page != RemotePage.TASKS && page != RemotePage.SHARE) {
            explainBefore = page
            return
        }
        vm.remote.clearError()
        if (remoteStack.lastOrNull() != page) remoteStack = remoteStack + page
    }
    fun closeRemote() {
        if (remoteStack.isNotEmpty()) remoteStack = remoteStack.dropLast(1)
        vm.remote.clearError()
    }
    explainBefore?.let { requested ->
        com.lsdlite.ui.RemoteFirstUse({ explainBefore = null }) {
            sendPrefs.explainedRemote = true
            explainBefore = null
            openRemote(requested)
        }
    }
    fun openClipboardSender() {
        runCatching {
            val item = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                ?.takeIf { it.itemCount > 0 }?.getItemAt(0)
            val uri = item?.uri
            when {
                uri != null && context.contentResolver.getType(uri)?.startsWith("image/") == true -> scope.launch {
                    val image = withContext(Dispatchers.IO) { readDraftImageMeta(context, uri) }
                        .copy(source = MessageSource.CLIPBOARD)
                    if (vm.realtimeDraft.image != null) replaceImage = image
                    else {
                        vm.realtimeDraft.image = image
                        currentTab = HomeTab.Realtime
                    }
                }
                !item?.text.isNullOrBlank() -> {
                    if (PrivateText.detected(item?.text.toString())) {
                        vm.showMessage(PrivateText.CLIP_HINT)
                        return
                    }
                    pendingSource = MessageSource.CLIPBOARD
                    pendingClipboardText = item?.text.toString()
                }
                else -> vm.showMessage("剪贴板里没有可用的文字或图片")
            }
        }.onFailure { vm.showMessage("暂时无法读取剪贴板") }
    }

    fun dispatchPaired(
        target: SendTarget.Remote, text: String, image: RealtimeDraftImage?, source: MessageSource,
        saved: () -> Unit = {},
    ) {
        val peer = vm.remote.state.value.find(target.key)
        if (peer == null || (target.lan != null && !peer.matches(target.lan))) {
            vm.showMessage("原设备绑定已变化，请重新选择")
            return
        }
        if (vm.state.value.busy) {
            vm.showMessage("正在处理其他发送，请稍后重试")
            return
        }
        if (target.lan != null) {
            vm.withPairedRoute(peer, target.lan) { lan ->
                when {
                    lan == null -> dispatchPaired(target.copy(lan = null), text, image, source, saved)
                    image == null -> { vm.sendClipboardToDevice(text, lan); saved() }
                    else -> { vm.sendRealtimeImageToDevice(image.uri, image.name, text, lan); saved() }
                }
            }
        } else {
            val picked = image?.let { PickedFile(it.uri, it.size, it.name) }
            vm.sendRemote(peer, listOfNotNull(picked), text, image != null, source = source, saved = saved)
        }
    }

    fun dispatchClipboard(text: String, target: SendTarget) {
        when (target) {
            is SendTarget.Remote -> dispatchPaired(target, text, null, MessageSource.REALTIME)
            is SendTarget.Lan -> vm.sendClipboardToDevice(text, target.device)
            is SendTarget.Fav ->
                if (target.online != null) vm.sendClipboardToDevice(text, target.online)
                else vm.sendClipboardToFavorite(text, target.fav)
            is SendTarget.Bt -> vm.sendClipboardToBluetooth(text, target.key)
        }
    }

    fun dispatchRealtimeImage(uri: Uri, name: String, caption: String, target: SendTarget) {
        when (target) {
            is SendTarget.Remote -> dispatchPaired(target, caption, RealtimeDraftImage(uri, name, -1), MessageSource.REALTIME)
            is SendTarget.Lan -> vm.sendRealtimeImageToDevice(uri, name, caption, target.device)
            is SendTarget.Fav ->
                if (target.online != null) vm.sendRealtimeImageToDevice(uri, name, caption, target.online)
                else vm.showMessage("请先等待 ${target.fav.label} 上线再发送图片")
            is SendTarget.Bt -> vm.sendRealtimeImageToBluetooth(uri, name, caption, target.name, target.key)
        }
    }
    // 正在重命名哪一台（null = 没打开改名框）
    var renaming by remember { mutableStateOf<Favorite?>(null) }
    // 还没选文件就点了电脑：记下目标，选完文件后自动发过去。
    var pendingTarget by remember { mutableStateOf<SendTarget?>(null) }
    // 点过「返回」、还没到第二次的时间点（毫秒）。0 表示当前不在待退出状态。
    var exitArmedAt by remember { mutableLongStateOf(0L) }

    fun submitFile(request: FileSendRequest, queue: Boolean) {
        fileRequest = null
        val snapshot = request.files
        val current = vm.state.value
        val staged = request.staged
        if (current.busy || snapshot.isEmpty()) return
        if ((staged == null && current.files != snapshot) || (staged != null && staged !in current.staged)) {
            vm.showMessage("选中的内容已改变，请重新选择")
            return
        }
        // 选文件或确认期间可能断开、换机、解绑。不能把原来的确认应用到新目标。
        val target = buildTargets(current).firstOrNull {
            it.key == request.target.key && it.recipient.key == request.target.recipient.key && it.line == request.target.line
        }
        if (target == null || (!queue && !target.available)) {
            vm.showMessage("设备或线路已改变，请重新选择")
            return
        }
        val saved = {
            if (staged == null && vm.state.value.files == snapshot) vm.clearFiles()
        }
        when {
            queue -> vm.enqueue(target.recipient, snapshot, "", false, saved)
            target is SendTarget.Remote -> {
                if (target.lan != null) vm.sendPairedLocal(target.peer, target.lan, snapshot, saved)
                else vm.sendRemote(target.peer, snapshot, saved = saved)
            }
            target is SendTarget.Bt -> if (staged != null) vm.sendStagedByBluetooth(staged, target.key)
                else vm.sendViaBluetooth(target.key)
            else -> {
                val device = if (target is SendTarget.Lan) target.device else (target as SendTarget.Fav).online ?: return
                if (staged != null) vm.sendStaged(listOf(staged), device) else vm.send(device)
            }
        }
    }

    fun dispatch(target: SendTarget, staged: StagedFile? = null) {
        val files = if (staged != null) StagingStore.toPickedFiles(listOf(staged)) else vm.state.value.files.toList()
        val request = FileSendRequest(target, files, staged)
        if (target.available && sendPrefs.directSend(target.line)) submitFile(request, false)
        else fileRequest = request
    }

    val importShared = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            vm.addToStaging(uris)
            currentTab = HomeTab.Relay
        }
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = pendingTarget
        val share = pendingLocalShare
        pendingLocalShare = false
        pendingTarget = null
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        vm.addFiles(uris) {
            if (share) showWebShare = true else if (target != null) dispatch(target)
        }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        vm.addFolder(uri)
    }
    val pickSaveDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        // 用户点取消回传 uri = null。以前这里直接把 null 交给 setSaveTree(null)，
        // 等于把已经选好的保存目录清掉了 —— 用户以为「改一下」，结果目录没了。
        // 只有真的选到目录才改。
        if (uri != null) vm.setSaveTree(uri)
    }
    val pickRealtimeSaveDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.setRealtimeSaveTree(uri)
    }
    val askNotification = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // 用户不给通知权限也照常开接收，只是提醒弱一些。
        if (!granted) vm.showMessage("没有通知权限，接收请求只能在本页面里确认")
        if (!vm.state.value.receiving) vm.startReceiving()
    }

    fun enableReceiving() {
        val needsPermission = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            vm.markNotificationsPrompted()
            askNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            vm.startReceiving()
        }
    }

    fun setReceiving(on: Boolean) {
        if (on) enableReceiving() else vm.stopReceiving()
    }

    // ---- 蓝牙权限请求 ----
    // Android 12+ 要运行时授权。用户拒绝的话蓝牙开关打不开，WiFi 那条路不受影响。
    val askBtPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.all { it }) {
            vm.enableBluetooth()
        } else {
            vm.onBtPermissionDenied()
            vm.showMessage("没有蓝牙权限，可在「通道」页再次开启；WiFi 传输不受影响")
        }
    }

    // 首次启动统一发起权限申请，避免蓝牙和通知两个 launcher 互相打断。
    val askStartupPermissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.POST_NOTIFICATIONS] == false) {
            vm.showMessage("未允许通知，接收请求请在 Ferry 内确认")
        }
        if (results.containsKey(Manifest.permission.BLUETOOTH_CONNECT)) {
            if (BtController.hasConnectPermission()) vm.enableBluetooth() else vm.onBtPermissionDenied()
        }
    }
    LaunchedEffect(Unit) {
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= 33 && vm.shouldRequestReceiveNotifications() &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                vm.markNotificationsPrompted()
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (vm.shouldAutoRequestBtPermission()) {
                vm.markBtPermissionAutoPrompted()
                addAll(BtController.requiredPermissions().toList())
            }
        }
        if (permissions.isNotEmpty()) askStartupPermissions.launch(permissions.toTypedArray())
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, currentTab) {
        if (currentTab == HomeTab.Realtime) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                vm.watchRealtimeDevices()
            }
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.remote.visible(lifecycleOwner, true)
            try {
                vm.onAppResumed()
                vm.watchForegroundLan()
            } finally {
                vm.remote.visible(lifecycleOwner, false)
            }
        }
    }

    fun toggleBluetooth(on: Boolean) {
        if (!on) {
            vm.disableBluetooth()
            return
        }
        if (BtController.hasConnectPermission()) {
            vm.enableBluetooth()
        } else {
            askBtPermission.launch(BtController.requiredPermissions())
        }
    }

    fun onTarget(target: SendTarget) {
        if (target is SendTarget.Bt && !target.connected) {
            // 蓝牙是电脑主动连手机：这里只能把手机这边的通道打开。
            if (!state.btLink.enabled) {
                toggleBluetooth(true)
                vm.showMessage("已开启蓝牙通道，请在电脑端 Ferry 发起蓝牙连接")
            } else if (!state.btLink.adapterOn) {
                vm.showMessage("请先在手机系统设置或下拉栏打开蓝牙")
            } else {
                vm.showMessage("等待 " + target.name + " 通过蓝牙连入手机")
            }
            return
        }
        if (state.files.isEmpty()) {
            pendingTarget = target
            pickFiles.launch(arrayOf("*/*"))
        } else {
            dispatch(target)
        }
    }

    fun onLongPressTarget(target: SendTarget) {
        when (target) {
            is SendTarget.Remote -> Unit
            is SendTarget.Fav -> renaming = target.fav
            is SendTarget.Lan -> vm.rememberFavorite(target.device)
            is SendTarget.Bt -> renameRoute = target
        }
    }

    var toastJob by remember { mutableStateOf<Job?>(null) }
    fun showCapsuleToast(text: String) {
        toastJob?.cancel()
        toastJob = scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val showJob = launch {
                snackbar.showSnackbar(text, duration = SnackbarDuration.Indefinite)
            }
            delay(1900)
            snackbar.currentSnackbarData?.dismiss()
            showJob.cancel()
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            showCapsuleToast(it)
            vm.showMessage(null)
        }
    }

    LaunchedEffect(sharedTab) {
        if (sharedTab != null) {
            remoteStack = emptyList()
            currentTab = sharedTab
            onShareShown()
        }
    }

    // ---- 连按两次返回才退出 ----
    //
    // 这个 App 没有二级页面，按一下返回就是直接退出应用：从别的 App「分享」
    // 进来收完文件、刚点完发送、想清掉底部提示，手一抖整个界面就没了。
    // 所以拦一层，按第一次只提示、按第二次（2.5 秒内）才真退。
    //
    // 有弹窗浮在顶层时不接管（enabled = false）——那时候返回键的语义是
    // 「关掉这个框」，截走会让人以为点了没反应。
    LaunchedEffect(exitArmedAt) {
        if (exitArmedAt > 0L) {
            delay(2500)
            exitArmedAt = 0L
        }
    }
    val btReceiveDialog = state.btTransfer?.takeIf { it.direction == BtTransfer.Direction.RECEIVE }
    val dialogOpen = pinRequest != null || state.incoming != null || state.receive != null || btReceiveDialog != null ||
        state.btIncoming != null || pendingClipboardText != null || manageQueue || replaceImage != null ||
        showSettings || showSendText || showAllPending || showWebShare || renaming != null ||
        remotePage != null || explainBefore != null || fileRequest != null || renameRoute != null || showHistory || stagedSelection != null
    BackHandler(enabled = !dialogOpen) {
        if (currentTab != HomeTab.Send) {
            currentTab = HomeTab.Send
            return@BackHandler
        }
        val now = System.currentTimeMillis()
        if (exitArmedAt > 0L && now - exitArmedAt < 2500) {
            exitArmedAt = 0L
            (context as? Activity)?.finish()
        } else {
            exitArmedAt = now
            showCapsuleToast("再按一次返回键退出")
        }
    }

    FerryHomeScaffold(
        state = state,
        dark = dark,
        currentTab = currentTab,
        remotePage = remotePage,
        snackbar = snackbar,
        onToggleReceive = { setReceiving(!state.receiving) },
        onToggleDark = onToggleDark,
        onSettings = { showSettings = true },
        onSelect = { remoteStack = emptyList(); currentTab = it },
    ) {
        if (remotePage != null) {
            RemotePanel(state, vm, remotePage, ::openRemote, ::closeRemote,
                nameOf = remember(renameVersion) { { peer -> SendTarget.Remote(peer, peer.online).label(sendPrefs) } },
                rename = { peer -> renameRoute = SendTarget.Remote(peer, peer.online) }) {
                if (state.files.none { it.clipboardText == null }) {
                    pendingLocalShare = true
                    pickFiles.launch(arrayOf("*/*"))
                } else showWebShare = true
            }
        } else FerryTabContent(currentTab) { tab ->
            when (tab) {
                HomeTab.Send -> SendTab(
                    state = state,
                    manualIpOpen = manualIpOpen,
                    onToggleManualIp = { manualIpOpen = !manualIpOpen },
                    onConnectIp = { vm.addManually(it) },
                    onPickFiles = { pickFiles.launch(arrayOf("*/*")) },
                    onPickFolder = { pickFolder.launch(null) },
                    onSendText = { showSendText = true },
                    onRemoveFile = { vm.removeFile(it) },
                    onClearFiles = { vm.clearFiles() },
                    onShowAll = { showAllPending = true },
                    onRescan = { vm.rescan() },
                    onTarget = { onTarget(it) },
                    onLongPressTarget = { onLongPressTarget(it) },
                    onCancelLan = { vm.cancelTransfer() },
                    onDismissLan = { vm.clearTransfer() },
                    onCancelBt = { vm.cancelBtTransfer() },
                    onDismissBt = { vm.clearBtTransfer() },
                    onForgetOffline = { vm.forgetOfflineFavorites() },
                    onWebShare = { openRemote(RemotePage.SHARE) },
                    remoteTasks = { RemoteTasks(state, vm.remote, ::openRemote, compact = true) },
                    receipts = { RecentReceipts(state, vm.remote, ::openRemote) { showHistory = true } },
                    targetName = remember(renameVersion) { { target -> target.label(sendPrefs) } },
                )
                HomeTab.Realtime -> RealtimeTab(
                    state = state,
                    draft = vm.realtimeDraft,
                    visible = currentTab == HomeTab.Realtime && !dialogOpen,
                    onSendText = { txt, target -> dispatchClipboard(txt, target) },
                    onSendImage = { uri, name, caption, target -> dispatchRealtimeImage(uri, name, caption, target) },
                    onRemoteMessage = { target, body, image, saved ->
                        dispatchPaired(target, body, image, image?.source ?: MessageSource.REALTIME, saved)
                    },
                    onRemoteTasks = { openRemote(RemotePage.TASKS) },
                    onResend = { msg, target ->
                        when (target) {
                            is SendTarget.Remote -> vm.resendRemote(target.peer, msg, target.lan)
                            is SendTarget.Lan -> vm.resendRealtimeMessage(msg, target.device, null)
                            is SendTarget.Fav -> vm.resendRealtimeMessage(msg, target.online, null)
                            is SendTarget.Bt -> vm.resendRealtimeMessage(msg, null, target.name, target.key)
                        }
                    },
                    onCopy = { vm.copyRealtimeMessage(it) },
                    onSaveMd = { vm.saveRealtimeMarkdownToDefault(it) },
                    onSaveImage = { vm.saveRealtimeImageToDownloads(it) },
                    onSaveMdToUri = { text, uri -> vm.saveRealtimeMarkdownToUri(text, uri) },
                    onSaveImageToUri = { msg, uri -> vm.saveRealtimeImageToUri(msg, uri) },
                    onOpenUrl = { url ->
                        runCatching { uriHandler.openUri(url) }
                            .onFailure { vm.showMessage("打不开这个链接") }
                    },
                    onDelete = { vm.deleteRealtimeMessage(it) },
                    onClearAll = { vm.clearRealtimeMessages() },
                    onToggleAutoCopy = { vm.setRealtimeAutoCopy(it) },
                    onSelectTarget = { vm.setRealtimeManualTarget(it) },
                    onEnterRealtime = { vm.probeRealtimeChannelQuietly() },
                    onMessage = { vm.showMessage(it) },
                )
                HomeTab.Relay -> RelayTab(
                    state = state,
                    onRemove = { vm.removeStaged(it) },
                    onClear = { vm.clearStaging() },
                    onBringToQueue = {
                        vm.stageToQueue()
                        currentTab = HomeTab.Send
                    },
                    onSendOne = { stagedSelection = it },
                )
                HomeTab.Channel -> ChannelTab(
                    state = state,
                    onToggleReceive = { setReceiving(it) },
                    onToggleBt = { toggleBluetooth(it) },
                    onDisconnectBt = { vm.disconnectBluetooth() },
                    onRefreshBt = { vm.refreshBluetooth() },
                    onHistory = { showHistory = true },
                )
            }
        }
        val toastMsg = state.realtimeToast
        if (currentTab != HomeTab.Realtime && remotePage == null && toastMsg != null) {
            RealtimeIncomingToast(
                msg = toastMsg,
                onCopy = {
                    vm.copyRealtimeMessage(toastMsg)
                    vm.dismissRealtimeToast()
                },
                onOpen = {
                    vm.dismissRealtimeToast()
                    currentTab = HomeTab.Realtime
                },
                onDismiss = { vm.dismissRealtimeToast() },
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }

    // ---- 网页链接分享（面对面临时热点 + 双二维码 / 电脑直连）----
    if (showWebShare && state.files.any { it.clipboardText == null }) {
        WebShareScreen(
            files = state.files.filter { it.clipboardText == null },
            onToast = { showCapsuleToast(it) },
            onClose = { showWebShare = false },
        )
    }
    if (showHistory) ReceiveHistorySheet { showHistory = false }
    stagedSelection?.let { staged ->
        StagedDestination(staged, state, { stagedSelection = null }) { target ->
            stagedSelection = null
            if (staged !in vm.state.value.staged) {
                vm.showMessage("暂存副本已移除，请重新选择")
            } else {
                currentTab = HomeTab.Send
                dispatch(target, staged)
            }
        }
    }
    fileRequest?.let { request ->
        RemoteSendDialog(request.target, request.target.label(sendPrefs), request.files,
            state.busy, { fileRequest = null }) { queue -> submitFile(request, queue) }
    }
    renameRoute?.let { target ->
        RenameFavoriteDialog(
            initial = target.label(sendPrefs), address = target.recipient.channel,
            isCustom = sendPrefs.peerLabel(target.key).isNotEmpty(), heading = "修改线路名称",
            onDismiss = { renameRoute = null },
            onConfirm = { name ->
                sendPrefs.renamePeer(target.key, name)
                renameVersion++
                renameRoute = null
            }, onForget = null,
        )
    }
    RemoteReceivePrompt(state, vm.remote, allow = !dialogOpen)

    // 当前发送请求需要接收端的 PIN。
    pinRequest?.let { prompt ->
        var pin by remember(prompt) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { prompt.answer(null) },
            containerColor = Ferry.colors.surface,
            title = { Text("输入 ${prompt.alias} 的接收 PIN", color = Ferry.colors.text) },
            text = {
                OutlinedTextField(
                    value = pin, onValueChange = { pin = it }, singleLine = true,
                    label = { Text(if (prompt.invalid) "PIN 不正确，请重试" else "接收 PIN") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    isError = prompt.invalid, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
                        imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onDone = { if (pin.isNotBlank()) prompt.answer(pin) },
                    ),
                )
            },
            confirmButton = { TextButton(enabled = pin.isNotBlank(), onClick = { prompt.answer(pin) }) { Text("确认发送") } },
            dismissButton = { TextButton(onClick = { prompt.answer(null) }) { Text("取消") } },
        )
    }

    state.incoming?.let { req ->
        IncomingDialog(req, onAccept = { vm.acceptIncoming() }, onReject = { vm.rejectIncoming() })
    }

    // ---- 接收进度 ----
    state.receive?.let { p ->
        ReceiveDialog(p, onDismiss = { vm.clearReceive() })
    }

    // ---- 蓝牙接收进度（发送进度在「传文件」页内联显示）----
    btReceiveDialog?.let { t ->
        BtTransferDialog(
            t = t,
            onDismiss = { vm.clearBtTransfer() },
            onCancel = { vm.cancelBtTransfer() },
        )
    }

    // ---- 电脑通过蓝牙想发文件 ----
    state.btIncoming?.let { req ->
        BtIncomingDialog(
            req = req,
            onAccept = { vm.acceptBtIncoming() },
            onReject = { vm.rejectBtIncoming() },
        )
    }

    if (manageQueue) com.lsdlite.ui.OutgoingSheet(vm, state, emptyList(),
        onSaved = { manageQueue = false }, onDismiss = { manageQueue = false })
    if (showSettings) {
        SettingsSheet(
            onRemote = { showSettings = false; openRemote(RemotePage.HOME) },
            onPair = { showSettings = false; openRemote(RemotePage.MANAGE) },
            onAskFolder = vm.remote::setAskFolder,
            onTraffic = { showSettings = false; openRemote(RemotePage.TRAFFIC) },
            onQueue = { showSettings = false; manageQueue = true },
            onTheme = onToggleDark,
            onRemoteReceive = { line, value -> vm.remote.setAccept(value, line) },
            state = state,
            onMigrate = migrate,
            onDismiss = { showSettings = false },
            onSave = { alias, _ ->
                if (alias.isNotEmpty() && alias != state.alias) vm.setAlias(alias)
                showSettings = false
            },
            // 开关改了就立刻存，不等「保存设置」——
            // 之前只有点保存按钮才写盘，用户滑走关掉弹窗就丢了。
            onAutoAccept = { vm.setAutoAccept(it) },
            onAutoStartReceive = { enabled ->
                vm.setAutoStartReceive(enabled)
                if (enabled && Build.VERSION.SDK_INT >= 33 && vm.shouldRequestReceiveNotifications() &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    vm.markNotificationsPrompted()
                    askNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onPickDir = { pickSaveDir.launch(null) },
            onClearDir = { vm.setSaveTree(null) },
            onRealtimeUseDefaultDir = { vm.setRealtimeUseDefaultDir(it) },
            onPickRealtimeDir = { pickRealtimeSaveDir.launch(null) },
            onClearRealtimeDir = { vm.setRealtimeSaveTree(null) },
        )
    }

    if (showSendText) {
        SendTextSheet(
            onDismiss = { showSendText = false },
            onDirect = { pendingSource = MessageSource.TYPED; pendingClipboardText = it; showSendText = false },
            onAdd = {
                vm.addText(it)
                showSendText = false
            },
        )
    }

    if (showAllPending) {
        val locked = state.busy || state.transfer?.let { !it.done && !it.failed } == true
        AllPendingSheet(
            files = state.files,
            totalBytes = state.totalBytes,
            locked = locked,
            onDismiss = { showAllPending = false },
            onRemove = { vm.removeFile(it) },
            onClear = { vm.clearFiles() },
            onPickFiles = { pickFiles.launch(arrayOf("*/*")) },
            onPickFolder = { pickFolder.launch(null) },
            onSendText = { showSendText = true },
            onClipboard = {
                showAllPending = false
                openClipboardSender()
            },
        )
    }

    replaceImage?.let { image ->
        RemoteConfirm("替换实时草稿中的图片？", "将使用剪贴板图片，已输入的文字会保留。", "替换图片",
            { replaceImage = null }) {
            vm.realtimeDraft.image = image
            currentTab = HomeTab.Realtime
        }
    }

    // ---- 发送输入的文字或纯文字剪贴板 ----
    pendingClipboardText?.let { clipText ->
        val source = pendingSource
        ClipboardSendSheet(
            text = clipText,
            targets = buildTargets(state),
            typed = source == MessageSource.TYPED,
            onDismiss = { pendingClipboardText = null },
            onSendNow = { target ->
                if (target is SendTarget.Remote) dispatchPaired(target, clipText, null, source) {
                    if (pendingClipboardText == clipText && pendingSource == source) pendingClipboardText = null
                } else {
                    pendingClipboardText = null
                    dispatchClipboard(clipText, target)
                }
            },
            onAddToQueue = {
                pendingClipboardText = null
                vm.addClipboardToQueue(clipText, source)
            },
        )
    }

    // 收到对方发来的「实时」消息已改为角标 + 非阻塞顶部提醒条（见 RealtimeIncomingToast）

    // ---- 重命名 / 移除常用电脑 ----
    renaming?.let { target ->
        RenameFavoriteDialog(
            initial = target.label,
            address = target.address,
            isCustom = target.custom,
            onDismiss = { renaming = null },
            onConfirm = { newName ->
                vm.renameFavorite(target, newName)
                renaming = null
            },
            onForget = {
                vm.forgetFavorite(target)
                renaming = null
            },
        )
    }
}

// ---------------------------------------------------------------- 顶部栏

@Composable
internal fun TopBar(
    state: UiState,
    dark: Boolean,
    onToggleReceive: () -> Unit,
    onToggleDark: () -> Unit,
    onSettings: () -> Unit,
) {
    val c = Ferry.colors
    Row(
        Modifier
            .fillMaxWidth()
            .background(c.bg)
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // ---- 本机身份胶囊：点一下切换接收状态 ----
        Box(Modifier.weight(1f)) { Row(
            Modifier
                .widthIn(max = 280.dp)
                .clip(CircleShape)
                .background(c.surface)
                .border(1.dp, c.border, CircleShape)
                .clickable(onClick = onToggleReceive)
                .padding(start = 5.dp, end = 16.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(36.dp)) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(c.accentSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        state.alias.trim().take(1).uppercase().ifEmpty { "F" },
                        color = c.onAccentSoft,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Box(Modifier.align(Alignment.BottomEnd)) {
                    StatusDot(color = if (state.receiving) c.wifi else c.text3, ring = c.surface, size = 12.dp)
                }
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        state.alias,
                        color = c.text,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        if (state.receiving) " · 接收中" else " · 仅发送",
                        color = if (state.receiving) c.wifi else c.text3,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
                Text(
                    state.networkLabel,
                    color = c.text3,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
        }
        Spacer(Modifier.width(12.dp))
        CircleIconButton(
            icon = if (dark) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
            contentDescription = if (dark) "切换到浅色" else "切换到深色",
            onClick = onToggleDark,
        )
        Spacer(Modifier.width(8.dp))
        CircleIconButton(
            icon = Icons.Outlined.Settings,
            contentDescription = "设置",
            onClick = onSettings,
        )
    }
}

/** Ferry 专属「青黛森林绿」悬浮胶囊轻提示（双端同款紧凑居中圆角药丸）。 */
@Composable
private fun FerryCapsuleToast(text: String) {
    val c = Ferry.colors
    val bg = if (c.isDark) Color(0xF5223830) else Color(0xF51F352D)
    val borderColor = if (c.isDark) Color(0x2EFFFFFF) else Color(0x20FFFFFF)
    val dotColor = when {
        listOf("失败", "错误", "是空", "为空", "丢失", "连不上", "打不开", "超过", "无法", "没有", "不存在").any { text.contains(it) } ->
            Color(0xFFF87171)
        listOf("正在", "请先", "等待", "较慢").any { text.contains(it) } ->
            Color(0xFFFBBF24)
        else ->
            Color(0xFF4CE0A3)
    }

    Row(
        Modifier
            .widthIn(max = 320.dp)
            .shadow(
                elevation = 10.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = 0.28f),
                spotColor = Color.Black.copy(alpha = 0.28f),
            )
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, borderColor, CircleShape)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            color = Color(0xFFF1F7F4),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------- 底部导航

@Composable
internal fun BottomNav(
    current: HomeTab,
    realtimeBadge: Int,
    relayBadge: Int,
    onSelect: (HomeTab) -> Unit,
) {
    val c = Ferry.colors
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.surface)
            // targetSdk 36 强制 edge-to-edge，不加这行底部标签会被手势条压住。
            .navigationBarsPadding(),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.border))

        // 流体滑块胶囊：选中底做成一块会滑动的胶囊，而不是每个 Tab 各自硬切。
        // 外层不用 clip + clickable —— 那会触发 Material 默认的灰黑 ripple，
        // 铺满整块圆角区域（原来的问题）。
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(64.dp)
                .padding(horizontal = 8.dp),
        ) {
            val tabWidth = maxWidth / HomeTab.entries.size
            val capsuleW = minOf(56.dp, tabWidth)
            val capsuleH = 30.dp
            val gap = 3.dp
            val labelH = 16.dp

            // 胶囊垂直位置 = 图标区顶部。Tab 的 Column 在 64dp 内垂直居中，
            // 内容总高 = 胶囊高 + 间隙 + 固定文字区高，
            // 所以图标区顶部 = (64 - 30 - 3 - 16) / 2 = 7.5dp，
            // 与胶囊 y 一致，浅色 / 深色同一套布局下位置完全相同。
            val capsuleTop = (64.dp - capsuleH - gap - labelH) / 2f

            val inset = (tabWidth - capsuleW) / 2f
            val targetX = tabWidth * current.ordinal + inset
            val slideX by ferrySlide(
                targetValue = targetX,
                animationSpec = spring(
                    dampingRatio = 0.72f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                label = "navCapsuleSlide",
            )

            // 滑动胶囊：背景层，画在所有 Tab 的图标下面。
            Box(
                Modifier
                    .offset(x = slideX.coerceIn(inset, maxWidth - capsuleW - inset), y = capsuleTop)
                    .size(width = capsuleW, height = capsuleH)
                    .clip(CircleShape)
                    .background(c.accentSoft),
            )

            Row(Modifier.fillMaxSize()) {
                HomeTab.entries.forEach { tab ->
                    Box(Modifier.weight(1f).fillMaxSize()) {
                        NavItem(
                            tab = tab,
                            active = tab == current,
                            badge = when (tab) {
                                HomeTab.Realtime -> realtimeBadge
                                HomeTab.Relay -> relayBadge
                                else -> 0
                            },
                            onClick = { onSelect(tab) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 底部导航的单个 Tab。
 *
 * 按压反馈用 graphicsLayer 缩放（0.92 → 1），**不用** Material ripple：
 * 外层 clickable 传 indication = null，所以点击时不会出现灰黑圆角蒙层。
 * 图标 / 文字颜色用 ferryInk 平滑过渡；选中切换时图标做
 * 1.08 → 1 的短弹簧回弹。
 */
@Composable
private fun NavItem(
    tab: HomeTab,
    active: Boolean,
    badge: Int,
    onClick: () -> Unit,
) {
    val c = Ferry.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    // 按下 0.92 → 松开 1
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "navPressScale",
    )

    // 选中态切换时的轻微弹性缩放（1.08 → 1）。
    val bounce = remember { Animatable(1f) }
    var firstRun by remember { mutableStateOf(true) }
    LaunchedEffect(active) {
        if (firstRun) {
            firstRun = false
            return@LaunchedEffect
        }
        if (active && coroutineContext[androidx.compose.ui.MotionDurationScale]?.scaleFactor != 0f) {
            bounce.snapTo(1.08f)
            bounce.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessLow,
                ),
            )
        } else {
            bounce.snapTo(1f)
        }
    }

    val iconColor by ferryInk(
        targetValue = if (active) c.onAccentSoft else c.text3,
        animationSpec = tween(180),
        label = "navIconColor",
    )
    val labelColor by ferryInk(
        targetValue = if (active) c.accent else c.text3,
        animationSpec = tween(180),
        label = "navLabelColor",
    )

    Column(
        Modifier
            .fillMaxSize()
            .ferryChoice(active, RoundedCornerShape(16.dp), Role.Tab, interaction, onClick)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(width = 56.dp, height = 30.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = tab.icon,
                contentDescription = tab.label,
                tint = iconColor,
                modifier = Modifier
                    .size(22.dp)
                    .graphicsLayer {
                        scaleX = bounce.value
                        scaleY = bounce.value
                    },
            )

            if (badge > 0) {
                // 角标跟着自己的图标走，层级高于滑动胶囊，不随胶囊滑移错位。
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 1.dp, end = 8.dp)
                        .heightIn(min = 16.dp)
                        .widthIn(min = 16.dp)
                        .clip(CircleShape)
                        .background(c.accent)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (badge > 99) "99+" else badge.toString(),
                        color = c.onAccent,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        Spacer(Modifier.height(3.dp))

        // 固定文字区高度，保证图标区在 64dp 内的位置恒定 ——
        // 滑动胶囊的 y 偏移（7.5dp）才能和图标中心严格对齐。
        Box(
            Modifier.height(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                tab.label,
                color = labelColor,
                fontSize = 11.5.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            )
        }
    }
}

// ---------------------------------------------------------------- 对话框

@Composable
private fun IncomingDialog(req: IncomingRequest, onAccept: () -> Unit, onReject: () -> Unit) {
    val c = Ferry.colors
    AlertDialog(
        onDismissRequest = { },
        containerColor = c.surface,
        shape = RoundedCornerShape(24.dp),
        title = { Text(req.senderAlias + " 想发文件给你", fontWeight = FontWeight.Bold, fontSize = 18.sp) },
        text = {
            Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                Text(
                    req.fileCount.toString() + " 个文件 · " + humanSize(req.totalBytes),
                    color = c.text2,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.height(10.dp))
                req.files.take(30).forEach { f ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            f.fileName,
                            color = c.text,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(humanSize(f.size), color = c.text3, fontSize = 12.sp)
                    }
                }
                if (req.fileCount > 30) {
                    Text("… 还有 " + (req.fileCount - 30) + " 个", color = c.text3, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAccept) { Text("接受", color = c.accent, fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onReject) { Text("拒绝", color = c.text2) }
        },
    )
}

@Composable
private fun ReceiveDialog(p: ReceiveProgress, onDismiss: () -> Unit) {
    val c = Ferry.colors
    val settled = p.done || p.failed
    AlertDialog(
        onDismissRequest = { if (settled) onDismiss() },
        containerColor = c.surface,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                when {
                    p.failed -> "接收失败"
                    p.done -> "接收完成"
                    else -> "正在接收"
                },
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
            )
        },
        text = {
            Column {
                Text(p.fileName, color = c.text, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(
                    p.senderAlias + " · 第 " + p.currentIndex + " / 共 " + p.fileCount + " 个 · " + p.phase,
                    color = c.text3,
                    fontSize = 12.5.sp,
                )
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator(
                    progress = { p.fraction },
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
                    color = if (p.failed) c.danger else c.accent,
                    trackColor = c.fill,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    humanSize(p.received) + " / " + humanSize(p.total),
                    color = c.text2,
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
                if (p.doneFiles.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("已保存 " + p.doneFiles.size + " 个文件", color = c.text3, fontSize = 12.5.sp)
                }
            }
        },
        confirmButton = {
            if (settled) {
                TextButton(onClick = onDismiss) { Text("好", color = c.accent, fontWeight = FontWeight.Bold) }
            } else {
                TextButton(onClick = onDismiss, enabled = false) { Text("请稍候") }
            }
        },
    )
}

/**
 * 给一台常用电脑改名字，或者把它从常用里移除。
 *
 * - 输入框自动聚焦，改起来最快
 * - 留空 = 恢复自动命名（下次连接时跟随对方的设备名）
 * - 下面显示地址，让用户确认改的是「哪一行」——
 *   同一台电脑可能有多行（不同网络），只改当前这一行
 */
@Composable
private fun RenameFavoriteDialog(
    initial: String,
    address: String,
    isCustom: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    onForget: (() -> Unit)?,
    heading: String = "常用电脑",
) {
    val c = Ferry.colors
    var text by remember { mutableStateOf(initial) }
    val focusRequester = remember { FocusRequester() }
    val changed = text.trim() != initial

    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        shape = RoundedCornerShape(24.dp),
        title = { Text(heading, fontWeight = FontWeight.Bold, fontSize = 18.sp) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    label = { Text("名字") },
                    placeholder = { Text("留空则恢复自动命名") },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = c.accent,
                        focusedLabelColor = c.accent,
                        cursorColor = c.accent,
                        unfocusedBorderColor = c.text3.copy(alpha = 0.4f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
                Spacer(Modifier.height(8.dp))
                Text(address, color = c.text3, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
                if (isCustom) {
                    Spacer(Modifier.height(4.dp))
                    Text("当前是自定义名字 · 清空可以恢复自动命名", color = c.text3, fontSize = 11.5.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }, enabled = changed || isCustom) {
                Text("确定", color = if (changed || isCustom) c.accent else c.text3, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row {
                if (onForget != null) TextButton(onClick = onForget) { Text("移除", color = c.danger) }
                TextButton(onClick = onDismiss) { Text("取消", color = c.text2) }
            }
        },
    )
}
