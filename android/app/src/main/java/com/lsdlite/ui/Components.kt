package com.lsdlite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---------------------------------------------------------------- 格式化

fun humanSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format("%.2f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> String.format("%.0f KB", bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

fun humanSpeed(bytesPerSec: Long): String = when {
    bytesPerSec >= 1L shl 20 -> String.format("%.1f MB/s", bytesPerSec / (1L shl 20).toDouble())
    bytesPerSec >= 1L shl 10 -> String.format("%.0f KB/s", bytesPerSec / (1L shl 10).toDouble())
    else -> "$bytesPerSec B/s"
}

/** 按扩展名挑一个线性图标。只是展示，认不出来就用通用文件图标。 */
fun fileIconFor(name: String): ImageVector {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "svg" -> Icons.Outlined.Image
        "mp4", "mov", "mkv", "avi", "webm", "3gp" -> Icons.Outlined.Movie
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "amr" -> Icons.Outlined.MusicNote
        "pdf" -> Icons.Outlined.PictureAsPdf
        "zip", "rar", "7z", "tar", "gz" -> Icons.Outlined.FolderZip
        "apk" -> Icons.Outlined.Android
        "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "json" -> Icons.Outlined.Description
        else -> Icons.AutoMirrored.Outlined.InsertDriveFile
    }
}

// ---------------------------------------------------------------- 卡片

val CardShape = RoundedCornerShape(20.dp)

/** 大圆角 + 1dp 细边框 + 很轻的阴影。所有分区卡片都用它。 */
@Composable
fun FerryCard(
    modifier: Modifier = Modifier,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Ferry.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = if (c.isDark) 0.dp else 1.5.dp,
                shape = CardShape,
                ambientColor = Color(0x14142E24),
                spotColor = Color(0x1F142E24),
            )
            .clip(CardShape)
            .background(c.surface)
            .border(1.dp, c.border, CardShape)
            .padding(padding),
        content = content,
    )
}

/** 虚线圆角边框（空状态卡、「查看全部」按钮）。 */
fun Modifier.dashedBorder(color: Color, radius: Dp, width: Dp = 1.2.dp): Modifier = drawBehind {
    val stroke = Stroke(
        width = width.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
    )
    val inset = stroke.width / 2
    drawRoundRect(
        color = color,
        topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
        size = androidx.compose.ui.geometry.Size(size.width - stroke.width, size.height - stroke.width),
        cornerRadius = CornerRadius(radius.toPx()),
        style = stroke,
    )
}

// ---------------------------------------------------------------- 按钮

enum class PillStyle { Accent, Soft, Neutral, Danger }

/** 胶囊按钮（`+ 添加` / `清空` / `发送 ›` 这一类）。高度由调用方决定，默认 34dp。 */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Soft,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    height: Dp = 34.dp,
    trailing: String? = null,
) {
    val c = Ferry.colors
    val (bg, fg) = when (style) {
        PillStyle.Accent -> c.accent to c.onAccent
        PillStyle.Soft -> c.accentSoft to c.onAccentSoft
        PillStyle.Neutral -> c.fill to c.text2
        PillStyle.Danger -> c.dangerSoft to c.danger
    }
    Row(
        modifier = modifier
            .height(height)
            .clip(CircleShape)
            .background(if (enabled) bg else c.fill)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        val tint = if (enabled) fg else c.text3
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(text, color = tint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (trailing != null) {
            Spacer(Modifier.width(3.dp))
            Text(trailing, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** 通栏主按钮：48dp 高、全宽、文字居中，不会被挤压。 */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val c = Ferry.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (enabled) c.accent else c.fill)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fg = if (enabled) c.onAccent else c.text3
        if (icon != null) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 圆形图标按钮（顶栏 / 关闭）。 */
@Composable
fun CircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    bg: Color = Ferry.colors.surface,
    tint: Color = Ferry.colors.text2,
    bordered: Boolean = true,
) {
    val c = Ferry.colors
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .then(if (bordered) Modifier.border(1.dp, c.border, CircleShape) else Modifier)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(size * 0.5f))
    }
}

// ---------------------------------------------------------------- 标签 / 图标块

@Composable
fun Tag(text: String, fg: Color, bg: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, color = fg, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
fun IconTile(
    icon: ImageVector,
    tint: Color,
    bg: Color,
    size: Dp = 40.dp,
    corner: Dp = 12.dp,
) {
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(size * 0.52f))
    }
}

@Composable
fun FerrySwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val c = Ferry.colors
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = c.accent,
            checkedBorderColor = c.accent,
            uncheckedThumbColor = c.text3,
            uncheckedTrackColor = c.fill,
            uncheckedBorderColor = c.text3.copy(alpha = 0.5f),
        ),
    )
}

// ---------------------------------------------------------------- 文件行

/**
 * 纵向单行文件条目：类型图标 + 文件名（单行省略）+ 大小，右侧 48dp 热区垃圾桶。
 * 待发列表、全部待发弹窗、中转站共用。
 */
@Composable
fun FileRow(
    name: String,
    subtitle: String,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onSend: (() -> Unit)? = null,
) {
    val c = Ferry.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(c.bg)
            .padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(fileIconFor(name), tint = c.accent, bg = c.accentSoft, size = 36.dp, corner = 10.dp)
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(
                name,
                color = c.text,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(1.dp))
            Text(subtitle, color = c.text3, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onSend != null) PillButton("发送", onSend)
        if (onDelete != null) {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.Delete, "删除", tint = c.danger, modifier = Modifier.size(21.dp))
            }
        } else {
            Spacer(Modifier.width(12.dp))
        }
    }
}

/** 区块标题行：左标题 + 可选计数，右侧放操作。 */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    actions: @Composable () -> Unit = {},
) {
    val c = Ferry.colors
    Row(modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        if (count != null) {
            Spacer(Modifier.width(6.dp))
            Text(count.toString(), color = c.text3, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            actions()
        }
    }
}

/** 状态点：外圈一层表面色描边，叠在头像右下角时边界清楚。 */
@Composable
fun StatusDot(color: Color, ring: Color, size: Dp = 10.dp) {
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(ring)
            .padding(2.dp)
            .clip(CircleShape)
            .background(color),
    )
}
