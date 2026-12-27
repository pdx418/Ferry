package com.lsdlite.mime

/**
 * 猜一个文件该用什么 MIME。
 *
 * 为什么需要它：`ContentResolver.getType()` 对 `file://` URI 一律返回 null
 * （file scheme 没有 authority，ContentResolver 无从查起），而中转站发出去的
 * 文件恰好全是 `file://`（见 StagingStore.toPickedFiles）。不兜一层的话，
 * 从微信/QQ 分享进来、再经中转站转发的照片会以 application/octet-stream
 * 发出去：对方存下来是没有类型的二进制，相册扫不到，桌面上是个白纸图标。
 *
 * 这个对象刻意不依赖任何 Android 类，纯字符串映射，这样能脱离设备直接单测。
 */
object MimeTypes {

    /** 实在猜不出来时用的兜底类型。 */
    const val FALLBACK = "application/octet-stream"

    /** 扩展名 → MIME。键一律小写，不带点。 */
    private val BY_EXTENSION: Map<String, String> = mapOf(
        // 图片
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "jpe" to "image/jpeg",
        "png" to "image/png",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "bmp" to "image/bmp",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        "svg" to "image/svg+xml",
        "ico" to "image/x-icon",
        "tif" to "image/tiff",
        "tiff" to "image/tiff",
        // 视频
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "avi" to "video/x-msvideo",
        "webm" to "video/webm",
        "3gp" to "video/3gpp",
        "flv" to "video/x-flv",
        "wmv" to "video/x-ms-wmv",
        "ts" to "video/mp2t",
        // 音频
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "wav" to "audio/wav",
        "flac" to "audio/flac",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        "amr" to "audio/amr",
        "mid" to "audio/midi",
        "midi" to "audio/midi",
        // 文档
        "pdf" to "application/pdf",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        "rtf" to "application/rtf",
        "epub" to "application/epub+zip",
        // 压缩包
        "zip" to "application/zip",
        "rar" to "application/vnd.rar",
        "7z" to "application/x-7z-compressed",
        "tar" to "application/x-tar",
        "gz" to "application/gzip",
        "bz2" to "application/x-bzip2",
        "xz" to "application/x-xz",
        "iso" to "application/x-iso9660-image",
        // 文本与代码
        "txt" to "text/plain",
        "log" to "text/plain",
        "md" to "text/markdown",
        "csv" to "text/csv",
        "html" to "text/html",
        "htm" to "text/html",
        "css" to "text/css",
        "js" to "text/javascript",
        "json" to "application/json",
        "xml" to "application/xml",
        "yaml" to "application/yaml",
        "yml" to "application/yaml",
        "kt" to "text/plain",
        "java" to "text/plain",
        "py" to "text/plain",
        "c" to "text/plain",
        "cpp" to "text/plain",
        "h" to "text/plain",
        "sh" to "application/x-sh",
        "bat" to "application/x-bat",
        // 安装包与其他二进制
        "apk" to "application/vnd.android.package-archive",
        "exe" to "application/vnd.microsoft.portable-executable",
        "msi" to "application/x-msdownload",
        "dmg" to "application/x-apple-diskimage",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "vcf" to "text/vcard",
        "ics" to "text/calendar",
    )

    /**
     * 取小写扩展名，没有则返回空串。
     *
     * 只认最后一段路径之后的扩展名；`".gitignore"` 这种以点开头的隐藏文件
     * 算「没有扩展名」，不该被当成 giz 类型。
     */
    internal fun extensionOf(fileName: String): String {
        val base = fileName.replace('\\', '/').substringAfterLast('/')
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.length - 1) return ""
        return base.substring(dot + 1).lowercase()
    }

    /** 按扩展名猜；猜不出返回 null。 */
    fun guess(fileName: String): String? = BY_EXTENSION[extensionOf(fileName)]

    /**
     * 综合判断：调用方已经拿到明确类型就以它为准，只有拿不到、或者拿到的就是
     * 兜底值时，才按文件名扩展名推断。
     *
     * 保留「已有声明值优先」这条，是因为对方可能故意用与扩展名不同的类型
     * （比如 `.md` 声明成 `text/x-markdown`），不该被我们覆盖掉。
     */
    fun resolve(declared: String?, fileName: String): String {
        val trimmed = declared?.trim().orEmpty()
        if (trimmed.isNotEmpty() && !trimmed.equals(FALLBACK, ignoreCase = true)) {
            return trimmed
        }
        return guess(fileName) ?: FALLBACK
    }
}
