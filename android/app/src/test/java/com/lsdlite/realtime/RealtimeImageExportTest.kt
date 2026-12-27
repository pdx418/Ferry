package com.lsdlite.realtime

import android.accessibilityservice.InputMethod
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Point
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.text.InputType
import android.view.DragEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.lsdlite.prefs.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.DragEventBuilder
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

// AndroidX 1.18 的目录判断写死了 '/'，Robolectric 在 Windows 使用宿主路径。
// 仅替换路径分隔符，真实的路径配置、URI 分发、权限标记和文件读取仍走 AndroidX。
@Implements(className = "androidx.core.content.FileProvider\$SimplePathStrategy", isInAndroidSdk = false)
class HostFileProviderPaths {
    @Implementation
    fun belongsToRoot(filePath: String, rootPath: String): Boolean =
        filePath.startsWith(rootPath.trimEnd(File.separatorChar) + File.separator)
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], instrumentedPackages = ["androidx.core.content"], shadows = [HostFileProviderPaths::class])
class RealtimeImageExportTest {
    private lateinit var context: Context
    private lateinit var clipboard: ClipboardManager
    private lateinit var qqProvider: QqDragProvider

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        clipboard = context.getSystemService(ClipboardManager::class.java)!!
        // 每个用例都有新沙箱，先按清单挂载 Provider，避免复用上一沙箱的路径。
        val authority = "${context.packageName}.fileprovider"
        val info = context.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
        val provider = FileProvider().also { it.attachInfo(context, info) }
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val drag = "${context.packageName}.qqdrag"
        val dragInfo = context.packageManager.resolveContentProvider(drag, PackageManager.GET_META_DATA)!!
        qqProvider = QqDragProvider().also { it.attachInfo(context, dragInfo) }
        ShadowContentResolver.registerProviderInternal(drag, qqProvider)
        SettingsStore(context).realtimeAutoCopy = false
        RealtimeStore.init(context)
        RealtimeStore.clearAll()
        WechatPaste.setConnected(true)
    }

    @After
    fun disconnectPasteService() = WechatPaste.setConnected(false)

    private fun encoded(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(9, 7, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff26745a.toInt())
        return ByteArrayOutputStream().use {
            assertTrue(bitmap.compress(format, 100, it))
            bitmap.recycle()
            it.toByteArray()
        }
    }

    // 刻意使用不可信后缀与配文，检查导出格式和分享内容。
    private fun message(bytes: ByteArray, ext: String = "png"): RealtimeMessage {
        val file = RealtimeStore.createImageTargetFile(context, ext).apply { writeBytes(bytes) }
        return RealtimeStore.addIncomingImage("电脑", "Wi-Fi", file, "剪贴板.$ext", "不要分享配文")!!
    }

    private fun read(uri: Uri) = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    private fun assertImage(clip: ClipData, expectedMime: String): Uri {
        assertEquals(1, clip.itemCount)
        assertTrue(clip.description.hasMimeType(expectedMime))
        assertFalse(clip.description.hasMimeType("text/plain"))
        val item = clip.getItemAt(0)
        assertEquals(null, item.text)
        val uri = item.uri!!
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        assertEquals(expectedMime, context.contentResolver.getType(uri))
        return uri
    }

    @Test
    fun copyPreservesBytesAndSurvivesDeletionAndLaterCopies() = runBlocking {
        val original = encoded(Bitmap.CompressFormat.PNG)
        val msg = message(original, "jpg")
        assertTrue(RealtimeStore.copyForUser(context, msg))
        val first = assertImage(clipboard.primaryClip!!, "image/png")
        RealtimeStore.deleteMessage(msg.id)
        assertFalse(File(msg.imagePath!!).exists())
        assertArrayEquals(original, read(first))

        val photo = encoded(Bitmap.CompressFormat.JPEG)
        assertTrue(RealtimeStore.copyForUser(context, message(photo)))
        val next = assertImage(clipboard.primaryClip!!, "image/jpeg")
        assertNotEquals(first, next)
        RealtimeStore.clearAll()
        assertArrayEquals(photo, read(next))
        assertArrayEquals(original, read(first))
    }

    @Test
    fun staticWebpBecomesARealPngWithoutTouchingHistory() {
        val bytes = encoded(Bitmap.CompressFormat.WEBP_LOSSLESS)
        val msg = message(bytes)
        assertTrue(RealtimeStore.copyToSystemClipboard(context, msg))
        val png = read(assertImage(clipboard.primaryClip!!, "image/png"))
        assertArrayEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10), png.copyOf(8))
        val decoded = BitmapFactory.decodeByteArray(png, 0, png.size)!!
        assertEquals(9, decoded.width)
        assertEquals(7, decoded.height)
        assertEquals(0xff26745a.toInt(), decoded.getPixel(0, 0))
        decoded.recycle()
        assertArrayEquals(bytes, File(msg.imagePath!!).readBytes())
    }

    @Test
    fun gifDoesNotGetFlattenedIntoAPng() {
        // 两帧 1×1 GIF，复制后帧和时序都必须保留。
        val gif = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7")
        assertTrue(RealtimeStore.copyToSystemClipboard(context, message(gif)))
        assertArrayEquals(gif, read(assertImage(clipboard.primaryClip!!, "image/gif")))
    }

    @Test
    fun sharingOffersOneReadOnlyOriginalAndLeavesClipboardAlone() {
        val bytes = encoded(Bitmap.CompressFormat.WEBP_LOSSLESS)
        val msg = message(bytes)
        clipboard.setPrimaryClip(ClipData.newPlainText("before", "保留剪贴板"))
        val chooser = RealtimeImageExport.shareChooser(context, msg)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/webp", send.type)
        assertFalse(send.hasExtra(Intent.EXTRA_TEXT))
        val uri = assertImage(send.clipData!!, "image/webp")
        assertEquals(uri, send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(uri, chooser.clipData!!.getItemAt(0).uri)
        for (intent in listOf(send, chooser)) {
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        assertEquals("保留剪贴板", clipboard.primaryClip!!.getItemAt(0).text)
        RealtimeStore.clearAll()
        assertArrayEquals(bytes, read(uri))
    }

    @Test
    fun onlyVerifiedManualImagesPrepareWechatPaste() = runBlocking {
        val image = message(encoded(Bitmap.CompressFormat.PNG))
        assertTrue(RealtimeStore.copyForUser(context, image))
        assertNotNull(WechatPaste.pending.value)
        val text = RealtimeStore.addIncomingText("电脑", "Wi-Fi", "文字")!!
        assertTrue(RealtimeStore.copyForUser(context, text))
        assertNull(WechatPaste.pending.value)
        assertTrue(RealtimeStore.copyForUser(context, image))
        assertNotNull(WechatPaste.pending.value)
        RealtimeStore.deleteMessage(image.id)
        assertFalse(RealtimeStore.copyForUser(context, image))
        assertNull(WechatPaste.pending.value)
    }

    @Test
    fun dragUsesOnlyTheNewestVerifiedImageEvenAfterHistoryDeletion() = runBlocking {
        assertTrue(RealtimeStore.copyForUser(context, message(encoded(Bitmap.CompressFormat.PNG))))
        val previous = WechatPaste.pending.value!!
        val jpg = encoded(Bitmap.CompressFormat.JPEG)
        assertTrue(RealtimeStore.copyForUser(context, message(jpg)))
        val request = WechatPaste.pending.value!!
        val original = clipboard.primaryClip!!.getItemAt(0).uri!!
        assertNotEquals(previous.imageName, request.imageName)
        RealtimeStore.clearAll()
        val clip = RealtimeImageExport.qqDragImage(context, request)
        val target = clip.getItemAt(0).uri!!
        assertEquals(1, clip.itemCount)
        assertEquals("${context.packageName}.qqdrag", target.authority)
        assertTrue(clip.description.hasMimeType("image/jpeg"))
        assertArrayEquals(jpg, read(target))
        assertEquals(original, clipboard.primaryClip!!.getItemAt(0).uri)
        WechatPaste.discard(previous)
        assertSame(request, WechatPaste.pending.value)
        WechatPaste.discard(request)
        assertFalse(WechatPaste.take(request, SystemClock.elapsedRealtime()))
    }

    @Test
    fun qqDragOnlyGrantsReadsToTheExactReceiver() {
        val bytes = encoded(Bitmap.CompressFormat.PNG)
        assertTrue(RealtimeStore.copyToSystemClipboard(context, message(bytes)))
        val uri = RealtimeImageExport.qqDragImage(context, WechatPaste.pending.value!!).getItemAt(0).uri!!
        val provider = shadowOf(qqProvider)
        val oldUid = Binder.getCallingUid()
        try {
            ShadowBinder.setCallingUid(Process.myUid() + 1)
            for (other in listOf("com.tencent.mm", "com.tencent.mobileqq.extra")) {
                provider.setCallingPackage(other)
                assertThrows(FileNotFoundException::class.java) { qqProvider.openFile(uri, "r") }
            }
            provider.setCallingPackage("com.tencent.mobileqq")
            assertThrows(FileNotFoundException::class.java) { qqProvider.openFile(uri, "rw") }
            ParcelFileDescriptor.AutoCloseInputStream(qqProvider.openFile(uri, "r")).use {
                assertArrayEquals(bytes, it.readBytes())
            }
        } finally {
            ShadowBinder.setCallingUid(oldUid)
            provider.setCallingPackage(null)
        }
    }

    private fun dragTile(service: WechatPasteService, title: String = "FerryQQDrag"): View? {
        val windows = Shadow.extract<ShadowWindowManagerImpl>(service.getSystemService(WindowManager::class.java))
        return windows.views.singleOrNull {
            it.isAttachedToWindow && (it.layoutParams as? WindowManager.LayoutParams)?.title == title
        }
    }

    private fun awaitTile(service: WechatPasteService): View {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (dragTile(service) == null && System.nanoTime() < deadline) {
            Thread.sleep(10)
            ShadowLooper.idleMainLooper()
        }
        return requireNotNull(dragTile(service)) { "应在切入 QQ 后显示一张缩略图" }
    }

    private fun withCopiedImage(block: (WechatPasteService) -> Unit) {
        val controller = Robolectric.buildService(WechatPasteService::class.java).create()
        try {
            val service = controller.get()
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            assertTrue(RealtimeStore.copyToSystemClipboard(context, message(encoded(Bitmap.CompressFormat.PNG))))
            ShadowLooper.idleMainLooper()
            block(service)
        } finally {
            controller.destroy()
        }
    }

    private fun WechatPasteService.windowChanged(pkg: String, at: Long = SystemClock.uptimeMillis()) {
        onAccessibilityEvent(AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = pkg
            eventTime = at
        })
        ShadowLooper.idleMainLooper()
    }

    private fun WechatPasteService.wechatClick(at: Long = SystemClock.uptimeMillis()) {
        onAccessibilityEvent(AccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED).apply {
            eventTime = at
            packageName = WechatPaste.WECHAT
            className = "android.widget.EditText"
        })
    }

    @Test
    fun lateHomeEventDoesNotHideQqButANewHomeEventDoes() = withCopiedImage { service ->
        // 真机上回桌面后约 340 ms 打开 QQ，桌面的旧通知在约 520 ms 时才到。
        val homeAt = SystemClock.uptimeMillis()
        ShadowLooper.idleMainLooper(340, TimeUnit.MILLISECONDS)
        service.windowChanged(WechatPaste.QQ)
        val tile = awaitTile(service)
        ShadowLooper.idleMainLooper(180, TimeUnit.MILLISECONDS)
        service.windowChanged("com.miui.home", homeAt)
        assertSame(tile, dragTile(service))

        service.windowChanged("com.miui.home")
        assertNull(dragTile(service))
        assertNotNull(WechatPaste.pending.value)
    }

    @Test
    fun qqEditorAlsoRejectsAnOlderWindowBeforeQqWindowNotification() = withCopiedImage { service ->
        val old = SystemClock.uptimeMillis()
        ShadowLooper.idleMainLooper(320, TimeUnit.MILLISECONDS)
        service.onCreateInputMethod().onStartInput(EditorInfo().apply { packageName = WechatPaste.QQ }, false)
        val tile = awaitTile(service)
        service.windowChanged(WechatPaste.WECHAT, old)
        assertSame(tile, dragTile(service))
    }

    @Test
    fun oldWechatTapAndKeyboardDoNotOverrideRealAppSwitches() = withCopiedImage { service ->
        val oldTap = SystemClock.uptimeMillis()
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        service.windowChanged(WechatPaste.QQ)
        val tile = awaitTile(service)
        service.wechatClick(oldTap)
        assertSame(tile, dragTile(service))

        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        val leftQq = SystemClock.uptimeMillis()
        ShadowLooper.idleMainLooper(30, TimeUnit.MILLISECONDS)
        service.onAccessibilityEvent(AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            eventTime = SystemClock.uptimeMillis()
            packageName = "keyboard.app"
            className = "android.inputmethodservice.SoftInputWindow"
        })
        assertSame(tile, dragTile(service))
        service.windowChanged("other.app", leftQq)
        assertNull(dragTile(service))
    }

    @Test
    fun wechatPasteSurvivesDelayedHomeAndQqWindows() = withCopiedImage { service ->
        val old = SystemClock.uptimeMillis()
        ShadowLooper.idleMainLooper(330, TimeUnit.MILLISECONDS)
        // Robolectric 不会连接真实输入法，给 Android 14 的输入会话提供一个空连接。
        val ime = service.onCreateInputMethod()
        ReflectionHelpers.setField(service, "mInputMethod", ime)
        val connection = Shadow.newInstanceOf("com.android.internal.inputmethod.RemoteAccessibilityInputConnection")
        val editor = EditorInfo().apply {
            packageName = WechatPaste.WECHAT
            inputType = InputType.TYPE_CLASS_TEXT
            contentMimeTypes = arrayOf("image/*")
        }
        InputMethod::class.java.getDeclaredMethod("startInput", connection.javaClass, EditorInfo::class.java)
            .apply { isAccessible = true }.invoke(ime, connection, editor)
        ShadowLooper.idleMainLooper()
        service.wechatClick()
        val root = dragTile(service, "FerryWechatPaste") as FrameLayout
        assertEquals(View.VISIBLE, root.getChildAt(0).visibility)
        service.windowChanged("com.miui.home", old)
        assertSame(root, dragTile(service, "FerryWechatPaste"))
        service.windowChanged(WechatPaste.QQ, old)
        assertSame(root, dragTile(service, "FerryWechatPaste"))
        assertEquals(View.VISIBLE, root.getChildAt(0).visibility)
        assertNull(dragTile(service))
        ime.onFinishInput()
        assertNull(dragTile(service, "FerryWechatPaste"))
    }

    @Test
    fun qqWindowShowsWithoutKeyboardAndHidesOnExitOrTap() {
        val controller = Robolectric.buildService(WechatPasteService::class.java).create()
        val service = controller.get()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        fun tile() = dragTile(service)
        fun enter(pkg: String) = service.windowChanged(pkg)
        try {
            enter(WechatPaste.QQ)
            assertNull(tile())
            assertTrue(RealtimeStore.copyToSystemClipboard(context, message(encoded(Bitmap.CompressFormat.PNG))))
            enter("com.tencent.mobileqq.extra")
            assertNull(tile())
            enter(WechatPaste.QQ)
            val first = awaitTile(service)
            val params = first.layoutParams as WindowManager.LayoutParams
            assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params.type)
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            val density = service.resources.displayMetrics.density
            assertEquals((54 * density).roundToInt(), params.width)
            assertEquals((52 * density).roundToInt(), params.height)
            assertEquals((5 * density).roundToInt(), params.x)
            enter(WechatPaste.QQ)
            assertSame(first, tile())
            val down = SystemClock.uptimeMillis()
            val press = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            assertTrue(first.dispatchTouchEvent(press))
            press.recycle()
            ShadowLooper.idleMainLooper()
            assertNotNull(dragTile(service, "FerryQQPreview"))
            enter("other.app")
            assertNull(tile())
            assertNull(dragTile(service, "FerryQQPreview"))
            assertNotNull(WechatPaste.pending.value)
            enter(WechatPaste.QQ)
            assertTrue(awaitTile(service).performClick())
            ShadowLooper.idleMainLooper()
            assertNull(WechatPaste.pending.value)
            assertNull(tile())
            enter(WechatPaste.QQ)
            assertNull(tile())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun gestureHandsOffExactBytesOnceAndEndsForEitherDropResult() {
        val controller = Robolectric.buildService(WechatPasteService::class.java).create()
        val service = controller.get()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val handedOff = mutableListOf<ClipData>()
        // 单测在交给系统时记录内容和授权标记。跨应用投递由手机上的 QQ 验证。
        val overlay = QqDragOverlay(service, scope) { source, data, shadow, flags ->
            assertSame(dragTile(service), source)
            assertNull(dragTile(service, "FerryQQPreview"))
            val size = Point()
            val touch = Point()
            shadow.onProvideShadowMetrics(size, touch)
            assertTrue(size.x > source.width)
            assertEquals(size.x / 2, touch.x)
            assertEquals(size.y - 1, touch.y)
            val pixels = Bitmap.createBitmap(size.x, size.y, Bitmap.Config.ARGB_8888)
            shadow.onDrawShadow(Canvas(pixels))
            assertNotEquals(0, pixels.getPixel(size.x / 2, size.y / 2))
            assertEquals(0, pixels.getPixel(touch.x, touch.y))
            assertEquals(View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ, flags)
            handedOff.add(data)
        }
        try {
            for (accepted in listOf(false, true)) {
                val bytes = encoded(Bitmap.CompressFormat.PNG)
                assertTrue(RealtimeStore.copyToSystemClipboard(context, message(bytes)))
                overlay.show(WechatPaste.pending.value!!)
                val source = awaitTile(service)
                handedOff.clear()
                val down = SystemClock.uptimeMillis()
                fun touch(action: Int, x: Float) {
                    val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, 60f, 0)
                    try {
                        assertTrue(source.dispatchTouchEvent(e))
                    } finally {
                        e.recycle()
                    }
                }
                touch(MotionEvent.ACTION_DOWN, 40f)
                touch(MotionEvent.ACTION_MOVE, 41f)
                ShadowLooper.idleMainLooper()
                val preview = requireNotNull(dragTile(service, "FerryQQPreview"))
                val params = preview.layoutParams as WindowManager.LayoutParams
                assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
                touch(MotionEvent.ACTION_CANCEL, 41f)
                assertNull(dragTile(service, "FerryQQPreview"))
                assertSame(source, dragTile(service))
                assertNotNull(WechatPaste.pending.value)
                assertTrue(handedOff.isEmpty())
                touch(MotionEvent.ACTION_DOWN, 40f)
                touch(MotionEvent.ACTION_MOVE, 200f)
                touch(MotionEvent.ACTION_MOVE, 220f)
                val sent = handedOff.single()
                val uri = sent.getItemAt(0).uri!!
                assertArrayEquals(bytes, read(uri))
                val drag = DragEventBuilder.newBuilder().setClipDescription(sent.description)
                assertTrue(source.dispatchDragEvent(drag.setAction(DragEvent.ACTION_DRAG_STARTED).build()))
                source.dispatchDragEvent(drag.setAction(DragEvent.ACTION_DRAG_ENDED).setResult(accepted).build())
                ShadowLooper.idleMainLooper()
                assertNull(WechatPaste.pending.value)
                overlay.hide()
                assertNull(dragTile(service))
            }
        } finally {
            scope.cancel()
            overlay.hide()
            controller.destroy()
        }
    }

    @Test
    fun unreadableOrMissingImageReportsFailureWithoutReplacingText() {
        val text = RealtimeStore.addIncomingText("电脑", "Wi-Fi", "保留文字")!!
        assertTrue(RealtimeStore.copyToSystemClipboard(context, text))
        val corrupt = message(byteArrayOf(1, 2, 3, 4))
        assertFalse(RealtimeStore.copyToSystemClipboard(context, corrupt))
        val gone = message(encoded(Bitmap.CompressFormat.PNG))
        RealtimeStore.deleteMessage(gone.id)
        assertFalse(RealtimeStore.copyToSystemClipboard(context, gone))
        assertTrue(runCatching { RealtimeImageExport.shareChooser(context, gone) }.isFailure)
        assertEquals("保留文字", clipboard.primaryClip!!.getItemAt(0).text)
    }

    @Test
    fun changedClipboardDoesNotReportSuccess() {
        val msg = message(encoded(Bitmap.CompressFormat.PNG))
        val listener = object : ClipboardManager.OnPrimaryClipChangedListener {
            override fun onPrimaryClipChanged() {
                clipboard.removePrimaryClipChangedListener(this)
                clipboard.setPrimaryClip(ClipData.newPlainText("interrupted", "较新的内容"))
            }
        }
        clipboard.addPrimaryClipChangedListener(listener)
        try {
            assertFalse(RealtimeStore.copyToSystemClipboard(context, msg))
            assertNull(WechatPaste.pending.value)
            assertEquals("较新的内容", clipboard.primaryClip!!.getItemAt(0).text)
        } finally {
            clipboard.removePrimaryClipChangedListener(listener)
        }
    }

    @Test
    fun cacheLimitsDoNotEvictTheNewestImageOrOtherFiles() {
        val original = encoded(Bitmap.CompressFormat.PNG)
        val msg = message(original)
        val dir = File(context.cacheDir, "realtime_exports/clipboard").apply { mkdirs() }
        val sentinel = File(context.cacheDir, "other-cache").apply { writeText("keep") }
        val old = File(dir, "large").apply {
            java.io.RandomAccessFile(this, "rw").use { it.setLength(64L * 1024 * 1024) }
            setLastModified(System.currentTimeMillis() - 60_000)
        }
        val first = assertImage(RealtimeImageExport.clipboardImage(context, msg), "image/png")
        assertArrayEquals(original, read(first))
        assertFalse(old.exists())
        repeat(70) { File(dir, "entry-$it").writeBytes(original) }
        val latest = assertImage(RealtimeImageExport.clipboardImage(context, msg), "image/png")
        assertTrue(dir.listFiles()!!.size <= 64)
        assertArrayEquals(original, read(latest))
        assertEquals("keep", sentinel.readText())
    }

    @Test
    fun automaticCopyUsesTheSameImageCache() {
        val bytes = encoded(Bitmap.CompressFormat.PNG)
        val store = SettingsStore(context)
        store.realtimeAutoCopy = true
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("before", "之前"))
            val msg = message(bytes, "jpg")
            val deadline = System.nanoTime() + 3_000_000_000L
            while (clipboard.primaryClip?.getItemAt(0)?.uri == null && System.nanoTime() < deadline) Thread.sleep(10)
            val uri = assertImage(clipboard.primaryClip!!, "image/png")
            assertNull(WechatPaste.pending.value)
            RealtimeStore.deleteMessage(msg.id)
            assertArrayEquals(bytes, read(uri))
        } finally {
            store.realtimeAutoCopy = false
        }
    }

    @Test
    fun expiredCopiesArePurgedWithoutDeletingHistoryOrFreshShares() {
        val original = encoded(Bitmap.CompressFormat.PNG)
        val msg = message(original)
        val uri = assertImage(RealtimeImageExport.clipboardImage(context, msg), "image/png")
        val file = File(context.cacheDir, "realtime_exports/clipboard/${File(uri.lastPathSegment!!).name}")
        assertTrue(file.setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000L))
        val chooser = RealtimeImageExport.shareChooser(context, msg)
        val share = chooser.clipData!!.getItemAt(0).uri!!
        RealtimeImageExport.clean(context)
        assertFalse(file.exists())
        assertArrayEquals(original, read(share))
        assertArrayEquals(original, File(msg.imagePath!!).readBytes())
    }
}
