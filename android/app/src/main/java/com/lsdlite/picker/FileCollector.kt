package com.lsdlite.picker

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.lsdlite.model.PickedFile
import java.util.Locale

/**
 * 把用户在选择器里点中的 Uri 变成可发送的 [PickedFile]。
 *
 * 单个文件走 OpenDocument（拿到的就是文件本身的 Uri）；
 * 整个文件夹走 OpenDocumentTree（拿到的是目录树根，需要用 DocumentsContract
 * 递归枚举）。这里刻意不引入 androidx.documentfile：DocumentFile 每次查询都会
 * 重新打开一遍 cursor，枚举几千个文件时慢得离谱，直接用 DocumentsContract 一次
 * 批量查询子项要快一个量级。
 */
object FileCollector {

    /** 单个文件。读不到大小或名字时返回 null，交给调用方提示。 */
    fun fromSingle(context: Context, uri: Uri): PickedFile? {
        val name = queryName(context, uri) ?: return null
        val size = querySize(context, uri)
        return PickedFile(uri = uri, size = size, relativeName = name)
    }

    /** 用户选择的整个文件夹，递归展开成文件列表。空目录返回空列表。 */
    fun fromTree(context: Context, treeUri: Uri): List<PickedFile> {
        if (!DocumentsContract.isTreeUri(treeUri)) return emptyList()
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return emptyList()
        val rootDocUri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        }.getOrNull() ?: return emptyList()
        val rootName = queryName(context, rootDocUri)?.trim().orEmpty().ifBlank { "文件夹" }

        val out = ArrayList<PickedFile>()
        // 用一个显式栈代替递归：某些文件管理器（尤其国产 ROM）的目录树很深，
        // 递归容易把栈打满。
        val stack = ArrayDeque<Pair<String, String>>() // docId to 相对路径
        stack.addLast(treeDocId to rootName)
        var guard = 0
        while (stack.isNotEmpty()) {
            // 防止某些 provider 返回环状结构把内存吃光。
            if (++guard > MAX_ENTRIES) break
            val (docId, prefix) = stack.removeLast()
            for (child in queryChildren(context, treeUri, docId)) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDir) {
                    stack.addLast(child.docId to rel)
                } else {
                    out += PickedFile(
                        uri = child.uri,
                        size = child.size,
                        relativeName = rel,
                        fromFolder = rootName,
                    )
                }
            }
        }
        out.sortBy { it.relativeName.lowercase(Locale.ROOT) }
        return out
    }

    private data class Child(
        val docId: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val uri: Uri,
    )

    private fun queryChildren(context: Context, treeUri: Uri, parentDocId: String): List<Child> {
        val childrenUri = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        }.getOrNull() ?: return emptyList()
        val out = ArrayList<Child>()
        runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                ),
                null,
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val docId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    out += Child(
                        docId = docId,
                        name = name,
                        isDir = isDir,
                        size = size,
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                    )
                }
            }
        }
        return out
    }

    fun queryName(context: Context, uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }
        // 有些 provider（比如某些网盘）不返回 DISPLAY_NAME，退回用 path 的最后一段。
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    /** 大小拿不到就退回文件描述符的长度；再拿不到就是 0，发送前会拦下来。 */
    fun querySize(context: Context, uri: Uri): Long {
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !c.isNull(idx)) size = c.getLong(idx)
                }
            }
        }
        if (size <= 0L) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
            }
        }
        return size
    }

    private const val MAX_ENTRIES = 20_000
}
