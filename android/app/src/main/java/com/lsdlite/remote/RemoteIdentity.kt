package com.lsdlite.remote

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun File.writeAtomically(data: ByteArray) {
    val parent = requireNotNull(parentFile)
    check(parent.isDirectory || parent.mkdirs() || parent.isDirectory)
    val temp = File.createTempFile("ferry-", ".tmp", parent)
    try {
        FileOutputStream(temp).use { stream -> stream.write(data); stream.fd.sync() }
        Files.move(temp.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}

/** 独立于局域网证书。已有密封文件时绝不重建密钥，防止解锁失败时意外覆盖原身份。 */
internal object RemoteIdentity {
    private const val KEY = "ferry.remote.wrap.v1"
    private const val IV_BYTES = 12
    private const val MASTER_BYTES = 32
    private const val TAG_BITS = 128
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun wrappingKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY, null) as? SecretKey)?.let { return it }
        check(create && !store.containsAlias(KEY)) { "远程身份暂时不可用" }
        val params = KeyGenParameterSpec.Builder(
            KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(params) }.generateKey()
    }

    @Synchronized
    fun master(root: File, key: (Boolean) -> SecretKey = ::wrappingKey): String {
        val file = File(root, "master.sealed")
        val cipher = Cipher.getInstance(TRANSFORM)
        val master = if (file.exists()) {
            check(file.length() == (IV_BYTES + MASTER_BYTES + TAG_BITS / 8).toLong())
            val blob = file.readBytes()
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES))
            cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
        } else {
            val engine = File(root, "engine")
            check(!engine.exists() || engine.listFiles()?.isEmpty() == true) { "原远程身份缺少解锁凭据" }
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            val raw = ByteArray(MASTER_BYTES).also { SecureRandom().nextBytes(it) }
            try {
                check(cipher.iv.size == IV_BYTES)
                file.writeAtomically(cipher.iv + cipher.doFinal(raw))
                raw
            } catch (e: Exception) {
                raw.fill(0)
                throw e
            }
        }
        return try {
            check(master.size == MASTER_BYTES)
            Base64.getUrlEncoder().withoutPadding().encodeToString(master)
        } finally {
            master.fill(0)
        }
    }
}
