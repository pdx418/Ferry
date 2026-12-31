package com.lsdlite.receive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.lsdlite.LanHeartbeat
import com.lsdlite.MainActivity
import com.lsdlite.TransferRuntime
import com.lsdlite.R
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.realtime.PrivateText
import com.lsdlite.remote.canAccept
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 把 [ReceiveServer] 挂在**前台服务**上。
 *
 * 为什么必须是前台服务：Android 8 以后普通后台进程随时可能被回收，而接收方
 * 恰恰是在「用户正在电脑上点发送、手机可能锁着屏」的时刻最需要有进程活着。
 * 通过局域网与外部设备通信，使用 connectedDevice 类型并保持常驻通知。
 */
class ReceiveService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var notifManager: NotificationManager? = null

    override fun onCreate() {
        super.onCreate()
        notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ReceiveServer.stop()
                // 服务要停了，两条通知都得收掉，否则「想给你发文件」会挂到
                // 下次打开 App 还在。
                dismissAsk()
                dismissClipboard()
                notifManager?.cancel(REMOTE_ID)
                notifManager?.cancel(NOTIF_ID)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ACCEPT, ACTION_REJECT -> {
                val id = intent.data?.lastPathSegment
                if (id != null) ReceiveServer.decide(id, intent.action == ACTION_ACCEPT)
                if (observing) return START_STICKY
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        startForegroundCompat()

        if (!ReceiveServer.running.value) {
            ReceiveServer.start(applicationContext)
        }
        if (!ReceiveServer.running.value) {
            // 端口被占或者 TLS 建不起来，直接退出，别留一条骗人的通知。
            stopSelf()
            return START_NOT_STICKY
        }

        observe()
        return START_STICKY
    }

    private var observing = false

    private fun observe() {
        if (observing) return
        observing = true
        val runtime = TransferRuntime.acquire(this, application)
        scope.launch {
            runtime.state.map { state ->
                val pending = state.remote.tasks.firstOrNull { task ->
                    task.phase == "incoming" && !state.remote.canAccept(task, state.remoteLocal)
                }
                when {
                    pending != null -> pending.id to "有新的远程接收请求"
                    state.remoteLocal.failures.isNotEmpty() ->
                        state.remoteLocal.failures.keys.first() to "远程文件需要处理"
                    else -> null
                }
            }.distinctUntilChanged().collectLatest { pending ->
                val manager = notifManager ?: return@collectLatest
                if (pending == null) {
                    manager.cancel(REMOTE_ID)
                } else if (manager.areNotificationsEnabled()) {
                    val open = PendingIntent.getActivity(this@ReceiveService, REMOTE_ID,
                        Intent(this@ReceiveService, MainActivity::class.java).setAction(ACTION_REMOTE)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), pendingFlags())
                    // 锁屏不显示正文、文件名或邀请信息。接收和选目录均须打开应用确认。
                    val notice = NotificationCompat.Builder(this@ReceiveService, CHANNEL_ID_ASK)
                        .setSmallIcon(R.drawable.ic_stat_receive)
                        .setContentTitle(pending.second).setContentText("打开 Ferry 查看并确认")
                        .setContentIntent(open).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).build()
                    runCatching { manager.notify(REMOTE_ID, notice) }
                }
            }
        }
        scope.launch {
            LanHeartbeat.everyMinute {
                if (ReceiveServer.running.value) LanHeartbeat.serviceTick(applicationContext)
            }
        }
        scope.launch {
            ReceiveServer.incoming.collectLatest { req ->
                if (req != null) postIncoming(req) else dismissAsk()
            }
        }
        scope.launch {
            ReceiveServer.progress.collectLatest { p ->
                if (p != null && !p.done && !p.failed) postProgress(p) else postIdle()
            }
        }
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(2000)
                ReceiveServer.expireIdle()
            }
        }
        scope.launch {
            ReceiveServer.clipboardIncoming.collectLatest { clip ->
                if (clip != null) postClipboard(clip) else dismissClipboard()
            }
        }
    }

    // ------------------------------------------------------------- 通知

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "接收文件",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "有设备想发送文件、以及接收进度"
            setShowBadge(false)
        }
        notifManager?.createNotificationChannel(ch)

        val high = NotificationChannel(
            CHANNEL_ID_ASK,
            "接收请求",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "别的设备想给你发文件时提醒你"
        }
        notifManager?.createNotificationChannel(high)
    }

    private fun startForegroundCompat() {
        val n = buildNotification(
            channel = CHANNEL_ID,
            title = "正在接收",
            text = "本机 " + ReceiveServer.portText() + " · 等待别的设备发送",
            ongoing = true,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun postIdle() {
        val n = buildNotification(
            channel = CHANNEL_ID,
            title = "正在接收",
            text = "本机 " + ReceiveServer.portText() + " · 等待别的设备发送",
            ongoing = true,
        )
        notifManager?.notify(NOTIF_ID, n)
    }

    /** 收掉「有人想发文件给你」那一条。没弹出过也无害。 */
    private fun dismissAsk() {
        notifManager?.cancel(ASK_ID)
    }

    private fun dismissClipboard() {
        notifManager?.cancel(CLIP_ID)
    }

    private fun postClipboard(clip: ClipboardIncoming) {
        // 必须先检查完整内容，再截取预览，避免恰好跨过截断位置的凭证进入通知历史。
        val preview = PrivateText.display(clip.text, PrivateText.HIDDEN_PREVIEW)
            .replace(Regex("\\s+"), " ").trim().take(80)
        val sender = PrivateText.display(clip.senderAlias, "已连接设备")
        val n = NotificationCompat.Builder(this, CHANNEL_ID_ASK)
            .setSmallIcon(R.drawable.ic_stat_receive)
            .setContentTitle("来自 ${sender} 的实时消息（${clip.channel}）")
            .setContentText(preview)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        notifManager?.notify(CLIP_ID, n)
    }

    private fun postIncoming(req: IncomingRequest) {
        val data = android.net.Uri.parse("ferry://lan/${req.sessionId}")
        val accept = PendingIntent.getService(
            this,
            1,
            Intent(this, ReceiveService::class.java).setAction(ACTION_ACCEPT).setData(data),
            pendingFlags(),
        )
        val reject = PendingIntent.getService(
            this,
            2,
            Intent(this, ReceiveService::class.java).setAction(ACTION_REJECT).setData(data),
            pendingFlags(),
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ID_ASK)
            .setSmallIcon(R.drawable.ic_stat_receive)
            .setContentTitle(PrivateText.display(req.senderAlias, "已连接设备") + " 想给你发 " + req.fileCount + " 个文件")
            .setContentText(humanSize(req.totalBytes) + " · 点接受开始接收")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .addAction(0, "拒绝", reject)
            .addAction(0, "接受", accept)
            .build()
        notifManager?.notify(ASK_ID, n)
    }

    private fun postProgress(p: ReceiveProgress) {
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_receive)
            .setContentTitle("正在接收 " + PrivateText.display(p.fileName, "文件"))
            .setContentText(humanSize(p.received) + " / " + humanSize(p.total))
            .setProgress(1000, (p.fraction * 1000).toInt(), p.total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .build()
        notifManager?.notify(NOTIF_ID, n)
    }

    private fun buildNotification(
        channel: String,
        title: String,
        text: String,
        ongoing: Boolean,
    ): Notification = NotificationCompat.Builder(this, channel)
        .setSmallIcon(R.drawable.ic_stat_receive)
        .setContentTitle(title)
        .setContentText(text)
        .setOngoing(ongoing)
        .setOnlyAlertOnce(true)
        .setContentIntent(openApp())
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        pendingFlags(),
    )

    private fun pendingFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    override fun onDestroy() {
        scope.cancel()
        notifManager?.cancel(REMOTE_ID)
        ReceiveServer.stop()
        TransferRuntime.release(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.lsdlite.receive.START"
        const val ACTION_STOP = "com.lsdlite.receive.STOP"
        const val ACTION_ACCEPT = "com.lsdlite.receive.ACCEPT"
        const val ACTION_REJECT = "com.lsdlite.receive.REJECT"
        internal const val ACTION_REMOTE = "com.lsdlite.receive.REMOTE"

        private const val CHANNEL_ID = "receive"
        private const val CHANNEL_ID_ASK = "receive_ask"
        private const val NOTIF_ID = 1001
        private const val ASK_ID = 1002
        private const val CLIP_ID = 1003
        private const val OUTBOX_ID = 1004
        private const val REMOTE_ID = 1005

        fun notifyOutbox(context: Context, visible: Boolean) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!visible) return manager.cancel(OUTBOX_ID)
            if (!manager.areNotificationsEnabled()) return
            val channel = "outbox"
            manager.createNotificationChannel(NotificationChannel(channel, "待发送提醒", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(
                context, OUTBOX_ID, Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notice = NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_stat_receive)
                .setContentTitle("待发送设备已上线")
                .setContentText("打开 Ferry，在「传文件 → 待发送」确认发送")
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build()
            runCatching { manager.notify(OUTBOX_ID, notice) }
        }

        fun start(context: Context) {
            val intent = Intent(context, ReceiveService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ReceiveService::class.java).setAction(ACTION_STOP))
        }

        internal fun humanSize(bytes: Long): String {
            if (bytes < 1024) return bytes.toString() + " B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format("%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024) return String.format("%.2f MB", mb)
            return String.format("%.2f GB", mb / 1024.0)
        }
    }
}
