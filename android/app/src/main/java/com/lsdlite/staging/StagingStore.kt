package com.lsdlite.staging

import android.content.Context
import android.net.Uri
import android.util.Log
import com.lsdlite.model.PickedFile
import com.lsdlite.model.StagedFile
import com.lsdlite.picker.FileCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** 一批放进中转站的结果。 */
data class StagedAdd(val added: Int, val failed: Int)

/**
 * 中转站：一个跨重启保留的文件篮子。
 *
 * 和「发送队列」的区别：发送队列是一次性的，发完就清空；中转站是攒着的，
 * 可以今天丢进来、明天再发，也可以反复挑其中几个发出去。
 *
 * **放进来 = 复制一份到本机私有目录**（filesDir/staging）。不这么做的话，
 * 微信、QQ 这类 App 分享出来的 content:// 授权过一会儿就失效，原图一删链接
 * 就死，用户第二天点发送只会看到「无法打开」。复制是唯一稳妥的做法。
 *
 * 索引落盘方式刻意做得极简：一个纯文本文件，一行一个文件，字段用 \t 分隔，
 * 形如 path<TAB>相对名<TAB>字节数<TAB>加入时间戳。不引 Room 也不引 DataStore。
 * 格式坏掉的行直接丢掉，不会让整个清单一死全死。
 */
object StagingStore {

    private const val TAG = "LsStaging"
    private const val FILE_NAME = "staging.tsv"
    private const val DIR_NAME = "staging"

    private val _items = MutableStateFlow<List<StagedFile>>(emptyList())
    val items: StateFlow<List<StagedFile>> = _items.asStateFlow()

    private fun indexFile(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun dir(context: Context): File =
        File(context.filesDir, DIR_NAME).also { if (!it.exists()) it.mkdirs() }

    /** 启动时读一次。文件已经不在了的条目顺手剔掉（用户可能清了缓存）。 */
    @Synchronized
    fun load(context: Context) {
        val f = indexFile(context.applicationContext)
        if (!f.exists()) return
        val list = runCatching {
            f.readLines().mapNotNull { line ->
                val p = line.split('\t')
                if (p.size != 4) return@mapNotNull null
                val path = p[0].trim()
                val size = p[2].trim().toLongOrNull() ?: return@mapNotNull null
                val added = p[3].trim().toLongOrNull() ?: 0L
                if (path.isEmpty()) return@mapNotNull null
                if (!File(path).exists()) return@mapNotNull null
                StagedFile(
                    path = path,
                    relativeName = p[1].replace('\n', ' '),
                    size = size,
                    addedAt = added,
                )
            }
        }.getOrElse {
            Log.w(TAG, "读取中转站失败：" + it.message)
            emptyList()
        }
        _items.value = list
    }

    private fun save(context: Context) {
        runCatching { persist(context, _items.value) }
            .onFailure { Log.w(TAG, "写中转站失败：" + it.message) }
    }

    private fun persist(context: Context, next: List<StagedFile>) {
        val f = indexFile(context.applicationContext)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.bufferedWriter().use { w ->
            next.forEach { s ->
                w.write(s.path)
                w.write("\t")
                w.write(s.relativeName.replace('\t', ' ').replace('\n', ' '))
                w.write("\t")
                w.write(s.size.toString())
                w.write("\t")
                w.write(s.addedAt.toString())
                w.write("\n")
            }
        }
        Files.move(tmp.toPath(), f.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    @Synchronized internal fun importVerified(context: Context, files: List<StagedFile>): Int {
        if (files.isEmpty()) return 0
        val current = _items.value
        val incoming = mutableListOf<StagedFile>()
        val folder = dir(context)
        val seen = current.groupByTo(mutableMapOf()) { it.relativeName to it.size }
        try {
            for (entry in files) {
                val source = File(entry.path)
                val sameName = seen.getOrPut(entry.relativeName to entry.size) { mutableListOf() }
                if (sameName.any { sameContents(File(it.path), source) }) continue
                val target = File(folder, UUID.randomUUID().toString())
                check(source.renameTo(target))
                val staged = entry.copy(path = target.absolutePath)
                incoming.add(staged)
                sameName.add(staged)
            }
            if (incoming.isNotEmpty()) {
                val next = (current + incoming).sortedByDescending { it.addedAt }
                persist(context, next)
                _items.value = next
            }
            return incoming.size
        } catch (e: Exception) {
            incoming.forEach { File(it.path).delete() }
            throw e
        }
    }

    /** 同名同大小仍有可能是新版本，只有内容一致才跳过。 */
    internal fun sameContents(existing: File, incoming: File): Boolean {
        if (existing.length() != incoming.length()) return false
        return try {
            java.io.DataInputStream(existing.inputStream()).use { left ->
                java.io.DataInputStream(incoming.inputStream()).use { right ->
                    val a = ByteArray(65536)
                    val b = ByteArray(a.size)
                    var remaining = incoming.length()
                    while (remaining > 0) {
                        val n = minOf(remaining, a.size.toLong()).toInt()
                        left.readFully(a, 0, n)
                        right.readFully(b, 0, n)
                        if (!a.contentEquals(b)) return false
                        remaining -= n
                    }
                    true
                }
            }
        } catch (_: java.io.IOException) {
            false
        }
    }

    /** 给复制出来的副本起一个不会撞车的名字。 */
    private fun uniqueTarget(d: File, relativeName: String, stamp: Long): File {
        val slash = relativeName.lastIndexOf('/')
        val base = if (slash >= 0) relativeName.substring(slash + 1) else relativeName
        val safe = base.replace('/', '_').replace('\\', '_').ifBlank { "received.bin" }
        var candidate = File(d, stamp.toString() + "-" + safe)
        var i = 1
        while (candidate.exists() && i < 1000) {
            candidate = File(d, stamp.toString() + "-" + i + "-" + safe)
            i++
        }
        return candidate
    }

    /**
     * 把一批文件（来自文件选择器或系统分享）复制进中转站。
     *
     * 先按相对名和实际大小分组，只跳过内容完全相同的副本。
     */
    @Synchronized
    fun addAll(context: Context, files: List<PickedFile>): StagedAdd {
        if (files.isEmpty()) return StagedAdd(0, 0)
        val ctx = context.applicationContext
        val d = dir(ctx)
        val seen = _items.value.groupByTo(mutableMapOf(), { it.relativeName to it.size }, { File(it.path) })
        var added = 0
        var failed = 0
        val now = System.currentTimeMillis()
        val incoming = ArrayList<StagedFile>(files.size)

        files.forEachIndexed { index, f ->
            val target = uniqueTarget(d, f.relativeName, now + index)
            val copied = runCatching {
                ctx.contentResolver.openInputStream(f.uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                } ?: error("打不开这个文件")
            }
            val realSize = if (copied.isSuccess) target.length() else 0L
            if (!copied.isSuccess || realSize <= 0L) {
                runCatching { target.delete() }
                failed++
                Log.w(TAG, "复制失败：" + f.relativeName + " — " + copied.exceptionOrNull()?.message)
                return@forEachIndexed
            }
            val candidates = seen.getOrPut(f.relativeName to realSize) { mutableListOf() }
            if (candidates.any { sameContents(it, target) }) {
                target.delete()
                return@forEachIndexed
            }
            candidates.add(target)
            incoming.add(
                StagedFile(
                    path = target.absolutePath,
                    relativeName = f.relativeName,
                    size = realSize,
                    addedAt = now,
                )
            )
            added++
        }

        if (added > 0) {
            // 新的排前面，刚丢进来的最显眼。
            _items.value = (incoming + _items.value).sortedByDescending { it.addedAt }
            save(ctx)
        }
        return StagedAdd(added, failed)
    }

    /** 接收系统分享面板送来的 uri 列表。名字和大小现查。 */
    @Synchronized
    fun addUris(context: Context, uris: List<Uri>): StagedAdd {
        val ctx = context.applicationContext
        val picked = uris.mapNotNull { uri ->
            runCatching {
                val name = FileCollector.queryName(ctx, uri) ?: uri.lastPathSegment ?: "文件"
                val size = FileCollector.querySize(ctx, uri)
                PickedFile(uri = uri, size = size, relativeName = name)
            }.getOrNull()
        }
        return addAll(ctx, picked)
    }

    @Synchronized
    fun remove(context: Context, path: String) {
        runCatching { File(path).delete() }
        _items.value = _items.value.filterNot { it.path == path }
        save(context.applicationContext)
    }

    @Synchronized
    fun clear(context: Context) {
        _items.value.forEach { runCatching { File(it.path).delete() } }
        _items.value = emptyList()
        save(context.applicationContext)
    }

    /** 转成发送用的 PickedFile 列表。副本在私有目录里，file:// 就够读了。 */
    fun toPickedFiles(list: List<StagedFile>): List<PickedFile> = list.map {
        PickedFile(
            uri = Uri.fromFile(File(it.path)),
            size = it.size,
            relativeName = it.relativeName,
            fromFolder = "中转站",
        )
    }
}
