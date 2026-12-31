package com.lsdlite.remote

import com.lsdlite.ui.DeploymentDraft
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class RemoteDeploymentTest {
    private val token = "opaque-credential-test-only"
    private val first = RemoteAccount("abc123", "个人账号")
    private val second = RemoteAccount("xyz789", "个人账号")
    private val zone = RemoteZone("zone-a", "example.test", "abc123")
    private val domain = "ferry-b7c18.device-9482.workers.dev"
    private val one = RemoteAccounts(listOf(first))
    private val neverDeploy: (String, DeploymentTarget, Boolean) -> Boolean = { _, _, _ ->
        throw AssertionError("意外启动部署")
    }

    @Test fun cancellationRequiresAnActiveNativeDeployment() {
        val launching = RemoteLocal(ready = true, deploying = true)
        assertFalse(RemoteState().canCancelDeployment(launching))
        val running = RemoteState(deployStep = "核验部署凭证")
        assertTrue(running.canCancelDeployment(launching))
        assertFalse(running.canCancelDeployment(launching.copy(action = "cancelDeploy")))
        assertFalse(running.canCancelDeployment(launching.copy(deploying = false)))
        assertFalse(running.copy(deployed = true).canCancelDeployment(launching))
        assertTrue(running.copy(deployed = true, emqxOnly = true).canCancelDeployment(launching))
    }

    @Test fun prefilledAuthorizationLinksAreNotInterchangeable() {
        val state = parseRemoteState(remoteJson.parseToJsonElement("""
            {"deployed":false,"peers":[],"tasks":[],"links":[],"tokenUrl":"custom","workersTokenUrl":"workers"}
        """))
        assertEquals("workers", DeploymentMode.WORKERS.tokenUrl(state))
        assertEquals("custom", DeploymentMode.CUSTOM.tokenUrl(state))
        assertEquals("", DeploymentMode.WORKERS.tokenUrl(state.copy(workersTokenUrl = "")))
    }

    @Test fun singleAccountUsesOneClickNoZoneApiAndNoRelayByDefault() = runBlocking {
        val draft = DeploymentDraft()
        val requests = mutableListOf<JsonObject>()
        val buffers = mutableListOf<ByteArray>()
        val api = RemoteProtocol { bytes ->
            buffers.add(bytes)
            val data = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            requests.add(data)
            when (data.getValue("op").jsonPrimitive.content) {
                "accounts" -> """{"ok":true,"data":{"accounts":[{"id":"abc123","name":"个人账号"}],"expiresOn":null}}"""
                "deploy" -> """{"ok":true}"""
                else -> throw AssertionError("免费地址不得请求域名")
            }.encodeToByteArray().also { buffers.add(it) }
        }
        assertEquals(DeploymentMode.WORKERS, draft.mode)
        assertFalse(draft.canSubmit)
        draft.changeToken("  $token  ")
        assertTrue(requests.isEmpty())
        repeat(2) {
            draft.submit(this, api::deploymentOptions) { credential, destination, relay ->
                api.createService(credential, destination, relay)
                true
            }
        }
        yield()
        assertEquals(2, requests.size)
        assertEquals(setOf("op", "token"), requests[0].keys)
        assertEquals("accounts", requests[0].getValue("op").jsonPrimitive.content)
        assertEquals(token, requests[0].getValue("token").jsonPrimitive.content)
        assertEquals(remoteJson.parseToJsonElement(
            """{"op":"deploy","mode":"workers","accountId":"abc123","token":"$token","allowRelay":false}"""), requests[1])
        assertTrue(buffers.all { bytes -> bytes.all { it == 0.toByte() } })
        assertFalse(draft.checking)
        assertNull(draft.options)
        assertTrue(draft.token.isEmpty())
        assertFalse(draft.canSubmit)
    }

    @Test fun unreachableFreeEntryRequiresASecondTapAndNeverAffectsAnotherCredential() = runBlocking {
        val draft = DeploymentDraft()
        val warning = one.copy(networkWarning = true)
        draft.changeToken(token)
        draft.submit(this, { _, _ -> warning }, neverDeploy)
        yield()
        assertEquals(warning, draft.options)
        assertEquals(first, draft.account)
        assertTrue(draft.canSubmit)
        var attempts = 0
        draft.submit(this, { _, _ -> error("不得重复查询账号") }) { _, target, relay ->
            assertEquals(DeploymentTarget.Workers(first.id), target)
            assertFalse(relay)
            attempts++
            true
        }
        yield()
        assertEquals(1, attempts)
        assertNull(draft.options)
        assertEquals("", draft.token)
        draft.changeToken(token)
        draft.submit(this, { _, _ -> warning }, neverDeploy)
        yield()
        draft.changeToken("replacement")
        assertNull(draft.options)
        assertNull(draft.account)
    }

    @Test fun multipleAccountsRequireAnExplicitSelectionForThisCredential() = runBlocking {
        val draft = DeploymentDraft()
        val accounts = RemoteAccounts(listOf(first, second))
        draft.changeToken(token)
        draft.submit(this, { _, _ -> accounts }, neverDeploy)
        yield()
        assertNull(draft.account)
        assertFalse(draft.canSubmit)
        draft.select(second.copy(id = "unknown"))
        assertFalse(draft.canSubmit)
        draft.select(second)
        assertTrue(draft.canSubmit)
        draft.changeToken("replacement")
        assertNull(draft.account)
        assertNull(draft.options)
        draft.submit(this, { _, _ -> accounts }, neverDeploy)
        yield()
        draft.select(second)
        draft.relay = true
        val submissions = mutableListOf<DeploymentTarget>()
        draft.submit(this, { _, _ -> throw AssertionError("重复查询") }) { credential, target, relay ->
            assertEquals("replacement", credential)
            assertTrue(relay)
            submissions.add(target)
            true
        }
        yield()
        assertEquals(listOf(DeploymentTarget.Workers(second.id)), submissions)
        assertTrue(draft.token.isEmpty())
        assertFalse(draft.relay)
    }

    @Test fun accountOrRelayChangesCannotRedirectAnAlreadyConfirmedDeployment() = runBlocking {
        val draft = DeploymentDraft().also { it.changeToken(token) }
        draft.submit(this, { _, _ -> RemoteAccounts(listOf(first, second)) }, neverDeploy)
        yield()
        draft.select(first)
        draft.submit(this, { _, _ -> one }, neverDeploy)
        draft.select(second)
        yield()
        assertTrue(draft.failure.isNotBlank())
        assertTrue(draft.canSubmit)
        draft.submit(this, { _, _ -> one }, neverDeploy)
        draft.relay = true
        yield()
        assertTrue(draft.failure.isNotBlank())
        assertTrue(draft.canSubmit)
    }

    @Test fun failedLookupKeepsTheFormRetryableWithoutExposingSecrets() = runBlocking {
        val draft = DeploymentDraft().also { it.changeToken(token) }
        val cases = listOf<() -> DeploymentOptions>(
            { RemoteAccounts(emptyList()) },
            { RemoteAccounts(listOf(first.copy(id = ""))) },
            { RemoteAccounts(listOf(first, first)) },
            { RemoteZones(listOf(zone)) },
            { RemoteAccounts(listOf(first), "2001-01-01T00:00:00Z") },
            { RemoteAccounts(listOf(first), "unknown") },
            { throw RemoteFailure("授权失败 $token") },
            { throw RemoteFailure("授权失败 " + token.take(10)) },
            { throw RemoteFailure("授权失败 cfut_another_secret") },
            { throw IllegalStateException("内部错误 $token") },
        )
        for (invalid in cases) {
            draft.submit(this, { _, _ -> invalid() }, neverDeploy)
            yield()
            assertTrue(draft.failure.isNotBlank())
            assertFalse(draft.failure.contains(token))
            assertFalse(draft.failure.contains(token.take(8)))
            assertFalse(draft.failure.contains("cfut_"))
            assertNull(draft.options)
            assertTrue(draft.canSubmit)
        }
        draft.submit(this, { _, _ -> one }) { _, _, _ -> false }
        yield()
        assertTrue(draft.failure.isNotBlank())
        assertTrue(draft.canSubmit)
        draft.submit(this, { _, _ -> one }) { _, _, _ -> true }
        yield()
        assertTrue(draft.token.isEmpty())
        assertTrue(draft.failure.isEmpty())
    }

    @Test fun staleLookupCannotDeployAfterModeOrCredentialChangeOrLeaving() = runBlocking {
        repeat(3) { change ->
            val draft = DeploymentDraft().also { it.changeToken(token); it.relay = true }
            val response = CompletableDeferred<DeploymentOptions>()
            draft.submit(this, { _, _ -> withContext(NonCancellable) { response.await() } }, neverDeploy)
            yield()
            assertTrue(draft.checking)
            when (change) {
                0 -> draft.switchMode(DeploymentMode.CUSTOM)
                1 -> draft.changeToken("updated")
                else -> draft.clear()
            }
            if (change != 1) {
                assertEquals("", draft.token)
                assertFalse(draft.relay)
            }
            response.complete(one)
            yield()
            assertFalse(draft.checking)
            assertNull(draft.options)
            assertTrue(draft.failure.isEmpty())
            if (change == 1) assertEquals("updated", draft.token)
        }
    }

    @Test fun emptyZoneListExplainsFreeAddressWithoutReusingCustomAuthorization() = runBlocking {
        val draft = DeploymentDraft()
        draft.switchMode(DeploymentMode.CUSTOM)
        draft.changeToken(token)
        draft.submit(this, { mode, _ ->
            assertEquals(DeploymentMode.CUSTOM, mode)
            RemoteZones(emptyList())
        }, neverDeploy)
        yield()
        assertTrue(draft.failure.contains("免费地址"))
        assertFalse(draft.failure.contains(token))
        assertEquals(DeploymentMode.CUSTOM, draft.mode)
        draft.switchMode(DeploymentMode.WORKERS)
        assertFalse(draft.canSubmit)
        assertTrue(draft.token.isEmpty())
        assertTrue(draft.failure.isEmpty())
        assertNull(draft.options)
    }

    @Test fun customDomainRequiresVerificationThenConfirmationAndUsesTheSelectedZone() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val api = RemoteProtocol { bytes ->
            val request = remoteJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            requests.add(request)
            when (request.getValue("op").jsonPrimitive.content) {
                "zones" -> """{"ok":true,"data":{"zones":[{"id":"zone-a","name":"example.test","accountId":"abc123"}]}}"""
                "deploy" -> """{"ok":true}"""
                else -> throw AssertionError("自有域名不应请求免费账号列表")
            }.encodeToByteArray()
        }
        val draft = DeploymentDraft().also { it.switchMode(DeploymentMode.CUSTOM); it.changeToken(token) }
        draft.submit(this, api::deploymentOptions, neverDeploy)
        yield()
        assertEquals(1, requests.size)
        assertEquals(zone, draft.zone)
        assertEquals("ferry.example.test", draft.domain)
        draft.domainInput = "https://Work.Example.Test/"
        assertTrue(draft.canSubmit)
        draft.submit(this, api::deploymentOptions) { secret, target, relay ->
            api.createService(secret, target, relay)
            true
        }
        yield()
        assertEquals(2, requests.size)
        assertEquals(remoteJson.parseToJsonElement(
            """{"op":"deploy","token":"$token","zoneId":"zone-a","accountId":"abc123","domain":"work.example.test","allowRelay":false}"""
        ), requests[1])
        assertTrue(draft.token.isEmpty())
        assertEquals(DeploymentMode.CUSTOM, draft.mode)
    }

    @Test fun multipleZonesNeverChangeTheRequestedHostSilently() = runBlocking {
        val draft = DeploymentDraft().also { it.switchMode(DeploymentMode.CUSTOM); it.changeToken(token) }
        val another = zone.copy(id = "zone-b", name = "another.test")
        draft.submit(this, { _, _ -> RemoteZones(listOf(zone, another)) }, neverDeploy)
        yield()
        assertNull(draft.zone)
        assertFalse(draft.canSubmit)
        draft.select(zone)
        draft.domainInput = "home.example.test"
        assertTrue(draft.canSubmit)
        draft.select(another)
        assertFalse(draft.canSubmit)
        draft.domainInput = "home"
        assertEquals("home.another.test", draft.domain)
        draft.switchMode(DeploymentMode.WORKERS)
        assertNull(draft.zone)
        assertNull(draft.options)
        assertEquals("", draft.token)
    }

    @Test fun onlyOneDnsLabelUnderTheSelectedDomainIsAllowed() {
        assertEquals("ferry-1.example.test", serviceDomain(zone, "  Ferry-1 "))
        assertEquals("ferry.example.test", serviceDomain(zone, "https://Ferry.Example.Test/"))
        assertEquals("ferry.example.test", serviceDomain(zone, "Ferry.Example.Test."))
        for (bad in listOf("", "-ferry", "a-", "a_b", "K", "a".repeat(41), "example.test", "a.b.example.test",
            "ferry.example.test.attacker.net", "https://ferry", "http://ferry.example.test", "ferry.example.test:443",
            "ferry.example.test/x", "https://user@ferry.example.test", "https://ferry.example.test#secret")) {
            assertNull(bad, serviceDomain(zone, bad))
        }
    }

    @Test fun workersShareKeysAreBoundToTheFullHostname() {
        val id = "z".repeat(22)
        val link = RemoteLink(id, url = "https://$domain/s/$id#" + "k".repeat(43), state = "ready", expires = 100, left = 1)
        assertTrue(link.available(99, domain))
        assertFalse(link.available(99, domain.substringAfter('.')))
        assertFalse(link.available(99, "other.device-9482.workers.dev"))
    }

    @Test fun healthRequestNamesFerryAndUsesOnlyTheExactServiceEndpoint() = runBlocking {
        var disconnected = false
        val health = checkRemoteService(domain) { uri ->
            assertEquals("https://$domain/v1/health", uri.toString())
            object : HttpsURLConnection(uri.toURL()) {
                override fun connect() {
                    assertEquals("Ferry/0.6.0", getRequestProperty("User-Agent"))
                    assertNull(getRequestProperty("Authorization"))
                    assertFalse(instanceFollowRedirects)
                }
                override fun getResponseCode() = 200
                override fun getInputStream() = """{"service":"ferry","version":1,"instance":"test"}""".byteInputStream()
                override fun disconnect() { disconnected = true }
                override fun getCipherSuite() = ""
                override fun getLocalCertificates() = emptyArray<Certificate>()
                override fun getServerCertificates() = emptyArray<Certificate>()
                override fun usingProxy() = false
            }
        }
        assertTrue(disconnected)
        assertEquals(listOf("可用", "可用", "可用"), health.map { it.second })
    }
}
