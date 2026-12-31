package com.lsdlite.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Input
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.UiState
import com.lsdlite.model.StagedFile

// ======================================================================
// 「中转站」Tab
// ======================================================================

@Composable
fun RelayTab(
    state: UiState,
    onRemove: (StagedFile) -> Unit,
    onClear: () -> Unit,
    onBringToQueue: () -> Unit,
    onSendOne: ((StagedFile) -> Unit)? = null,
) {
    val c = Ferry.colors
    Column(Modifier.fillMaxSize()) {
        if (state.staged.isEmpty()) {
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 16.dp),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clip(CardShape)
                        .dashedBorder(c.text3.copy(alpha = 0.5f), 20.dp)
                        .padding(horizontal = 24.dp, vertical = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    IconTile(Icons.Outlined.Inbox, tint = c.accent, bg = c.accentSoft, size = 56.dp, corner = 18.dp)
                    Spacer(Modifier.height(14.dp))
                    Text("中转站是空的", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "从微信、QQ 或相册点「分享 → Ferry」\n文件会先暂存在这里，随时一键带去发送",
                        color = c.text3,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            val total = state.staged.size
            val locked = state.busy || state.btTransfer?.let { !it.done && !it.failed } == true
            LazyColumn(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 16.dp)
                    .clip(CardShape)
                    .background(c.surface)
                    .border(1.dp, c.border, CardShape),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "relay-header", contentType = "header") {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "暂存 $total 项",
                                color = c.text,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                "共 " + humanSize(state.stagedBytes) + " · 重启后仍保留",
                                color = c.text3,
                                fontSize = 12.sp,
                            )
                        }
                        PillButton("清空", onClear, style = PillStyle.Neutral, enabled = !locked)
                    }
                }
                itemsIndexed(
                    items = state.staged,
                    key = { _, s -> s.path },
                    contentType = { _, _ -> "staged-file" },
                ) { _, s ->
                    FileRow(
                        name = s.displayName,
                        subtitle = humanSize(s.size),
                        onDelete = if (locked) null else ({ onRemove(s) }),
                        onSend = if (locked) null else onSendOne?.let { send -> { send(s) } },
                    )
                }
            }
        }
        if (state.staged.isNotEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(c.bg)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                PrimaryButton(
                    "一键带入待发列表",
                    onBringToQueue,
                    enabled = !state.busy,
                    icon = Icons.AutoMirrored.Outlined.Input,
                )
            }
        }
    }
}

// ======================================================================
// 「通道」Tab
// ======================================================================

// 局域网探测排除了蜂窝和虚拟网卡。没有局域网地址时，顶栏再看系统默认网络。
internal val UiState.lanAddress: String?
    get() = localIp.takeIf { it.isNotBlank() && it != "未联网" }

internal val UiState.networkLabel: String
    get() = lanAddress ?: when {
        !remoteLocal.ready -> "暂无局域网地址"
        !remote.online -> "未联网"
        remote.mobile -> "移动或计费网络"
        else -> "网络已连接"
    }

@Composable
fun ChannelTab(
    state: UiState,
    onToggleReceive: (Boolean) -> Unit,
    onToggleBt: (Boolean) -> Unit,
    onDisconnectBt: () -> Unit,
    onRefreshBt: () -> Unit,
    onHistory: () -> Unit = {},
) {
    val c = Ferry.colors
    val link = state.btLink
    var logOpen by rememberSaveable { mutableStateOf(false) }
    val btBusy = state.btTransfer?.let { !it.done && !it.failed } == true

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RemoteGroup("远程互传") {
            val service = state.remote
            SmallText("国内线路 · EMQX　" + when {
                service.emqxHost.isBlank() -> "未配置"
                service.emqxAvailable -> "已连接"
                !service.enabled || service.emqxPaused -> "已暂停"
                else -> "未连接"
            })
            SmallText((if (service.personal) "个人自建" else "国外线路 · Cloudflare") + "　" + when {
                !service.deployed || service.emqxOnly -> "未配置"
                service.cloudAvailable -> "已连接"
                !service.enabled || service.cloudPaused -> "已暂停"
                else -> "未连接"
            })
            SmallText("管理线路与绑定设备，请打开右上角「设置」。")
        }
        FerryCard(padding = 4.dp) {
            RemoteRow(Icons.Outlined.Inbox, "接收历史", "打开、分享或移除已接收的记录", onTap = onHistory)
        }
        Text(
            "接收通道",
            color = c.text3,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
        )
        FerryCard(padding = 0.dp) {
            ChannelRow(
                icon = Icons.Outlined.Wifi,
                tint = c.wifi,
                tintBg = c.wifiSoft,
                title = "局域网接收",
                subtitle = (if (state.receiving) "接收中 · " else "已关闭 · ") +
                    (state.lanAddress?.let { "本机 $it" } ?: "暂无局域网地址"),
                monoSubtitle = true,
                checked = state.receiving,
                onChecked = onToggleReceive,
            )
            HorizontalDivider(color = c.fill, thickness = 1.dp, modifier = Modifier.padding(start = 70.dp))
            ChannelRow(
                icon = Icons.Outlined.Bluetooth,
                tint = c.bt,
                tintBg = c.btSoft,
                title = "蓝牙兜底通道",
                subtitle = if (!link.supported) "这台设备不支持蓝牙" else "无 Wi-Fi 或校园网 AP 隔离时启用",
                monoSubtitle = false,
                checked = link.enabled,
                enabled = link.supported && !btBusy,
                onChecked = onToggleBt,
            )
            AnimatedVisibility(
                visible = link.enabled,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 12.dp, bottom = 14.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (link.connected) c.btSoft else c.bg)
                        .padding(start = 12.dp, end = 6.dp)
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusDot(color = if (link.connected) c.bt else c.text3, ring = Color.Transparent, size = 13.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(
                            if (link.connected) "已连接 " + link.peerName else "等待电脑通过蓝牙连入",
                            color = c.text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val detail = link.status.ifBlank { "已配对电脑 " + link.pairedComputers.size + " 台" }
                        Text(detail, color = c.text3, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (link.connected) {
                        PillButton("断开", onDisconnectBt, style = PillStyle.Danger, enabled = !btBusy, height = 32.dp)
                    } else {
                        PillButton("刷新", onRefreshBt, style = PillStyle.Neutral, enabled = !btBusy, height = 32.dp)
                    }
                }
            }
        }

        Text(
            "排障",
            color = c.text3,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
        )
        FerryCard(padding = 0.dp) {
            val rot by animateFloatAsState(if (logOpen) 180f else 0f, label = "chevron")
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { logOpen = !logOpen }
                    .heightIn(min = 64.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconTile(Icons.Outlined.Terminal, tint = c.text2, bg = c.fill, size = 40.dp, corner = 12.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("连接诊断日志", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (state.btDiagnostics.isEmpty()) "暂无记录" else state.btDiagnostics.size.toString() + " 条记录",
                        color = c.text3,
                        fontSize = 12.sp,
                    )
                }
                Icon(Icons.Outlined.ExpandMore, null, tint = c.text3, modifier = Modifier.size(24.dp).rotate(rot))
            }
            AnimatedVisibility(
                visible = logOpen,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.bg)
                        .padding(12.dp),
                ) {
                    if (state.btDiagnostics.isEmpty()) {
                        Text(
                            "还没有日志。打开蓝牙通道并连接电脑后会记录。",
                            color = c.text2,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    } else {
                        val recentLogs = remember(state.btDiagnostics) { state.btDiagnostics.takeLast(80) }
                        LazyColumn(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp),
                        ) {
                            itemsIndexed(
                                items = recentLogs,
                                key = { idx, line -> "$idx:$line" },
                                contentType = { _, _ -> "log-line" },
                            ) { _, line ->
                                Text(
                                    line,
                                    color = c.text2,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    lineHeight = 16.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(
    icon: ImageVector,
    tint: Color,
    tintBg: Color,
    title: String,
    subtitle: String,
    monoSubtitle: Boolean,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val c = Ferry.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onChecked(!checked) }
            .heightIn(min = 72.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(icon, tint = if (checked) tint else c.text3, bg = if (checked) tintBg else c.fill, size = 40.dp, corner = 12.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                color = c.text3,
                fontSize = 12.sp,
                fontFamily = if (monoSubtitle) FontFamily.Monospace else FontFamily.Default,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(10.dp))
        FerrySwitch(checked = checked, onCheckedChange = onChecked, enabled = enabled)
    }
}
