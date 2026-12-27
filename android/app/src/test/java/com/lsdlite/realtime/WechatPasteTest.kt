package com.lsdlite.realtime

import android.text.InputType
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WechatPasteTest {
    private val chat = "com.tencent.mm"
    private val media = arrayOf("image/*", "video/*", "application/*")
    private val text = InputType.TYPE_CLASS_TEXT

    @After fun disconnect() = WechatPaste.setConnected(false)

    @Test fun acceptsWechatImageEditorsOnly() {
        assertTrue(WechatPaste.accepts(chat, 0x224001, media))
        assertTrue(WechatPaste.accepts(chat, text, arrayOf("image/png")))
        for (pkg in listOf(null, "", "com.tencent.mobileqq", "com.tencent.mm.extra")) {
            assertFalse(WechatPaste.accepts(pkg, text, media))
        }
        assertFalse(WechatPaste.accepts(chat, text, null))
        assertFalse(WechatPaste.accepts(chat, text, arrayOf("text/plain", "video/*")))
        assertFalse(WechatPaste.accepts(chat, InputType.TYPE_CLASS_NUMBER, media))
    }

    @Test fun passwordsAreNeverEligible() {
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        )) {
            assertFalse(WechatPaste.accepts(chat, text or variation, media))
        }
    }

    @Test fun oneTapPerCopyWithoutDisablingTheService() {
        WechatPaste.setConnected(true)
        repeat(2) {
            WechatPaste.imageCopied(100, "Ferry-a.png")
            val request = WechatPaste.pending.value!!
            assertTrue(WechatPaste.take(request, 101))
            assertFalse(WechatPaste.take(request, 102))
            assertNull(WechatPaste.pending.value)
            assertTrue(WechatPaste.connected.value)
        }
    }

    @Test fun previousTimerAndButtonCannotAffectNewCopy() {
        WechatPaste.setConnected(true)
        WechatPaste.imageCopied(100, "Ferry-first.png")
        val old = WechatPaste.pending.value!!
        WechatPaste.imageCopied(100, "Ferry-latest.png")
        val latest = WechatPaste.pending.value!!
        WechatPaste.discard(old)
        assertFalse(WechatPaste.take(old, 101))
        assertSame(latest, WechatPaste.pending.value)
        assertTrue(WechatPaste.take(latest, 102))
    }

    @Test fun timeoutAndScreenOffOnlyEndTheCurrentRequest() {
        WechatPaste.setConnected(true)
        WechatPaste.imageCopied(100, "Ferry-a.png")
        assertFalse(WechatPaste.take(WechatPaste.pending.value!!, 120_100))
        assertNull(WechatPaste.pending.value)
        WechatPaste.imageCopied(121_000, "Ferry-b.png")
        val fresh = WechatPaste.pending.value!!
        WechatPaste.clear()
        assertFalse(WechatPaste.take(fresh, 121_001))
        assertTrue(WechatPaste.connected.value)
    }

    @Test fun enablingOrReconnectingDoesNotExposePreviousCopies() {
        WechatPaste.imageCopied(100, "Ferry-a.png")
        WechatPaste.setConnected(true)
        assertNull(WechatPaste.pending.value)
        WechatPaste.imageCopied(101, "Ferry-b.png")
        WechatPaste.setConnected(false)
        WechatPaste.setConnected(true)
        assertNull(WechatPaste.pending.value)
    }
}
