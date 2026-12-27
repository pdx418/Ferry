package com.lsdlite.realtime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "notnight-xhdpi")
class PasteOverlayViewsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun render(view: View, name: String): Bitmap {
        val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(free, free)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val pixels = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(pixels))
        val folder = File("build/snapshots").apply { mkdirs() }
        File(folder, "paste-$name.png").outputStream().use {
            pixels.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        return pixels
    }

    @Test
    fun qqCropsOnlyTheSmallTileAndShowsTheWarningOnlyOnHold() {
        val ui = PasteOverlayViews(context)
        val panorama = Bitmap.createBitmap(400, 80, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(108, 66, 164))
        }
        val tile = ui.qqTile(panorama)
        val small = render(tile, "qq")
        assertEquals(108, small.width)
        assertEquals(104, small.height)
        val frame = tile.getChildAt(0) as FrameLayout
        val image = frame.getChildAt(0) as ImageView
        assertEquals(78, image.width)
        assertEquals(ImageView.ScaleType.CENTER_CROP, image.scaleType)
        assertEquals(panorama.getPixel(0, 0), small.getPixel(52, 20))
        assertEquals(Color.rgb(7, 105, 78), small.getPixel(16, 16))
        assertNotNull((tile.getChildAt(1) as ImageView).drawable)
        val card = ui.qqPreview(panorama)
        render(card, "hold")
        assertEquals(ImageView.ScaleType.FIT_CENTER, (card.getChildAt(0) as ImageView).scaleType)
        assertEquals("松手即发", (card.getChildAt(1) as TextView).text.toString())
    }

    @Test
    fun wechatHasAWhiteRimAndTransparentTouchSpace() {
        val button = PasteOverlayViews(context).wechatButton()
        val pixels = render(button, "wechat")
        assertEquals("贴上", button.text.toString())
        assertTrue(button.compoundDrawables.all { it == null })
        assertEquals(140, pixels.width)
        assertEquals(96, pixels.height)
        assertEquals(0, pixels.getPixel(70, 3))
        assertEquals(Color.WHITE, pixels.getPixel(70, 12))
        assertEquals(Color.rgb(7, 105, 78), pixels.getPixel(70, 17))
    }

    @Test
    fun textFitsWithLargeFontsAtNight() {
        val config = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            fontScale = 2f
        }
        val ui = PasteOverlayViews(context.createConfigurationContext(config))
        val button = ui.wechatButton()
        val pixels = render(button, "wechat-night-large")
        assertEquals(Color.rgb(8, 116, 88), pixels.getPixel(pixels.width / 2, 17))
        val card = ui.qqPreview(Bitmap.createBitmap(40, 160, Bitmap.Config.ARGB_8888))
        render(card, "hold-night-large")
        for (text in listOf(button, card.getChildAt(1) as TextView)) {
            assertEquals(1, text.lineCount)
            assertTrue(text.layout.height <= text.height - text.paddingTop - text.paddingBottom)
            assertEquals(0, text.layout.getEllipsisCount(0))
        }
    }
}
