package com.lsdlite.realtime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import androidx.annotation.WorkerThread
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.protocol.LsJson
import com.lsdlite.protocol.TextShareHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Serializable
enum class RealtimeType { TEXT, IMAGE }

@Serializable
enum class RealtimeDirection { OUTGOING, INCOMING }

/** 与电脑端共用相同匹配范围。只拦明确的凭证、邀请码或带密钥的分享地址。 */
internal object PrivateText {
    private val pattern = Regex(
        "cf[au]t_[A-Za-z0-9_-]+|ferry://join(?:[/?#]|\\s|$)|/s/[A-Za-z0-9_-]{22}#[A-Za-z0-9_-]+",
        RegexOption.IGNORE_CASE,
    )
    const val CLIP_HINT = "检测到部署凭证、邀请码或私人链接，已停止快捷导入。"
    const val QUEUE_HINT = "私密内容不能暂存或自动发送。请选择在线设备，手动确认发送。"
    const val HIDDEN_PREVIEW = "收到私密内容，打开 Ferry 查看"
    fun detected(text: String) = pattern.containsMatchIn(text)
    fun display(text: String, hidden: String) = if (detected(text)) hidden else text
}

@Immutable
@Serializable
data class RealtimeMessage(
    val id: String,
    val direction: RealtimeDirection,
    val peerAlias: String,
    val channel: String,
    val type: RealtimeType,
    val text: String = "",
    val imagePath: String? = null,
    val imageName: String? = null,
    val imageSize: Long = 0L,
    val imageDims: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
    val failed: Boolean = false,
    val errorMessage: String? = null,
    val targetKey: String? = null,
    val starred: Boolean = false,
) {
    fun matches(query: String): Boolean = query.isBlank() || text.contains(query, ignoreCase = true) ||
        imageName?.contains(query, ignoreCase = true) == true || peerAlias.contains(query, ignoreCase = true)
}

/**
 * 「实时」文字/图片对话流的本地持久化仓库（最近 100 条）。
 *
 * 文字记录存在 `filesDir/realtime_history.json`，图片副本存在 `filesDir/realtime_images/`。
 * 删除单条或清空历史时，同步删掉对应图片文件，避免空间泄漏。
 */
object RealtimeStore {

    const val MAX_ENTRIES = 100
    private const val HISTORY_FILE = "realtime_history.json"
    private const val IMAGES_DIR = "realtime_images"

    private val lock = Any()
    // 自动和手动复制按请求顺序执行，慢图片不能最后覆盖后复制的文字。
    private val clipboardIo = Dispatchers.IO.limitedParallelism(1)
    private val automaticCopies = CoroutineScope(SupervisorJob() + clipboardIo)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ferry-rt-io").apply { isDaemon = true }
    }
    private val pendingSnapshot = AtomicReference<List<RealtimeMessage>?>(null)
    private val writeScheduled = AtomicBoolean(false)
    private var appContext: Context? = null
    private var initialized = false
    private val viewers = mutableMapOf<Any, (RealtimeMessage) -> Boolean>()
    private val sensitiveWindows = mutableSetOf<Any>()

    /** 允许当前会话主动复制。明文历史和迁移包不保存敏感正文或配文。 */
    internal fun forHistory(messages: List<RealtimeMessage>): List<RealtimeMessage> = messages.mapNotNull { original ->
        val message = if (PrivateText.detected(original.errorMessage.orEmpty())) original.copy(errorMessage = null) else original
        when {
            !PrivateText.detected(message.text) -> message
            message.type == RealtimeType.IMAGE -> message.copy(text = "")
            else -> null
        }
    }

    internal fun protectClipboard(owner: Any, active: Boolean) {
        synchronized(lock) {
            if (active) sensitiveWindows.add(owner) else sensitiveWindows.remove(owner)
        }
    }

    internal fun mayAutoCopy(text: String) =
        synchronized(lock) { sensitiveWindows.isEmpty() } && !PrivateText.detected(text)
    private val unreadIds = mutableSetOf<String>()

    private data class CachedThumb(val bitmap: ImageBitmap, val sizeKb: Int)
    private const val MAX_THUMB_CACHE_KB = 20 * 1024
    private val thumbCache = object : LruCache<String, CachedThumb>(MAX_THUMB_CACHE_KB) {
        override fun sizeOf(key: String, value: CachedThumb): Int = value.sizeKb
    }

    fun getCachedThumbnail(path: String, maxDim: Int): ImageBitmap? {
        val file = File(path)
        if (!file.exists()) return null
        val key = thumbKey(path, maxDim, file)
        return synchronized(thumbCache) { thumbCache.get(key)?.bitmap }
    }

    fun putCachedThumbnail(path: String, maxDim: Int, bitmap: Bitmap): ImageBitmap {
        val file = File(path)
        val imageBitmap = bitmap.asImageBitmap()
        val sizeKb = (bitmap.allocationByteCount / 1024).coerceAtLeast(1)
        val key = thumbKey(path, maxDim, file)
        synchronized(thumbCache) { thumbCache.put(key, CachedThumb(imageBitmap, sizeKb)) }
        return imageBitmap
    }

    private fun thumbKey(path: String, maxDim: Int, file: File): String =
        "$path|$maxDim|${file.length()}|${file.lastModified()}"

    private fun evictThumbnailsFor(paths: Collection<String>) {
        if (paths.isEmpty()) return
        synchronized(thumbCache) {
            val snapshotKeys = thumbCache.snapshot().keys
            for (k in snapshotKeys) {
                if (paths.any { p -> k.startsWith("$p|") }) {
                    thumbCache.remove(k)
                }
            }
        }
    }

    private fun clearThumbnailCache() {
        synchronized(thumbCache) { thumbCache.evictAll() }
    }

    private val _messages = MutableStateFlow<List<RealtimeMessage>>(emptyList())
    val messages: StateFlow<List<RealtimeMessage>> = _messages.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _toast = MutableStateFlow<RealtimeMessage?>(null)
    val toast: StateFlow<RealtimeMessage?> = _toast.asStateFlow()

    fun init(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            appContext = ctx
            if (initialized) return
            initialized = true
            _messages.value = loadFromDisk(ctx)
            ioExecutor.execute { RealtimeImageExport.clean(ctx) }
        }
    }

    fun imagesDir(context: Context): File =
        File(context.applicationContext.filesDir, IMAGES_DIR).apply { mkdirs() }

    fun createImageTargetFile(context: Context, ext: String): File {
        val safe = ext.lowercase().removePrefix(".").filter { it.isLetterOrDigit() }.ifBlank { "png" }
        return File(imagesDir(context), "${UUID.randomUUID()}.$safe")
    }

    fun probeImageDims(file: File): String? = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) "${opts.outWidth} × ${opts.outHeight}" else null
    }.getOrNull()

    fun setViewingRealtime(viewing: Boolean) = setVisibleFilter(this, if (viewing) ({ true }) else null)

    internal fun setVisibleFilter(owner: Any, accepts: ((RealtimeMessage) -> Boolean)?) {
        synchronized(lock) {
            if (accepts == null) {
                viewers.remove(owner)
            } else {
                viewers[owner] = accepts
                for (message in _messages.value) {
                    if (message.id in unreadIds && accepts(message)) unreadIds.remove(message.id)
                }
                _unread.value = unreadIds.size
                if (_toast.value?.id !in unreadIds) _toast.value = null
            }
        }
    }

    fun dismissToast(id: String? = null) {
        _toast.update { cur ->
            if (id == null || cur?.id == id) null else cur
        }
    }

    fun addIncomingText(senderAlias: String, channel: String, text: String): RealtimeMessage? {
        val clean = text
        if (clean.isBlank()) return null
        val msg = RealtimeMessage(
            id = UUID.randomUUID().toString(),
            direction = RealtimeDirection.INCOMING,
            peerAlias = senderAlias.ifBlank { "未知设备" },
            channel = channel,
            type = RealtimeType.TEXT,
            text = clean,
        )
        appendAndNotify(msg)
        maybeAutoCopy(msg)
        return msg
    }

    fun addIncomingImage(
        senderAlias: String,
        channel: String,
        imageFile: File,
        imageName: String? = null,
        caption: String = "",
    ): RealtimeMessage? {
        if (!imageFile.exists() || imageFile.length() <= 0L) return null
        val ext = imageFile.extension.ifBlank { "png" }
        val display = imageName?.takeIf { it.isNotBlank() && !TextShareHelper.isRealtimeImageFileName(it) }
            ?: "图片-${imageFile.name.take(8)}.$ext"
        val msg = RealtimeMessage(
            id = UUID.randomUUID().toString(),
            direction = RealtimeDirection.INCOMING,
            peerAlias = senderAlias.ifBlank { "未知设备" },
            channel = channel,
            type = RealtimeType.IMAGE,
            text = caption.trim(),
            imagePath = imageFile.absolutePath,
            imageName = display,
            imageSize = imageFile.length(),
            imageDims = probeImageDims(imageFile),
        )
        appendAndNotify(msg)
        maybeAutoCopy(msg)
        return msg
    }

    fun addOutgoingText(
        peerAlias: String,
        channel: String,
        text: String,
        failed: Boolean = false,
        errorMessage: String? = null,
        targetKey: String? = null,
    ): RealtimeMessage? {
        if (text.isBlank()) return null
        val msg = RealtimeMessage(
            id = UUID.randomUUID().toString(),
            direction = RealtimeDirection.OUTGOING,
            peerAlias = peerAlias.ifBlank { "对方设备" },
            channel = channel,
            type = RealtimeType.TEXT,
            text = text,
            failed = failed,
            errorMessage = errorMessage,
            targetKey = targetKey,
        )
        append(msg)
        return msg
    }

    fun addOutgoingImage(
        peerAlias: String,
        channel: String,
        storedFile: File,
        imageName: String,
        caption: String = "",
        failed: Boolean = false,
        errorMessage: String? = null,
        targetKey: String? = null,
    ): RealtimeMessage? {
        if (!storedFile.exists() || storedFile.length() <= 0L) return null
        val msg = RealtimeMessage(
            id = UUID.randomUUID().toString(),
            direction = RealtimeDirection.OUTGOING,
            peerAlias = peerAlias.ifBlank { "对方设备" },
            channel = channel,
            type = RealtimeType.IMAGE,
            text = caption.trim(),
            imagePath = storedFile.absolutePath,
            imageName = imageName,
            imageSize = storedFile.length(),
            imageDims = probeImageDims(storedFile),
            failed = failed,
            errorMessage = errorMessage,
            targetKey = targetKey,
        )
        append(msg)
        return msg
    }

    fun updateMessageStatus(
        id: String, failed: Boolean, errorMessage: String? = null,
        peerAlias: String? = null, channel: String? = null, targetKey: String? = null,
    ) {
        val snapshot = synchronized(lock) {
            val next = _messages.value.map { m ->
                if (m.id == id) m.copy(
                    failed = failed, errorMessage = errorMessage,
                    peerAlias = peerAlias ?: m.peerAlias, channel = channel ?: m.channel,
                    targetKey = targetKey ?: m.targetKey,
                ) else m
            }.toList()
            _messages.value = next
            next
        }
        enqueueSave(snapshot)
    }

    fun deleteMessage(id: String) {
        val removedPaths = mutableListOf<String>()
        val snapshot = synchronized(lock) {
            val current = _messages.value
            unreadIds.remove(id)
            _unread.value = unreadIds.size
            val target = current.firstOrNull { it.id == id }
            if (target?.imagePath != null) removedPaths += target.imagePath
            val next = current.filterNot { it.id == id }.toList()
            _messages.value = next
            next
        }
        evictThumbnailsFor(removedPaths)
        enqueueSave(snapshot)
        removedPaths.forEach { path -> runCatching { File(path).delete() } }
        dismissToast(id)
    }

    fun toggleStar(id: String) {
        updateHistory { items -> items.map { if (it.id == id) it.copy(starred = !it.starred) else it } }
    }

    fun clearAll() {
        val removed = synchronized(lock) {
            val (keep, remove) = _messages.value.partition { it.starred }
            _messages.value = keep
            retainUnread(keep)
            enqueueSave(keep)
            remove.mapNotNull { it.imagePath }
        }
        evictThumbnailsFor(removed)
        removed.forEach { path -> runCatching { File(path).delete() } }
    }

    private fun retainUnread(kept: List<RealtimeMessage>) {
        unreadIds.retainAll(kept.mapTo(hashSetOf()) { it.id })
        _unread.value = unreadIds.size
        if (_toast.value?.id !in unreadIds) _toast.value = null
    }

    private fun retainLatest(list: List<RealtimeMessage>): List<RealtimeMessage> {
        var extra = list.count { !it.starred } - MAX_ENTRIES
        return list.filterNot { !it.starred && extra-- > 0 }
    }

    private fun appendAndNotify(msg: RealtimeMessage) = updateHistory { current ->
        if (viewers.values.none { it(msg) }) {
            unreadIds.add(msg.id)
            _unread.value = unreadIds.size
            _toast.value = msg
        }
        current + msg
    }

    private fun append(msg: RealtimeMessage) = updateHistory { it + msg }

    /** 远程接收回执会释放引擎的临时副本。先与其他历史写入排队落盘，再允许回执。 */
    @WorkerThread
    internal fun commitRemote(ctx: Context, msg: RealtimeMessage, existingOnly: Boolean = false) {
        init(ctx)
        val dropped = mutableListOf<String>()
        val notify = ioExecutor.submit<Boolean> {
            synchronized(lock) {
                val before = _messages.value
                val previous = before.firstOrNull { it.id == msg.id }
                if (existingOnly && previous == null) return@synchronized false
                if (previous != null && !previous.failed) return@synchronized false
                val merged = if (previous == null) before + msg else before.map {
                    if (it.id == msg.id) msg.copy(starred = it.starred, timestampMs = it.timestampMs) else it
                }
                val next = retainLatest(merged)
                persist(ctx, next)
                pendingSnapshot.set(null)
                _messages.value = next
                if (before.size >= MAX_ENTRIES) {
                    val retained = next.mapTo(hashSetOf()) { it.id }
                    before.filterNot { it.id in retained }.mapNotNullTo(dropped) { it.imagePath }
                    retainUnread(next)
                }
                val incoming = previous == null && msg.direction == RealtimeDirection.INCOMING
                if (incoming && viewers.values.none { it(msg) }) {
                    unreadIds.add(msg.id)
                    _unread.value = unreadIds.size
                    _toast.value = msg
                }
                incoming
            }
        }.get()
        evictThumbnailsFor(dropped)
        dropped.forEach { path -> runCatching { File(path).delete() } }
        if (notify) maybeAutoCopy(msg)
    }

    private fun updateHistory(transform: (List<RealtimeMessage>) -> List<RealtimeMessage>) {
        val evictedPaths = mutableListOf<String>()
        val snapshot = synchronized(lock) {
            val combined = transform(_messages.value)
            val next = retainLatest(combined)
            if (combined.size != next.size) {
                retainUnread(next)
                combined.asSequence().filterNot { it.starred }.take(combined.size - next.size)
                    .mapNotNullTo(evictedPaths) { it.imagePath }
            }
            _messages.value = next
            next
        }
        evictThumbnailsFor(evictedPaths)
        enqueueSave(snapshot)
        evictedPaths.forEach { p -> runCatching { File(p).delete() } }
    }

    private fun maybeAutoCopy(msg: RealtimeMessage) {
        val ctx = appContext ?: return
        if (!SettingsStore(ctx).realtimeAutoCopy || !mayAutoCopy(msg.text)) return
        automaticCopies.launch {
            if (SettingsStore(ctx).realtimeAutoCopy && mayAutoCopy(msg.text)) writeClipboard(ctx, msg, verify = false)
        }
    }

    internal suspend fun copyForUser(context: Context, msg: RealtimeMessage): Boolean =
        withContext(clipboardIo) { copyToSystemClipboard(context, msg) }

    @WorkerThread
    fun copyToSystemClipboard(context: Context, msg: RealtimeMessage): Boolean =
        writeClipboard(context, msg, verify = true)

    private fun writeClipboard(context: Context, msg: RealtimeMessage, verify: Boolean): Boolean = runCatching {
        WechatPaste.clear()
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = if (msg.type == RealtimeType.IMAGE) {
            RealtimeImageExport.clipboardImage(context, msg)
        } else {
            ClipData.newPlainText("Ferry", msg.text)
        }
        if (PrivateText.detected(msg.text)) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        cm.setPrimaryClip(clip)
        // 只有用户在前台点复制时回读。后台自动复制不读取系统剪贴板。
        if (!verify) return true
        val current = cm.primaryClip ?: return false
        if (current.itemCount == 0) return false
        val item = current.getItemAt(0)
        if (msg.type == RealtimeType.IMAGE) {
            val copied = current.description.hasMimeType("image/*") && item.uri == clip.getItemAt(0).uri
            if (copied) {
                // 只用刚导出且核对过的缓存名。切换应用后无需再次访问系统剪贴板。
                val name = clip.getItemAt(0).uri?.lastPathSegment
                if (name != null) WechatPaste.imageCopied(SystemClock.elapsedRealtime(), File(name).name)
            }
            copied
        } else {
            item.text?.toString() == msg.text
        }
    }.getOrDefault(false)

    private fun loadFromDisk(ctx: Context): List<RealtimeMessage> = runCatching {
        val file = File(ctx.filesDir, HISTORY_FILE)
        if (!file.exists()) return emptyList()
        val raw = file.readText()
        if (raw.isBlank()) return emptyList()
        val list = LsJson.decodeFromString(ListSerializer(RealtimeMessage.serializer()), raw)
        val safe = forHistory(list)
        if (safe != list) runCatching { persist(ctx, safe) }
        safe.filter { m ->
            if (m.type == RealtimeType.IMAGE) m.imagePath != null && File(m.imagePath).exists()
            else m.text.isNotBlank()
        }.let(::retainLatest)
    }.getOrDefault(emptyList())

    private fun enqueueSave(snapshot: List<RealtimeMessage>) {
        // 派发前已拍好不可变快照，后台单线程顺序落盘并合并高频连写，避免乱序覆盖与主线程卡顿。
        synchronized(lock) {
            // 接收线程和界面都能改记录；迟到的旧快照不可覆盖后一次收藏。
            pendingSnapshot.set(if (_messages.value === snapshot) snapshot else _messages.value)
        }
        scheduleWriter()
    }

    /** Import on the same writer as ordinary snapshots. Local records always win. */
    internal fun importVerified(ctx: Context, messages: List<RealtimeMessage>, images: Map<String, File>): Int =
        ioExecutor.submit<Int> {
            synchronized(lock) {
                val current = _messages.value
                val seen = current.mapTo(hashSetOf()) { it.id }
                var free = MAX_ENTRIES - current.count { !it.starred }
                val added = forHistory(messages).sortedByDescending { it.timestampMs }.filter {
                    seen.add(it.id) && (it.starred || free-- > 0)
                }
                if (added.isEmpty()) return@synchronized 0
                val moved = mutableListOf<File>()
                try {
                    val incoming = added.map { msg ->
                        if (msg.type == RealtimeType.TEXT) msg else {
                            val ext = msg.imageName.orEmpty().substringAfterLast('.', "").take(12)
                            val file = createImageTargetFile(ctx, ext)
                            check(images.getValue(msg.id).renameTo(file))
                            moved.add(file)
                            msg.copy(imagePath = file.absolutePath)
                        }
                    }
                    val next = (current + incoming).sortedBy { it.timestampMs }
                    persist(ctx, next)
                    pendingSnapshot.set(null)
                    _messages.value = next
                    incoming.size
                } catch (e: Exception) {
                    moved.forEach { it.delete() }
                    throw e
                }
            }
        }.get()

    private fun scheduleWriter() {
        if (!writeScheduled.compareAndSet(false, true)) return
        ioExecutor.execute {
            try {
                while (true) {
                    val snap = pendingSnapshot.getAndSet(null) ?: break
                    writeSnapshotToDisk(snap)
                }
            } finally {
                writeScheduled.set(false)
                if (pendingSnapshot.get() != null) {
                    scheduleWriter()
                }
            }
        }
    }

    private fun writeSnapshotToDisk(list: List<RealtimeMessage>) {
        val ctx = appContext ?: return
        runCatching { persist(ctx, list) }
    }

    private fun persist(ctx: Context, list: List<RealtimeMessage>) {
        val file = File(ctx.filesDir, HISTORY_FILE)
        val tmp = File(ctx.filesDir, "$HISTORY_FILE.tmp")
        tmp.writeText(LsJson.encodeToString(ListSerializer(RealtimeMessage.serializer()), forHistory(list)))
        Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }
}
