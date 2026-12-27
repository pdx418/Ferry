package com.lsdlite.realtime

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.lsdlite.MainActivity
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class WechatPasteService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windows by lazy { getSystemService(WindowManager::class.java) }
    private val qqDrag = QqDragOverlay(this, scope)
    private var inQq = false
    private var lastFocusUptime = 0L
    private var overlay: FrameLayout? = null
    private var button: Button? = null
    private var boundRequest: WechatPaste.Request? = null
    private var listening = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) WechatPaste.clear()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (listening) return
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        listening = true
        WechatPaste.setConnected(true)
        scope.launch {
            WechatPaste.pending.collectLatest { request ->
                refresh()
                if (request != null) {
                    delay(request.expiresAt - SystemClock.elapsedRealtime())
                    WechatPaste.discard(request)
                }
            }
        }
    }

    // 只检查编辑器的包名、输入类型和可接收格式，不获取窗口树、文字或剪贴板内容。
    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            if (WechatPaste.pending.value != null) {
                // 输入会话可能先于窗口通知就绪。与 AccessibilityEvent.eventTime 使用同一时钟。
                lastFocusUptime = SystemClock.uptimeMillis()
                setQqWindow(attribute.packageName == WechatPaste.QQ)
            }
            refresh()
        }

        override fun onFinishInput() {
            removeButton()
            super.onFinishInput()
        }
    }

    private fun acceptsImage(): Boolean {
        val info = inputMethod?.currentInputEditorInfo ?: return false
        return WechatPaste.accepts(info.packageName, info.inputType, info.contentMimeTypes)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (WechatPaste.pending.value == null || event == null) return
        val app = event.packageName?.toString() ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // 自己添加的浮窗和软键盘不代表用户切换了应用。
                if (app == packageName && event.className != MainActivity::class.java.name) return
                if (event.className == "android.inputmethodservice.SoftInputWindow") return
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (app != WechatPaste.WECHAT || event.className?.endsWith("EditText") != true) return
            }
            else -> return
        }
        // 快速经过桌面时，旧窗口的通知可能最后送达。按发生时间判断，真正切走仍立即隐藏。
        if (event.eventTime < lastFocusUptime) return
        lastFocusUptime = event.eventTime
        setQqWindow(app == WechatPaste.QQ)
        refresh()
        // 实体键盘或浮动键盘可能不占用屏幕底部空间，点到编辑框时也允许显示。
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) button?.visibility = View.VISIBLE
    }

    private fun setQqWindow(active: Boolean) {
        if (inQq == active) return
        inQq = active
        // 仅浮窗显示期间接收离开 QQ 的窗口切换通知，不接收其他应用的点击事件。
        // 不申请窗口内容权限，不访问事件文字，也不记录应用切换历史。
        val info = serviceInfo ?: return
        info.eventTypes = if (active) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            else AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_VIEW_CLICKED
        info.packageNames = if (active) null else arrayOf(WechatPaste.WECHAT, WechatPaste.QQ)
        serviceInfo = info
    }

    private fun refresh() {
        val request = WechatPaste.pending.value
        if (request == null || SystemClock.elapsedRealtime() >= request.expiresAt) {
            setQqWindow(false)
            qqDrag.hide()
            removeButton()
            return
        }
        if (inQq) {
            removeButton()
            qqDrag.show(request)
            return
        }
        qqDrag.hide()
        if (!acceptsImage() || inputMethod?.currentInputConnection == null) {
            removeButton()
            return
        }
        if (boundRequest === request) return
        removeButton()

        // 微信恢复会话时，输入框可能已有焦点但键盘未展开。此时不显示按钮，也不占点击区域。
        val capsule = makeButton(request)
        val root = FrameLayout(this).apply {
            addView(capsule)
            var keyboardOpen = false
            setOnApplyWindowInsetsListener { _, insets ->
                val visible = insets.isVisible(WindowInsets.Type.ime())
                if (visible || keyboardOpen) capsule.visibility = if (visible) View.VISIBLE else View.GONE
                keyboardOpen = visible
                insets
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(5)
            val bounds = windows.currentWindowMetrics.bounds
            y = (bounds.height() * if (bounds.width() > bounds.height()) 0.22f else 0.44f).toInt()
            title = "FerryWechatPaste"
        }
        try {
            windows.addView(root, params)
            overlay = root
            button = capsule
            boundRequest = request
            root.requestApplyInsets()
        } catch (_: WindowManager.BadTokenException) {
            WechatPaste.discard(request)
            Toast.makeText(this, "无法显示「贴上」，请在微信里长按输入框粘贴", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()

    private fun makeButton(request: WechatPaste.Request) = PasteOverlayViews(this).wechatButton().apply {
        visibility = View.GONE
        setOnClickListener { pasteOnce(request) }
    }

    private fun pasteOnce(request: WechatPaste.Request) {
        val connection = inputMethod?.currentInputConnection
        if (connection == null || !acceptsImage() || boundRequest !== request ||
            !WechatPaste.take(request, SystemClock.elapsedRealtime())
        ) {
            refresh()
            return
        }
        removeButton()
        // 只给当前输入连接分发一对粘贴按键。微信自己的预览及发送确认完全交给用户。
        val downAt = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            connection.sendKeyEvent(
                KeyEvent(
                    downAt, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_PASTE,
                    0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
                )
            )
        }
    }

    private fun removeButton() {
        val root = overlay ?: return
        overlay = null
        button = null
        boundRequest = null
        windows.removeViewImmediate(root)
    }

    override fun onInterrupt() = WechatPaste.clear()

    override fun onDestroy() {
        scope.cancel()
        WechatPaste.setConnected(false)
        qqDrag.hide()
        removeButton()
        if (listening) unregisterReceiver(screenOff)
        super.onDestroy()
    }
}
