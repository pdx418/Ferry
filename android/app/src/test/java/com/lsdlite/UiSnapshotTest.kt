package com.lsdlite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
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
import com.lsdlite.ui.SettingsContent
import com.lsdlite.ui.buildTargets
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
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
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
}
