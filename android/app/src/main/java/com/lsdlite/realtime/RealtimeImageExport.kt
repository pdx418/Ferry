package com.lsdlite.realtime

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.annotation.WorkerThread
import androidx.core.content.FileProvider
import com.lsdlite.MainActivity
import java.io.File
import java.io.IOException
import kotlin.math.sqrt

/** 剪贴板和分享面板各自持有独立的图片副本，不依赖实时记录的寿命。 */
internal object RealtimeImageExport {
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private const val MAX_BYTES = 64L * 1024 * 1024
    private const val MAX_FILES = 64
    private const val COPY = "clipboard"
    private const val SHARE = "share"
    private val directCopyFormats = setOf("image/png", "image/jpeg", "image/gif")

    private fun directory(context: Context, name: String) = File(context.cacheDir, "realtime_exports/$name")

    @WorkerThread
    @Synchronized
    fun clean(context: Context) {
        trim(directory(context, COPY))
        trim(directory(context, SHARE))
    }

    private fun trim(dir: File, newest: File? = null) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        var bytes = newest?.length() ?: 0L
        var count = if (newest == null) 0 else 1
        val entries = dir.listFiles()?.filter { it != newest && it.isFile } ?: return
        for (file in entries.sortedByDescending { it.lastModified() }) {
            val size = file.length()
            if (file.lastModified() < cutoff || count >= MAX_FILES || bytes + size > MAX_BYTES) {
                file.delete()
            } else {
                bytes += size
                count++
            }
        }
    }

    @WorkerThread
    fun clipboardImage(context: Context, msg: RealtimeMessage): ClipData =
        prepare(context, msg, COPY)

    @WorkerThread
    fun qqDragImage(context: Context, request: WechatPaste.Request): ClipData {
        val name = request.imageName
        require(name.startsWith("Ferry-") && File(name).name == name)
        val file = File(directory(context, COPY), name)
        if (!file.isFile) throw IOException("图片缓存已失效")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.qqdrag", file)
        return ClipData.newUri(context.contentResolver, "Ferry", uri)
    }

    @WorkerThread
    fun shareChooser(context: Context, msg: RealtimeMessage): Intent {
        val image = prepare(context, msg, SHARE)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = image.description.getMimeType(0)
            putExtra(Intent.EXTRA_STREAM, image.getItemAt(0).uri)
            clipData = image
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "分享图片").apply {
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        }
    }

    @Synchronized
    private fun prepare(context: Context, msg: RealtimeMessage, purpose: String): ClipData {
        require(msg.type == RealtimeType.IMAGE)
        val src = File(requireNotNull(msg.imagePath)).canonicalFile
        val size = src.length()
        if (src.parentFile != RealtimeStore.imagesDir(context).canonicalFile || !src.isFile || size == 0L) {
            throw IOException("图片文件不存在")
        }

        // 旧记录可能把 HEIC 等格式命名为 .png。只信解码器从文件头读出的格式。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.path, bounds)
        val mime = bounds.outMimeType
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || mime == null || !mime.startsWith("image/")) {
            throw IOException("无法识别图片格式")
        }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        val dir = directory(context, purpose)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建图片缓存")

        // 分享尽量保留原始文件。剪贴板优先兼容性，常见格式和动图不重编码。
        val convert = ext == null || (purpose == COPY && mime !in directCopyFormats)
        val bitmap = if (convert) decodeStill(src, bounds) else null
        val suffix = if (bitmap != null) "png" else ext ?: throw IOException("无法导出此图片")
        val file = try {
            File.createTempFile("Ferry-", ".$suffix", dir)
        } catch (e: IOException) {
            bitmap?.recycle()
            throw e
        }
        var complete = false
        try {
            file.outputStream().buffered(64 * 1024).use { output ->
                if (bitmap != null) {
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("图片转换失败")
                } else {
                    val copied = src.inputStream().use { it.copyTo(output, 64 * 1024) }
                    if (copied != size) throw IOException("图片未完整读取")
                }
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val clip = ClipData.newUri(context.contentResolver, "Ferry", uri)
            if (!clip.description.hasMimeType("image/*")) throw IOException("无法提供图片类型")
            complete = true
            trim(dir, file)
            return clip
        } finally {
            bitmap?.recycle()
            if (!complete) file.delete()
        }
    }

    /** 超大静态图只缩放剪贴板兼容副本，预留内存给实时页缩略图和大图。 */
    private fun decodeStill(src: File, bounds: BitmapFactory.Options): Bitmap? {
        val maxPixels = minOf(12_000_000L, Runtime.getRuntime().maxMemory() / 16)
        if (Build.VERSION.SDK_INT >= 28) {
            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(src)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val pixels = w.toLong() * h
                if (pixels > maxPixels) {
                    val scale = sqrt(maxPixels.toDouble() / pixels)
                    decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
                }
            }
            // AnimatedImageDrawable 保留原始字节，避免只剩第一帧。
            return (drawable as? BitmapDrawable)?.bitmap
        }
        // Android 8 不能可靠地区分静态和动态 WebP，保留 WebP 文件。
        if (bounds.outMimeType == "image/webp") return null
        val opts = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (bounds.outWidth.toLong() * bounds.outHeight / opts.inSampleSize / opts.inSampleSize > maxPixels) {
            opts.inSampleSize *= 2
        }
        return BitmapFactory.decodeFile(src.path, opts) ?: throw IOException("图片解码失败")
    }
}
