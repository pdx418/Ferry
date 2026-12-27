package com.lsdlite.bt

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 主页上的「蓝牙传输」卡片。
 *
 * 三种形态：
 * - 关闭：只有开关和一句「为什么需要它」的说明；
 * - 就绪：列出已配对电脑；
 * - 已连接：显示链路状态 + 收发入口 + 待发清单。
 */
@Composable
internal fun BluetoothCard(
    link: BtLinkState,
    pendingFiles: Int,
    pendingBytes: Long,
    busy: Boolean,
    diagnostics: List<String>,
    onToggle: (Boolean) -> Unit,
    onDisconnect: () -> Unit,
    onRefresh: () -> Unit,
    onSend: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(Modifier.padding(12.dp)) {
            // ---- 标题行 ----
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    // 这里原来在「蓝牙传输」右边挂了一个「新」徽章。
                    // 蓝牙通道已经做完并实测通过，不再是新功能，
                    // 去掉之后那一层 Row + Spacer 也没用了，直接放一个 Text。
                    Text("蓝牙传输", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        when {
                            !link.supported -> "这台设备不支持蓝牙"
                            link.connected -> "已连接 " + link.peerName
                            link.enabled -> "已就绪 · 等待电脑连入"
                            else -> "WiFi 不通时走这里。先在系统设置里和电脑配对好"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = link.enabled,
                    onCheckedChange = onToggle,
                    enabled = link.supported && !busy,
                )
            }

            // ---- 关闭态：解释为什么需要它 ----
            if (!link.enabled && link.supported) {
                Spacer(Modifier.height(8.dp))
                HintBox(
                    "校园网、酒店 WiFi 常开 AP 隔离，同网段设备互相看不见。" +
                        "蓝牙不依赖路由器，也不需要 IP —— 这是那种场合唯一的办法。"
                )
            }

            // ---- 开关开了但没连上：列已配对电脑 ----
            if (link.enabled && !link.connected) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "已配对的电脑",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onRefresh) { Text("刷新") }
                }

                if (link.pairedComputers.isEmpty()) {
                    Text(
                        link.status.ifBlank { "还没有配对过电脑。去系统设置 → 蓝牙里配对" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    link.pairedComputers.forEach { dev ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier.size(30.dp)
                                    .background(
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                        RoundedCornerShape(8.dp),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) { Text("💻", style = MaterialTheme.typography.bodyMedium) }

                            Spacer(Modifier.width(10.dp))

                            Column(Modifier.weight(1f)) {
                                Text(
                                    dev.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "等待它主动连入 · 手机上不用点",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "请在电脑上打开 ferry-bt 工具，它会主动连过来。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // ---- 已连接 ----
            if (link.connected) {
                Spacer(Modifier.height(10.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(8.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        "已连接 " + link.peerName,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDisconnect, enabled = !busy) { Text("断开") }
                }

                Spacer(Modifier.height(6.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSend,
                        enabled = !busy && pendingFiles > 0,
                    ) { Text("用蓝牙发这批") }
                }

                if (pendingFiles == 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "先在下面「待发队列」里选文件",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "待发 " + pendingFiles + " 个文件 · " + btHumanSize(pendingBytes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // ---- 诊断（仅在出过问题时显示）----
            //
            // 蓝牙这块在 release 构建里 logcat 抓不到东西，所以把关键事件
            // 直接摆在界面上。连接正常时这里是空的，不打扰。
            if (diagnostics.isNotEmpty() && (link.enabled || link.connected)) {
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier.fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
                            RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                        .heightIn(max = 96.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    diagnostics.forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HintBox(text: String) {
    Box(
        Modifier.fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surface.copy(alpha = 0.5f),
                RoundedCornerShape(8.dp),
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 蓝牙传输进度对话框。 */
@Composable
internal fun BtTransferDialog(
    t: BtTransfer,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
) {
    val settled = t.done || t.failed
    val sending = t.direction == BtTransfer.Direction.SEND

    AlertDialog(
        onDismissRequest = { if (settled) onDismiss() },
        title = {
            Text(
                when {
                    // ★ 「已取消」要排在 failed 前面。
                    //
                    // 取消时 BtEngine 会把 failed 置 true（否则 settled 为假、
                    // 弹窗卡死关不掉），但那是「为了让弹窗能收尾」，
                    // 不代表传输出错了。给用户看「发送失败」会让人以为
                    // 出了问题、想去找原因 —— 实际是他自己点的取消。
                    //
                    // 所以按 phase 先判一次，取消显示「已取消」。
                    t.phase == "已取消" -> "已取消"
                    t.failed -> if (sending) "发送失败" else "接收失败"
                    t.done -> if (sending) "发送完成" else "接收完成"
                    else -> if (sending) "正在发送" else "正在接收"
                }
            )
        },
        text = {
            Column {
                t.current?.let { f ->
                    Text(f.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    t.peerAlias + " · 第 " + (t.currentIndex + 1) + " / 共 " + t.fileCount +
                        " 个 · " + t.phase,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(
                    progress = { t.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    btHumanSize(t.transferred) + " / " + btHumanSize(t.total),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (t.direction == BtTransfer.Direction.SEND && !settled) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "蓝牙实测 1–2 MB/s，比 WiFi 慢，大文件耐心等",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (settled) {
                TextButton(onClick = onDismiss) { Text("好") }
            } else {
                TextButton(onClick = onCancel) { Text("取消") }
            }
        },
    )
}

/** 电脑想通过蓝牙发文件的确认框。 */
@Composable
internal fun BtIncomingDialog(
    req: BtIncoming,
    onAccept: () -> Unit,
    onReject: () -> Unit,
) {
    AlertDialog(
        // 空白处点击不关：和 ReceiveServer 那边一样，防误关
        onDismissRequest = { },
        title = { Text(req.senderAlias + " 想发文件给你") },
        text = {
            Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                Text(
                    req.fileCount.toString() + " 个文件 · " + btHumanSize(req.totalBytes) + " · 通过蓝牙",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(8.dp))
                req.files.take(30).forEach { f ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            f.name,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            btHumanSize(f.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (req.fileCount > 30) {
                    Text(
                        "… 还有 " + (req.fileCount - 30) + " 个",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { Button(onClick = onAccept) { Text("接受") } },
        dismissButton = { TextButton(onClick = onReject) { Text("拒绝") } },
    )
}

/**
 * 蓝牙模块自己的体积格式化。
 *
 * 刻意不和 MainActivity 里那个 `humanSize` 混用：那个的 KB 取整规则
 * （%.0f）和通知栏那份（%.1f）本来就不一致，这里按蓝牙的显示需要固定一套，
 * 避免又添第三、第四种写法。
 */
internal fun btHumanSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format("%.2f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> String.format("%.1f KB", bytes / (1L shl 10).toDouble())
    else -> bytes.toString() + " B"
}
