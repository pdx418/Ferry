package com.lsdlite.receive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toUri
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
    val sha256: String = "",
    val reused: Boolean = false,
    val destinationKey: String = "",
) {
    // Records from another installation carry neither an openable URI nor its access grant.
    val imported: Boolean get() = uri.startsWith("ferry-history:")
    internal fun forMigration(): ReceivedFile {
        if (imported) return this
        val key = MessageDigest.getInstance("SHA-256").digest(uri.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return copy(uri = "ferry-history:$key", destinationKey = "")
    }
}

/** 只保存接收索引；移除记录不会操作用户文件。 */
object ReceiveHistory {
    const val MAX_LIMIT = 5000
    fun limit(ctx: Context) = prefs(ctx).getInt("limit", 500).coerceIn(1, MAX_LIMIT)

    @Synchronized
    @Suppress("UseKtx")
    fun setLimit(ctx: Context, count: Int) {
        require(count in 1..MAX_LIMIT)
        load(ctx)
        val kept = rows.value.take(count)
        // Only trim our index. Never delete, move or revoke access to the underlying file.
        check(prefs(ctx).edit().putInt("limit", count).putString("files", LsJson.encodeToString(kept)).commit())
        rows.value = kept
    }
    private val rows = MutableStateFlow<List<ReceivedFile>>(emptyList())
    val items = rows.asStateFlow()
    private var loaded = false
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("received_files", Context.MODE_PRIVATE)

    @Synchronized fun load(ctx: Context) {
        if (loaded) return
        rows.value = runCatching {
            LsJson.decodeFromString<List<ReceivedFile>>(prefs(ctx).getString("files", null) ?: "[]")
        }.getOrDefault(emptyList()).take(limit(ctx))
        loaded = true
    }

    fun record(ctx: Context, saver: Saver, path: String, size: Long, peer: String, channel: String,
               sha256: String = "", selectedTree: String? = null, reused: Boolean = false) {
        runCatching {
            val uri = saver.savedUri ?: return
            recordSaved(ctx, uri, saver.label, path, size, peer, channel, sha256, selectedTree, reused, defer = false)
        }.onFailure { android.util.Log.w("Ferry", "无法记录接收历史", it) }
    }

    /** 接收进程可能在写完文件后、写入索引前停止。用已核实的回执即可补记，不必再新建文件。 */
    internal fun recordSaved(ctx: Context, uri: Uri, label: String, path: String, size: Long, peer: String,
                             channel: String, sha256: String, selectedTree: String?, reused: Boolean, defer: Boolean) {
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: path.substringAfterLast('/')
        val tree = selectedTree ?: uri.takeIf { DocumentsContract.isTreeUri(it) }?.toString()
        val folder = when {
            uri.authority == ctx.packageName + ".fileprovider" -> "应用专属目录"
            tree != null -> SettingsStore(ctx).decodeTreeLabel(tree)
            label == "自定义目录" -> SettingsStore(ctx).saveLocationLabel()
            else -> label
        }
        val dir = listOf(folder, path.substringBeforeLast('/', "")).filter { it.isNotBlank() }.joinToString("/")
        add(ctx, ReceivedFile(uri.toString(), name, dir, size, peer, channel, System.currentTimeMillis(), sha256,
            reused, destinationKey(tree, path)), defer)
    }

    /** 目录展示名可能相同。保留提供方、树文档 ID 和相对目录的组合，不把授权 URI 写入额外字段。 */
    internal fun destinationKey(tree: String?, path: String): String {
        val directory = Saver.split(path).first
        val root = if (tree == null) "default" else {
            val uri = tree.toUri()
            require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
            uri.authority + "\u0000" + DocumentsContract.getTreeDocumentId(uri)
        }
        return MessageDigest.getInstance("SHA-256").digest((root + "\u0000" + directory).encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    @Synchronized internal fun add(ctx: Context, item: ReceivedFile, defer: Boolean = false) {
        load(ctx)
        val next = (listOf(item) + rows.value.filterNot { it.uri == item.uri }).take(limit(ctx))
        if (defer) rows.value = next else save(ctx, next)
    }

    @Suppress("UseKtx") // 交付回执前等待整批文件索引写入完成。
    @Synchronized internal fun flush(ctx: Context) {
        load(ctx)
        check(prefs(ctx).edit().putString("files", LsJson.encodeToString(rows.value)).commit())
    }

    @Suppress("UseKtx") // Check the synchronous commit result before reporting an imported record.
    @Synchronized internal fun importVerified(ctx: Context, history: List<ReceivedFile>): Int {
        load(ctx)
        if (history.isEmpty()) return 0
        val current = rows.value
        val seen = current.mapTo(hashSetOf()) { it.forMigration().uri }
        val incoming = history.sortedByDescending { it.time }
            .filter { seen.add(it.uri) }.take((limit(ctx) - current.size).coerceAtLeast(0))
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
