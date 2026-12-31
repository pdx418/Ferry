package com.lsdlite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.net.toUri
import com.lsdlite.R
import com.lsdlite.realtime.RealtimeStore
import kotlinx.coroutines.delay
import java.util.Locale

internal enum class RemotePage(val label: String) {
    HOME("远程互传"), JOIN("加入国外线路"), INVITE("出示国外线路配对码"), TRAFFIC("线路用量与限制"),
    CLOUD("国外线路 · Cloudflare"), DEPLOY("部署 Cloudflare 服务"), PERSONAL("个人自建"),
    PERSONAL_JOIN("加入个人自建服务"), MANAGE("绑定设备"), GUIDE("远程互传说明"),
    SHARE("网页链接分享"), TASKS("远程传输"), EMQX("国内线路 · EMQX"),
    EMQX_INVITE("国内线路配对"), EMQX_JOIN("加入国内线路配对"),
}

internal fun remaining(ms: Long): String {
    val seconds = ((ms.coerceAtLeast(0L) + 999) / 1000)
    return if (seconds >= 3600) (seconds / 3600).toString() + " 小时 " + (seconds / 60 % 60) + " 分"
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

@Composable
internal fun nowUntil(expiry: Long): Long {
    var now by remember(expiry) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiry) {
        while (now < expiry) {
            delay((expiry - now).coerceIn(100L, 1000L))
            now = System.currentTimeMillis()
        }
    }
    return now
}

internal fun copySensitive(context: Context, label: String, text: String): Boolean = runCatching {
    val data = ClipData.newPlainText(label, text)
    // 与 API 33 的 ClipDescription.EXTRA_IS_SENSITIVE 相同，旧系统也能随剪贴板传递该标志。
    data.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    requireNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(data)
}.isSuccess

internal fun openSecureLink(context: Context, url: String, expectedHost: String): Boolean = runCatching {
    val uri = url.toUri()
    require(uri.scheme == "https" && !expectedHost.isBlank() && expectedHost.equals(uri.host, true) &&
        uri.userInfo == null && (uri.port == -1 || uri.port == 443))
    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
}.isSuccess

// 仅在 Compose 主线程操作。多个敏感弹窗重叠时，最后一个退出后才能还原原有窗口标志。
private data class ProtectedWindow(val wasSecure: Boolean, var count: Int = 0)
private val protectedWindows = mutableMapOf<Window, ProtectedWindow>()

/** 防止部署 Token、配对邀请码及链接密钥进入最近任务缩略图。 */
@Composable
internal fun ProtectRemoteSecrets() {
    val activity = LocalActivity.current?.window
    val dialog = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(activity, dialog) {
        val owner = Any()
        RealtimeStore.protectClipboard(owner, true)
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val windows = listOfNotNull(activity, dialog).distinct()
        windows.forEach { window ->
            val entry = protectedWindows.getOrPut(window) { ProtectedWindow(window.attributes.flags and secure != 0) }
            entry.count++
            if (!entry.wasSecure) window.addFlags(secure)
        }
        onDispose {
            RealtimeStore.protectClipboard(owner, false)
            windows.forEach { window ->
                val entry = protectedWindows.getValue(window)
                if (--entry.count == 0) {
                    protectedWindows.remove(window)
                    if (!entry.wasSecure) window.clearFlags(secure)
                }
            }
        }
    }
}

@Composable
internal fun RemoteBody(title: String, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val c = Ferry.colors
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircleIconButton(Icons.AutoMirrored.Outlined.ArrowBack, "返回", back)
            Text(title, fontWeight = FontWeight.Bold, fontSize = 20.sp, color = c.text)
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

@Composable
internal fun RemoteHero(badge: String, title: String, detail: String) {
    val c = Ferry.colors
    val bg = if (c.isDark) Color(0xFF1B3C31) else Color(0xFFE0EFE6)
    val ink = if (c.isDark) Color(0xFFCAF1DF) else Color(0xFF164A38)
    Box(Modifier.fillMaxWidth().heightIn(min = 125.dp).clip(CardShape).background(bg)) {
        Image(painterResource(R.drawable.remote_coast), contentDescription = null, contentScale = ContentScale.Fit,
            alignment = Alignment.BottomEnd, modifier = Modifier.align(Alignment.BottomEnd)
                .fillMaxWidth(.79f).heightIn(max = 146.dp))
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            .38f to bg, .61f to bg.copy(alpha = .80f), .77f to bg.copy(alpha = 0f))))
        Column(Modifier.fillMaxWidth(.66f).padding(start = 16.dp, top = 14.dp, bottom = 15.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Tag(badge, c.onAccentSoft, c.surface)
            Text(title, color = ink, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 26.sp)
            Text(detail, color = ink, fontSize = 12.sp, lineHeight = 18.sp)
        }
    }
}

@Composable
internal fun RemoteGroup(title: String = "", content: @Composable ColumnScope.() -> Unit) {
    FerryCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (title.isNotBlank()) Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ferry.colors.text)
            content()
        }
    }
}

@Composable
internal fun RemoteHint(text: String, warning: Boolean = false) {
    val c = Ferry.colors
    val bg = if (!warning) c.fill else if (c.isDark) Color(0xFF413324) else Color(0xFFFBefd9)
    val fg = if (!warning) c.text2 else if (c.isDark) Color(0xFFFFCE86) else Color(0xFF8E581A)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(bg).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Outlined.Info, null, tint = fg, modifier = Modifier.size(18.dp))
        Text(text, color = fg, fontSize = 12.5.sp, lineHeight = 19.sp)
    }
}

@Composable
internal fun SmallText(text: String) = Text(text, fontSize = 13.sp, lineHeight = 20.sp, color = Ferry.colors.text2)

@Composable
internal fun RemoteRow(
    icon: ImageVector, label: String, detail: String = "", tag: String = "", enabled: Boolean = true,
    onTap: () -> Unit,
) {
    val c = Ferry.colors
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(enabled = enabled, onClick = onTap)
        .padding(horizontal = 12.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        IconTile(icon, c.onAccentSoft, c.accentSoft, size = 36.dp)
        Column(Modifier.weight(1f)) {
            Text(label, color = c.text, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            if (detail.isNotBlank()) Text(detail, color = c.text2, fontSize = 12.sp, lineHeight = 18.sp)
        }
        if (tag.isNotBlank()) Tag(tag, c.onAccentSoft, c.accentSoft)
        else Icon(Icons.Outlined.ChevronRight, null, tint = c.text2, modifier = Modifier.size(18.dp))
    }
}

@Composable
internal fun RemoteToggle(label: String, detail: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = Ferry.colors.text)
            if (detail.isNotBlank()) SmallText(detail)
        }
        FerrySwitch(checked, onChange, enabled)
    }
}

@Composable
internal fun RemoteAction(
    label: String, modifier: Modifier = Modifier, primary: Boolean = false, danger: Boolean = false,
    enabled: Boolean = true, onClick: () -> Unit,
) {
    val c = Ferry.colors
    val color = when {
        !enabled -> c.fill
        danger -> c.dangerSoft
        primary -> c.accent
        else -> c.accentSoft
    }
    val ink = when {
        !enabled -> c.text3
        danger -> c.danger
        primary -> c.onAccent
        else -> c.onAccentSoft
    }
    Box(modifier.heightIn(min = 42.dp).clip(RoundedCornerShape(13.dp)).background(color)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 13.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text(label, color = ink, fontSize = 13.5.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun RemoteConfirm(
    title: String, message: String, confirmLabel: String, onDismiss: () -> Unit, danger: Boolean = false,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Ferry.colors.surface,
        shape = RoundedCornerShape(23.dp),
        title = { Text(title, fontSize = 18.sp, color = Ferry.colors.text, fontWeight = FontWeight.Bold) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { SmallText(message) } },
        dismissButton = { TextButton(onDismiss) { Text("取消", color = Ferry.colors.text2) } },
        confirmButton = { RemoteAction(confirmLabel, primary = !danger, danger = danger) { onDismiss(); onConfirm() } },
    )
}

@Composable
internal fun RemoteSegments(options: List<Pair<Int, String>>, value: Int, choose: (Int) -> Unit) {
    val c = Ferry.colors
    val index = options.indexOfFirst { it.first == value }.coerceAtLeast(0)
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup().clip(RoundedCornerShape(13.dp)).background(c.fill).padding(3.dp)) {
        val width = maxWidth / options.size
        val maxOffset = maxWidth - width
        val offset by ferrySlide(width * index, spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium), label = "remoteSegment")
        Box(Modifier.matchParentSize()) {
            Box(Modifier.offset { IntOffset(offset.coerceIn(0.dp, maxOffset).roundToPx(), 0) }.width(width).fillMaxHeight().clip(RoundedCornerShape(11.dp))
                .background(c.surface).border(1.dp, c.border, RoundedCornerShape(11.dp)))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            options.forEach { (id, label) ->
                val active = id == value
                val ink by ferryInk(if (active) c.onAccentSoft else c.text2, label = "segmentInk")
                Box(Modifier.weight(1f).heightIn(min = 40.dp)
                    .ferryChoice(active, RoundedCornerShape(11.dp)) { choose(id) }
                    .padding(5.dp), contentAlignment = Alignment.Center) {
                    Text(label, fontSize = 13.sp, color = ink, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}
