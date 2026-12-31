package com.lsdlite.receive

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import com.lsdlite.mime.MimeTypes
import com.lsdlite.prefs.SettingsStore
import java.io.File
import java.io.OutputStream

/**
 * 把收到的文件落到磁盘。
 *
 * 三套实现，按设备能力选：
 * - [MediaStoreSaver] API 29+，写公共"下载"目录，不需要任何权限，别的 App 也看得见；
 * - [TreeSaver] 用户自己用 SAF 选过目录（比如 SD 卡、网盘挂载点）；
 * - [FileSaver] API 26–28，受限存储之前只能落应用私有目录。
 *
 * 统一接口是「给一个相对路径，还我一个能写的流」。相对路径里带斜杠就自动
 * 逐级建目录，这样发送方用 fileName 表达的目录结构能被原样还原。
 */
interface Saver {
    /** 给用户看的落地位置，显示在界面上。 */
    val label: String
    /** 最近一次实际写入的位置，包含系统分配的重名后缀。 */
    val savedUri: Uri? get() = null

    /**
     * 为相对路径 [relativePath]（例如 "相册/子目录/a.jpg"）打开一个输出流。
     * @param mimeType 文件的 MIME，MediaStore 建条目时要。
     */
    fun open(relativePath: String, mimeType: String): OutputStream

    /**
     * 撤销一个刚写到一半的文件（用户取消、或传输失败）。
     *
     * 为什么需要它：`open()` 会真的在磁盘/MediaStore 里创建条目，
     * 中途失败时如果不清理，会留下 0 字节或半截的残件，还占着文件名 ——
     * 下次重传同名的只能叫 `xxx(1)`。实测踩过：
     * 取消一次后手机里留下 142 KB 的 `cancel-test.png`。
     *
     * 默认实现什么都不做（保持兼容），由各实现覆盖。
     * 传入的是**实际写到磁盘的文件名**，不是相对路径。
     */
    fun abort(actualName: String) { }

    companion object {
        fun create(context: Context, store: SettingsStore): Saver {
            val tree = store.saveTreeUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (tree != null) {
                runCatching { TreeSaver(context, tree) }.getOrNull()?.let { return it }
            }
            return forAcceptedTree(context, null)
        }

        /** 远程接收可能跨重启。只用确认时选定的目录，权限变化时交由用户重新选择。 */
        internal fun forAcceptedTree(context: Context, tree: String?): Saver {
            if (tree != null) {
                val uri = tree.toUri()
                require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
                return TreeSaver(context, uri)
            }
            return if (Build.VERSION.SDK_INT >= 29) {
                MediaStoreSaver(context)
            } else {
                FileSaver(SettingsStore.fallbackDir(context), context)
            }
        }

        fun createForTree(context: Context, treeUriString: String?, fallbackStore: SettingsStore): Saver {
            val tree = treeUriString?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (tree != null) {
                runCatching { TreeSaver(context, tree) }.getOrNull()?.let { return it }
            }
            return create(context, fallbackStore)
        }

        /**
         * 拆相对路径为 (目录, 文件名)。
         *
         * # 纵深防御：这里也过滤 `.` / `..` / 空段
         *
         * 调用方（`ReceiveServer` / `BtEngine`）已经用 `sanitize` 清过一遍，
         * 但 `Saver` 是落盘的最后一环，不能假设上游一定干净 —— 万一哪天
         * 有人加了一条新路径忘了调 sanitize，`../../etc/x` 就直接写到保存
         * 目录外面去了。
         *
         * 所以这里再过滤一次：只要某一段是空的、`.` 或 `..`，就丢弃。
         * 双保险的代价只是几行代码，收益是「路径穿越不可能从 Saver 进」。
         */
        internal fun split(relativePath: String): Pair<String, String> {
            val parts = relativePath
                .replace('\\', '/')
                .split('/')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != "." && it != ".." }

            if (parts.isEmpty()) return "" to "received.bin"
            if (parts.size == 1) return "" to parts[0]

            // 最后一段是文件名，前面全部是目录；逐段再清一次防止空目录名
            val name = parts.last().ifBlank { "received.bin" }
            val dir = parts.dropLast(1).joinToString("/")
            return dir to name
        }

        /**
         * 实际要写进条目 / 建文档的 MIME。
         *
         * 和请求里声明的 [mimeType] 不一样：这个按**文件名扩展名**决定。原因
         * 是我们已经按扩展名把类型还原出来了，再把它当 MIME 写进 SAF，会让
         * `xx.md` 在 Windows 上被带上 `.txt` 后缀。扩展名认不出来就返回空串，
         * 调用方据此**不写** MIME，让系统按文件名自己定。
         */
        fun resolveMime(mimeType: String, fileName: String): String {
            val guessed = MimeTypes.guess(fileName)
            if (guessed != null) return guessed
            val declared = mimeType.trim()
            return if (declared.equals(MimeTypes.FALLBACK, ignoreCase = true)) "" else declared
        }

        /** 同名文件自动改名 a.txt → a(1).txt，免得覆盖。 */
        internal fun dedupe(name: String, exists: (String) -> Boolean): String {
            if (!exists(name)) return name
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var i = 1
            while (i < 1000) {
                val candidate = "$stem($i)$ext"
                if (!exists(candidate)) return candidate
                i++
            }
            return "$stem(${System.currentTimeMillis()})$ext"
        }
    }
}

/**
 * API 29+：写 MediaStore 的 Downloads 集合。
 *
 * 注意 RELATIVE_PATH 必须带上 "Download/" 前缀。Downloads 集合只允许落在
 * 系统约定的 Download 目录下，写成裸的 "LocalSendLite" 会被系统拒绝：
 * "Primary directory LocalSendLite not allowed for content://media/external_primary/downloads;
 * allowed directories are [Download]"。
 */
@androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
private class MediaStoreSaver(private val context: Context) : Saver {

    /** 最近一次 insert 出来的条目。取消时删它。 */
    @Volatile
    private var lastInserted: Uri? = null

    /**
     * 最近一次 open 是否退到了 [fallback]。
     *
     * # 为什么需要这个标志
     *
     * `open()` 有三条退路：MediaStore 拒绝 insert、insert 返回 null、
     * openOutputStream 返回 null —— 三者都会改走 `fallback.open()`。
     * 那时候文件实际是 fallback（FileSaver）创建的，`lastInserted` 是 null。
     *
     * 原来的 `abort()` 只看 `lastInserted`，为 null 就直接 return，
     * **完全不通知 fallback** —— 于是失败时那个半截文件永远留在
     * 应用目录里，没人删。用户看到的是「接收失败」但磁盘上多了一个
     * 142 KB 的残件，下次重传只能叫 `xxx(1)`。
     */
    @Volatile
    private var usedFallback = false

    override val label: String = "下载/" + SettingsStore.DEFAULT_SUBDIR

    private val resolver get() = context.contentResolver

    /** "Download/LocalSendLite"，Downloads 集合只认这个前缀。 */
    private val baseRoot: String = Environment.DIRECTORY_DOWNLOADS + "/" + SettingsStore.DEFAULT_SUBDIR

    /** 万一 MediaStore 还是写不了（个别 ROM 改过规则），退到应用自己的下载目录，别让整次接收失败。 */
    private val fallback: Saver by lazy { FileSaver(SettingsStore.fallbackDir(context), context) }
    override val savedUri: Uri? get() = if (usedFallback) fallback.savedUri else lastInserted

    override fun open(relativePath: String, mimeType: String): OutputStream {
        val (dir, rawName) = Saver.split(relativePath)
        val baseDir = if (dir.isEmpty()) baseRoot else baseRoot + "/" + dir

        // MediaStore 允许同名，得自己查一遍重名。
        val name = Saver.dedupe(rawName) { candidate -> exists(baseDir, candidate) }

        // 按文件名（而不是声明值）取 MIME：见 Saver.resolveMime 的注释。
        // 拿不到就干脆不写这一列，让系统按扩展名自己判断，比强行写
        // octet-stream 好——后者会让照片在相册里彻底消失。
        val mime = Saver.resolveMime(mimeType, rawName)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            if (mime.isNotEmpty()) {
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
            }
            put(MediaStore.MediaColumns.RELATIVE_PATH, baseDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        // 三条退路都要记下「这次走了 fallback」，abort() 才知道该转发给谁
        usedFallback = true
        val uri = try {
            resolver.insert(collection, values)
        } catch (e: Exception) {
            Log.w("LsSaver", "MediaStore 拒绝写入，改用应用目录：" + e.message)
            return fallback.open(relativePath, mimeType)
        } ?: return fallback.open(relativePath, mimeType)
        val out = try {
            resolver.openOutputStream(uri) ?: run {
                runCatching { resolver.delete(uri, null, null) }
                return fallback.open(relativePath, mimeType)
            }
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }

        // 走到这里说明 MediaStore 成功了，标志要改回来
        usedFallback = false
        // 记住这个条目，取消/失败时 abort() 用它删掉
        lastInserted = uri
        return object : OutputStream() {
            private var closed = false
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun close() {
                if (closed) return
                closed = true
                try {
                    out.close()
                    // 清掉 pending 标记，文件才对其他 App 可见。
                    val published = resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null,
                    )
                    check(published > 0) { "文件未能保存到下载目录" }
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            }
        }
    }

    override fun abort(actualName: String) {
        // ★ 先看这次是不是走的 fallback。
        //
        // 走了 fallback 的话，文件是那个 FileSaver 建的，lastInserted 是 null。
        // 必须把 abort 转发过去，否则半截文件永远留在应用目录里 ——
        // 原来就是这样，用户看到「接收失败」但磁盘上多了个残件，
        // 下次重传只能叫 xxx(1)。
        if (usedFallback) {
            usedFallback = false
            runCatching { fallback.abort(actualName) }
                .onFailure { Log.w("LsSaver", "清理 fallback 未完成文件失败：" + it.message) }
            return
        }

        val uri = lastInserted ?: return
        lastInserted = null
        // 条目是用 IS_PENDING=1 建的，还没对外可见，直接删掉即可
        runCatching { resolver.delete(uri, null, null) }
            .onFailure { Log.w("LsSaver", "清理未完成文件失败：" + it.message) }
    }

    private fun exists(dir: String, name: String): Boolean {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?"
        val args = arrayOf(if (dir.endsWith("/")) dir else "$dir/", name)
        return runCatching {
            resolver.query(collection, projection, selection, args, null)?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
    }
}

/** 用户用 SAF 选过目录：按 tree uri 逐级建子文档。 */
private class TreeSaver(context: Context, treeUri: Uri) : Saver {

    private val resolver = context.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)
    private val rootUri: Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)

    /** 最近一次 createDocument 出来的文档。取消时删它。 */
    @Volatile
    private var lastDoc: Uri? = null
    override val savedUri: Uri? get() = lastDoc

    override val label: String = "自定义目录"

    override fun open(relativePath: String, mimeType: String): OutputStream {
        val (dir, rawName) = Saver.split(relativePath)
        val parentId = ensureDir(rootUri, rootDocId, dirPaths(dir))

        val taken = childUri(rootUri, parentId, rawName) != null
        val name = if (taken) {
            Saver.dedupe(rawName) { candidate -> childUri(rootUri, parentId, candidate) != null }
        } else {
            rawName
        }
        val docUri = DocumentsContract.createDocument(
            resolver,
            DocumentsContract.buildDocumentUriUsingTree(rootUri, parentId),
            // createDocument 的 mimeType 不能为空串，这里退到 octet-stream。
            // （MediaStore 那边可以干脆不写这一列，SAF 这边必须给个值。）
            Saver.resolveMime(mimeType, rawName).ifBlank { MimeTypes.FALLBACK },
            name,
        ) ?: error("无法创建 $name")
        lastDoc = docUri
        return resolver.openOutputStream(docUri) ?: error("无法写入 $name")
    }

    override fun abort(actualName: String) {
        val doc = lastDoc ?: return
        lastDoc = null
        runCatching { DocumentsContract.deleteDocument(resolver, doc) }
            .onFailure { Log.w("LsSaver", "清理未完成文件失败：" + it.message) }
    }

    private fun dirPaths(dir: String): List<String> =
        if (dir.isEmpty()) emptyList() else dir.split('/').filter { it.isNotEmpty() }

    /** 逐级创建目录，返回最深一级的 documentId。 */
    private fun ensureDir(treeUri: Uri, parentId: String, parts: List<String>): String {
        var currentId = parentId
        for (part in parts) {
            val existing = childUri(treeUri, currentId, part)
            currentId = if (existing != null) {
                DocumentsContract.getDocumentId(existing)
            } else {
                val created = DocumentsContract.createDocument(
                    resolver,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, currentId),
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    part,
                ) ?: error("无法创建目录 $part")
                DocumentsContract.getDocumentId(created)
            }
        }
        return currentId
    }

    /** 在 [parentId] 下找名为 [name] 的子文档。 */
    private fun childUri(treeUri: Uri, parentId: String, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        return runCatching {
            resolver.query(children, projection, null, null, null)?.use { c ->
                var found: Uri? = null
                while (c.moveToNext()) {
                    if (c.getString(1) == name) {
                        found = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                        break
                    }
                }
                found
            }
        }.getOrNull()
    }
}

/** API 26–28：直接写文件系统。 */
private class FileSaver(private val base: File, private val context: Context) : Saver {
    override val savedUri: Uri? get() = lastFile?.let {
        androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", it)
    }

    /** 最近一次创建的文件。取消时删它。 */
    @Volatile
    private var lastFile: File? = null

    override val label: String = base.absolutePath

    override fun open(relativePath: String, mimeType: String): OutputStream {
        val (dir, rawName) = Saver.split(relativePath)
        val parent = if (dir.isEmpty()) base else File(base, dir)
        parent.mkdirs()
        val name = Saver.dedupe(rawName) { candidate -> File(parent, candidate).exists() }
        val f = File(parent, name)

        // ★ 最后一道闸：解析出的真实路径必须落在 base 之下。
        //
        // `Saver.split` 已经过滤了 `.` / `..`，这里再校验一次是**纵深防御**：
        // 万一将来有一处调用忘了走 split（或者 split 的规则被改坏了），
        // canonicalPath 会把符号链接、`..`、以及各种平台差异一并解析出来，
        // 只要结果是「不在 base 目录里」就直接拒绝，不给写盘机会。
        //
        // 用 canonicalPath 而不是 absolutePath：absolutePath 只是字符串拼接，
        // 解析不了 `..` 和软链接；canonicalPath 是文件系统算出来的真实路径。
        val baseCanonical = base.canonicalFile
        val targetCanonical = f.canonicalFile
        if (!targetCanonical.path.startsWith(baseCanonical.path + File.separator) &&
            targetCanonical.path != baseCanonical.path
        ) {
            throw SecurityException(
                "拒绝写入保存目录之外：${targetCanonical.path}（保存目录 ${baseCanonical.path}）"
            )
        }

        lastFile = f
        return f.outputStream()
    }

    override fun abort(actualName: String) {
        val f = lastFile ?: return
        lastFile = null
        runCatching { f.delete() }
            .onFailure { Log.w("LsSaver", "清理未完成文件失败：" + it.message) }
    }
}
