package com.lsdlite

import com.lsdlite.model.Device
import com.lsdlite.net.HttpTransport
import com.lsdlite.receive.ReceiveServer
import com.lsdlite.ui.SendTarget
import com.lsdlite.ui.lanAddress
import com.lsdlite.ui.networkLabel
import com.lsdlite.ui.pickRealtimeTarget
import com.lsdlite.ui.sortRealtimeTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalIpFilterTest {

    @Test
    fun networkLabel_prefersHotspotAddressAndDistinguishesMobileFromOffline() {
        val initial = UiState()
        assertEquals("暂无局域网地址", initial.networkLabel)
        val offline = initial.copy(localIp = "未联网", remoteLocal = initial.remoteLocal.copy(ready = true))
        assertEquals("未联网", offline.networkLabel)
        val online = offline.copy(remote = offline.remote.copy(online = true))
        assertEquals("网络已连接", online.networkLabel)
        val mobile = online.copy(remote = online.remote.copy(mobile = true))
        assertNull(mobile.lanAddress)
        assertEquals("移动或计费网络", mobile.networkLabel)
        val hotspot = mobile.copy(localIp = "192.0.2.1")
        assertEquals(hotspot.localIp, hotspot.networkLabel)
        assertEquals(hotspot.localIp, hotspot.lanAddress)
    }

    @Test
    fun selectPhysicalIpv4_filtersVpnTunAndPrefersWlan() {
        val picked = MainViewModel.selectPhysicalIpv4(
            listOf(
                "tun0" to "172.19.0.1",
                "tun1" to "198.18.0.1",
                "rmnet_data0" to "10.66.1.2",
                "wlan0" to "192.168.1.23",
            )
        )
        assertEquals("192.168.1.23", picked)
    }

    @Test
    fun selectPhysicalIpv4_fallsBackWhenOnlyVpnExists() {
        val picked = MainViewModel.selectPhysicalIpv4(
            listOf(
                "tun0" to "198.18.0.1",
                "wg0" to "10.8.0.2",
            )
        )
        assertEquals("10.8.0.2", picked)
        assertNull(MainViewModel.selectPhysicalIpv4(emptyList()))
    }

    @Test
    fun virtualMatchers_behaveAccurately() {
        assertTrue(MainViewModel.isVirtualInterfaceName("tun0"))
        assertTrue(MainViewModel.isVirtualInterfaceName("wg0"))
        assertTrue(MainViewModel.isVirtualInterfaceName("clash-meta"))
        assertFalse(MainViewModel.isVirtualInterfaceName("wlan0"))
        assertFalse(MainViewModel.isVirtualInterfaceName("eth0"))

        assertTrue(MainViewModel.isVirtualOrProxyIp("198.18.0.1"))
        assertTrue(MainViewModel.isVirtualOrProxyIp("169.254.1.2"))
        assertFalse(MainViewModel.isVirtualOrProxyIp("172.22.10.56"))
    }

    @Test
    fun selectPhysicalIpv4_prefersUsbTetheringRndisOverCellularRmnet() {
        val picked = MainViewModel.selectPhysicalIpv4(
            listOf(
                "rmnet_data6" to "10.34.68.8",
                "rndis0" to "10.42.12.59",
            )
        )
        assertEquals("10.42.12.59", picked)
        assertTrue(MainViewModel.isCellularInterfaceName("rmnet_data6"))
        assertFalse(MainViewModel.isCellularInterfaceName("rndis0"))
    }

    @Test
    fun subnetHostsFor_generatesPhysicalSlash24AndSkipsSelfOrProxy() {
        val hosts = MainViewModel.subnetHostsFor("172.22.10.56")
        assertEquals(253, hosts.size)
        assertTrue(hosts.contains("172.22.10.1"))
        assertTrue(hosts.contains("172.22.10.254"))
        assertFalse(hosts.contains("172.22.10.56"))
        assertFalse(hosts.contains("172.22.10.0"))
        assertFalse(hosts.contains("172.22.10.255"))

        assertTrue(MainViewModel.subnetHostsFor("198.18.0.1").isEmpty())
        assertTrue(MainViewModel.subnetHostsFor("未联网").isEmpty())
    }

    @Test
    fun httpTransport_privateLanAndSubnetMatchers() {
        assertTrue(HttpTransport.isPrivateLanIpv4("172.22.10.56"))
        assertTrue(HttpTransport.isPrivateLanIpv4("192.168.1.5"))
        assertTrue(HttpTransport.isPrivateLanIpv4("10.16.32.8"))
        assertFalse(HttpTransport.isPrivateLanIpv4("198.18.0.1"))
        assertFalse(HttpTransport.isPrivateLanIpv4("8.8.8.8"))

        assertTrue(HttpTransport.sameSubnet("172.22.10.56", "172.22.10.101", 24))
        assertTrue(HttpTransport.sameSubnet("172.22.10.56", "172.22.11.12", 22))
        assertFalse(HttpTransport.sameSubnet("172.22.10.56", "172.22.11.12", 24))
    }

    @Test
    fun receiveServer_recognizesDesktopPlainTextFileTypeForRealtime() {
        val marker = com.lsdlite.protocol.TextShareHelper.CLIPBOARD_MARKER_FILENAME
        assertTrue(ReceiveServer.isRealtimeTextRequest("text", marker, "冬至要吃饺子哦"))
        assertTrue(ReceiveServer.isRealtimeTextRequest("text/plain", "note.txt", "hello"))
        assertTrue(ReceiveServer.isRealtimeTextRequest("other", marker, "hello"))
        assertFalse(ReceiveServer.isRealtimeTextRequest("text", marker, "   "))
        assertFalse(ReceiveServer.isRealtimeTextRequest("image/png", "__ferry_clip_img__.png", "配文"))
    }

    @Test
    fun realtimeTargetSelection_prefersLanFallsBackToBtAndPreservesManualChoice() {
        val bt = SendTarget.Bt(name = "示例电脑", address = "AA:BB", connected = true)
        val lan = SendTarget.Lan(
            Device(alias = "TST", ip = "10.42.12.40", port = 53317, protocol = "https", fingerprint = "fp-1")
        )
        val sorted = sortRealtimeTargets(listOf(bt, lan))
        assertEquals(lan.key, sorted.first().key)

        // 未手动改过：优先局域网
        assertEquals(lan.key, pickRealtimeTarget(sorted, null)?.key)
        // 手动切到蓝牙：两者都在线时保留手动选择
        assertEquals(bt.key, pickRealtimeTarget(sorted, bt.key)?.key)
        // 无局域网时自动切到蓝牙
        assertEquals(bt.key, pickRealtimeTarget(sortRealtimeTargets(listOf(bt)), null)?.key)
        // 两者都没有时返回 null
        assertNull(pickRealtimeTarget(emptyList(), null))
    }
}
