package com.lsdlite.protocol

/**
 * 文本转 Markdown 与纯文字剪贴板通道的共用规则（纯 Kotlin，JVM 单测可直接验证）。
 */
object TextShareHelper {

    /**
     * 蓝牙与局域网剪贴板共用的保留文件名。
     *
     * 用保留文件名区分「剪贴板直弹窗」和「真实文档」：
     * - 蓝牙收到单个且名为此值的条目时，直接内存接收并弹框，不写入磁盘；
     * - 局域网同时依赖 `FileDto.fileType = "text/plain"` + `preview` 字段。
     */
    const val CLIPBOARD_MARKER_FILENAME = "__ferry_clipboard__.txt"

    /** 蓝牙与局域网「实时」图片消息共用的保留文件名前缀。 */
    const val REALTIME_IMAGE_PREFIX = "__ferry_clip_img__"

    /** 蓝牙剪贴板文本直接内存接收上限（1 MB，防止恶意超大 OFFER 打爆内存）。 */
    const val MAX_BT_CLIPBOARD_BYTES = 1024 * 1024L

    /** 实时图片单张安全上限（20 MB，流式写盘，不提示压缩）。 */
    const val MAX_REALTIME_IMAGE_BYTES = 20L * 1024 * 1024L

    /** 蓝牙发送图片超过 2 MB 时给出温和慢速提示（无压缩按钮）。 */
    const val BT_IMAGE_SLOW_HINT_BYTES = 2L * 1024 * 1024L

    fun isRealtimeImageFileName(name: String): Boolean =
        name.startsWith(REALTIME_IMAGE_PREFIX)

    fun realtimeImageFileName(ext: String): String {
        val clean = ext.trim().lowercase().removePrefix(".").filter { it.isLetterOrDigit() }
        val safeExt = when (clean) {
            "png", "jpg", "jpeg", "webp", "gif", "bmp" -> clean
            else -> "png"
        }
        return "$REALTIME_IMAGE_PREFIX.$safeExt"
    }

    fun imageExtFromMimeOrName(mimeType: String?, fileName: String?): String {
        val mime = mimeType?.lowercase().orEmpty()
        return when {
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("webp") -> "webp"
            mime.contains("gif") -> "gif"
            mime.contains("bmp") -> "bmp"
            mime.contains("png") -> "png"
            else -> {
                val ext = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
                when (ext) {
                    "jpg", "jpeg" -> "jpg"
                    "webp", "gif", "bmp", "png" -> ext
                    else -> "png"
                }
            }
        }
    }

    fun imageMimeFromExt(ext: String): String = when (ext.lowercase().removePrefix(".")) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        else -> "image/png"
    }

    private val FORBIDDEN_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
    private val HEADING_PREFIX = Regex("""^#+\s*""")
    private val WINDOWS_RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /**
     * 根据正文第一行生成 `.md` 文件名；首行过短或不可用时退回 `笔记-<stamp>.md`。
     */
    fun suggestMarkdownFileName(text: String, stamp: String): String {
        val firstLine = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val stripped = firstLine
            .replace(HEADING_PREFIX, "")
            .replace(FORBIDDEN_CHARS, "")
            .trim()
            .trimEnd('.')
            .trim()
            .take(18)
            .trim()
            .trimEnd('.')
        val valid = stripped.length >= 2 && stripped.uppercase() !in WINDOWS_RESERVED
        return if (valid) "$stripped.md" else "笔记-$stamp.md"
    }

    /** 判断文本是否是一个独立的 http/https 链接（供弹窗显示「打开链接」按钮）。 */
    fun isHttpUrl(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return false
        return t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)
    }
}
