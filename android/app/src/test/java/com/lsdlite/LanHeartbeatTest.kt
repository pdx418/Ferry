package com.lsdlite

import com.lsdlite.model.Device
import com.lsdlite.model.Favorite
import com.lsdlite.protocol.InfoResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanHeartbeatTest {
    private val pc = Device("电脑", "172.22.10.56", 53317, "https", "pc")

    @Test fun serviceOnlyRefreshesLatestScreenAndFallsBackAfterExit() {
        val calls = mutableListOf<String>()
        val previous: () -> Unit = { calls.add("旧界面") }
        val current: () -> Unit = { calls.add("当前界面") }
        try {
            LanHeartbeat.attach(previous)
            LanHeartbeat.attach(current)
            assertTrue(LanHeartbeat.refreshCurrent())
            LanHeartbeat.detach(previous)
            assertTrue(LanHeartbeat.refreshCurrent())
            assertEquals(listOf("当前界面", "当前界面"), calls)
        } finally {
            LanHeartbeat.detach(current)
            LanHeartbeat.detach(previous)
        }
        assertFalse(LanHeartbeat.refreshCurrent())
    }

    @Test fun minuteProbeIncludesOtherSubnetsWithoutAddingBluetoothOrPublicAddresses() {
        assertEquals(60_000L, LanHeartbeat.INTERVAL_MS)
        val recent = listOf(
            Recipient.lan(pc), Recipient("bt:123", "蓝牙"),
            Recipient.lan(pc.copy(ip = "198.18.0.1")), Recipient.lan(pc.copy(ip = "8.8.8.8")),
        )
        val favorites = listOf(Favorite("旧名称", pc.ip, pc.port), Favorite("家里", "192.168.1.3", pc.port))
        val targets = LanHeartbeat.targets(emptyList(), recent, favorites)
        assertEquals(listOf(pc.ip, "192.168.1.3"), targets.map { it.ip })
        assertEquals("pc", targets.first().fingerprint)
    }

    @Test fun currentConnectionHasPriorityOverOldMetadata() {
        val live = pc.copy(alias = "改名后", protocol = "http")
        assertEquals(listOf(live), LanHeartbeat.targets(listOf(live), listOf(Recipient.lan(pc)), emptyList()))
    }

    @Test fun failedProbeRemovesOnlyUnconfirmedAddresses() {
        val phone = pc.copy(ip = "172.25.8.12", fingerprint = "phone")
        val before = mapOf("pc" to 1L, "phone" to 2L)
        val latest = before + ("pc" to 3L) + ("new" to 4L)
        assertEquals(setOf(phone.key), LanHeartbeat.staleKeys(listOf(pc, phone), before, latest))
        assertTrue(LanHeartbeat.staleKeys(listOf(pc), before, latest).isEmpty())
    }

    @Test fun multicastAndReusedAddressesRequireAValidPeer() {
        assertNull(LanHeartbeat.confirmed(pc, InfoResponse(fingerprint = "other"), "me"))
        assertNull(LanHeartbeat.confirmed(pc, InfoResponse(fingerprint = "pc"), "pc"))
        val info = InfoResponse(alias = "台式机", fingerprint = "pc", deviceType = "desktop")
        assertEquals(pc.copy(alias = "台式机", deviceType = "desktop", registered = true),
            LanHeartbeat.confirmed(pc, info, "me"))
    }
}
