package com.lsdlite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal const val FerryVersionLabel = "Ferry v0.5.0"

private class Update(val date: String, val title: String, vararg val changes: String)

private val androidUpdates = listOf(
    Update(
        "2026.12.27", "正式版、数据迁移与图片浮窗",
        "正式版可与调试版并存。在旧版设置中导出加密迁移包，在新版设置中导入。接收历史只保留记录，待发送任务仍在旧版。",
        "设备身份、自动信任和授权需要重新设置。系统备份与换机不再自动复制应用数据。",
        "修复 Android 12 开临时热点时的权限申请，使用普通局域网分享时无需给位置权限。",
        "每台手机首次启动时生成独立身份。旧版共享身份仍可手动收发，更新后请重新记住设备，再开启自动发送。",
        "修复复制图片后从桌面快速打开 QQ，拖图浮窗偶尔一闪就消失的问题。",
        "修复从 QQ 切到微信后，输入框旁的「贴上」按钮偶尔自动消失的问题。",
    ),
    Update(
        "2026.12.26", "微信贴上与 QQ 拖图",
        "Android 13 及以上可在设置中开启「Ferry 微信贴上与 QQ 拖图」。在「实时」里手动复制图片后，两分钟内可使用一次。",
        "切到 QQ，屏幕左侧会出现带箭头的小图。按住看完整预览，核对会话后拖到消息区，松手可能直接发送。拖完自动隐藏，轻点小图也能关闭。",
        "点微信聊天输入框，左侧会出现绿底白边的「贴上」小按钮。点一次就收起，是否发送由你确认。下次复制图片无需再次开启无障碍。",
    ),
    Update(
        "2026.12.24", "设备状态与文件收发",
        "「实时」页会定期检查电脑是否在线。断开后自动移除，恢复连接后重新显示。",
        "重发失败消息时，如果设备或连接方式变了，会先请你确认。发送记录也会显示实际接收方。",
        "对方只接收部分文件时，进度按实际接收量计算，完成后显示跳过的数量。",
        "等待对方接受时可以取消发送。电脑取消后，手机上的接收确认框会自动关闭。",
        "删除中转站里的文件时，发送队列也会移除对应副本。",
        "修复收到实时消息后，按返回键无法回到「传文件」页的问题。",
        "优化长时间后台接收。首次自动开启接收时，会按需申请通知权限。",
        "在设置中新增「更新日志」，可以离线查看安卓版的更新记录。",
    ),
    Update(
        "2026.12.23", "网页分享与局域网连接",
        "新增「网页链接分享」。手机可以创建临时热点，对方扫码后用浏览器下载文件，无需安装 Ferry。",
        "可在设置中选择是否在启动时自动开启局域网接收。",
        "「实时」优先使用局域网。手动选择蓝牙后，切换页面再回来仍会保留选择。",
        "修复电脑通过局域网发送文字时，手机收不到消息的问题。",
        "切换网络后自动刷新设备。开启 VPN 或 USB 网络共享时，优先显示可用于互传的本机地址。",
        "设置中的「保存位置」会显示所选文件夹的名称。",
    ),
    Update(
        "2026.12.19", "实时文字与图片",
        "新增「实时」页，可与电脑互发文字和图片。本地保留最近 100 条消息，可按文字或图片筛选。",
        "点击图片可放大预览。保存原图或导出 Markdown 时，可每次选择位置，也可指定默认文件夹。",
        "消息发送失败时，点击红色感叹号即可查看原因并重发。",
        "修复键盘遮挡输入栏，以及「仅发送」模式下蓝牙文字消息未保存的问题。",
    ),
    Update(
        "2026.12.18", "蓝牙与文本发送",
        "首次使用时会按需申请蓝牙权限。系统蓝牙重新打开后，已启用的蓝牙通道会自动恢复。",
        "「发文本」会把文字保存为 Markdown 文件发送，默认用首行文字命名。剪贴板文字可以直接发送或加入队列。",
    ),
    Update(
        "2026.12.09", "界面与快捷操作",
        "新增浅色和深色主题，切换后会记住你的选择。",
        "点击顶部的本机名称即可切换接收状态。选好文件后，点电脑名称就能发送。",
    ),
    Update(
        "2026.12.03", "传输与重连",
        "修复蓝牙断开后立即重连失败、取消传输后弹窗无法关闭的问题。",
        "支持传送空文件。接收失败时会清理未传完的文件。",
    ),
)

@Composable
internal fun ChangelogContent(onClose: () -> Unit) {
    val c = Ferry.colors
    Column(Modifier.fillMaxWidth()) {
        SheetHeader("更新日志", "$FerryVersionLabel · 安卓版", onClose = onClose)
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(androidUpdates, key = { it.date }) { update ->
                Column(
                    modifier = Modifier.fillMaxWidth().background(c.bg, RoundedCornerShape(18.dp)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            update.date,
                            modifier = Modifier.background(c.accentSoft, CircleShape).padding(horizontal = 9.dp, vertical = 4.dp),
                            color = c.onAccentSoft,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(update.title, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                    update.changes.forEach { change ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.padding(top = 8.dp).size(5.dp).background(c.accent, CircleShape))
                            Text(change, color = c.text2, fontSize = 14.sp, lineHeight = 22.sp)
                        }
                    }
                }
            }
        }
    }
}
