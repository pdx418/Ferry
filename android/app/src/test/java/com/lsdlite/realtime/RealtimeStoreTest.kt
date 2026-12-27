package com.lsdlite.realtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.TextShareHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RealtimeStoreTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("lsdlite", Context.MODE_PRIVATE).edit().clear().commit()
        RealtimeStore.init(ctx)
        RealtimeStore.clearAll()
        RealtimeStore.setViewingRealtime(false)
    }

    @Test
    fun favoritesSurviveExpiryAndClear() {
        val file = RealtimeStore.createImageTargetFile(ctx, "png").apply { writeBytes(byteArrayOf(42)) }
        val old = RealtimeStore.addOutgoingImage("Laptop", "蓝牙", file, "aBc.png", "旅行")!!
        RealtimeStore.toggleStar(old.id)
        try {
            repeat(102) { RealtimeStore.addOutgoingText("B", "Wi-Fi", "n$it") }
            assertEquals(101, RealtimeStore.messages.value.size)
            RealtimeStore.clearAll()
            val kept = RealtimeStore.messages.value.single()
            assertTrue(kept.starred && kept.matches("ABC") && kept.matches("旅行") && kept.matches("laptop"))
            assertTrue(file.exists())
        } finally {
            RealtimeStore.deleteMessage(old.id)
        }
        assertFalse(file.exists())
    }

    @Test
    fun confirmedRetryUpdatesDestinationWithoutDuplicatingHistory() {
        val old = RealtimeStore.addOutgoingText("A", "Wi-Fi", "重试", failed = true, targetKey = "wifi:a")!!
        RealtimeStore.updateMessageStatus(old.id, false, peerAlias = "B", channel = "蓝牙", targetKey = "bt:b")
        val updated = RealtimeStore.messages.value.single()
        assertEquals("bt:b", updated.targetKey)
        assertEquals("B", updated.peerAlias)
        assertEquals("蓝牙", updated.channel)
        assertFalse(updated.failed)
    }

    @Test
    fun textShareHelper_realtimeImageHelpers() {
        assertTrue(TextShareHelper.isRealtimeImageFileName("__ferry_clip_img__.png"))
        assertTrue(TextShareHelper.isRealtimeImageFileName("__ferry_clip_img__.jpg"))
        assertFalse(TextShareHelper.isRealtimeImageFileName("__ferry_clipboard__.txt"))
        assertFalse(TextShareHelper.isRealtimeImageFileName("photo.png"))

        assertEquals("__ferry_clip_img__.jpg", TextShareHelper.realtimeImageFileName("jpg"))
        assertEquals("__ferry_clip_img__.png", TextShareHelper.realtimeImageFileName("../bad!"))
        assertEquals("jpg", TextShareHelper.imageExtFromMimeOrName("image/jpeg", "foo.bin"))
        assertEquals("webp", TextShareHelper.imageExtFromMimeOrName(null, "shot.webp"))
        assertEquals("image/jpeg", TextShareHelper.imageMimeFromExt("jpg"))
    }

    @Test
    fun settingsStore_realtimeAutoCopyDefaultsFalse() {
        val store = SettingsStore(ctx)
        assertFalse(store.realtimeAutoCopy)
        store.realtimeAutoCopy = true
        assertTrue(SettingsStore(ctx).realtimeAutoCopy)
    }

    @Test
    fun filteredOrBackgroundMessagesRemainUnreadUntilActuallyVisible() {
        val owner = Any()
        RealtimeStore.setVisibleFilter(owner) { it.starred }
        try {
            RealtimeStore.addIncomingText("PC", "Wi-Fi", "not starred")
            assertEquals(1, RealtimeStore.unread.value)
            RealtimeStore.setVisibleFilter(owner, null)
            RealtimeStore.addIncomingText("PC", "Wi-Fi", "background")
            assertEquals(2, RealtimeStore.unread.value)
            RealtimeStore.setVisibleFilter(owner) { it.text == "background" }
            assertEquals(1, RealtimeStore.unread.value)
            RealtimeStore.setVisibleFilter(owner) { true }
            assertEquals(0, RealtimeStore.unread.value)
        } finally {
            RealtimeStore.setVisibleFilter(owner, null)
        }
    }

    @Test
    fun realtimeStore_unreadToastAndImageLifecycle() {
        RealtimeStore.setViewingRealtime(false)
        val msg = RealtimeStore.addIncomingText("PC", "Wi-Fi", "hello")
        assertNotNull(msg)
        assertEquals(1, RealtimeStore.unread.value)
        assertEquals(msg?.id, RealtimeStore.toast.value?.id)

        RealtimeStore.setViewingRealtime(true)
        assertEquals(0, RealtimeStore.unread.value)
        assertNull(RealtimeStore.toast.value)

        val imgFile = RealtimeStore.createImageTargetFile(ctx, "png")
        imgFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        val imgMsg = RealtimeStore.addIncomingImage("PC", "蓝牙", imgFile, "shot.png", "配文")
        assertNotNull(imgMsg)
        assertTrue(imgFile.exists())

        RealtimeStore.deleteMessage(imgMsg!!.id)
        assertFalse(imgFile.exists())
    }

    @Test
    fun realtimeStore_evictsOldestBeyondMaxEntries() {
        repeat(RealtimeStore.MAX_ENTRIES + 5) { idx ->
            RealtimeStore.addOutgoingText("PC", "Wi-Fi", "m-$idx")
        }
        val list = RealtimeStore.messages.value
        assertEquals(RealtimeStore.MAX_ENTRIES, list.size)
        assertEquals("m-5", list.first().text)
        assertEquals("m-${RealtimeStore.MAX_ENTRIES + 4}", list.last().text)
    }
}
