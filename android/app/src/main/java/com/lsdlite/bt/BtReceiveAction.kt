package com.lsdlite.bt

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.lsdlite.MainActivity
import com.lsdlite.R
import com.lsdlite.realtime.PrivateText

/** 蓝牙可独立于局域网接收服务运行。每个通知操作只对对应请求有效。 */
class BtReceiveAction : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.lastPathSegment ?: return
        BtEngine.decideIncoming(id, intent.getBooleanExtra("accept", false))
    }

    companion object {
        private const val CHANNEL = "receive_ask"
        private const val ID = 1005

        internal fun show(context: Context, request: BtIncoming, timeout: Long) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            val id = request.sessionId
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            fun decision(accept: Boolean) = PendingIntent.getBroadcast(
                context, if (accept) 1 else 0,
                Intent(context, BtReceiveAction::class.java)
                    .setData(Uri.parse("ferry://bt/$id"))
                    .putExtra("accept", accept), flags,
            )
            val open = PendingIntent.getActivity(
                context, ID, Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags,
            )
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "接收请求", NotificationManager.IMPORTANCE_HIGH))
            val sender = PrivateText.display(request.senderAlias, "已连接设备")
            val file = PrivateText.display(request.files.first().name, "文件名已隐藏")
            val notice = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_receive)
                .setContentTitle("${sender} 想通过蓝牙发来 ${request.files.size} 个文件")
                .setContentText(file.substringAfterLast('/'))
                .setContentIntent(open).setTimeoutAfter(timeout).setAutoCancel(true)
                .addAction(0, "拒绝", decision(false))
                .addAction(0, "接受", decision(true))
                .build()
            runCatching { manager.notify(id, ID, notice) }
        }

        internal fun dismiss(context: Context, id: String) {
            context.getSystemService(NotificationManager::class.java)?.cancel(id, ID)
        }
    }
}
