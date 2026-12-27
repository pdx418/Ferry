package com.lsdlite.migration

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * V1: magic, random salt, bounded manifest length, authenticated manifest, attachments,
 * authenticated end marker. Only the manifest specifies attachment sizes and order.
 * Give each record its own tag so even a large staged video uses bounded memory.
 */
internal object MigrationArchive {
    private val magic = "FERRYM01".toByteArray(Charsets.US_ASCII)
    private const val SALT = 16
    private const val TAG = 16
    private const val BLOCK = 256 * 1024
    private const val MAX_METADATA = 16 * 1024 * 1024

    private class Records(password: CharArray, salt: ByteArray, private val mode: Int) {
        private val key: SecretKeySpec
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var number = 0L

        init {
            require(password.size >= 8 && password.any { !it.isWhitespace() })
            val spec = PBEKeySpec(password, salt, 600_000, 256)
            try {
                val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
                key = try { SecretKeySpec(bytes, "AES") } finally { bytes.fill(0) }
            } finally {
                spec.clearPassword()
            }
        }

        fun transform(buffer: ByteArray, size: Int): ByteArray {
            // Each export has a fresh salt/key. Never reuse a nonce within that export.
            val nonce = ByteBuffer.allocate(12).putInt(1).putLong(number++).array()
            cipher.init(mode, key, GCMParameterSpec(TAG * 8, nonce))
            cipher.updateAAD(magic)
            return cipher.doFinal(buffer, 0, size)
        }
    }

    fun write(output: OutputStream, password: CharArray, data: MigrationData, files: List<File>) {
        data.validate()
        val sizes = data.sizes()
        require(sizes.size == files.size)
        val manifest = Json.encodeToString(data).encodeToByteArray()
        require(manifest.size in 1..MAX_METADATA)
        val salt = ByteArray(SALT).also(SecureRandom()::nextBytes)
        val records = Records(password, salt, Cipher.ENCRYPT_MODE)
        val stream = DataOutputStream(output.buffered())
        stream.write(magic)
        stream.write(salt)
        stream.writeInt(manifest.size)
        stream.write(records.transform(manifest, manifest.size))
        val buffer = ByteArray(BLOCK)
        files.forEachIndexed { index, file ->
            DataInputStream(file.inputStream()).use { source ->
                var left = sizes[index]
                while (left > 0) {
                    val count = minOf(left, BLOCK.toLong()).toInt()
                    source.readFully(buffer, 0, count)
                    stream.write(records.transform(buffer, count))
                    left -= count
                }
                check(source.read() == -1) { "Attachment changed during export" }
            }
        }
        stream.write(records.transform(magic, magic.size))
        stream.flush()
    }

    /** No store is changed until all tags, including the last one, have been verified. */
    fun read(input: InputStream, password: CharArray, scratch: File): Pair<MigrationData, List<File>> {
        val stream = DataInputStream(input.buffered())
        require(ByteArray(magic.size).also(stream::readFully).contentEquals(magic))
        val salt = ByteArray(SALT).also(stream::readFully)
        val size = stream.readInt()
        require(size in 1..MAX_METADATA)
        val records = Records(password, salt, Cipher.DECRYPT_MODE)
        val manifest = ByteArray(size + TAG).also(stream::readFully)
        val data = Json.decodeFromString<MigrationData>(
            records.transform(manifest, manifest.size).decodeToString(throwOnInvalidSequence = true)
        )
        data.validate()
        val buffer = ByteArray(BLOCK + TAG)
        val files = data.sizes().mapIndexed { index, length ->
            val file = File(scratch, index.toString())
            require(file.createNewFile())
            file.outputStream().use { output ->
                var left = length
                while (left > 0) {
                    val count = minOf(left, BLOCK.toLong()).toInt()
                    stream.readFully(buffer, 0, count + TAG)
                    output.write(records.transform(buffer, count + TAG))
                    left -= count
                }
            }
            file
        }
        stream.readFully(buffer, 0, magic.size + TAG)
        require(records.transform(buffer, magic.size + TAG).contentEquals(magic))
        require(stream.read() == -1)
        return data to files
    }
}
