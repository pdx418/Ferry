package com.lsdlite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.remote.*
import com.lsdlite.ui.*
import com.lsdlite.webshare.WebSharePeerPicker
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-xhdpi")
class HomeMotionTest {
    @Test fun phone() = home(false, "phone")
    @Test fun reducedPhone() = home(true, "reduced")
    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun compactPhone() = home(false, "compact")
    @Test @Config(qualifiers = "w412dp-h860dp-xhdpi")
    fun tallPhone() = home(false, "tall")

    private fun semanticsOwner(v: View): ViewRootForTest? {
        if (v is ViewRootForTest) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) semanticsOwner(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun home(reduced: Boolean, size: String) {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = ctl.get()
        val root = activity.window.decorView
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock +
            object : MotionDurationScale { override val scaleFactor = if (reduced) 0f else 1f })
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        var frameNs = 0L
        fun step() {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
            frameNs += 16_000_000L
            clock.sendFrame(frameNs)
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }
        val state = UiState(alias = "Ferry", remoteLocal = RemoteLocal(ready = true), remote = RemoteState(enabled = false))
        var tab by mutableStateOf(HomeTab.Send)
        var remote by mutableStateOf<RemotePage?>(null)
        var preferences by mutableStateOf(false)
        var dual by mutableStateOf(false)
        var rename by mutableStateOf<RemotePeer?>(null)
        var namesVersion by mutableIntStateOf(0)
        val prefs = SettingsStore(activity)
        val domestic = state.copy(remote = RemoteState(deployed = true, enabled = true, online = true,
            connected = true, emqxHost = "local.invalid", emqxId = "local", emqxOnly = true, emqxConnected = true,
            peers = listOf(RemotePeer("testpeer", "generation", "测试设备", line = "emqx", emqxOnly = true, emqxOnline = true))))
        val together = domestic.copy(remote = domestic.remote.copy(
            cloudId = "cloud-self", cloudConnected = true, domain = "worker.invalid", emqxOnly = false,
            peers = domestic.remote.peers + RemotePeer("testpeer", "generation", "测试设备", line = "cloud", cloudOnline = true)))
        val mqttKey = domestic.remote.targets.single().key
        val cloudKey = together.remote.targets.single { it.line == "cloud" }.key
        prefs.renamePeer(mqttKey, "")
        prefs.renamePeer(cloudKey, "")
        var dark by mutableStateOf(false)
        var webControl by mutableStateOf(false)
        lateinit var inputMode: InputModeManager
        val visible = mutableSetOf<HomeTab>()
        val bounds = mutableMapOf<HomeTab, Float>()
        try {
            activity.setContent(recomposer) {
                inputMode = LocalInputModeManager.current
                val context = LocalContext.current
                val owner = rememberCoroutineScope()
                val controller = remember {
                    RemoteController(context, owner, SettingsStore(context), Outbox(File(context.noBackupFilesDir, "outbox")), "", {})
                }
                val currentState = when (remote) {
                    RemotePage.MANAGE, RemotePage.JOIN -> if (dual) together else domestic
                    else -> state
                }
                FerryTheme(darkTheme = dark) {
                    if (webControl) {
                        // Isolate the production picker. The rest of the web page starts a hotspot.
                        var pc by remember { mutableStateOf(false) }
                        Box(Modifier.fillMaxSize().background(Ferry.colors.bg).padding(24.dp)) {
                            WebSharePeerPicker(pc) { pc = it }
                        }
                    } else FerryHomeScaffold(currentState, dark, tab, remote, remember { SnackbarHostState() },
                        {}, { dark = !dark }, { preferences = true }, { tab = it; remote = null }) {
                        val page = remote
                        if (preferences) {
                            fun open(p: RemotePage) { preferences = false; remote = p }
                            SettingsContent(state, { preferences = false }, { _, _ -> }, {}, {}, {},
                                onRemote = { open(RemotePage.HOME) }, onPair = { open(RemotePage.MANAGE) },
                                onTraffic = { open(RemotePage.TRAFFIC) })
                        } else if (page != null) {
                            RemoteBody(page.label, { remote = null }) {
                                if (page == RemotePage.HOME) RemoteRoutes(state, controller) { remote = it }
                                else if (page == RemotePage.MANAGE) BindingDevices(currentState, controller,
                                    { remote = it }, remember(namesVersion) { { peer -> SendTarget.Remote(peer, peer.online).label(prefs) } },
                                    { rename = it })
                                else if (page == RemotePage.JOIN) PairContent(domestic, controller, false, {})
                                else Traffic(state, controller)
                            }
                        } else FerryTabContent(tab) { current ->
                            DisposableEffect(current) {
                                visible.add(current)
                                onDispose { visible.remove(current) }
                            }
                            Box(Modifier.fillMaxSize().onGloballyPositioned { bounds[current] = it.positionInWindow().x }) {
                                when (current) {
                                    HomeTab.Send -> SendTab(state, false, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {})
                                    HomeTab.Relay -> RelayTab(state, {}, {}, {})
                                    HomeTab.Channel -> ChannelTab(state, {}, {}, {}, {})
                                    HomeTab.Realtime -> RealtimeTab(
                                        state, { _, _ -> }, { _, _, _, _ -> }, { _, _ -> }, {}, {}, {},
                                        onOpenUrl = {}, onDelete = {}, onClearAll = {}, onToggleAutoCopy = {},
                                        onMessage = {}, onRemoteMessage = { _, _, _, _ -> }, onRemoteTasks = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }
            repeat(24) { step() }
            val owner = requireNotNull(semanticsOwner(root))
            val pixels = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            val out = System.getenv("FERRY_CAPTURE")?.let { File(it, size).apply { mkdirs() } }
            val report = StringBuilder("frame,page,visible,x,dark,capsule,edges,bg,contrast\n")
            fun node(label: String): SemanticsNode {
                fun walk(n: SemanticsNode): SemanticsNode? {
                    if (n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return n
                    return n.children.firstNotNullOfOrNull(::walk)
                }
                return requireNotNull(walk(owner.semanticsOwner.rootSemanticsNode)) { "Missing $label" }
            }
            fun press(label: String) {
                val pos = node(label).boundsInWindow.center
                val now = SystemClock.uptimeMillis()
                for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, pos.x, pos.y, 0)
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
            fun frame(name: String, save: Boolean): Float {
                root.draw(Canvas(pixels))
                val c = if (dark) FerryDarkPalette else FerryLightPalette
                val current = remote
                val route = current?.label ?: tab.name
                val x = if (current == null) requireNotNull(bounds[tab]) else 0f
                if (save && out != null) File(out, "$name.png").outputStream().use { pixels.compress(Bitmap.CompressFormat.PNG, 100, it) }
                assertEquals("multiple pages $name", if (current == null) setOf(tab) else emptySet(), visible)
                assertTrue("$name entry position $x", kotlin.math.abs(x) <= pixels.width / 12f + .1f)
                if (reduced) assertEquals(name, 0f, x, .1f)
                val d = activity.resources.displayMetrics.density
                val navTop = root.height - (65 * d).roundToInt()
                // Capture the full Scaffold. Excluding the background here
                // would miss old white-on-white headings on a dark preview.
                val backdrop = pixels.getPixel(2, (if (current == null) 6 * d else 91 * d).roundToInt())
                // The uncovered edge can only contain the scaffold, even when the
                // entering page is partially clipped at the opposite edge.
                val edge = if (x < 0) pixels.width - 3 else 2
                assertEquals("entry edge $name x=$x", c.bg.toArgb(), pixels.getPixel(edge, (91 * d).roundToInt()))
                assertEquals("page backdrop $name", c.bg.toArgb(), backdrop)
                fun same(a: Int, b: Int) = (0..16 step 8).all {
                    kotlin.math.abs((a ushr it and 255) - (b ushr it and 255)) <= 2
                }
                val tint = c.accentSoft.compositeOver(c.surface).toArgb()
                val strip = IntArray(pixels.width)
                pixels.getPixels(strip, 0, pixels.width, 0, navTop + (10.5f * d).roundToInt(), pixels.width, 1)
                val filled = strip.indices.filter { same(strip[it], tint) }
                val cell = (root.width - 16f * d) / HomeTab.entries.size
                // A 2 dp keyboard outline inside the focused first item is
                // legitimate. Count its two edges separately from the fill.
                val keyboard = name.startsWith("focus-") || name.startsWith("enter-")
                fun inRing(i: Int) = keyboard && (i.toFloat() in (8*d)..(12*d) || i.toFloat() in (cell+4*d)..(cell+8*d))
                val stray = strip.indices.count { !inRing(it) && !same(strip[it], tint) && !same(strip[it], c.surface.toArgb()) }
                if (name.startsWith("focus-")) {
                    assertTrue("focus border missing", strip.indices.count { inRing(it) && same(strip[it], c.accent.toArgb()) } >= 2)
                }
                assertTrue("second fill at $name ($stray)", stray <= 12)
                assertTrue("missing capsule $name", filled.isNotEmpty())
                assertTrue("clipped or doubled capsule $name", (filled.last() - filled.first()) / d in 30f..56f)
                val pill = (filled.first() + filled.last()) / 2f
                val active = if (current == null) tab else HomeTab.Channel
                assertTrue("$name capsule position $pill", pill in (8*d + cell/2 - 2)..(root.width - 8*d - cell/2 + 2))
                if (reduced) assertEquals("motion disabled $name", 8*d + cell*(active.ordinal+.5f), pill, 2f)
                fun text(label: String, ink: Color, bg: Color): Float {
                    val rect = node(label).boundsInWindow
                    val left = rect.left.toInt().coerceAtLeast(0)
                    val top = rect.top.toInt().coerceAtLeast(0)
                    val w = minOf(rect.right.roundToInt(), root.width) - left
                    val h = minOf(rect.bottom.roundToInt(), navTop) - top
                    assertTrue("offscreen $label $name", w > 0 && h > 0)
                    val data = IntArray(w * h)
                    pixels.getPixels(data, 0, w, left, top, w, h)
                    assertTrue("wrong ink $label $name", data.any { same(it, ink.toArgb()) })
                    assertTrue("wrong background $label $name", data.any { same(it, bg.toArgb()) })
                    val a = ink.luminance() + .05f
                    val b = bg.luminance() + .05f
                    return maxOf(a, b) / minOf(a, b)
                }
                val ratio = when {
                    current != null -> text(current.label, c.text, c.bg)
                    tab == HomeTab.Send -> minOf(
                        text("选择要发送的内容", c.text, c.surface),
                        text("选文件", c.onAccent, c.accent),
                        text("文件夹", c.text, c.bg),
                    )
                    else -> null
                }
                if (ratio != null) assertTrue("low contrast $name $ratio", ratio >= 4.5f)
                report.appendLine("$name,$route,${visible.joinToString("+")},$x,$dark,$pill,$stray,${backdrop.toUInt().toString(16)},${ratio ?: ""}")
                return x
            }
            fun tap(label: String, name: String) {
                press(label)
                repeat(26) { i ->
                    step()
                    frame("$name-${i * 16}", i in listOf(0, 1, 2, 3, 4, 7, 10, 14, 25))
                }
            }
            frame("initial", true)
            tap("通道", "send-channel")
            tap("传文件", "channel-send")
            tap("切换到深色", "light-dark")
            tap("切换到浅色", "dark-light")
            for (at in listOf(4, 10)) {
                press(if (dark) "切换到浅色" else "切换到深色")
                step()
                frame("theme-$at", true)
                press("通道")
                var before = 0f
                repeat(at + 1) { i -> step(); before = frame("turn-$at-$i", i == 0 || i == at) }
                if (!reduced) assertTrue("no intermediate motion", before > 0f)
                press("传文件")
                step()
                val after = frame("return-$at", true)
                assertEquals(HomeTab.Send, tab)
                assertTrue("jump at $at: $before to $after", kotlin.math.abs(after) <= kotlin.math.abs(before) + 1)
                repeat(24) { i -> step(); frame("settle-$at-$i", i == 4 || i == 23) }
            }
            listOf(HomeTab.Relay, HomeTab.Channel, HomeTab.Send, HomeTab.Channel, HomeTab.Send).forEachIndexed { i, target ->
                press(target.label)
                repeat(3) { j -> step(); frame("burst-$i-$j", true) }
                assertEquals(target, tab)
            }
            repeat(24) { i -> step(); frame("finish-$i", i == 23) }
            press("通道")
            repeat(25) { step() }
            frame("channel", true)
            fun activate(label: String) {
                val action = node(label).config.getOrNull(SemanticsActions.OnClick)?.action
                assertTrue("inaccessible $label", requireNotNull(action).invoke())
            }
            fun openSettings(label: String) {
                activate("设置")
                repeat(5) { step() }
                activate(label)
            }
            openSettings("远程互传")
            repeat(5) { step() }
            assertEquals(RemotePage.HOME, remote)
            node("启用远程互传") // The last line was removed while remote service was off.
            frame("remote-light", true)
            tap("切换到深色", "remote-dark")
            assertNull(runCatching { node("绑定设备") }.getOrNull())
            assertNull(runCatching { node("线路用量与限制") }.getOrNull())
            openSettings("绑定设备")
            repeat(5) { step() }
            assertEquals(RemotePage.MANAGE, remote)
            node("国内线路设备")
            node("测试设备")
            node("国外线路设备")
            frame("bindings-dark", true)
            if (size == "phone") {
                val bounds = node("加入国外线路配对").boundsInWindow
                assertTrue("foreign join should be on the first screen", bounds.height > 0 && bounds.bottom < root.height - 65*activity.resources.displayMetrics.density)
            }
            activate("加入国外线路配对")
            repeat(5) { step() }
            assertEquals(RemotePage.JOIN, remote)
            node("加入国外线路")
            dual = true
            openSettings("绑定设备")
            repeat(5) { step() }
            activate("改名 · 国内线路 · 测试设备")
            assertEquals(mqttKey, rename?.key)
            prefs.renamePeer(requireNotNull(rename).key, "手机 · 国内")
            namesVersion++
            repeat(5) { step() }
            node("手机 · 国内")
            node("测试设备")
            assertTrue(prefs.peerLabel(cloudKey).isBlank())
            activate("改名 · 国外线路 · 测试设备")
            assertEquals(cloudKey, rename?.key)
            prefs.renamePeer(requireNotNull(rename).key, "手机 · 国外")
            namesVersion++
            repeat(5) { step() }
            node("手机 · 国内")
            node("手机 · 国外")
            frame("two-bindings-dark", true)
            tap("切换到浅色", "two-bindings-light")
            tap("切换到深色", "two-bindings-return")
            openSettings("线路用量与限制")
            repeat(5) { step() }
            assertEquals(RemotePage.TRAFFIC, remote)
            frame("budgets-dark", true)
            tap("切换到浅色", "budgets-light")
            if (size == "phone" || reduced) {
                press("实时")
                repeat(28) { step() }
                assertEquals(HomeTab.Realtime, tab)
                frame("realtime-light", true)
            }
            // The same hit regions must work for touch, mouse and hardware keys.
            if (size == "phone") {
                press("传文件")
                repeat(28) { step() }
                for (i in 0..4) {
                    press(if (dark) "切换到浅色" else "切换到深色")
                    repeat(3) { j -> step(); frame("palette-$i-$j", true) }
                    assertEquals(i % 2 == 0, dark)
                }
                val pos = node("通道").boundsInWindow.center
                val now = SystemClock.uptimeMillis()
                fun input(action: Int, mouse: Boolean) {
                    val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, pos.x, pos.y, 0)
                    try {
                        if (mouse) {
                            event.source = android.view.InputDevice.SOURCE_MOUSE
                            activity.dispatchGenericMotionEvent(event)
                        } else activity.dispatchTouchEvent(event)
                    } finally { event.recycle() }
                }
                input(MotionEvent.ACTION_HOVER_ENTER, true)
                input(MotionEvent.ACTION_HOVER_MOVE, true)
                repeat(3) { step(); frame("hover-$it", true) }
                input(MotionEvent.ACTION_HOVER_EXIT, true)
                input(MotionEvent.ACTION_DOWN, false)
                repeat(12) { step(); frame("held-$it", it == 0 || it == 11) }
                assertEquals(HomeTab.Send, tab)
                input(MotionEvent.ACTION_UP, false)
                repeat(26) { step(); frame("lift-$it", it == 0 || it == 25) }
                assertEquals(HomeTab.Channel, tab)
                // A touch-mode Compose host will intentionally refuse keyboard focus.
                inputMode.requestInputMode(InputMode.Keyboard)
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    activity.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_TAB))
                }
                repeat(3) { step() }
                assertEquals(InputMode.Keyboard, inputMode.inputMode)
                val focus = node("传文件").config.getOrNull(SemanticsActions.RequestFocus)?.action
                assertTrue("no tab focus", requireNotNull(focus).invoke())
                repeat(3) { step(); frame("focus-$it", true) }
                assertEquals(true, node("传文件").config.getOrNull(SemanticsProperties.Focused))
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    activity.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))
                }
                repeat(26) { step(); frame("enter-$it", it == 0 || it == 25) }
                assertEquals(HomeTab.Send, tab)
            }
            if (size == "phone" || reduced) {
                if (tab != HomeTab.Realtime) {
                    press("实时")
                    repeat(28) { step() }
                }
                val records = StringBuilder("step,dark,start,end,unexpectedPixels\n")
                for (web in listOf(false, true)) {
                    if (web) {
                        webControl = true
                        repeat(12) { step() }
                    }
                    val group = if (web) "web" else "realtime"
                    val first = if (web) "手机接收（双二维码）" else "全部"
                    val last = if (web) "电脑接收（大字直连）" else "图片"
                    val d = activity.resources.displayMetrics.density
                    val a = node(first).boundsInWindow
                    val b = node(last).boundsInWindow
                    val y = (a.top + 3 * d).roundToInt()
                    fun checkPicker(name: String, target: String, settled: Boolean, save: Boolean) {
                        root.draw(Canvas(pixels))
                        if (out != null && save) File(out, "$group-$name.png").outputStream().use {
                            pixels.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                        val c = if (dark) FerryDarkPalette else FerryLightPalette
                        val front = if (web) c.surface else if (dark) Color(0xFF1A231F) else Color.White
                        val from = a.left.roundToInt()
                        val to = b.right.roundToInt()
                        val line = (from until to).map { pixels.getPixel(it, y) }
                        val left = line.indexOf(front.toArgb())
                        val right = line.lastIndexOf(front.toArgb())
                        val odd = line.count { it != c.fill.toArgb() && it != front.toArgb() }
                        assertTrue("$group $name stray=$odd", odd <= 12 * d)
                        assertTrue("$group $name lost or doubled highlight $left..$right", left >= 0 &&
                            (right - left).toFloat() in (a.width - 22*d)..(b.width + 3*d))
                        assertEquals("$group $name selection", true, node(target).config.getOrNull(SemanticsProperties.Selected))
                        if (settled || reduced) {
                            val expected = node(target).boundsInWindow.center.x
                            assertEquals("$group $name", expected, from + (left + right) / 2f, d * 2)
                        }
                        records.appendLine("$group-$name,$dark,$left,$right,$odd")
                    }
                    checkPicker("initial", first, true, true)
                    for ((index, label) in listOf(last, first, last, first).withIndex()) {
                        press(label)
                        val count = if (index == 0) 5 else if (index == 1) 11 else 42
                        repeat(count) { i ->
                            if (i == 2) dark = !dark
                            step()
                            checkPicker("$index-$i", label, count == 42 && i == 41, i in listOf(0, 2, 3, 5, 10, 41))
                        }
                    }
                }
                if (out != null) File(out, "pickers.csv").writeText(records.toString())
            }
            if (out != null) File(out, "frames.csv").writeText(report.toString())
            pixels.recycle()
        } finally {
            recomposer.cancel()
            scope.cancel()
            ctl.pause().stop().destroy()
        }
    }
}
