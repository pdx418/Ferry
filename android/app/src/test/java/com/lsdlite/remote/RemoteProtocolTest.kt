package com.lsdlite.remote

import com.lsdlite.OutboxState
import com.lsdlite.Outgoing
import com.lsdlite.ParcelFile
import com.lsdlite.Recipient
import com.lsdlite.batchCandidates
import com.lsdlite.realtime.PrivateText
import com.lsdlite.resumable
import com.lsdlite.retryStep
import com.lsdlite.model.Device
import com.lsdlite.model.LEGACY_SHARED_FINGERPRINT
import com.lsdlite.ui.SendTarget
import com.lsdlite.ui.blockedHint
import com.lsdlite.ui.blockedReason
import com.lsdlite.ui.pairWaitTitle
import com.lsdlite.ui.pickRealtimeTarget
import com.lsdlite.ui.resolvePrivateTarget
import com.lsdlite.ui.selectionKey
import com.lsdlite.ui.sortRealtimeTargets
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

class RemoteProtocolTest {
    @Test fun onlyDefaultRouteChangedDoesNotResetALiveLink() {
        val state = RemoteNetworkState(handle = 1, online = true, mobile = true)
        val first = state.copy(routes = setOf(2, 3))
        val moved = state.copy(routes = setOf(3, 4))
        assertFalse(first.routeChangedSince(null))
        assertFalse(first.routeChangedSince(state))
        assertFalse(first.linkChangedSince(state))
        assertFalse(state.copy(routes = setOf(3, 2)).routeChangedSince(first))
        assertTrue(moved.routeChangedSince(first))
        assertFalse(moved.linkChangedSince(first))
        for (hard in listOf(moved.copy(handle = 2), moved.copy(mobile = false), moved.copy(online = false),
            moved.copy(vpn = true), moved.copy(addresses = setOf("192.0.2.5/24")))) {
            assertTrue(hard.linkChangedSince(first))
            assertFalse(hard.routeChangedSince(first))
        }
    }

    @Test fun directIceRemovesVirtualHostsButKeepsCellularAndPhysicalIpv6() {
        val adapters = listOf(
            "rmnet_data0" to "100.64.1.2", "v4-rmnet_data0" to "192.0.0.4",
            "ccmni0" to "2001:db8::1", "wlan0" to "10.2.3.4",
            "tun0" to "10.2.3.4", "tun0" to "10.0.0.2",
            "wg2" to "fd00::1%wg2", "custom" to "2001:db8::2",
            "wlan1" to "198.19.0.2", "lo" to "127.0.0.1",
        )
        val blocked = setOf("10.0.0.2", "fd00::1", "2001:db8::2", "198.19.0.2", "127.0.0.1")
        assertEquals(blocked, remoteExcludedIps(adapters, vpnName = "custom"))
        assertEquals(blocked, remoteExcludedIps(adapters, vpnAddresses = setOf("2001:db8::2/64")))
        assertEquals(setOf("fd00::1"), remoteExcludedIps(emptyList(), vpnAddresses = setOf("fd00::1%tun0/64")))
        assertTrue(remoteExcludedIps(emptyList()).isEmpty())
    }

    @Test fun directFailureAppendsOnlyTheLocalMappingVerdict() {
        val task = Json.decodeFromString<RemoteTask>(
            """{"id":"a","phase":"blocked","reason":"directOnly","mapping":"different"}""",
        )
        val message = blockedHint(task.reason, task.mapping)
        assertTrue(message.contains("本次没有使用中转"))
        assertTrue(message.contains("地址或端口不同"))
        assertTrue(blockedHint("directOnly", "portChanged").contains("地址相同，端口不同"))
        assertTrue(blockedHint("directOnly", "addressChanged").contains("出口地址不同"))
        assertTrue(blockedHint("directOnly", "unstable").contains("地址或端口发生变化"))
        assertEquals(blockedReason("mobile"), blockedHint("mobile", "portChanged"))
        assertTrue(blockedHint("relay", "same").contains("地址和端口一致"))
        assertTrue(blockedHint("peerRelay", "insufficient").contains("样本不足"))
        assertEquals(blockedReason("peer"), blockedHint("peer", "same"))
        assertEquals(blockedReason("directOnly"), blockedHint("directOnly", "192.0.2.1"))
        assertEquals("", Json.decodeFromString<RemoteTask>("""{"id":"old"}""").mapping)
    }

    @Test fun domesticLoginOnlySendsClientCredentialsAndWipesBuffers() {
        var input: ByteArray? = null
        val result = """{"ok":true,"data":null}""".encodeToByteArray()
        val api = RemoteProtocol { bytes ->
            input = bytes
            val message = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            assertEquals(setOf("op", "host", "user", "password"), message.keys)
            assertEquals("configureEmqx", message["op"]!!.jsonPrimitive.content)
            assertEquals("demo.ala.cn-hangzhou.emqxsl.cn", message["host"]!!.jsonPrimitive.content)
            assertEquals("local-test", message["user"]!!.jsonPrimitive.content)
            assertEquals(" fixture password ", message["password"]!!.jsonPrimitive.content)
            result
        }
        api.verifyEmqx(" demo.ala.cn-hangzhou.emqxsl.cn ", " local-test ", " fixture password ")
        assertTrue(requireNotNull(input).all { it == 0.toByte() })
        assertTrue(result.all { it == 0.toByte() })
        assertThrows(RemoteFailure::class.java) { api.verifyEmqx("demo", "  ", "sample") }
        val failure = RemoteProtocol { """{"ok":false,"error":"fixture-only credentials"}""".encodeToByteArray() }
        val e = assertThrows(RemoteFailure::class.java) { failure.verifyEmqx("demo", "user", "fixture-only") }
        assertFalse(e.message.orEmpty().contains("fixture-only"))
    }

    @Test fun independentProfilesSurviveSameIdentityAndConcurrentPairing() {
        val s = parseRemoteState(remoteJson.parseToJsonElement("""
            {"deployed":true,"enabled":true,"connected":true,"online":true,
             "cloudId":"cloud-local","emqxId":"mqtt-local","cloudConnected":true,"tasks":[],"links":[],
             "emqxConnected":true,"emqxHost":"demo.invalid","domain":"worker.invalid",
             "peers":[{"id":"host","binding":"epoch_one","line":"emqx","emqxOnly":true,
                       "inherited":true,"cloudOnline":true,"emqxOnline":true},
                      {"id":"host","binding":"epoch_one","line":"cloud","cloudOnline":true,"emqxOnline":true}],
             "cloudPair":{"role":"join","phase":"confirm","digits":"123456"},
             "emqxPair":{"role":"host","emqx":true,"phase":"waiting","code":"sample"}}
        """))
        assertEquals("mqtt-local", s.emqxId)
        assertEquals("cloud-local", s.cloudId)
        assertEquals("123456", s.pairing(false)?.digits)
        assertEquals("sample", s.pairing(true)?.code)
        assertEquals(2, s.targets.size)
        val cloud = s.targets.single { it.line == "cloud" }
        val mqtt = s.targets.single { it.line == "emqx" }
        assertTrue(s.ready(cloud) && s.ready(mqtt))
        assertEquals("cloud", s.find(cloud.bindingKey)?.line)
        val local = RemoteLocal(ready = true, receiveKeys = setOf(mqtt.key))
        assertTrue(s.canAccept(incoming.copy(line = "emqx"), local))
        assertFalse(s.canAccept(incoming.copy(line = "cloud"), local))
        val only = s.copy(peers = listOf(mqtt))
        assertNull(only.find(cloud.bindingKey))
        assertNull(only.find(cloud.key))
        assertFalse(only.canAccept(incoming.copy(line = "cloud", kind = "realtimeText"), local))
        assertTrue(only.ready(mqtt))
        assertTrue(only.copy(owner = true, otherMembers = listOf(RemoteMember(mqtt.id))).members.isNotEmpty())
        assertTrue(s.copy(emqxConnected = false).ready(cloud))
        assertFalse(s.copy(emqxConnected = false).ready(mqtt))
    }

    @Test fun separateServiceAvailabilityPreservesCloudIdentityAndLinkRestrictions() {
        val state = parseRemoteState(remoteJson.parseToJsonElement("""
            {"deployed":true,"enabled":true,"connected":true,"online":true,
            "cloudConnected":false,"domain":"demo.example.test","emqxOnly":false,
            "emqxConnected":true,"emqxHost":"demo.ala.cn-hangzhou.emqxsl.cn","emqxPort":8084,
            "peers":[{"id":"host","binding":"epoch_one","online":true,"emqx":true}],"links":[],"tasks":[]}
        """))
        assertFalse(state.cloudAvailable)
        assertTrue(state.emqxAvailable)
        assertTrue(state.emqxStatus.contains("WSS 8084"))
        assertEquals("inviteEmqx", state.inviteCommand)
        assertTrue(state.ready(peer))
        assertTrue(state.find(peer.key)?.emqx == true)
        val both = state.copy(cloudConnected = true)
        assertTrue(both.cloudAvailable)
        assertEquals("invite", both.inviteCommand)
        assertEquals("inviteEmqx", both.copy(pair = RemotePair(emqx = true)).inviteCommand)
        val direct = both.copy(emqxOnly = true, emqxPort = 8883)
        assertFalse(direct.cloudAvailable)
        assertTrue(direct.trafficSummary.contains("EMQX 本月估算"))
        assertTrue(direct.trafficSummary.contains("250 MB"))
        assertFalse(direct.emqxRelay)
        assertTrue(direct.copy(emqxRelay = true).emqxStatus.contains("中转需确认"))
        assertTrue(direct.emqxStatus.contains("TLS 8883"))
        assertTrue(blockedReason("directOnly").contains("本次没有使用中转"))
        assertEquals("正在连接国内线路", both.copy(emqxConnected = false, pair = RemotePair(emqx = true)).pairWaitTitle())
    }

    @Test fun usageSummaryDistinguishesLocalAndServiceBudgets() {
        val fresh = RemoteState()
        assertEquals("EMQX 250 MB · Cloudflare 5 GB / 月", fresh.trafficSummary)
        val both = fresh.copy(deployed = true, emqxHost = "mqtt.example.test", emqxUsage = 21_000_000L,
            usage = 2 * GB, limit = 10 * GB)
        assertEquals("EMQX 本月估算 21 MB / 250 MB\nCloudflare 本月中转 2 GB / 10 GB", both.trafficSummary)
        val personal = both.copy(personal = true)
        assertEquals("EMQX 250 MB · 个人自建 10 GB / 月", personal.monthlyLimits)
        assertTrue(personal.trafficSummary.contains("个人自建 本月中转"))
        assertFalse(personal.trafficSummary.contains("Cloudflare"))
        assertFalse(both.copy(emqxOnly = true).trafficSummary.contains("Cloudflare"))
    }

    @Test fun verifiedLineTargetsAreIndependentAndRoundTrip() {
        val both = parseRemoteState(remoteJson.parseToJsonElement("""
            {"deployed":true,"enabled":true,"online":true,"connected":true,"emqxConnected":true,"cloudConnected":true,
            "peers":[{"id":"host","binding":"one","name":"same","online":true,"cloudOnline":false,"emqxOnline":true,"emqxPaired":true}],"links":[],"tasks":[]}
        """))
        val targets = both.targets.associateBy { it.line }
        assertEquals(2,targets.size)
        val cloud = targets.getValue("cloud")
        val domestic = targets.getValue("emqx")
        assertFalse(both.ready(cloud))
        assertTrue(both.ready(domestic))
        assertEquals(domestic, both.find(domestic.recipient.key))
        assertTrue(domestic.recipient.canAuto)
        assertTrue(cloud.recipient.canAuto)
        assertTrue(both.find("remote:host:one") != null)
        assertNull(both.find("remote:host:two:emqx"))
        assertFalse(both.copy(emqxConnected=false).ready(domestic))
        assertTrue(both.copy(personal=true).targets.first { it.line=="cloud" }.channel.contains("个人自建"))
    }

    @Test fun oldStateWithoutDomesticFieldsStillUsesCloudflare() {
        val state = parseRemoteState(remoteJson.parseToJsonElement("""
            {"deployed":true,"enabled":true,"connected":true,"online":true,"peers":[],"links":[],"tasks":[]}
        """))
        assertTrue(state.cloudAvailable)
        assertFalse(state.emqxAvailable)
        assertFalse(state.domesticInvite)
        assertEquals("invite", state.inviteCommand)
        assertTrue(state.trafficSummary.contains("中转"))
    }

    @Test fun joiningOnlyWaitsForPeerAfterServiceLogin() {
        val pending = RemoteState(online = true)
        assertEquals("等待网络恢复", pending.copy(online = false).pairWaitTitle())
        assertEquals("正在连接私人服务", pending.pairWaitTitle())
        assertEquals("正在等待原设备", pending.copy(connected = true).pairWaitTitle())
    }

    @Test fun blockedPeerConsentIsNotReportedAsOffline() {
        assertTrue(blockedReason("peerRelay").contains("等待对方允许加密中转"))
        assertTrue(blockedReason("peerMobile").contains("等待对方允许使用移动数据"))
        assertTrue(blockedReason("peerLimit").contains("对方的中转用量"))
        assertTrue(blockedReason("peer").contains("离线"))
        assertFalse(blockedReason("peerWaiting").contains("离线"))
    }

    private val peer = RemotePeer("host", "epoch_one", "书房电脑", "ab".repeat(32), online = true)
    private val service = RemoteState(deployed = true, enabled = true, connected = true, online = true, peers = listOf(peer))
    private val incoming = RemoteTask("task-1", peer = peer.id, direction = "receive", kind = "text",
        phase = "incoming", total = 12, textSize = 12)
    private val done = RemoteTask("task-2", clientId = "out-abc", peer = peer.id, direction = "send",
        phase = "done", kind = "files")
    private val job = Outgoing("abc", peer.recipient, emptyList(), "文字", "")
    private val queue = OutboxState(jobs = listOf(job), automatic = listOf(peer.recipient))

    @Test fun privateContentDetectionIsNarrowAndCannotAuthorizeAutomaticSending() {
        val id = "a_B-".repeat(5) + "12"
        listOf("Token cfut_x", "cfat_0", "CFUT_short", "加入 Ferry://join/test", "ferry://join?code=1",
            "ferry://join", "ferry://join\n", "https://example.test/s/${id}#short").forEach { text ->
            assertTrue(PrivateText.detected(text))
            val unsafe = queue.copy(jobs = listOf(job.copy(text = text)))
            assertNull(unsafe.ready(setOf(peer.key)))
            assertFalse(unsafe.jobs.single().label.contains(text))
        }
        listOf("Cloudflare API Token", "cfut_", "cfat", "ferry://joining", "ferry://other",
            "https://example.test/s/${id}", "https://example.test/s/short#section", "普通文本").forEach {
            assertFalse(PrivateText.detected(it))
        }
    }

    @Test fun sensitiveConfirmationRevalidatesOneOnlinePeerAndRejectsSameNameOrNewBinding() {
        val chosen = SendTarget.Remote(peer, true)
        val another = chosen.copy(peer = peer.copy(id = "another"))
        assertEquals(chosen, resolvePrivateTarget(chosen, listOf(another, chosen)))
        assertNull(resolvePrivateTarget(chosen, listOf(another)))
        assertNull(resolvePrivateTarget(chosen, listOf(chosen.copy(connected = false))))
        assertNull(resolvePrivateTarget(chosen, listOf(chosen.copy(peer = peer.copy(binding = "new")))))
        assertNull(resolvePrivateTarget(chosen, listOf(chosen, chosen)))
        val lan = SendTarget.Lan(Device(peer.name, "192.168.0.10", 53317, "https", peer.fingerprint))
        assertNull(resolvePrivateTarget(lan, listOf(lan.copy(device = lan.device.copy(protocol = "http")))))
        assertNull(resolvePrivateTarget(lan, listOf(lan.copy(device = lan.device.copy(fingerprint = "cd".repeat(32))))))
        val bt = SendTarget.Bt(peer.name, "12:34:56:78:AB:CD", true)
        assertNull(resolvePrivateTarget(bt, listOf(bt.copy(address = "12:34:56:78:AB:CE"))))
        assertNull(resolvePrivateTarget(bt, listOf(bt.copy(connected = false))))
        assertNull(resolvePrivateTarget(bt.copy(address = ""), listOf(bt.copy(address = ""))))
    }

    @Test fun onlyKnownFailuresWithAnUnchangedTrustedTargetCanBeBatched() {
        val failed = job.copy(error = "网络中断")
        val lan = failed.copy(id = "lan", to = Recipient("wifi:" + peer.fingerprint, peer.name))
        val bt = failed.copy(id = "bt", to = Recipient("bt:12:34:56:78:AB:CD", peer.name))
        val eligible = listOf(failed, lan, bt)
        val others = listOf(job, failed.copy(review = true), failed.copy(removedSecret = true),
            failed.copy(text = "cfut_example"), failed.copy(text = ""), failed.copy(error = "已拒绝"),
            failed.copy(error = "正在等待确认"), failed.copy(error = "对方拒收"), failed.copy(error = "已暂停"),
            failed.copy(error = "已取消"), failed.copy(error = "上次传输中断，请确认后重试"),
            failed.copy(to = peer.copy(binding = "new-binding").recipient),
            lan.copy(to = lan.to.copy(https = false)), lan.copy(to = Recipient("wifi:" + LEGACY_SHARED_FINGERPRINT, "电脑")),
            bt.copy(to = Recipient("bt:同名电脑", "同名电脑"))).mapIndexed { index, item -> item.copy(id = "skip-$index") }
        val box = queue.copy(jobs = others + eligible, automatic = emptyList())
        assertEquals(eligible, box.batchCandidates(service))
        assertNull(box.ready(eligible.mapTo(hashSetOf()) { it.to.key }))
        assertEquals(listOf(lan, bt), box.batchCandidates(service.copy(peers = emptyList())))
    }

    @Test fun batchNeverResubmitsAnExistingRemoteTaskOrResumesPausedOrUnrelatedTransfers() {
        val failed = job.copy(error = "失败", remoteId = done.id)
        val box = queue.copy(jobs = listOf(failed))
        val linked = done.copy(phase = "failed")
        val matching = service.copy(tasks = listOf(linked))
        assertTrue(failed.resumable(matching))
        assertEquals(listOf(failed), box.batchCandidates(matching))
        assertTrue(box.copy(jobs = listOf(failed.copy(remoteId = ""))).batchCandidates(matching).isEmpty())
        val inactive = listOf("done", "paused", "blocked", "waiting", "transferring", "cancelled", "rejected")
        (inactive.map { linked.copy(phase = it) } + listOf(linked.copy(peer = "other"), linked.copy(clientId = "out-other"),
            linked.copy(direction = "receive"), linked.copy(id = "different"))).forEach {
            val state = service.copy(tasks = listOf(it))
            assertFalse(failed.resumable(state))
            assertTrue(box.batchCandidates(state).isEmpty())
        }
        assertTrue(box.batchCandidates(service).isEmpty())
        assertTrue(box.batchCandidates(matching.copy(peers = listOf(peer.copy(binding = "new")))).isEmpty())
        val offline = matching.copy(connected = false)
        val approved = listOf(failed)
        // 同时发现了局域网通道，但旧传输只能由原远程任务继续。
        assertNull(box.retryStep(approved, offline, setOf(peer.key), false).next)
        assertNull(box.retryStep(approved, matching.copy(mobile = true), setOf(peer.key), false).next)
        assertEquals(failed, box.retryStep(approved, matching, setOf(peer.key), false).next)
    }

    @Test fun retryApprovalIsOrderedOneShotAndPreservesOnlyTheUnsentAttachmentSnapshot() {
        val left = ParcelFile("remaining", "相册/第二张.png", 7)
        val first = job.copy(error = "中断", text = "", files = listOf(left))
        val second = job.copy(id = "next", to = Recipient("wifi:" + peer.fingerprint, peer.name), error = "断开")
        val approved = listOf(first, second)
        val box = OutboxState(approved + job.copy(id = "new", error = "中断"))
        val both = setOf(first.to.key, second.to.key)
        val busy = box.retryStep(approved, service, both, true)
        assertNull(busy.next)
        assertEquals(approved, busy.pending)
        val active = service.copy(tasks = listOf(done.copy(phase = "transferring", clientId = "other")))
        assertNull(box.retryStep(approved, active, both, false).next)
        val offline = box.retryStep(approved, service, emptySet(), false)
        assertEquals(approved, offline.pending)
        val firstStep = box.retryStep(offline.pending, service, both, false)
        assertEquals(first, firstStep.next)
        assertEquals(listOf(left), firstStep.next?.files)
        assertEquals(listOf(second), firstStep.pending)
        val last = box.retryStep(firstStep.pending, service, both, false)
        assertEquals(second, last.next)
        assertTrue(last.pending.isEmpty())
        assertNull(box.retryStep(last.pending, service, both, false).next)
        assertTrue(box.automatic.isEmpty())
    }

    @Test fun disconnectedBatchWaitsForTheSameBindingAndDropsChangedOrDeletedContent() {
        val failed = job.copy(error = "网络中断")
        val next = job.copy(id = "next", to = Recipient("bt:12:34:56:78:AB:CD", peer.name), error = "中断")
        val approved = listOf(failed, next)
        val box = OutboxState(approved)
        val step = box.retryStep(approved, service, setOf(next.to.key), false)
        assertEquals(next, step.next)
        assertEquals(listOf(failed), step.pending)
        val check = box.retryStep(step.pending, RemoteState(), setOf(peer.key), false, remoteReady = false)
        assertEquals(step.pending, check.pending)
        assertNull(check.next)
        assertEquals(failed, box.retryStep(check.pending, service, setOf(peer.key), false).next)
        val changed = service.copy(peers = listOf(peer.copy(binding = "new")))
        assertTrue(box.retryStep(check.pending, changed, setOf(peer.key), false).pending.isEmpty())
        listOf(emptyList(), listOf(failed.copy(text = "changed")), listOf(failed.copy(to = next.to)),
            listOf(failed.copy(files = listOf(ParcelFile("x", "new", 1))))).forEach {
            val dropped = OutboxState(it).retryStep(step.pending, service, setOf(peer.key, next.to.key), false)
            assertNull(dropped.next)
            assertTrue(dropped.pending.isEmpty())
        }
    }

    @Test fun incompleteSnapshotNeverAuthorizesSourceCleanup() {
        val safe = remoteJson.parseToJsonElement("""{"deployed":false,"peers":[],"tasks":[],"links":[]}""")
        assertFalse(parseRemoteState(safe).deployed)
        for (key in safe.jsonObject.keys) {
            assertThrows(RemoteFailure::class.java) { parseRemoteState(JsonObject(safe.jsonObject - key)) }
        }
        assertThrows(RemoteFailure::class.java) { parseRemoteState(JsonNull) }
    }

    private fun stateResponse(vararg jobs: RemoteTask, omit: Boolean = false): ByteArray {
        val json = Json(remoteJson) { encodeDefaults = true }
        val tasks = jobs.map {
            val item = json.encodeToJsonElement(it).jsonObject
            if (omit) JsonObject(item - "files") else item
        }
        val state = json.encodeToJsonElement(service).jsonObject
        val data = JsonObject(state + ("tasks" to JsonArray(tasks)))
        return buildJsonObject { put("ok", true); put("data", data) }.toString().encodeToByteArray()
    }

    @Test fun largeFileSetIsReusedOnlyForTheCurrentFrameAndRemovedTasksDisappear() {
        val many = done.copy(files = List(20_000) { RemoteFile("目录/" + it + ".txt") }, fileSet = "large")
        val small = done.copy(id = "small", files = many.files.take(31), fileSet = "small")
        val legacy = many.copy(id = "legacy", files = many.files.take(32), fileSet = "")
        val api = RemoteProtocol { bytes ->
            val request = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            assertEquals("state", request["op"]!!.jsonPrimitive.content)
            assertEquals(mapOf(many.id to JsonPrimitive("large")), request["knownFiles"]!!.jsonObject)
            stateResponse(many.copy(files = emptyList(), done = 57), omit = true)
        }
        val task = api.state(service.copy(tasks = listOf(many, small, legacy))).tasks.single()
        assertSame(many.files, task.files)
        assertEquals(57L, task.done)
        assertEquals("目录/19999.txt", task.files.last().name)
        val noTasks = RemoteProtocol { stateResponse() }.state(service.copy(tasks = listOf(many)))
        assertTrue(noTasks.tasks.isEmpty())
        val restart = RemoteProtocol { bytes ->
            assertFalse(bytes.decodeToString().contains("knownFiles"))
            stateResponse(legacy)
        }
        assertEquals(legacy, restart.state(noTasks).tasks.single())
    }

    @Test fun changedFileSetAndMismatchedDeltaFallBackToAnExplicitFullList() {
        val prior = done.copy(files = List(32) { RemoteFile("old/" + it) }, fileSet = "old")
        val updated = prior.copy(files = List(32) { RemoteFile("new/" + it) }, fileSet = "new")
        val previous = service.copy(tasks = listOf(prior))
        val changed = RemoteProtocol { stateResponse(updated) }.state(previous).tasks.single()
        assertEquals(updated, changed)
        val attempts = AtomicInteger()
        val api = RemoteProtocol { bytes ->
            val compact = bytes.decodeToString().contains("knownFiles")
            assertEquals(attempts.getAndIncrement() == 0, compact)
            stateResponse(updated, omit = compact)
        }
        assertEquals(updated, api.state(previous).tasks.single())
        assertEquals(2, attempts.get())
        assertThrows(RemoteFailure::class.java) {
            RemoteProtocol { stateResponse(updated, omit = true) }.state(previous)
        }
        assertThrows(RemoteFailure::class.java) {
            RemoteProtocol { stateResponse(prior, omit = true) }.state(service)
        }
        assertThrows(RemoteFailure::class.java) {
            RemoteProtocol { stateResponse(prior.copy(peer = "newPeer"), omit = true) }.state(previous)
        }
    }

    @Test fun concurrentStateRequestsUseIndependentFileSets() = runBlocking {
        val api = RemoteProtocol { bytes ->
            val request = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            val id = request["knownFiles"]!!.jsonObject[done.id]!!.jsonPrimitive.content
            stateResponse(done.copy(fileSet = id), omit = true)
        }
        (1..10).map { run ->
            async(Dispatchers.Default) {
                val task = done.copy(files = List(32) { RemoteFile("f" + run + "/" + it) }, fileSet = "v" + run)
                val result = api.state(service.copy(tasks = listOf(task))).tasks.single()
                assertSame(task.files, result.files)
            }
        }.awaitAll()
        Unit
    }

    @Test fun protocolUsesUtf8AndScrubsBothBuffersEvenOnError() {
        lateinit var bytes: ByteArray
        val result = """{"ok":true,"data":{"id":"主机","pair":null,"error":null,"future":true}}""".encodeToByteArray()
        val api = RemoteProtocol { req ->
            bytes = req
            val value = remoteJson.parseToJsonElement(req.decodeToString()).jsonObject
            assertEquals("init", value["op"]!!.jsonPrimitive.content)
            assertEquals("本机名称", value["name"]!!.jsonPrimitive.content)
            result
        }
        val state = remoteJson.decodeFromJsonElement<RemoteState>(api.call("init") { put("name", "本机名称") })
        assertEquals("主机", state.id)
        assertEquals("", state.error)
        assertTrue(bytes.all { it == 0.toByte() })
        assertTrue(result.all { it == 0.toByte() })

        val malformed = """{"ok":true,"token":"secret-value" """.encodeToByteArray()
        val error = assertThrows(RemoteFailure::class.java) {
            RemoteProtocol { bytes = it; malformed }.call("zones") { put("token", "secret-value") }
        }
        assertFalse(error.message.orEmpty().contains("secret-value"))
        assertTrue(malformed.all { it == 0.toByte() } && bytes.all { it == 0.toByte() })
        val missing = assertThrows(RemoteFailure::class.java) {
            RemoteProtocol { bytes = it; throw UnsatisfiedLinkError("private path") }.call("init")
        }
        assertFalse(missing.message.orEmpty().contains("private path"))
        assertTrue(bytes.all { it == 0.toByte() })
        assertEquals("设备已解绑", assertThrows(RemoteFailure::class.java) {
            RemoteProtocol { """{"ok":false,"error":"设备已解绑"}""".encodeToByteArray() }.call("send")
        }.message)
    }

    @Test fun sealedMasterSurvivesConcurrentOpensAndFailsClosedOnTamper() {
        val root = Files.createTempDirectory(File("build").toPath(), "remote-identity-").toFile()
        try {
            val keys = KeyGenerator.getInstance("AES").apply { init(256) }
            val key = keys.generateKey()
            val creations = AtomicInteger()
            val values = runBlocking {
                (1..10).map { async(Dispatchers.IO) { RemoteIdentity.master(root) { create ->
                    if (create) creations.incrementAndGet()
                    key
                } } }.awaitAll()
            }
            assertEquals(1, creations.get())
            val encoded = values.distinct().single()
            assertFalse(encoded.contains('='))
            assertEquals(32, Base64.getUrlDecoder().decode(encoded).size)
            val sealed = File(root, "master.sealed")
            val intact = sealed.readBytes()
            assertEquals(60, intact.size)
            assertFalse(intact.decodeToString().contains(encoded))
            assertThrows(Exception::class.java) { RemoteIdentity.master(root) { keys.generateKey() } }
            assertArrayEquals(intact, sealed.readBytes())
            sealed.writeBytes(intact.copyOf().apply { this[26] = (this[26].toInt() xor 1).toByte() })
            assertThrows(Exception::class.java) { RemoteIdentity.master(root) { key } }
            sealed.writeBytes(intact.copyOf(3))
            assertThrows(IllegalStateException::class.java) { RemoteIdentity.master(root) { key } }
            assertTrue(sealed.delete())
            val engine = File(root, "engine").apply { mkdirs() }
            File(engine, "existing").writeText("old")
            assertThrows(IllegalStateException::class.java) { RemoteIdentity.master(root) { key } }
            assertFalse(sealed.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun onlyCurrentPinnedPeerCanUseLanOrAutomaticQueue() {
        val lan = Device(peer.name, "192.168.0.4", 53317, "https", peer.fingerprint.uppercase())
        assertTrue(peer.matches(lan))
        assertFalse(peer.matches(lan.copy(protocol = "http")))
        assertFalse(peer.matches(lan.copy(fingerprint = "ab".repeat(31) + "cd")))
        assertFalse(peer.copy(fingerprint = LEGACY_SHARED_FINGERPRINT).matches(lan.copy(fingerprint = LEGACY_SHARED_FINGERPRINT)))
        assertFalse(peer.copy(binding = "").matches(lan))
        assertFalse(Recipient("remote:host", peer.name).canAuto)
        assertFalse(Recipient("remote:host:../../escape", peer.name).canAuto)
        assertTrue(queue.auto(peer.recipient))
        assertEquals(job, queue.ready(setOf(peer.key)))
        val changed = peer.copy(binding = "epoch_two")
        val revoked = service.copy(peers = listOf(changed), tasks = listOf(done.copy(phase = "cancelled")))
        assertNull(revoked.find(peer.key))
        assertFalse(revoked.ready(peer))
        val locked = queue.reconcileRemote(revoked)
        assertTrue(locked.automatic.isEmpty())
        assertFalse(locked.jobs.single().error.isBlank())
        assertNull(locked.ready(setOf(peer.key, changed.key)))
        assertEquals(peer.key, locked.jobs.single().to.key)
    }

    @Test fun reconcileDoesNotAutoResendMissingTransferredOrFailedJobs() {
        val paused = queue.reconcileRemote(service.copy(tasks = listOf(done.copy(phase = "paused"))))
        assertEquals(done.id, paused.jobs.single().remoteId)
        assertNull(paused.ready(setOf(peer.key)))
        val started = paused.reconcileRemote(service)
        assertEquals(done.id, started.jobs.single().remoteId)
        val recovered = started.reconcileRemote(service, recovering = true)
        assertTrue(recovered.jobs.single().remoteId.isEmpty())
        assertNull(recovered.ready(setOf(peer.key)))
        val failed = paused.reconcileRemote(service.copy(tasks = listOf(done.copy(phase = "failed", error = "暂时离线"))))
        assertEquals("暂时离线", failed.jobs.single().error)
        assertNull(failed.ready(setOf(peer.key)))
        assertTrue(failed.reconcileRemote(service.copy(tasks = listOf(done))).jobs.isEmpty())
        assertEquals(job, queue.reconcileRemote(service.copy(tasks = listOf(done.copy(peer = "other")))).jobs.single())
    }

    @Test fun automaticReceptionIsScopedAndDoesNotOpenOrdinaryText() {
        val manual = RemoteLocal()
        assertFalse(service.canAccept(incoming, manual))
        assertTrue(service.canAccept(incoming, RemoteLocal(autoAccept = true)))
        assertFalse(service.canAccept(incoming, RemoteLocal(autoAccept = true, askFolder = true)))
        for (kind in listOf("realtimeText", "realtimeImage", "clipboardText", "clipboardImage")) {
            val chat = incoming.copy(kind = kind)
            assertTrue(service.canAccept(chat, manual))
            assertFalse(service.copy(enabled = false).canAccept(chat, manual))
            assertFalse(service.copy(peers = emptyList()).canAccept(chat, manual))
        }
    }

    @Test fun incomingTextCanRemainSealedUntilAccepted() {
        validateIncoming(incoming)
        validateIncoming(incoming.copy(phase = "received", text = "已解密"))
        assertThrows(IllegalArgumentException::class.java) { validateIncoming(incoming.copy(phase = "received")) }
        assertThrows(IllegalArgumentException::class.java) { validateIncoming(incoming.copy(textSize = 65537)) }
        assertThrows(IllegalArgumentException::class.java) { validateIncoming(incoming.copy(text = "汉".repeat(22000))) }
        assertThrows(IllegalArgumentException::class.java) { validateIncoming(incoming.copy(kind = "unknown")) }
        assertThrows(IllegalArgumentException::class.java) { validateIncoming(incoming.copy(id = "..")) }
    }

    @Test fun filePathsAndDeclaredTypesAreCheckedBeforeAcceptance() {
        assertEquals("相册/五月/海边.png", relativeRemoteName("相册\\五月\\海边.png"))
        listOf("a/../b", "a/ .. /b", "x/./z", "/etc/passwd", "C:\\x", "a//b", "", "a\u0000b",
            "x/".repeat(2050) + "b", "x".repeat(256), "Nul.jpg", "a/COM2", "bad.", "a?.pdf",
            "a\u202Etxt.jpg", "图".repeat(86)).forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { relativeRemoteName(name) }
        }
        val file = RemoteFile("相册/1.png", 128, sha256 = "a".repeat(64))
        val image = incoming.copy(kind = "realtimeImage", files = listOf(file))
        validateIncoming(image)
        listOf(file.copy(size = 0), file.copy(size = 21L * 1024 * 1024), file.copy(sha256 = ""),
            file.copy(name = "a/../b")).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { validateIncoming(image.copy(files = listOf(invalid))) }
        }
        assertThrows(IllegalArgumentException::class.java) { validateIncoming(image.copy(files = listOf(file, file))) }
        validateIncoming(image.copy(kind = "files", files = listOf(file.copy(size = 0))))
    }

    @Test fun streamedCopiesVerifyAllBytesAndHandleEmptyFiles() {
        val input = ByteArray(600_000) { (it * 17).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
        val output = ByteArrayOutputStream()
        val seen = mutableListOf<Long>()
        runBlocking {
            assertEquals(input.size.toLong(), input.inputStream().copyRemote(output, input.size.toLong(), sha) { seen += it })
            assertEquals(0L, byteArrayOf().inputStream().copyRemote(null, 0L,
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"))
        }
        assertArrayEquals(input, output.toByteArray())
        assertTrue(seen.size > 1 && seen.last() == input.size.toLong())
        assertThrows(RemoteFailure::class.java) { runBlocking { input.inputStream().copyRemote(null, input.size - 1L) } }
        input[input.lastIndex] = 0
        assertThrows(RemoteFailure::class.java) { runBlocking { input.inputStream().copyRemote(null, input.size.toLong(), sha) } }
    }

    @Test fun linkNeedsExactDomainResourceKeyLifetimeAndRemainingDownloads() {
        val id = "a".repeat(22)
        val domain = "transfer.example.test"
        val url = "https://$domain/s/$id#" + "B".repeat(43)
        val link = RemoteLink(id = id, url = url, state = "ready", expires = 1000, left = 1)
        assertTrue(link.available(999, domain))
        assertTrue(link.copy(state = "downloading").available(999, domain))
        assertFalse(link.available(1000, domain))
        assertFalse(link.copy(left = 0).available(999, domain))
        val held = link.copy(state = "empty", left = 0, retainSource = true)
        assertFalse(held.terminal)
        assertFalse(held.available(999, domain))
        assertTrue(held.copy(retainSource = false).terminal)
        assertFalse(link.available(999, domain + ".other"))
        listOf("revoked", "preparing", "failed", "empty", "expired").forEach { state ->
            assertFalse(link.copy(state = state).available(0, domain))
        }
        listOf(url.dropLast(1), url + "?x", url.replace(id, id.uppercase()), url.substringBefore('#'),
            url.replace("https", "http"), url.replace(domain, "$domain@redirect.test")).forEach { altered ->
            assertFalse(link.copy(url = altered).available(999, domain))
        }
    }

    @Test fun serviceMembershipIsNotATransferBinding() {
        val other = RemoteMember("unpaired", "书房电脑", online = true)
        val members = listOf(other, other, RemoteMember("phone"), RemoteMember(peer.id), RemoteMember("../x"))
        val host = service.copy(owner = true, id = "phone", otherMembers = members)
        assertEquals(listOf(other), host.members)
        assertTrue(host.copy(owner = false).members.isEmpty())
        assertNull(host.find("remote:unpaired:binding"))
        assertEquals(listOf(peer), host.peers)
    }

    @Test fun repeatTapCanOnlyResumeTheOriginalFailedTaskForTheSameBinding() {
        val original = done.copy(kind = "realtimeText", id = "first", phase = "failed")
        val bubble = "remote-" + original.id
        val targets = listOf(peer.key, null, "remote:host:otherBinding")
        listOf("waiting", "hashing", "connecting", "transferring", "blocked", "paused", "done",
            "cancelled", "rejected", "verifying").forEach { phase ->
            val current = service.copy(tasks = listOf(original.copy(phase = phase)))
            targets.forEach { target ->
                val decision = requireNotNull(current.retryStatus(bubble, peer.key, target))
                assertNull(decision.resume)
                assertTrue(decision.hint.isNotBlank())
                if (phase == "done") assertTrue(decision.hint.contains("已送达"))
            }
        }
        val failed = service.copy(tasks = listOf(original))
        assertEquals(original.id, failed.retryStatus(bubble, peer.key, peer.key)?.resume)
        assertNull(requireNotNull(failed.retryStatus(bubble, peer.key, null)).resume)
        assertNull(requireNotNull(failed.retryStatus(bubble, peer.key, "remote:host:otherBinding")).resume)
        assertNull(failed.retryStatus("unrelated", peer.key, peer.key))
        assertNull(service.copy(tasks = listOf(original.copy(direction = "receive"))).retryStatus(bubble, peer.key, peer.key))
    }

    @Test fun lanRetryClientIdIsStableAndNeverMatchesAnIncomingMessage() {
        val original = newClientId()
        val retry = done.copy(id = "second", clientId = retryClientId(original), kind = "realtimeImage")
        assertEquals(retry.clientId, retryClientId(original))
        assertEquals(original, retry.retryOf)
        assertNull(retry.copy(direction = "receive").retryOf)
        val progress = service.copy(tasks = listOf(retry.copy(phase = "waiting")))
        assertNull(requireNotNull(progress.retryStatus(original, "wifi:host", peer.key)).resume)
        val failed = progress.copy(tasks = listOf(retry.copy(phase = "failed")))
        assertEquals(retry.id, failed.retryStatus(original, peer.key, peer.key)?.resume)
        assertThrows(IllegalArgumentException::class.java) { retryClientId("../x") }
    }

    @Test fun disappearingManualTargetNeverFallsThroughToAnotherDevice() {
        val lan = SendTarget.Lan(Device("同名", "192.168.0.3", 53317, "https", "01".repeat(32)))
        val bt = SendTarget.Bt("同名", "AA:BB:CC:DD:EE:FF", true)
        val another = SendTarget.Remote(peer.copy(name = "同名"), connected = true)
        val remaining = listOf(another)
        assertNull(pickRealtimeTarget(remaining, lan.key))
        assertNull(pickRealtimeTarget(remaining, lan.selectionKey()))
        assertNull(pickRealtimeTarget(remaining, bt.selectionKey()))
        assertNull(pickRealtimeTarget(remaining, peer.copy(binding = "rebound").key))
        assertEquals(another, pickRealtimeTarget(remaining, null))
        assertEquals(lan, pickRealtimeTarget(sortRealtimeTargets(listOf(bt, another, lan)), null))
        val matched = another.copy(peer = peer.copy(fingerprint = lan.device.fingerprint.uppercase()))
        assertEquals(matched, pickRealtimeTarget(listOf(another, matched), lan.selectionKey()))
        val mqtt = matched.copy(peer = matched.peer.copy(line = "emqx"))
        val cloud = matched.copy(peer = matched.peer.copy(line = "cloud"))
        val all = listOf(lan, mqtt, cloud)
        assertEquals(lan, pickRealtimeTarget(all, lan.selectionKey()))
        assertEquals(mqtt, pickRealtimeTarget(all, mqtt.selectionKey()))
        assertNull(pickRealtimeTarget(listOf(mqtt), lan.selectionKey()))
        assertNull(pickRealtimeTarget(listOf(lan, cloud), mqtt.selectionKey()))
        val insecure = SendTarget.Lan(lan.device.copy(protocol = "http"))
        assertNull(pickRealtimeTarget(listOf(matched), insecure.selectionKey()))
        val old = SendTarget.Lan(lan.device.copy(fingerprint = LEGACY_SHARED_FINGERPRINT))
        assertNull(pickRealtimeTarget(listOf(another.copy(peer = peer.copy(fingerprint = LEGACY_SHARED_FINGERPRINT))),
            old.selectionKey()))
    }

    @Test fun manualPromptRequiresTheCurrentBoundAndEnabledDevice() {
        val ready = RemoteLocal(ready = true)
        assertTrue(service.needsManualReceive(incoming, ready))
        assertFalse(service.needsManualReceive(incoming, ready.copy(processing = setOf(incoming.id))))
        assertFalse(service.needsManualReceive(incoming, ready.copy(autoAccept = true)))
        assertFalse(service.copy(enabled = false).needsManualReceive(incoming, ready))
        assertFalse(service.copy(peers = emptyList()).needsManualReceive(incoming, ready))
        assertFalse(service.needsManualReceive(incoming.copy(kind = "realtimeText"), ready))
    }

    @Test fun lineAloneIsNotEvidenceOfDirectDelivery() {
        val t = done.copy(line = "emqx", route = "")
        assertEquals("EMQX", t.channel)
        assertEquals("EMQX 加密中转", t.copy(route = "relay").channel)
        assertEquals("Cloudflare 直连", t.copy(line = "cloud", route = "direct").channel)
        assertEquals("个人自建", t.copy(line = "cloud", personal = true).channel)
    }

    @Test fun diagnosticsAndTrafficMatchServiceContract() {
        assertTrue(isFerryHealth("""{"service":"ferry","version":1,"instance":"site"}"""))
        listOf("{}", "not json", """{"service":"ferry","version":1}""",
            """{"service":"other","version":1,"instance":"site"}""",
            """{"service":"ferry","version":2,"instance":"site"}""").forEach { assertFalse(isFerryHealth(it)) }
        assertEquals(1_000_000_000L, parseTrafficLimit("1"))
        assertEquals(10_000_000_000_000L, parseTrafficLimit("10000"))
        listOf("-1", "0", "", "10001", "10.2", "20000000000000").forEach { assertNull(parseTrafficLimit(it)) }
        assertEquals("1.25 GB", trafficSize(1_250_000_000L))
        assertEquals("15 MB", trafficSize(15_000_000L))
        assertEquals(1f, service.copy(usage = 20 * GB).ratio)
        assertEquals(5 * GB, service.limit)
        assertEquals(.8f, service.copy(usage = 4 * GB).ratio)
        assertEquals(.8f, service.copy(limit = 10 * GB, usage = 8 * GB).ratio)
        assertTrue(validDomainPrefix("ferry-1"))
        listOf("", "δοκιμή", "-ferry", "a.b", "https://x", "a_", "ftp-").forEach { assertFalse(validDomainPrefix(it)) }
    }
}
