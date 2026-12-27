package com.lsdlite.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/** 局域网身份与 APK 发布签名无关。私钥只由本次安装的 Android Keystore 持有。 */
class Identity private constructor(
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
    val fingerprint: String,
) {
    companion object {
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "ferry.lan.v1"

        @Volatile
        private var cached: Identity? = null

        @Suppress("UNUSED_PARAMETER")
        fun get(context: Context): Identity = cached ?: synchronized(this) {
            cached ?: load().also { cached = it }
        }

        private fun load(): Identity {
            val store = KeyStore.getInstance(STORE).apply { load(null) }
            return loadOrCreate(
                read = {
                    if (!store.containsAlias(ALIAS)) null
                    else checkNotNull(store.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry) {
                        "无法读取已保存的本机身份"
                    }
                },
                generate = {
                    KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).apply {
                        initialize(keySpec())
                        generateKeyPair()
                    }
                },
            )
        }

        internal fun keySpec(): KeyGenParameterSpec =
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // Android TLS 可能已在协议栈中计算摘要，交给 Keystore 的是待签名摘要。
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(X500Principal("CN=Ferry"))
                .setCertificateSerialNumber(BigInteger(127, SecureRandom()).add(BigInteger.ONE))
                .setCertificateNotBefore(Date(0))
                .setCertificateNotAfter(Date(4_102_444_800_000L)) // 2100-01-01 UTC
                .build()

        internal fun loadOrCreate(
            read: () -> KeyStore.PrivateKeyEntry?,
            generate: () -> Unit,
        ): Identity {
            // 只有条目不存在才生成。读取失败时不覆盖旧身份，也不退回到共享密钥。
            val entry = read() ?: run {
                generate()
                checkNotNull(read()) { "系统未保存本机身份" }
            }
            val cert = entry.certificate as X509Certificate
            cert.checkValidity()
            cert.verify(cert.publicKey)
            return Identity(cert, entry.privateKey, fingerprintOf(cert))
        }

        /** SHA-256(DER) 大写十六进制，与 LocalSend 的 fingerprint 格式一致。 */
        fun fingerprintOf(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            return digest.joinToString("") { "%02X".format(it) }
        }
    }

    // 只交给 TLS 这一把钥匙的句柄。不能复制不可导出的私钥，也不枚举其他用途的条目。
    private val keyManager = object : X509ExtendedKeyManager() {
        private fun supports(type: String?) = type?.substringBefore('_') == "EC"

        override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(certificate) else null
        override fun getPrivateKey(alias: String?) = privateKey.takeIf { alias == ALIAS }
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
            if (supports(keyType)) arrayOf(ALIAS) else null

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) =
            getClientAliases(keyType, issuers)

        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
            ALIAS.takeIf { types?.any(::supports) == true }

        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
            ALIAS.takeIf { supports(type) }

        override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) =
            chooseClientAlias(types, issuers, null)

        override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
            chooseServerAlias(type, issuers, null)
    }

    private val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    })

    /** 已知对端身份时在 TLS 握手中校验 [expected]。首次发现没有可预先核对的指纹。 */
    fun sslContext(expected: String? = null): SSLContext {
        val trust = if (expected == null) trustAll else arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull()
                if (cert == null || !expected.equals(fingerprintOf(cert), ignoreCase = true)) {
                    throw java.security.cert.CertificateException("设备证书已变化")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        return SSLContext.getInstance("TLS").apply {
            init(arrayOf(keyManager), trust, SecureRandom())
        }
    }
}
