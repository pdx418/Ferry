package com.lsdlite

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.lsdlite.model.PickedFile
import com.lsdlite.receive.ReceivedFile
import com.lsdlite.receive.ReceiveHistory
import com.lsdlite.remote.RemotePeer
import org.robolectric.shadows.ShadowDialog
import kotlinx.coroutines.*
import androidx.compose.ui.MotionDurationScale
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import com.lsdlite.ui.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-xhdpi")
class SelectionFeedbackTest {
    @Test fun slideLight() = slide(false)
    @Test fun slideDark() = slide(true)

    @Test fun settingsLight() = settings(false)
    @Test fun settingsDark() = settings(true)
    @Test fun halfHeightQueue() = sheet(.5f, false)
    @Test fun twoThirdsHistory() = sheet(2f / 3f, true)
    @Test fun twoThirdsSettings() = sheet(2f / 3f, false, settings = true)

    private val testClock = BroadcastFrameClock()
    private val uiScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + testClock +
        object : MotionDurationScale { override val scaleFactor = 0f })
    private fun compose(activity: ComponentActivity, content: @Composable () -> Unit) {
        val recomposer = Recomposer(uiScope.coroutineContext)
        uiScope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContent(recomposer, content)
    }
    private fun idle(ms: Int = 500) {
        repeat(ms / 16 + 1) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
            testClock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }
    }

    private fun capture(view: android.view.View): Bitmap {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private fun save(bitmap: Bitmap, name: String) {
        val out = File("build/snapshots/selection").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // Exercise the real Material dialog and drag handle. The anchor stays put as content scrolls.
    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    private fun sheet(fraction: Float, dark: Boolean, settings: Boolean = false) {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = ctl.get()
            var rect = Rect.Zero
            lateinit var root: android.view.View
            lateinit var scroll: ScrollState
            lateinit var state: androidx.compose.material3.SheetState
            val colors = if (dark) FerryDarkPalette else FerryLightPalette
            compose(activity) {
                FerryTheme(darkTheme = dark) {
                    state = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
                    FerrySheet(onDismiss = {}, maxFraction = fraction, state = state) {
                        root = LocalView.current.rootView
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { rect = it.boundsInWindow() }) {
                            if (settings) {
                                SettingsContent(UiState(), {}, { _, _ -> }, {}, {}, {}, onMigrate = {})
                            } else {
                                Column(Modifier.fillMaxWidth()) {
                                    SheetHeader(if (dark) "接收历史" else "待发送", onClose = {})
                                    scroll = rememberScrollState()
                                    Column(Modifier.fillMaxWidth().verticalScroll(scroll)) {
                                        repeat(20) { Text("样例 ${it + 1}", color = colors.text, modifier = Modifier.padding(18.dp)) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            idle()
            // Robolectric doesn't continuously draw modal windows. A first draw
            // publishes the drag anchors, then the dialog opens on its own.
            capture(root).recycle()
            idle()
            assertEquals(androidx.compose.material3.SheetValue.Expanded, state.currentValue)
            val density = activity.resources.displayMetrics.density
            val maxPixels = (activity.window.decorView.height * fraction).roundToInt()
            val handle = 20 * density
            assertTrue("content not visible: $rect", rect.height > 100 && rect.width > 0)
            assertTrue("sheet $rect, limit $maxPixels", rect.height + handle <= maxPixels + 1)
            assertEquals("sheet top $rect in ${root.height}", (root.height - maxPixels).toFloat(), rect.top - handle, 2f)
            assertTrue("sheet bottom $rect in ${root.height}", rect.bottom <= root.height + 1)
            val before = capture(root)
            try {
                save(before, if (settings) "real-settings" else if (dark) "real-history" else "real-queue")
                if (!settings) {
                    val anchor = rect
                    assertTrue(scroll.maxValue in 1 until Int.MAX_VALUE)
                    scroll.dispatchRawDelta(scroll.maxValue.toFloat() + 50f)
                    idle()
                    assertEquals(scroll.maxValue, scroll.value)
                    assertEquals(anchor, rect)
                    val after = capture(root)
                    try {
                        save(after, "real-bottom-$dark")
                        assertFalse("bottom content unchanged", before.sameAs(after))
                    } finally { after.recycle() }
                }
            } finally { before.recycle() }
        } finally { uiScope.cancel(); ctl.pause().stop().destroy() }
    }

    @Test fun actualQueueLight() = taskList(history = false, dark = false)
    @Test fun actualQueueDark() = taskList(history = false, dark = true)
    @Test fun actualHistoryLight() = taskList(history = true, dark = false)
    @Test fun actualHistoryDark() = taskList(history = true, dark = true)

    private fun taskList(history: Boolean, dark: Boolean) {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = ctl.get()
        try {
            fun item(i: Int) = "课堂笔记 $i.txt"
            val recipient = Recipient("wifi:test", "书房电脑")
            val jobs = (1..24).map { Outgoing("fixture-$it", recipient, emptyList(), item(it), "") }
            val state = UiState(outbox = OutboxState(jobs))
            if (history) {
                val records = (1..24).map {
                    ReceivedFile("content://fixture/$it", item(it), "收件箱", 1024, recipient.name,
                        "局域网", 1_800_000_000_000L - 60_000L * it)
                }
                // These are local receipts, not migrated records with hashed identifiers.
                records.asReversed().forEach { ReceiveHistory.add(activity, it, defer = true) }
                assertEquals(records, ReceiveHistory.items.value.take(24))
            }
            compose(activity) {
                FerryTheme(darkTheme = dark) {
                    if (history) ReceiveHistorySheet {}
                    else FerrySheet(onDismiss = {}, maxFraction = .5f) {
                        OutgoingContent(state, false, false, {}, {}, {}, {}, {}, { _, _ -> }, {})
                    }
                }
            }
            idle()
            val view = requireNotNull(ShadowDialog.getLatestDialog().window).decorView
            capture(view).recycle()
            idle()
            val owner = requireNotNull(semanticsOwner(view))
            fun find(test: (SemanticsNode) -> Boolean): SemanticsNode {
                fun walk(node: SemanticsNode): SemanticsNode? {
                    return if (test(node)) node else node.children.firstNotNullOfOrNull(::walk)
                }
                return requireNotNull(walk(owner.semanticsOwner.rootSemanticsNode))
            }
            fun bounds(text: String) = find { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }.boundsInWindow
            val title = if (history) "接收历史" else "待发送 · 24"
            val anchor = bounds(title)
            val limit = activity.window.decorView.height * if (history) 2f / 3f else .5f
            assertTrue("header $anchor, limit $limit", anchor.top >= view.height - limit - 1f)
            assertTrue(bounds(item(1)).height > 0)
            val file = (if (history) "history" else "queue") + if (dark) "-dark" else "-light"
            fun snapshot(suffix: String) {
                val bitmap = capture(view)
                try { save(bitmap, file + suffix) } finally { bitmap.recycle() }
            }
            snapshot("")
            val list = find { SemanticsActions.ScrollToIndex in it.config }
            assertTrue(requireNotNull(list.config[SemanticsActions.ScrollToIndex].action).invoke(23))
            idle()
            snapshot("-end")
            assertEquals(anchor, bounds(title))
            val last = bounds(item(24))
            assertTrue("last row $last", last.height > 0 && last.top >= anchor.bottom && last.bottom <= view.height)
        } finally {
            uiScope.cancel()
            if (history) ReceiveHistory.remove(activity)
            ctl.pause().stop().destroy()
        }
    }

    private fun semanticsOwner(v: View): ViewRootForTest? {
        if (v is ViewRootForTest) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) semanticsOwner(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun dialogButton(view: View, title: String): SemanticsNode {
        fun find(node: SemanticsNode): SemanticsNode? {
            if (SemanticsActions.OnClick in node.config &&
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith(title) } == true) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        return requireNotNull(find(requireNotNull(semanticsOwner(view)).semanticsOwner.rootSemanticsNode)) { "missing button $title" }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun narrowSendButtonsDoNotOverlap() {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val results = mutableListOf<String>()
            compose(ctl.get()) {
                FerryTheme(darkTheme = false) {
                    RemoteSendDialog(
                        SendTarget.Remote(RemotePeer("device", "pair", "书房电脑", online = true, line = "emqx"), true),
                        "书房电脑", listOf(PickedFile(android.net.Uri.parse("content://test/1"), 1024, "一份照片.jpg")),
                        false, { results.add("cancel") }, { results.add(if (it) "queue" else "send") }
                    )
                }
            }
            idle()
            val view = requireNotNull(ShadowDialog.getLatestDialog().window).decorView
            val bitmap = capture(view)
            try { save(bitmap, "real-send") } finally { bitmap.recycle() }
            val actions = listOf("确认发送", "加入待发送", "取消").map { dialogButton(view, it) }
            val (send, queue, cancel) = actions.map { it.boundsInWindow }
            for (r in listOf(send, queue, cancel)) {
                assertTrue("clipped button $r in ${view.width} x ${view.height}",
                    r.width > 0 && r.height > 0 && r.left >= 0 && r.top >= 0 && r.right <= view.width && r.bottom <= view.height)
            }
            assertTrue(send.bottom < minOf(queue.top, cancel.top))
            assertTrue("overlap: $queue and $cancel", queue.right < cancel.left)
            for (node in actions) assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(listOf("send", "queue", "cancel"), results)
        } finally { uiScope.cancel(); ctl.pause().stop().destroy() }
    }

    @Test fun firstUseWaitsThreeSeconds() {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            var accepted = 0
            compose(ctl.get()) {
                FerryTheme(darkTheme = true) { RemoteFirstUse({}, { accepted++ }) }
            }
            idle(250)
            val view = requireNotNull(ShadowDialog.getLatestDialog().window).decorView
            fun confirm() = dialogButton(view, "我知道了")
            assertTrue(SemanticsProperties.Disabled in confirm().config)
            assertFalse(SemanticsProperties.Disabled in dialogButton(view, "取消").config)
            val bitmap = capture(view)
            try { save(bitmap, "real-first-use") } finally { bitmap.recycle() }
            idle(2600)
            assertTrue(SemanticsProperties.Disabled in confirm().config)
            assertEquals(0, accepted)
            idle(300)
            assertFalse(SemanticsProperties.Disabled in confirm().config)
            assertTrue(confirm().config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(1, accepted)
        } finally { uiScope.cancel(); ctl.pause().stop().destroy() }
    }

    private fun settings(dark: Boolean) {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = ctl.get()
            val colors = if (dark) FerryDarkPalette else FerryLightPalette
            val root = activity.window.decorView
            val rows = Array(3) { Rect.Zero }
            var tapped = -1
            compose(activity) {
                FerryTheme(darkTheme = dark) {
                    Column(Modifier.fillMaxSize().background(colors.bg)) {
                        SettingsGroup("收发与保存") {
                            listOf("免确认设置", "接收与保存", "待发送").forEachIndexed { i, name ->
                                Box(Modifier.onGloballyPositioned { rows[i] = it.boundsInWindow() }) {
                                    SettingsLink(Icons.Outlined.Schedule, name, "设置说明", last = i == 2) { tapped = i }
                                }
                            }
                        }
                    }
                }
            }
            idle()
            val normal = capture(root)
            for ((i, row) in rows.withIndex()) {
                assertTrue(row.width > 0 && row.height > 0)
                val down = SystemClock.uptimeMillis()
                fun touch(action: Int) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, row.left + 5, row.center.y, 0)
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN)
                idle(180)
                val pressed = capture(root)
                fun changed(x: Float, y: Float) = normal.getPixel(x.toInt(), y.toInt()) != pressed.getPixel(x.toInt(), y.toInt())
                try {
                    save(pressed, "settings-$dark-$i")
                    for (x in listOf(row.left + 4, row.right - 5)) {
                        assertTrue("row $i did not fill $x", changed(x, row.center.y))
                    }
                    if (i == 0) assertFalse(changed(row.left + 1, row.top + 1))
                    if (i == 2) {
                        assertTrue(changed(row.center.x, row.bottom - 5))
                        assertFalse(changed(row.left + 1, row.bottom - 2))
                    }
                } finally { pressed.recycle() }
                touch(MotionEvent.ACTION_UP)
                idle()
                assertEquals(i, tapped)
            }
            normal.recycle()
        } finally { uiScope.cancel(); ctl.pause().stop().destroy() }
    }

    @Test fun bottomTabsLight() = bottomTabs(false, false)
    @Test fun bottomTabsDark() = bottomTabs(true, false)
    @Test fun bottomTabsReducedMotion() = bottomTabs(true, true)

    private fun bottomTabs(dark: Boolean, reduced: Boolean) {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = ctl.get()
        val root = activity.window.decorView
        val colors = if (dark) FerryDarkPalette else FerryLightPalette
        var bounds = Rect.Zero
        var selected by mutableStateOf(HomeTab.Send)
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + testClock +
            object : MotionDurationScale { override val scaleFactor = if (reduced) 0f else 1f })
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        try {
            activity.setContent(recomposer) {
                FerryTheme(darkTheme = dark) {
                    Column(Modifier.fillMaxSize().background(colors.bg)) {
                        Spacer(Modifier.weight(1f))
                        Box(Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }) {
                            BottomNav(selected, 0, 0) { selected = it }
                        }
                    }
                }
            }
            idle()
            val dp = activity.resources.displayMetrics.density
            val left = bounds.left.roundToInt()
            val top = bounds.top.roundToInt()
            val width = bounds.width.roundToInt()
            val step = (width - 16 * dp) / 4
            fun center(i: Int) = 8 * dp + step * (i + .5f)
            var down = 0L
            fun touch(i: Int, action: Int) {
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) down = now
                val event = MotionEvent.obtain(down, now, action, left + center(i), top + 28 * dp, 0)
                try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            val canvas = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            var previous = -1f
            fun frame(name: String): Float {
                root.draw(Canvas(canvas))
                val strip = Bitmap.createBitmap(canvas, left, top, width, (65 * dp).roundToInt())
                try {
                    if (name in listOf("held", "forward4", "reverse4", "settled")) save(strip, "nav-$dark-$reduced-$name")
                    // Sample above the icons, inside the moving capsule. Any second background would widen this band.
                    val pixels = (0 until width).map { strip.getPixel(it, (10.5f * dp).roundToInt()) }
                    val expected = colors.accentSoft.compositeOver(colors.surface).toArgb()
                    // The 8-bit rasterizer rounds premultiplied color components to whole bytes.
                    fun matches(pixel: Int) = listOf(0, 8, 16, 24).all { shift ->
                        kotlin.math.abs((pixel ushr shift and 255) - (expected ushr shift and 255)) <= 1
                    }
                    val filled = pixels.indices.filter { matches(pixels[it]) }
                    val stray = pixels.count { !matches(it) && it != colors.surface.toArgb() }
                    assertTrue("no capsule at $name", filled.isNotEmpty())
                    assertTrue("extra background at $name ($stray)", stray <= 12)
                    assertTrue("oversize capsule at $name", filled.last() - filled.first() <= 57 * dp)
                    val x = (filled.first() + filled.last()) / 2f
                    if (!reduced && previous >= 0) assertTrue("jump $previous -> $x at $name", kotlin.math.abs(x - previous) < step * .65f)
                    previous = x
                    return x
                } finally { strip.recycle() }
            }
            try {
                assertEquals(center(0), frame("start"), 2f)
                touch(1, MotionEvent.ACTION_DOWN)
                idle(180)
                assertEquals(center(0), frame("held"), 2f)
                touch(1, MotionEvent.ACTION_UP)
                repeat(5) { idle(15); frame("forward$it") }
                assertEquals(HomeTab.Realtime, selected)
                if (reduced) assertEquals(center(1), previous, 2f)
                else assertTrue("no intermediate tab", previous > center(0) && previous < center(1))
                touch(0, MotionEvent.ACTION_DOWN)
                idle(16)
                touch(0, MotionEvent.ACTION_UP)
                repeat(12) { idle(15); frame("reverse$it") }
                idle(500)
                assertEquals(HomeTab.Send, selected)
                assertEquals(center(0), frame("settled"), 2f)
                touch(1, MotionEvent.ACTION_DOWN)
                idle(250)
                touch(1, MotionEvent.ACTION_UP)
                repeat(36) { idle(15); frame("slow$it") }
                assertEquals(center(1), previous, 2f)
            } finally { canvas.recycle() }
        } finally { recomposer.cancel(); scope.cancel(); ctl.pause().stop().destroy() }
    }

    private fun slide(dark: Boolean) {
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = ctl.get()
        val root = activity.window.decorView
        var bounds = Rect.Zero
        var selected by mutableIntStateOf(0)
        val colors = if (dark) FerryDarkPalette else FerryLightPalette
        // Use a deterministic clock. Robolectric otherwise shares the host's animation scale.
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock +
            object : MotionDurationScale { override val scaleFactor = 1f })
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContent(recomposer) {
            FerryTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(colors.bg).padding(16.dp)) {
                    Box(Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }) {
                        RemoteSegments(listOf(0 to "免费地址", 1 to "自有域名"), selected) { selected = it }
                    }
                }
            }
        }
        var time = 0L
        fun advance(ms: Long) {
            var remaining = ms
            while (remaining > 0) {
                val step = remaining.coerceAtMost(16)
                ShadowLooper.idleMainLooper(step, TimeUnit.MILLISECONDS)
                time += step
                clock.sendFrame(time * 1_000_000L)
                ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
                remaining -= step
            }
        }
        advance(500)
        assertTrue(bounds.width > 0f)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        val out = File("build/snapshots/selection/" + if (dark) "dark" else "light").apply { mkdirs() }
        var down = 0L
        fun press(right: Boolean, action: Int) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val event = MotionEvent.obtain(down, now, action, bounds.left + bounds.width * (if (right) .75f else .25f), bounds.center.y, 0)
            try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        val artifacts = mutableListOf<String>()
        var previous = -1
        fun frame(name: String) {
            root.draw(Canvas(bitmap))
            val strip = Bitmap.createBitmap(bitmap, bounds.left.toInt(), bounds.top.toInt(), bounds.width.roundToInt(), bounds.height.roundToInt())
            strip.let { img ->
                File(out, "$name.png").outputStream().use { img.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val sample = (35 until img.width - 35).map { img.getPixel(it, 18) }
                val stray = sample.count { it != colors.fill.toArgb() && it != colors.surface.toArgb() }
                if (stray > 18) artifacts.add("$name=$stray")
                val start = sample.indexOf(colors.surface.toArgb())
                val end = sample.lastIndexOf(colors.surface.toArgb())
                if (start < 0 || end - start > img.width / 2 + 3 || end - start < img.width / 3) artifacts.add("$name width=" + (end-start))
                if (previous >= 0 && kotlin.math.abs(previous - start) > img.width * .4) artifacts.add("$name jump")
                previous = start
                img.recycle()
            }
        }
        try {
            frame("start")
            press(true, MotionEvent.ACTION_DOWN)
            advance(180)
            frame("held")
            press(true, MotionEvent.ACTION_UP)
            repeat(5) { advance(20); frame("forward$it") }
            assertEquals(1, selected)
            assertTrue("no intermediate frame", previous in 10..(bounds.width * .48f).toInt())
            press(false, MotionEvent.ACTION_DOWN)
            advance(25)
            press(false, MotionEvent.ACTION_UP)
            repeat(9) { advance(20); frame("reverse$it") }
            advance(500)
            frame("settled")
            assertEquals(0, selected)
            assertTrue(previous <= 3)
            press(true, MotionEvent.ACTION_DOWN)
            advance(250)
            press(true, MotionEvent.ACTION_UP)
            repeat(16) { advance(25); frame("slow$it") }
            assertEquals(1, selected)
            assertTrue("indicator did not settle on right", previous > bounds.width * .39f)
            assertTrue("extra paint $artifacts", artifacts.isEmpty())
        } finally {
            bitmap.recycle()
            recomposer.cancel()
            scope.cancel()
            ctl.pause().stop().destroy()
        }
    }
}
