package com.lsdlite.realtime

import android.content.ClipData
import android.graphics.ImageDecoder
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.SystemClock
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.RequiresApi
import java.io.IOException
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 复用已连接的无障碍服务，不抢 QQ 焦点，不启动 Activity，也不自动执行拖动。 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class QqDragOverlay(
    private val host: WechatPasteService,
    private val scope: CoroutineScope,
    private val startDrag: (View, ClipData, View.DragShadowBuilder, Int) -> Boolean = { source, clip, shadow, flags ->
        source.startDragAndDrop(clip, shadow, null, flags)
    },
) {
    private val windows by lazy { host.getSystemService(WindowManager::class.java) }
    private var bound: WechatPaste.Request? = null
    private var loading: Job? = null
    private var tile: View? = null
    private var heldPreview: View? = null
    private var dragging = false

    private fun dp(value: Int) = (value * host.resources.displayMetrics.density).roundToInt()

    private fun current(request: WechatPaste.Request) =
        bound === request && WechatPaste.pending.value === request &&
            SystemClock.elapsedRealtime() < request.expiresAt

    fun show(request: WechatPaste.Request) {
        if (bound === request) return
        hide()
        bound = request
        loading = scope.launch {
            try {
                val (clip, bitmap) = withContext(Dispatchers.IO) {
                    val data = RealtimeImageExport.qqDragImage(host, request)
                    val source = ImageDecoder.createSource(host.contentResolver, data.getItemAt(0).uri!!)
                    val preview = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        // 系统绘制拖动预览时可能使用软件画布，不能直接绘制硬件位图。
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width
                        val h = info.size.height
                        val scale = dp(89).toFloat() / maxOf(w, h)
                        if (scale < 1f) {
                            decoder.setTargetSize(maxOf(1, (w * scale).roundToInt()), maxOf(1, (h * scale).roundToInt()))
                        }
                    }
                    data to preview
                }
                // 缩略图解码期间可能已经切走、锁屏，或重新复制了另一张图片。
                if (!current(request)) return@launch
                val ui = PasteOverlayViews(host)
                val view = ui.qqTile(bitmap)
                view.setOnClickListener { WechatPaste.discard(request) }
                enableDrag(view, request, clip, ui.qqPreview(bitmap))
                windows.addView(view, layout())
                tile = view
            } catch (_: IOException) {
                unavailable(request)
            } catch (_: WindowManager.BadTokenException) {
                unavailable(request)
            } catch (_: SecurityException) {
                unavailable(request)
            }
        }
    }

    private fun unavailable(request: WechatPaste.Request) {
        if (!current(request)) return
        WechatPaste.discard(request)
        Toast.makeText(host, "无法拖图，请回 Ferry 重新复制或选择「分享图片」", Toast.LENGTH_SHORT).show()
    }

    private fun layout() = WindowManager.LayoutParams(
        dp(54), dp(52),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = dp(5)
        val bounds = windows.currentWindowMetrics.bounds
        y = (bounds.height() * if (bounds.width() > bounds.height()) 0.16f else 0.30f).roundToInt() - dp(26)
        title = "FerryQQDrag"
    }

    private fun showPreview(card: View) {
        val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        card.measure(free, free)
        card.layout(0, 0, card.measuredWidth, card.measuredHeight)
        val params = layout().apply {
            width = card.measuredWidth
            height = card.measuredHeight
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            y = if (y >= height + dp(6)) y - height - dp(6) else y + dp(58)
            title = "FerryQQPreview"
        }
        windows.addView(card, params)
        heldPreview = card
    }

    private fun hidePreview() {
        val card = heldPreview ?: return
        heldPreview = null
        windows.removeViewImmediate(card)
    }

    // 让预览跟在触点上方。下方留一段透明空间，避免手指遮住「松手即发」。
    private fun dragShadow(card: View) = object : View.DragShadowBuilder(card) {
        override fun onProvideShadowMetrics(size: Point, touch: Point) {
            size.set(card.width, card.height + dp(16))
            touch.set(size.x / 2, size.y - 1)
        }
    }

    private fun enableDrag(view: View, request: WechatPaste.Request, clip: ClipData, card: View) {
        val slop = ViewConfiguration.get(host).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var pressed = false
        view.setOnDragListener { source, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> dragging
                DragEvent.ACTION_DRAG_ENDED -> {
                    // 接收方报告的 result 不能证明已发送。无论松在哪里都只拖一次。
                    dragging = false
                    source.post { WechatPaste.discard(request) }
                    true
                }
                else -> false
            }
        }
        view.setOnTouchListener { source, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    pressed = !dragging && current(request)
                    if (pressed) {
                        try {
                            showPreview(card)
                        } catch (_: WindowManager.BadTokenException) {
                            pressed = false
                            unavailable(request)
                        } catch (_: SecurityException) {
                            pressed = false
                            unavailable(request)
                        }
                    }
                }
                MotionEvent.ACTION_MOVE -> if (pressed && hypot(event.x - startX, event.y - startY) > slop) {
                    pressed = false
                    hidePreview()
                    if (current(request)) {
                        dragging = true
                        val started = try {
                            startDrag(source, clip, dragShadow(card), View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ)
                        } catch (_: SecurityException) {
                            false
                        }
                        if (started) {
                            source.alpha = 0.17f
                        } else {
                            dragging = false
                            unavailable(request)
                        }
                    }
                }
                MotionEvent.ACTION_UP -> if (pressed) {
                    pressed = false
                    hidePreview()
                    source.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressed = false
                    hidePreview()
                }
            }
            true
        }
    }

    fun hide() {
        val request = bound ?: return
        bound = null
        loading?.cancel()
        loading = null
        hidePreview()
        val view = tile ?: return
        tile = null
        if (dragging) {
            dragging = false
            view.cancelDragAndDrop()
            WechatPaste.discard(request)
        }
        windows.removeViewImmediate(view)
    }
}
