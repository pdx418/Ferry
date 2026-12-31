package com.lsdlite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.lsdlite.bt.BtLinkState
import com.lsdlite.bt.BtPairedDevice
import com.lsdlite.model.Device
import com.lsdlite.model.Favorite
import com.lsdlite.model.PickedFile
import com.lsdlite.model.StagedFile
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.remote.*
import com.lsdlite.ui.PairContent
import com.lsdlite.ui.OutgoingContent
import com.lsdlite.ui.ProtectRemoteSecrets
import com.lsdlite.ui.RealtimeTab
import com.lsdlite.ui.RemoteBody
import com.lsdlite.ui.RemoteShare
import com.lsdlite.ui.RemoteTaskCard
import com.lsdlite.ui.Deployment
import com.lsdlite.ui.DeploymentDraft
import com.lsdlite.ui.EmqxSettings
import com.lsdlite.ui.Traffic
import com.lsdlite.receive.ClipboardIncoming
import com.lsdlite.ui.AllPendingContent
import com.lsdlite.ui.ChangelogContent
import com.lsdlite.ui.ChannelTab
import com.lsdlite.ui.ClipboardReceiveContent
import com.lsdlite.ui.ClipboardSendContent
import com.lsdlite.ui.Ferry
import com.lsdlite.ui.FerryTheme
import com.lsdlite.ui.RelayTab
import com.lsdlite.ui.SendTab
import com.lsdlite.ui.SendTarget
import com.lsdlite.ui.SettingsContent
import com.lsdlite.ui.buildTargets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 界面截图自检：把几个核心状态画成 PNG，输出到 app/build/snapshots/。
 *
 * 不做像素比对（字体/渲染随环境变），只是让没有真机时也能**看到**实际排版，
 * 排查文字截断、控件挤压、按钮高度不够这一类问题。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w392dp-h850dp-xhdpi")
class UiSnapshotTest {

    private val outDir = File("build/snapshots").apply { mkdirs() }

    private fun snap(name: String, dark: Boolean, content: @Composable () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            FerryTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(Ferry.colors.bg)) { content() }
            }
        }
        repeat(6) { ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS) }
        val root = activity.window.decorView
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File(outDir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        controller.pause().stop().destroy()
    }

    @Composable
    private fun Screen(state: UiState, tab: HomeTab, body: @Composable () -> Unit) {
        Scaffold(
            containerColor = Ferry.colors.bg,
            topBar = { TopBar(state, Ferry.colors.isDark, {}, {}, {}) },
            bottomBar = { BottomNav(tab, state.realtimeUnread, state.staged.size) {} },
        ) { p -> Box(Modifier.padding(p)) { body() } }
    }

    @Composable
    private fun Send(state: UiState, manualIp: Boolean = false) = Screen(state, HomeTab.Send) {
        SendTab(
            state, manualIp, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {},
        )
    }

    private val devices = listOf(
        Device("DESKTOP-TST", "192.168.1.23", 53317, "https", "fp1", "desktop"),
        Device("实验室-工作站-超长名字的电脑", "192.168.1.88", 53317, "https", "fp2", "desktop"),
    )
    private val favorites = listOf(
        Favorite("DESKTOP-TST", "192.168.1.23", 53317, "fp1"),
        Favorite("备用笔记本", "10.15.8.7", 53317, "fp3"),
    )
    private val bt = BtLinkState(
        supported = true,
        enabled = true,
        connected = true,
        peerName = "TST-LAPTOP",
        status = "RFCOMM 已连接",
        pairedComputers = listOf(BtPairedDevice("TST-LAPTOP", "AA:BB:CC:11:22:33"), BtPairedDevice("LAB-PC", "AA:BB:CC:44:55:66")),
    )
    private val base = UiState(
        alias = "tst",
        localIp = "192.168.1.42",
        devices = devices,
        favorites = favorites,
        receiving = true,
        btLink = bt,
        saveLabel = "Download/Ferry",
    )
    private fun file(i: Int, name: String, size: Long) =
        PickedFile(Uri.parse("content://test/$i"), size, name)

    private val files = listOf(
        file(1, "IMG_20261208_183522_HDR_非常长的文件名会被中间省略.jpg", 4_200_000),
        file(2, "毕业论文_终稿_v12.docx", 1_830_000),
        file(3, "presentation.pdf", 12_400_000),
        file(4, "screen-recording.mp4", 88_000_000),
        file(5, "notes.txt", 2_400),
    )

    @Test fun send_empty_light() = snap("01_send_empty_light", false) { Send(base) }

    @Test fun send_empty_dark_manual_ip() = snap("02_send_empty_dark_ip", true) {
        // scanning=true 会让无限旋转动画在 Robolectric 里停不下来，这里只看静态排版。
        Send(base.copy(receiving = false), manualIp = true)
    }

    @Test fun send_files_progress_light() = snap("03_send_files_progress_light", false) {
        Send(
            base.copy(
                files = files,
                busy = true,
                transfer = TransferState("DESKTOP-TST", "presentation.pdf", 41_000_000, 106_432_400, "传输中", 3, 5),
            ),
        )
    }

    @Test fun send_files_dark() = snap("04_send_files_dark", true) { Send(base.copy(files = files)) }

    @Test fun send_no_devices_light() = snap("05_send_no_devices_light", false) {
        Send(base.copy(devices = emptyList(), favorites = emptyList(), btLink = BtLinkState()))
    }

    private val staged = listOf(
        StagedFile("/x/1", "微信图片_20261209.jpg", 820_000, 0),
        StagedFile("/x/2", "QQ截图20261209.png", 310_000, 0),
        StagedFile("/x/3", "会议纪要.pdf", 2_100_000, 0),
    )

    @Test fun relay_light() = snap("06_relay_light", false) {
        val s = base.copy(staged = staged)
        Screen(s, HomeTab.Relay) { RelayTab(s, {}, {}, {}) }
    }

    @Test fun relay_empty_dark() = snap("07_relay_empty_dark", true) {
        Screen(base, HomeTab.Relay) { RelayTab(base, {}, {}, {}) }
    }

    @Test fun channel_light() = snap("08_channel_light", false) {
        val s = base.copy(btDiagnostics = listOf("12:01:02 listen ok", "12:01:09 accepted TST-LAPTOP"))
        Screen(s, HomeTab.Channel) { ChannelTab(s, {}, {}, {}, {}) }
    }

    @Test fun channel_dark() = snap("09_channel_dark", true) {
        val s = base.copy(receiving = false, btLink = BtLinkState(enabled = false))
        Screen(s, HomeTab.Channel) { ChannelTab(s, {}, {}, {}, {}) }
    }

    @Composable
    private fun FakeSheet(content: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)), contentAlignment = Alignment.BottomCenter) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                    .background(Ferry.colors.surface)
                    .padding(top = 20.dp),
            ) { content() }
        }
    }

    @Test fun settings_light() = snap("10_settings_light", false) {
        Send(base)
        FakeSheet { SettingsContent(base, {}, { _, _ -> }, {}, {}, {}, onMigrate = {}) }
    }

    @Test fun settings_dark() = snap("11_settings_dark", true) {
        Send(base)
        FakeSheet { SettingsContent(base.copy(saveLabel = "自定义目录", autoAccept = true), {}, { _, _ -> }, {}, {}, {}, onMigrate = {}) }
    }

    @Test fun changelog_light() = snap("changelog_light", false) {
        FakeSheet { ChangelogContent {} }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun changelog_dark_narrow() = snap("changelog_dark_narrow", true) {
        FakeSheet { ChangelogContent {} }
    }

    @Test fun all_pending_light() = snap("12_all_pending_light", false) {
        Send(base.copy(files = files))
        FakeSheet { AllPendingContent(files + files.map { it.copy(uri = Uri.parse(it.uri.toString() + "b")) }, 217_000_000, false, {}, {}, {}, {}, {}, {}) }
    }

    @Test fun clipboard_send_light() = snap("13_clipboard_send_light", false) {
        Send(base)
        FakeSheet {
            ClipboardSendContent(
                text = "https://github.com/localsend/localsend\n测试纯文字剪贴板极速直发",
                targets = buildTargets(base),
                onDismiss = {},
                onSendNow = {},
                onAddToQueue = {},
            )
        }
    }

    @Test fun clipboard_receive_dark() = snap("14_clipboard_receive_dark", true) {
        Send(base)
        FakeSheet {
            ClipboardReceiveContent(
                clip = ClipboardIncoming("s1", "TST", "Wi-Fi", "https://github.com/localsend/localsend"),
                onDismiss = {},
                onCopyAndClose = {},
                onOpenUrl = {},
                onSaveMd = {},
            )
        }
    }

    // 截图只走 Compose。控制器不启动，测试不会读取密钥、联网或请求相机。
    @Composable private fun panelController(): RemoteController {
        val context = LocalContext.current
        val owner = rememberCoroutineScope()
        return remember {
            RemoteController(context, owner, SettingsStore(context), Outbox(File(context.noBackupFilesDir, "outbox")), "", {})
        }
    }

    private val remote = RemoteState(
        deployed = true, enabled = true, connected = true, online = true, domain = "ferry.example.test",
        peers = listOf(RemotePeer("owner", "binding", "办公室笔记本", online = true)),
        month = "2026-12", usage = 8_140_000_000, allowRelay = true, directBytes = 26_300_000_000, owner = true,
    )
    private val active = base.copy(remote = remote, remoteLocal = RemoteLocal(ready = true))

    @Test fun overlappingPrivatePanelsProtectTheWindowUntilTheLastPanelCloses() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val first = androidx.compose.runtime.mutableStateOf(true)
        val second = androidx.compose.runtime.mutableStateOf(false)
        // Drive a dedicated clock even when Robolectric has paused the window's Choreographer.
        val frames = androidx.compose.runtime.BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + frames)
        val recomposer = androidx.compose.runtime.Recomposer(scope.coroutineContext)
        var applied: Pair<Boolean, Boolean>? = null
        fun checkWindow(expected: Boolean) {
            val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
            var remaining = 60
            val target = first.value to second.value
            do {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
                frames.sendFrame(android.os.SystemClock.uptimeMillis() * 1_000_000L)
                ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            } while (--remaining > 0 && applied != target)
            org.junit.Assert.assertEquals("both panel states must have been composed", target, applied)
            org.junit.Assert.assertEquals(expected, activity.window.attributes.flags and flag != 0)
            org.junit.Assert.assertEquals(!expected, com.lsdlite.realtime.RealtimeStore.mayAutoCopy("普通文字"))
        }
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            activity.setContent(recomposer) {
                val panels = first.value to second.value
                androidx.compose.runtime.SideEffect { applied = panels }
                if (first.value) ProtectRemoteSecrets()
                if (second.value) ProtectRemoteSecrets()
            }
            checkWindow(true)
            second.value = true
            checkWindow(true)
            first.value = false
            checkWindow(true)
            second.value = false
            checkWindow(false)
        } finally {
            controller.pause().stop().destroy()
            recomposer.cancel()
            scope.cancel()
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun private_text_narrow() = snap("private_text_narrow", true) {
        Send(active)
        FakeSheet {
            ClipboardSendContent("https://example.test/s/" + "A".repeat(22) + "#private",
                listOf(SendTarget.Remote(remote.peers.single(), true)), {}, {}, {}, typed = true)
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun retry_batch_narrow() = snap("retry_batch_narrow", false) {
        val to = remote.peers.single().recipient
        val file = ParcelFile("entry", "项目资料/协作会议纪要与附件.zip", 120000)
        val box = OutboxState(jobs = listOf(
            Outgoing("one", to, listOf(file), "", "", error = "网络已断开"),
            Outgoing("two", to, emptyList(), "下午三点半开始开会", "", error = "连接中断"),
            Outgoing("three", to, emptyList(), "等待手动发送的消息", ""),
        ))
        val state = active.copy(outbox = box, readyKeys = setOf(to.key))
        Send(state)
        FakeSheet { OutgoingContent(state, false, false, {}, {}, {}, {}, {}, { _, _ -> }, {}) }
    }

    private fun snapDeployment(name: String, dark: Boolean, options: DeploymentOptions? = null, pasted: Boolean = false) {
        val draft = DeploymentDraft()
        if (options is RemoteZones) draft.switchMode(DeploymentMode.CUSTOM)
        if (pasted || options != null) draft.changeToken("example-deployment-credential")
        if (options != null) runBlocking {
            draft.submit(this, { _, _ -> options }) { _, _, _ -> throw AssertionError("必须明确选择才能部署") }
        }
        assertEquals(options, draft.options)
        val setup = base.copy(remoteLocal = RemoteLocal(ready = true))
        snap(name, dark) {
            Screen(setup, HomeTab.Channel) {
                RemoteBody("远程互传", {}) { Deployment(setup, panelController(), draft) }
            }
        }
        assertEquals("", draft.token)
    }

    @Test fun remote_setup_light() = snapDeployment("remote_setup_light", false)

    @Test fun remote_credentialNeverEntersActivitySavedState() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val marker = "credential-not-for-state-recovery"
        val draft = DeploymentDraft().also { it.changeToken(marker) }
        val setup = base.copy(remoteLocal = RemoteLocal(ready = true))
        controller.get().setContent {
            FerryTheme(darkTheme = false) {
                RemoteBody("远程互传", {}) { Deployment(setup, panelController(), draft) }
            }
        }
        repeat(4) { ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS) }
        val saved = Bundle()
        controller.pause().saveInstanceState(saved)
        val parcel = Parcel.obtain()
        try {
            assertEquals(marker, draft.token)
            parcel.writeBundle(saved)
            val bytes = parcel.marshall().toString(Charsets.ISO_8859_1)
            assertFalse(bytes.contains(marker))
            assertFalse(bytes.contains(marker.toByteArray(Charsets.UTF_16LE).toString(Charsets.ISO_8859_1)))
        } finally {
            parcel.recycle()
            controller.stop().destroy()
        }
        assertEquals("", draft.token)
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_workers_narrow() = snapDeployment("remote_workers_narrow", true, pasted = true)

    @Test fun remote_accounts_light() = snapDeployment("remote_accounts_light", false,
        RemoteAccounts(listOf(RemoteAccount("2222eeee", "个人账号"),
            RemoteAccount("9999aaaa", "日常使用的 Cloudflare 团队账号"))))

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_custom_narrow() = snapDeployment("remote_custom_narrow", true,
        RemoteZones(listOf(RemoteZone("zone", "example.test", "id", "个人账号")), "2099-01-01T00:00:00Z"))

    @Test fun remote_traffic_light() = snap("remote_traffic_light", false) {
        Screen(active, HomeTab.Channel) { RemoteBody("线路用量与限制", {}) { Traffic(active, panelController()) } }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_emqx_setup_narrow() = snap("remote_emqx_setup_narrow", true) {
        val state = base.copy(remoteLocal = RemoteLocal(ready = true))
        Screen(state, HomeTab.Channel) {
            RemoteBody("国内线路 · EMQX", {}) { EmqxSettings(state, panelController()) }
        }
    }

    @Test fun remote_emqx_connected_light() = snap("remote_emqx_connected_light", false) {
        val state = active.copy(remote = remote.copy(emqxHost = "demo.ala.cn-hangzhou.emqxsl.cn",
            emqxConnected = true, emqxPort = 8883, cloudConnected = false))
        Screen(state, HomeTab.Channel) {
            RemoteBody("国内线路 · EMQX", {}) { EmqxSettings(state, panelController()) }
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_emqx_direct_only_narrow() = snap("remote_emqx_direct_only_narrow", true) {
        val task = RemoteTask("remote-transfer", name = "笔记本", phase = "blocked", reason = "directOnly",
            direction = "send", kind = "files", total = 4_000_000, files = listOf(RemoteFile("测试文件.zip", 4_000_000)))
        Screen(active, HomeTab.Send) {
            RemoteBody("远程传输", {}) { RemoteTaskCard(task, active, panelController()) }
        }
    }

    @Test fun remote_invitation_light() = snap("remote_invitation_light", false) {
        val pair = remember { RemotePair("host", "waiting", code = "ferry://join/ferry.example.test/" +
            "h".repeat(22) + "/" + "i".repeat(22) + "/" + "k".repeat(43) + "/1234567890000",
            expires = System.currentTimeMillis() + 120000) }
        val state = active.copy(remote = remote.copy(pair = pair))
        Screen(state, HomeTab.Channel) {
            RemoteBody("添加设备", {}) { PairContent(state, panelController(), host = true, back = {}) }
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_activating_narrow() = snap("remote_activating_narrow", true) {
        val joining = base.copy(remote = RemoteState(pair = RemotePair("join", "activating", name = "办公室笔记本")))
        Screen(joining, HomeTab.Channel) {
            RemoteBody("加入已有服务", {}) { PairContent(joining, panelController(), host = false, back = {}) }
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_scan_narrow() = snap("remote_scan_narrow", true) {
        Screen(base, HomeTab.Channel) {
            RemoteBody("加入已有服务", {}) { PairContent(base, panelController(), host = false, back = {}) }
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_send_narrow() = snap("remote_send_narrow", true) { Send(active) }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_realtime_narrow() = snap("remote_realtime_narrow", true) {
        val peer = remote.peers.single().copy(name = "办公室用于处理图像的超长名字笔记本电脑")
        val job = RemoteTask("in-flight", name = peer.name, peer = peer.id, direction = "send",
            phase = "blocked", kind = "realtimeText", total = 155, reason = "relay")
        val state = active.copy(remote = remote.copy(peers = listOf(peer), tasks = listOf(job)),
            realtimeManualTargetKey = peer.key)
        Screen(state, HomeTab.Realtime) {
            RealtimeTab(state, onSendText = { _, _ -> }, onSendImage = { _, _, _, _ -> },
                onResend = { _, _ -> }, onCopy = {}, onSaveMd = {}, onSaveImage = {}, onOpenUrl = {},
                onDelete = {}, onClearAll = {}, onToggleAutoCopy = {}, onMessage = {},
                onRemoteMessage = { _, _, _, _ -> }, onRemoteTasks = {})
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_link_narrow() = snap("remote_link_narrow", true) {
        val selection = active.copy(files = listOf(files.first()))
        Screen(selection, HomeTab.Send) {
            RemoteBody("网页链接分享", {}) { RemoteShare(selection, panelController(), {}) }
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_paused_link_narrow() = snap("remote_paused_link_narrow", true) {
        val link = remember { RemoteLink("a".repeat(22), state = "ready", left = 1, times = 1,
            name = "会议资料.pdf", size = 5_872_449L, expires = System.currentTimeMillis() + 1800000) }
        val paused = active.copy(remote = remote.copy(enabled = false, connected = false, links = listOf(link)))
        Screen(paused, HomeTab.Send) {
            RemoteBody("网页链接分享", {}) { RemoteShare(paused, panelController(), {}) }
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun remote_receipt_narrow() = snap("remote_receipt_narrow", true) {
        val task = RemoteTask("remote-transfer", name = "办公室的笔记本电脑和很长的名字", phase = "incoming",
            direction = "receive", kind = "files", total = 1_234_567_890,
            files = files.map { RemoteFile(it.displayName, it.size) })
        Screen(active, HomeTab.Send) {
            RemoteBody("远程传输", {}) { RemoteTaskCard(task, active, panelController()) }
        }
    }

    @Test fun remote_progress_light() = snap("remote_progress_light", false) {
        val task = RemoteTask("remote-transfer", name = "办公室笔记本", phase = "blocked", reason = "mobile",
            direction = "send", kind = "files", total = 3_656_000_000, done = 1_512_000_000, skipped = 30_000_000,
            files = listOf(RemoteFile("设计图纸及素材.zip", 3_656_000_000)))
        Screen(active, HomeTab.Send) {
            RemoteBody("远程传输", {}) { RemoteTaskCard(task, active, panelController()) }
        }
    }
}
