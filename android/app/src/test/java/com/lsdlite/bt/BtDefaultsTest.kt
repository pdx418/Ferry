package com.lsdlite.bt

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lsdlite.prefs.SettingsStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BtDefaultsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("lsdlite", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun settingsStore_bluetoothDefaultsToEnabled_andRemembersManualOff() {
        val store = SettingsStore(ctx)
        assertTrue(store.bluetoothEnabled)
        assertFalse(store.btAutoPrompted)

        store.bluetoothEnabled = false
        store.btAutoPrompted = true

        val reloaded = SettingsStore(ctx)
        assertFalse(reloaded.bluetoothEnabled)
        assertTrue(reloaded.btAutoPrompted)
    }

    @Test
    fun btController_permissionDenied_updatesStateWithoutCrash() {
        BtController.init(ctx, autoEnable = false)
        BtController.onPermissionDenied()
        assertFalse(BtController.link.value.enabled)
        assertTrue(BtController.link.value.status.contains("蓝牙权限"))
    }
}
