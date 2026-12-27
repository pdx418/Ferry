package com.lsdlite.realtime

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.withClip
import com.lsdlite.R
import kotlin.math.roundToInt

/** 浮窗的可见部分贴边，外侧透明区域保留手指操作空间。 */
internal class PasteOverlayViews(private val context: Context) {
    private val density = context.resources.displayMetrics.density
    private val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    private val green = if (dark) Color.rgb(8, 116, 88) else Color.rgb(7, 105, 78)
    private val rim = if (dark) Color.rgb(232, 255, 246) else Color.WHITE

    private fun dp(value: Number) = (value.toFloat() * density).roundToInt()
    private fun rounded(radius: Float, color: Int = green, outline: Boolean = true) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius * density
            if (outline) setStroke(dp(1.5), rim)
        }

    // 默认 60 × 34 dp 的绿色胶囊，触控范围至少 70 × 48 dp。大号字体允许撑开。
    fun wechatButton() = Button(context).apply {
        setText(R.string.wechat_paste)
        textSize = 15f
        letterSpacing = 0.04f
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        stateListAnimator = null
        backgroundTintList = null
        val shape = InsetDrawable(rounded(48f), dp(3.5), dp(5.5), dp(3.5), dp(5.5))
        background = RippleDrawable(ColorStateList.valueOf(0x35FFFFFF), shape, null)
        minWidth = dp(70)
        minHeight = dp(48)
        minimumWidth = minWidth
        minimumHeight = minHeight
        setPadding(dp(14), dp(10), dp(14), dp(10))
        elevation = dp(3).toFloat()
    }

    // 拖动影子也会在软件画布上绘制，此时只设 clipToOutline 无法裁掉图片的四角。
    private fun photo(preview: Bitmap, radius: Float, scale: ImageView.ScaleType): ImageView =
        object : ImageView(context) {
            private val corners = Path()
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                val r = radius * density
                corners.rewind()
                corners.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), r, r, Path.Direction.CW)
            }
            override fun onDraw(canvas: Canvas) {
                canvas.withClip(corners) { super.onDraw(canvas) }
            }
        }.apply {
            scaleType = scale
            background = rounded(radius, Color.WHITE, outline = false)
            setImageBitmap(preview)
        }

    fun qqTile(preview: Bitmap) = FrameLayout(context).apply {
        contentDescription = context.getString(R.string.qq_drag_hint)
        minimumWidth = dp(54)
        minimumHeight = dp(52)
        // 44 dp 绿框外加一圈白边。宽图和长图居中裁剪，不留常驻白边。
        val frame = FrameLayout(context).apply {
            background = rounded(14.5f)
            elevation = dp(2).toFloat()
            addView(photo(preview, 10.5f, ImageView.ScaleType.CENTER_CROP),
                FrameLayout.LayoutParams(dp(39), dp(39), Gravity.CENTER))
        }
        addView(frame, FrameLayout.LayoutParams(dp(47), dp(47)).apply {
            marginStart = dp(2.5)
            topMargin = dp(2.5)
        })
        addView(ImageView(context).apply {
            background = rounded(10f)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(R.drawable.ic_qq_drag)
            elevation = dp(3).toFloat()
        }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.END or Gravity.BOTTOM).apply {
            marginEnd = dp(2)
        })
    }

    // 按住与拖动共用同一张预览卡。只有小图裁剪，核对时展示完整图片。
    fun qqPreview(preview: Bitmap) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = rounded(11f, outline = false)
        setPadding(dp(3), dp(3), dp(3), dp(2))
        addView(photo(preview, 8f, ImageView.ScaleType.FIT_CENTER), dp(89), dp(50))
        addView(TextView(context).apply {
            setText(R.string.qq_drag_caption)
            textSize = 12f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(21)
            setPadding(dp(5), 0, dp(5), 0)
        }, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
}
