package com.lsdlite.receive

import android.content.Context
import android.provider.OpenableColumns
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.LsJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.MessageDigest

@Serializable
data class ReceivedFile(
    val uri: String, val name: String, val folder: String, val size: Long,
    val from: String, val channel: String, val time: Long,
) {
    // Records from another installation carry neither an openable URI nor its access grant.
    val imported: Boolean get() = uri.startsWith("ferry-history:")
    internal fun forMigration(): ReceivedFile {
        if (imported) return this
        val key = MessageDigest.getInstance("SHA-256").digest(uri.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return copy(uri = "ferry-history:$key")
    }
}

/** 只保存接收索引；移除记录不会操作用户文件。 */
object ReceiveHistory {
    private const val LIMIT = 500
    private val rows = MutableStateFlow<List<ReceivedFile>>(emptyList())
    val items = rows.asStateFlow()
    private var loaded = false
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("received_files", Context.MODE_PRIVATE)

    @Synchronized fun load(ctx: Context) {
        if (loaded) return
        rows.value = runCatching {
            LsJson.decodeFromString<List<ReceivedFile>>(prefs(ctx).getString("files", null) ?: "[]")
        }.getOrDefault(emptyList())
        loaded = true
    }

    fun record(ctx: Context, saver: Saver, path: String, size: Long, peer: String, channel: String) {
        runCatching {
            val uri = saver.savedUri ?: return
            val name = runCatching {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: path.substringAfterLast('/')
            val folder = when {
                uri.authority == ctx.packageName + ".fileprovider" -> "应用专属目录"
                saver.label == "自定义目录" -> SettingsStore(ctx).saveLocationLabel()
                else -> saver.label
            }
            val dir = listOf(folder, path.substringBeforeLast('/', "")).filter { it.isNotBlank() }.joinToString("/")
            add(ctx, ReceivedFile(uri.toString(), name, dir, size, peer, channel, System.currentTimeMillis()))
        }.onFailure { android.util.Log.w("Ferry", "无法记录接收历史", it) }
    }

    @Synchronized internal fun add(ctx: Context, item: ReceivedFile) {
        load(ctx)
        save(ctx, (listOf(item) + rows.value.filterNot { it.uri == item.uri }).take(LIMIT))
    }

    @Suppress("UseKtx") // Check the synchronous commit result before reporting an imported record.
    @Synchronized internal fun importVerified(ctx: Context, history: List<ReceivedFile>): Int {
        load(ctx)
        if (history.isEmpty()) return 0
        val current = rows.value
        val seen = current.mapTo(hashSetOf()) { it.forMigration().uri }
        val incoming = history.sortedByDescending { it.time }
            .filter { seen.add(it.uri) }.take((LIMIT - current.size).coerceAtLeast(0))
        if (incoming.isNotEmpty()) {
            val next = (current + incoming).sortedByDescending { it.time }
            check(prefs(ctx).edit().putString("files", LsJson.encodeToString(next)).commit())
            rows.value = next
        }
        return incoming.size
    }

    @Synchronized fun remove(ctx: Context, file: ReceivedFile? = null) {
        load(ctx)
        save(ctx, if (file == null) emptyList() else rows.value - file)
    }

    private fun save(ctx: Context, next: List<ReceivedFile>) {
        prefs(ctx).edit().putString("files", LsJson.encodeToString(next)).apply()
        rows.value = next
    }
}
