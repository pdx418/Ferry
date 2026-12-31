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

internal const val FerryVersionLabel = "Ferry v0.6.0"

private class Update(val date: String, val title: String, vararg val changes: String)

private val androidUpdates = listOf(
    Update(
        "2026.12.31 · v0.6.0+27", "国内和国外线路独立绑定",
        "EMQX 和 Cloudflare 可以先后绑定、同时在线。已有绑定会保留。暂停或退出一条线路，另一条仍可使用。",
        "到「设置 → 绑定设备」分别配对、改名或移除设备。「远程互传」只管理连接，接收目录在「接收与保存」中设置。",
    ),
    Update(
        "2026.12.30 · v0.6.0+26", "切页与主题显示",
        "快速切换底部标签时，只显示刚选中的页面。关闭系统动画后，页面和选中底板直接就位。",
        "深浅主题切换时，按钮、文字和背景一起换色。提高辅助文字和深色按钮的对比度。",
    ),
    Update(
        "2026.12.30 · v0.6.0+25", "分线路收发与授权",
        "局域网、蓝牙、Cloudflare 与 EMQX 分开选择和命名。设置中可以分别控制直接发送和自动接收。",
        "远程互传仍为实验性功能。可选择国内线路、国外线路或接入已有的个人服务。直连成功与双方网络有关。",
        "EMQX 文件中转默认关闭。双方开启后，直连失败仍需发送方按次确认。本机默认每月 250 MB，新建 Cloudflare 服务默认每月 5 GB。用量估算无法保证账单不超额。",
        "远程接收请求单独弹出，在「最近收到」查看进度。接收历史超过设定条数时只移除旧记录，保留文件。",
    ),
    Update(
        "2026.12.28 · v0.6.0", "私人远程互传",
        "「通道 → 远程互传」默认使用免费的 workers.dev 地址，无需购买域名。粘贴临时 Token 后点「一键部署」，多个账号时再选择账号。也可以使用自己接入 Cloudflare 的域名。",
        "部署后请在 Cloudflare 撤销临时 Token。其他设备可扫描一次性邀请码加入。",
        "传文件、实时文字和图片、中转站、系统分享、待发送均可选择已绑定设备。局域网优先，跨网尝试直连，加密中转和移动流量默认关闭。",
        "远程任务可暂停和续传。切换网络后恢复连接，核对内容一致的文件可以免传。流量管理可查看用量并限制中转额度。",
        "网页链接分享支持远程临时链接，可设置取件码、有效期和下载次数。分享期间请保持发送设备在线。",
        "待发送支持批量重试，确认后只按原设备和原内容依次发送。手选设备离线时，实时草稿不会自动改发给其他设备。",
        "部署 Token、邀请码和带密钥的分享链接不进入待发送或实时历史。手动发送时会再次确认接收设备。",
    ),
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
