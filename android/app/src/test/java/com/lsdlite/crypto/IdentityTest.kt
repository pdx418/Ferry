package com.lsdlite.crypto

import com.lsdlite.OutboxState
import com.lsdlite.Outgoing
import com.lsdlite.Recipient
import com.lsdlite.model.Device
import com.lsdlite.model.Favorite
import com.lsdlite.model.LEGACY_SHARED_FINGERPRINT
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import org.junit.Assert.*
import org.junit.Test

/** 仅供 JVM 测试使用。密钥按次生成，不读取设备、签名库或工作区里的旧证书。 */
internal fun temporaryEntry(): KeyStore.PrivateKeyEntry {
    val root = File("build").apply { mkdirs() }.toPath()
    val dir = Files.createTempDirectory(root, "test-identity-")
    val file = dir.resolve("test.p12")
    try {
        val password = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val tool = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/$tool").absolutePath, "-genkeypair",
            "-storetype", "PKCS12", "-keystore", file.toAbsolutePath().toString(),
            "-alias", "test", "-storepass:env", "FERRY_TEST_PASSWORD", "-dname", "CN=Ferry Test",
            "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "365",
        ).apply {
            environment()["FERRY_TEST_PASSWORD"] = password
            redirectErrorStream(true)
        }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
        val store = KeyStore.getInstance("PKCS12")
        Files.newInputStream(file).use { store.load(it, password.toCharArray()) }
        return store.getEntry("test", KeyStore.PasswordProtection(password.toCharArray())) as KeyStore.PrivateKeyEntry
    } finally {
        Files.deleteIfExists(file)
        Files.deleteIfExists(dir)
    }
}

internal fun testIdentity() = Identity.loadOrCreate({ temporaryEntry() }) { error("unexpected rotation") }

class IdentityTest {
    @Test fun installationsDifferAndReloadingPreservesTheFingerprint() {
        var entry: KeyStore.PrivateKeyEntry? = null
        var generated = 0
        fun load() = Identity.loadOrCreate({ entry }) {
            generated++
            entry = temporaryEntry()
        }
        val first = load()
        val reloaded = load()
        assertEquals(1, generated)
        assertTrue(first.fingerprint.matches(Regex("[A-F0-9]{64}")))
        assertEquals(first.fingerprint, reloaded.fingerprint)
        assertNotEquals(first.fingerprint, testIdentity().fingerprint)
        assertNotEquals(LEGACY_SHARED_FINGERPRINT, first.fingerprint)
    }

    @Test fun unavailableStoreNeverReplacesAnExistingIdentity() {
        var generated = false
        assertThrows(IllegalStateException::class.java) {
            Identity.loadOrCreate({ error("locked") }) { generated = true }
        }
        assertFalse(generated)
        assertThrows(IllegalStateException::class.java) {
            Identity.loadOrCreate({ null }) { generated = true }
        }
        assertTrue(generated)
    }

    @Test fun oldSharedIdentityCannotInheritFavoritesOrAutomaticSends() {
        for (fp in listOf(LEGACY_SHARED_FINGERPRINT, LEGACY_SHARED_FINGERPRINT.lowercase(), "A".repeat(64))) {
            val device = Device("Ferry", "192.168.1.2", 53317, "https", fp)
            val favorite = Favorite(device.alias, device.ip, device.port, fp)
            val recipient = Recipient.lan(device)
            val job = Outgoing("id", recipient, emptyList(), "text", "")
            val queue = OutboxState(jobs = listOf(job), automatic = listOf(recipient))
            val unique = fp == "A".repeat(64)
            assertEquals(unique, favorite.matches(device))
            assertEquals(unique, queue.auto(recipient))
            assertEquals(unique, queue.ready(setOf(recipient.key)) != null)
            assertSame(job, queue.jobs.single())
            assertEquals(fp, recipient.tlsPin)
        }
    }

    @Test fun clientAndServerPresentTheirOwnIdentityOverRealTls() {
        val sender = testIdentity()
        val receiver = testIdentity()
        for (protocol in listOf("TLSv1.2", "TLSv1.3")) {
            val address = InetAddress.getLoopbackAddress()
            val listener = receiver.sslContext().serverSocketFactory.createServerSocket(0, 1, address) as SSLServerSocket
            listener.use {
                it.soTimeout = 5000
                it.enabledProtocols = arrayOf(protocol)
                it.needClientAuth = true
                val remote = FutureTask {
                    (listener.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 5000
                        socket.startHandshake()
                        val peer = socket.session.peerCertificates.first() as X509Certificate
                        socket.outputStream.write(socket.inputStream.read())
                        Identity.fingerprintOf(peer)
                    }
                }
                Thread(remote, "test-loopback-tls").start()
                val client = sender.sslContext(receiver.fingerprint).socketFactory
                (client.createSocket(address, listener.localPort) as SSLSocket).use { socket ->
                    socket.soTimeout = 5000
                    socket.enabledProtocols = arrayOf(protocol)
                    socket.startHandshake()
                    val peer = socket.session.peerCertificates.first() as X509Certificate
                    assertEquals(receiver.fingerprint, Identity.fingerprintOf(peer))
                    socket.outputStream.write(42)
                    assertEquals(42, socket.inputStream.read())
                }
                assertEquals(sender.fingerprint, remote.get(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun wrongFingerprintRejectsTlsBeforeSendingAnyData() {
        val sender = testIdentity()
        val receiver = testIdentity()
        val address = InetAddress.getLoopbackAddress()
        val listener = receiver.sslContext().serverSocketFactory.createServerSocket(0, 1, address) as SSLServerSocket
        listener.use {
            it.soTimeout = 5000
            val remote = FutureTask {
                (listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 5000
                    runCatching { socket.startHandshake() }.isFailure
                }
            }
            Thread(remote, "test-loopback-pin").start()
            val client = sender.sslContext(sender.fingerprint).socketFactory
            (client.createSocket(address, listener.localPort) as SSLSocket).use { socket ->
                socket.soTimeout = 5000
                assertThrows(SSLHandshakeException::class.java) { socket.startHandshake() }
            }
            assertTrue(remote.get(5, TimeUnit.SECONDS))
        }
    }
}
