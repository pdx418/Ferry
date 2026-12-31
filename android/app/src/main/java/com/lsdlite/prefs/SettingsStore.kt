package com.lsdlite.prefs

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import com.lsdlite.model.Favorite
import com.lsdlite.protocol.Proto
import android.os.Environment
import java.io.File

/**
 * 用户可调的几项设置。用 SharedPreferences 存，量小、不需要数据库。
 *
 * 保存位置没有做成"随便填个路径"——Android 10 以后受限存储，能自由写的
 * 只有两个地方：MediaStore 的公共目录，或者用户手动授权的 SAF 目录。
 */
class SettingsStore(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences("lsdlite", Context.MODE_PRIVATE)

    /** 设备名，别人在你的设备列表里看到的就是它。 */
    var alias: String
        get() = sp.getString(KEY_ALIAS, null)?.takeIf { it.isNotBlank() } ?: defaultAlias()
        set(value) {
            sp.edit().putString(KEY_ALIAS, value.trim().ifBlank { defaultAlias() }).apply()
        }

    /** 收到别人的发送请求时，不经确认直接接受。 */
    var autoAccept: Boolean
        get() = sp.getBoolean(KEY_AUTO_ACCEPT, false)
        set(value) = sp.edit {
            // Keep the old Bluetooth value when the first independent LAN change is made.
            if (!sp.contains("btReceive25")) putBoolean("btReceive25", autoAccept)
            putBoolean(KEY_AUTO_ACCEPT, value)
        }

    var bluetoothAccept: Boolean
        get() = sp.getBoolean("btReceive25", autoAccept)
        set(value) = sp.edit { putBoolean("btReceive25", value) }

    fun directSend(line: String) = sp.getBoolean("send25.$line", false)
    fun setDirectSend(line: String, enabled: Boolean) = sp.edit { putBoolean("send25.$line", enabled) }
    fun peerLabel(key: String) = sp.getString("peer25.$key", "").orEmpty()
    fun renamePeer(key: String, value: String) = sp.edit {
        if (value.isBlank()) remove("peer25.$key") else putString("peer25.$key", value.trim().take(36))
    }
    var explainedRemote: Boolean
        get() = sp.getBoolean("remoteNotice25", false)
        set(value) = sp.edit { putBoolean("remoteNotice25", value) }

    var receiveKeys: Set<String>?
        get() = sp.getStringSet("receiveKeys25", null)?.toSet()
        set(value) = sp.edit { putStringSet("receiveKeys25", value?.toSet()) }

    /** 与局域网免确认相互独立，新服务不继承旧服务的授权。 */
    var remoteAcceptFor: String?
        get() = sp.getString("remoteAcceptFor", null)
        set(value) = sp.edit { putString("remoteAcceptFor", value) }

    var remoteAskFolder: Boolean
        get() = sp.getBoolean("remoteAskFolder", false)
        set(value) = sp.edit { putBoolean("remoteAskFolder", value) }

    var remoteRevokeReminder: Boolean
        get() = sp.getBoolean("remoteRevokeReminder", false)
        set(value) = sp.edit { putBoolean("remoteRevokeReminder", value) }

    /** 启动 Ferry 时是否默认开启局域网 53317 接收（默认开启）。 */
    var autoStartReceive: Boolean
        get() = sp.getBoolean(KEY_AUTO_START_RECEIVE, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_START_RECEIVE, value).apply()

    var notificationPrompted: Boolean
        get() = sp.getBoolean("notificationPrompted", false)
        set(value) = sp.edit().putBoolean("notificationPrompted", value).apply()

    /** 用户用 SAF 选的保存目录；为空则落到「下载/LocalSendLite」。 */
    var saveTreeUri: String?
        get() = sp.getString(KEY_TREE_URI, null)?.takeIf { it.isNotBlank() }
        set(value) {
            sp.edit().putString(KEY_TREE_URI, value).apply()
        }

    /** 是否开启蓝牙兜底通道（默认开启，手动关闭后记住选择）。 */
    var bluetoothEnabled: Boolean
        get() = sp.getBoolean(KEY_BT_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_BT_ENABLED, value).apply()

    /** 是否在首次默认开启蓝牙时自动弹出过权限申请，避免用户拒绝后每次打开重复弹窗。 */
    var btAutoPrompted: Boolean
        get() = sp.getBoolean(KEY_BT_AUTO_PROMPTED, false)
        set(value) = sp.edit().putBoolean(KEY_BT_AUTO_PROMPTED, value).apply()

    /** 「实时」页收到新消息后是否自动写入系统剪贴板（默认关闭）。 */
    var realtimeAutoCopy: Boolean
        get() = sp.getBoolean(KEY_REALTIME_AUTO_COPY, false)
        set(value) = sp.edit().putBoolean(KEY_REALTIME_AUTO_COPY, value).apply()

    /** 「实时」页存图 / 存 .md 是否直接存入默认文件夹（默认关闭 = 每次手动选择路径）。 */
    var realtimeUseDefaultDir: Boolean
        get() = sp.getBoolean(KEY_REALTIME_USE_DEFAULT_DIR, false)
        set(value) = sp.edit().putBoolean(KEY_REALTIME_USE_DEFAULT_DIR, value).apply()

    /** 「实时」页自定义的默认保存 SAF 目录；为空时跟随「保存位置」。 */
    var realtimeSaveTreeUri: String?
        get() = sp.getString(KEY_REALTIME_TREE_URI, null)?.takeIf { it.isNotBlank() }
        set(value) {
            sp.edit().putString(KEY_REALTIME_TREE_URI, value).apply()
        }

    /**
     * 记住的电脑。存成一个极简的自定义格式，不去引 JSON 库：
     * 每条是 "名字\tIP\t端口\t指纹"，条与条之间用 \n 分隔。
     * 名字里可能有空格，但不会有制表符和换行，所以这个切法是安全的。
     *
     * 指纹是后加的第四段：老版本存的是三段，读的时候允许 3 或 4 段，
     * 三段的那条 fingerprint 记成空串——不至于因为升级把用户记住的电脑全丢了。
     */
    var favorites: List<Favorite>
        get() = sp.getString(KEY_FAVORITES, null)
            ?.lineSequence()
            ?.mapNotNull { line ->
                val parts = line.split('\t')
                // ★ 允许 3/4/5 段，向后兼容：
                //   3 段 = 最老版本（没有指纹）
                //   4 段 = 有指纹（当前主流）
                //   5 段 = 再加 custom 标记（本次新增）
                // 用 `size < 3` 而不是 `!= 5`，老数据不会因为升级被丢掉。
                if (parts.size < 3) return@mapNotNull null
                val host = parts[1].trim()
                if (host.isBlank()) return@mapNotNull null
                val port = parts[2].trim().toIntOrNull() ?: Proto.DEFAULT_PORT
                Favorite(
                    label = parts[0].trim().ifBlank { host },
                    ip = host,
                    port = port,
                    fingerprint = parts.getOrNull(3)?.trim().orEmpty(),
                    // 老数据没有这一段 -> 视为「自动填的名字」
                    custom = parts.getOrNull(4)?.trim() == "1",
                )
            }
            ?.toList()
            ?: emptyList()
        set(value) {
            val text = value.joinToString("\n") { f ->
                f.label + "\t" + f.ip + "\t" + f.port + "\t" + f.fingerprint +
                    "\t" + (if (f.custom) "1" else "0")
            }
            sp.edit().putString(KEY_FAVORITES, text).apply()
        }

    /** 从 SAF Tree URI 里提取可读的文件夹名（如 `Ferry`、`Download/Ferry`、`ferry实时`）。 */
    internal fun decodeTreeLabel(raw: String): String {
        val decoded = runCatching { android.net.Uri.decode(raw) }.getOrDefault(raw)
        val tail = decoded.substringAfterLast("/tree/", "").substringAfter(':', "").trim('/')
        return tail.ifBlank { "自定义目录" }
    }

    /** 给用户看的保存位置描述。 */
    fun saveLocationLabel(): String = when {
        saveTreeUri != null -> decodeTreeLabel(saveTreeUri!!)
        Build.VERSION.SDK_INT >= 29 -> "下载/" + DEFAULT_SUBDIR
        else -> "应用专属目录"
    }

    /** 给用户看的「实时」默认保存位置描述。 */
    fun realtimeSaveLocationLabel(): String {
        val raw = realtimeSaveTreeUri ?: return "跟随接收目录（${saveLocationLabel()}）"
        return decodeTreeLabel(raw)
    }

    companion object {
        private const val KEY_ALIAS = "alias"
        private const val KEY_AUTO_ACCEPT = "autoAccept"
        private const val KEY_AUTO_START_RECEIVE = "autoStartReceive"
        private const val KEY_TREE_URI = "saveTreeUri"
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_BT_ENABLED = "btEnabled"
        private const val KEY_BT_AUTO_PROMPTED = "btAutoPrompted"
        private const val KEY_REALTIME_AUTO_COPY = "realtimeAutoCopy"
        private const val KEY_REALTIME_USE_DEFAULT_DIR = "realtimeUseDefaultDir"
        private const val KEY_REALTIME_TREE_URI = "realtimeSaveTreeUri"

        /** MediaStore 里的相对目录名。 */
        const val DEFAULT_SUBDIR = "LocalSendLite"

        fun defaultAlias(): String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"

        /** API 26–28 没有 MediaStore.Downloads，只能落应用私有目录。 */
        fun fallbackDir(context: Context): File =
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), DEFAULT_SUBDIR)
    }
}
