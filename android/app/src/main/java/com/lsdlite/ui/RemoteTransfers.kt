package com.lsdlite.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.window.Dialog
import com.lsdlite.receive.ReceiveHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lsdlite.UiState
import com.lsdlite.remote.RemoteController
import com.lsdlite.remote.RemoteTask
import com.lsdlite.remote.canAccept
import com.lsdlite.remote.needsManualReceive
import kotlinx.serialization.json.put

internal fun blockedReason(reason: String) = when (reason) {
    "offline" -> "网络已断开，恢复连接后将继续。"
    "disabled" -> "远程互传已暂停。在「设置 → 远程互传」开启后可以继续。"
    "mobile" -> "当前为移动或计费网络，进度已保留。"
    "relay" -> "当前网络无法直连，需要允许加密中转。"
    "directOnly" -> "直连未成功，本次没有使用中转，进度已保留。请检查双方的中转设置或切换网络后重试。"
    "limit" -> "中转达到本月上限，进度已保留。可在「设置 → 线路用量与限制」查看。"
    "peer" -> "对方暂时离线，重新上线后将继续。"
    "peerRelay" -> "等待对方允许加密中转。请在另一台设备上确认。"
    "peerMobile" -> "等待对方允许使用移动数据或计费网络。"
    "peerLimit" -> "对方的中转用量已达上限，正在等待恢复。"
    "peerDisabled" -> "对方已暂停远程互传，开启后继续。"
    "peerNetwork" -> "对方正在恢复网络连接。"
    "peerWaiting" -> "等待对方恢复传输。"
    "network" -> "网络已变化，正在重新连接。"
    else -> "正在等待网络恢复。"
}

internal fun blockedHint(reason: String, mapping: String): String {
    val message = blockedReason(reason)
    if (reason != "directOnly" && reason != "relay" && reason != "peerRelay") return message
    return message + when (mapping) {
        "same" -> "两个检测点看到的本机 IPv4 出口地址和端口一致。"
        "portChanged" -> "两个检测点看到的本机 IPv4 出口地址相同，端口不同。"
        "addressChanged" -> "两个检测点看到的本机 IPv4 出口地址不同。"
        "unstable" -> "向同一检测点复测时，本机 IPv4 出口地址或端口发生变化。"
        "different" -> "两个检测点看到的本机 IPv4 出口地址或端口不同。"
        "insufficient" -> "本机 IPv4 出口检测样本不足。"
        else -> ""
    }
}

internal fun RemoteTask.title() = when (phase) {
    "hashing" -> "正在校验源文件"
    "waiting" -> if (sending) "等待对方接收" else "等待发送方上线"
    "incoming" -> if (kind == "text") "收到文字" else "收到文件"
    "verifying" -> "正在核对已有内容"
    "connecting" -> "正在连接"
    "transferring" -> if (sending) "正在发送" else "正在接收"
    "paused" -> "传输已暂停"
    "blocked" -> if (reason == "directOnly") "直连未成功" else "等待恢复"
    "received" -> "正在保存"
    "done" -> when {
        skipped > 0L && skipped == total -> "重复文件已秒传"
        sending -> "发送完成"
        else -> "接收完成"
    }
    "rejected" -> "接收方已拒绝"
    "cancelled" -> "传输已取消"
    "failed" -> "传输中断"
    else -> "远程传输"
}

internal fun visibleTasks(state: UiState): List<RemoteTask> = state.remote.tasks.filterNot {
    it.immediate && it.id !in state.remoteLocal.failures &&
        (it.phase == "done" || state.remote.canAccept(it, state.remoteLocal) || it.phase == "received")
}.sortedWith(compareBy<RemoteTask> {
    when {
        it.phase == "incoming" -> 0
        it.id in state.remoteLocal.failures || it.phase == "blocked" -> 1
        !it.terminal -> 2
        else -> 3
    }
}.thenByDescending { it.created })

@Composable
internal fun RoutePermission(
    id: String, reason: String, bytes: Long, controller: RemoteController,
    mapping: String = "", line: String = "",
) {
    var asking by remember(id, reason, line) { mutableStateOf(false) }
    RemoteHint(blockedHint(reason, mapping), warning = true)
    when (reason) {
        "mobile", "relay" -> RemoteAction(if (reason == "mobile") "本次允许移动数据" else "本次允许加密中转",
            Modifier.fillMaxWidth(), primary = true) { asking = true }
    }
    if (asking) {
        val relay = reason == "relay"
        val domestic = relay && line == "emqx"
        val cost = if (domestic) "EMQX 上下行都会计量，约为剩余文件大小的两倍，另有加密和重传开销。可能产生费用。" else if (relay) "将占用私人中转额度，可能产生 Cloudflare 费用。" else "将使用移动或计费网络，可能产生额外费用。"
        RemoteConfirm(if (relay) "本次允许加密中转？" else "本次允许移动数据？",
            "预计还需传输 " + humanSize(bytes.coerceAtLeast(0L)) + "。" + cost,
            "仅本次允许", { asking = false }) {
            controller.command(if (domestic) "permitEmqx" else "permit") { put("id", id); put(if (relay) "relay" else "mobile", true) }
        }
    }
}

@Composable
internal fun RemoteTasks(state: UiState, controller: RemoteController, go: (RemotePage) -> Unit, compact: Boolean) {
    val tasks = visibleTasks(state).filter { !compact || it.sending }
    if (state.remoteLocal.preparing.isNotBlank()) {
        RemoteHint(state.remoteLocal.preparing)
        RemoteAction("取消准备", danger = true, onClick = controller::cancelPreparation)
    }
    if (tasks.isEmpty() && !compact) SmallText("暂无远程传输任务。")
    if (tasks.size > 1 && compact) {
        RemoteAction("查看全部远程任务 · " + tasks.size, Modifier.fillMaxWidth()) { go(RemotePage.TASKS) }
    }
    if (compact) {
        tasks.firstOrNull()?.let { task -> key(task.id) { RemoteTaskCard(task, state, controller) } }
    } else {
        var count by remember { mutableIntStateOf(12) }
        tasks.take(count).forEach { task -> key(task.id) { RemoteTaskCard(task, state, controller) } }
        if (tasks.size > count) RemoteAction("显示更多任务") { count += 12 }
    }
}

@Composable
internal fun RemoteReceivePrompt(state: UiState, controller: RemoteController, allow: Boolean) {
    val incoming = state.remote.tasks.filter { state.remote.needsManualReceive(it, state.remoteLocal) }
    val later = remember { mutableStateListOf<String>() }
    LaunchedEffect(incoming.map { it.id }) { later.retainAll(incoming.map { it.id }.toSet()) }
    val task = incoming.firstOrNull { it.id !in later } ?: return
    if (!allow) return
    val maxHeight = ferryWindowHeight() * (2f / 3f)
    key(task.id) {
        Dialog(onDismissRequest = { later.add(task.id) }) {
            Column(Modifier.fillMaxWidth()
                .heightIn(max = maxHeight)
                .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
                RemoteTaskCard(task, state, controller)
                RemoteAction("稍后处理", Modifier.fillMaxWidth()) { later.add(task.id) }
            }
        }
    }
}

@Composable
internal fun RecentReceipts(state: UiState, controller: RemoteController, go: (RemotePage) -> Unit, history: () -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ReceiveHistory.load(ctx) } }
    val files by ReceiveHistory.items.collectAsState()
    val tasks = visibleTasks(state).filter { !it.sending && (it.phase != "done" || it.id in state.remoteLocal.failures) }
    if (files.isEmpty() && tasks.isEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("最近收到", Modifier.weight(1f), fontWeight = FontWeight.Bold, color = Ferry.colors.text)
        PillButton("全部历史", history, style = PillStyle.Neutral)
    }
    if (tasks.size > 1) RemoteAction("查看全部接收任务 · ${tasks.size}", Modifier.fillMaxWidth()) { go(RemotePage.TASKS) }
    tasks.firstOrNull()?.let { task -> key(task.id) { RemoteTaskCard(task, state, controller) } }
    if (files.isNotEmpty()) FerryCard {
        files.take(3).forEach { item ->
            FileRow(item.name, "${item.from} · ${item.channel} · ${humanSize(item.size)}", null)
        }
    }
}

@Composable
internal fun RemoteTaskCard(task: RemoteTask, state: UiState, controller: RemoteController) {
    var cancel by remember(task.id) { mutableStateOf(false) }
    var expanded by remember(task.id) { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var dirFailure by remember { mutableStateOf("") }
    var selectedDirectory by remember(task.id) { mutableStateOf<String?>(null) }
    var acceptAfterPick by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val local = state.remoteLocal
    val processing = task.id in local.processing
    val available = !processing && local.action.isBlank()
    val failure = local.failures[task.id]
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }.onSuccess {
                selectedDirectory = uri.toString()
                dirFailure = ""
                if (acceptAfterPick && controller.state.value.tasks.any { it.id == task.id && it.phase == "incoming" }) {
                    controller.accept(task, uri.toString())
                } else if (controller.state.value.tasks.any { it.id == task.id && it.phase == "received" }) {
                    controller.retryInFolder(task, uri.toString())
                }
            }.onFailure { dirFailure = "无法保留此目录的读写权限，请另选位置。" }
        }
        acceptAfterPick = false
    }
    val label = if (task.terminal) (if (task.phase == "done") "已校验" else "已结束") else task.channel
    val detail = (if (task.sending) "发给 " else "来自 ") + task.name.ifBlank { "已绑定设备" } +
        if (task.phase == "done" && task.skipped > 0) " · 免传 " + humanSize(task.skipped) else " · 端到端加密"
    FerryCard(padding = 0.dp) {
        RemoteHero(label, if (failure != null) "需要处理" else task.title(), detail)
        Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (task.files.isEmpty()) SmallText("文字 · " + humanSize(task.total))
            else {
                val first = task.files.first()
                FileRow(first.name, if (task.files.size == 1) humanSize(first.size) else
                    "共 " + task.files.size + " 个文件 · " + humanSize(task.total), null)
                if (task.textSize > 0L) SmallText("另含文字 " + humanSize(task.textSize))
                if (task.files.size > 1) {
                    RemoteAction(if (expanded) "收起文件列表" else "查看本批文件") { expanded = !expanded }
                    if (expanded) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 210.dp)) {
                            items(task.files.size - 1) { i ->
                                val file = task.files[i + 1]
                                SmallText(file.name + "　" + humanSize(file.size))
                            }
                        }
                    }
                }
            }
            if (task.phase in setOf("transferring", "paused", "blocked", "done", "verifying", "received", "failed")) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(humanSize(task.done) + " / " + humanSize(task.total), color = Ferry.colors.onAccentSoft,
                        fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Text((task.progress * 100).toInt().toString() + "%", color = Ferry.colors.text)
                }
                MeterBar(task.progress, task.phase == "blocked")
                if (task.phase == "done" && task.route.isNotEmpty()) SmallText(task.channel)
                if (task.phase == "transferring" && task.speed > 0) {
                    val seconds = (task.total - task.done).coerceAtLeast(0) / task.speed
                    SmallText(humanSize(task.speed) + "/s · 剩余约 " + seconds + " 秒")
                }
                if (task.skipped > 0L) SmallText("已复用接收端完整内容 " + humanSize(task.skipped))
            }
            if (task.error.isNotBlank()) RemoteHint(task.error, true)
            if (failure != null) {
                RemoteHint(failure, true)
                if (task.phase != "incoming") RemoteAction("重试保存", enabled = !processing) { controller.action("retrySave", task.id) }
                if (task.phase == "received" && !task.chat) {
                    RemoteAction("另选目录保存剩余文件", enabled = available) { picker.launch(null) }
                }
            }
            if (dirFailure.isNotEmpty()) RemoteHint(dirFailure, true)
            when {
                task.phase == "incoming" -> {
                    if (!task.chat) RemoteAction(selectedDirectory?.let { android.net.Uri.decode(it).substringAfterLast(':') }
                        ?: if (local.askFolder) "本次保存到…" else "接收位置 · " + state.saveLabel,
                        Modifier.fillMaxWidth(), enabled = available) { picker.launch(null) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        RemoteAction("拒绝", Modifier.weight(1f), danger = true, enabled = available) {
                            controller.action("reject", task.id)
                        }
                        RemoteAction(if (processing) "正在核对…" else "接收", Modifier.weight(1f), primary = true, enabled = available) {
                            val target = selectedDirectory
                            when {
                                target != null -> controller.accept(task, target)
                                local.askFolder && !task.chat -> { acceptAfterPick = true; picker.launch(null) }
                                else -> controller.accept(task)
                            }
                        }
                    }
                }
                task.terminal -> {
                    if (!task.sending && task.phase == "done" && !task.chat) {
                        RemoteAction("接收历史") { history = true }
                    }
                    RemoteAction("完成", Modifier.fillMaxWidth(), enabled = available && failure == null) {
                        controller.action("dismiss", task.id)
                    }
                }
                task.phase == "received" -> if (failure == null) SmallText("文件校验已通过，保存完成后将通知对方。")
                else -> {
                    if (task.phase == "blocked") {
                        RoutePermission(task.id, task.reason, task.total - task.done, controller, task.mapping, task.line)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (task.phase == "blocked" && task.reason == "directOnly") {
                            RemoteAction("重试直连", Modifier.weight(1f), primary = true, enabled = available) {
                                controller.action("resume", task.id)
                            }
                        } else if (task.phase in setOf("paused", "failed")) {
                            RemoteAction(if (task.phase == "failed") "重新连接" else "继续传输", Modifier.weight(1f),
                                primary = true, enabled = available) { controller.action("resume", task.id) }
                        } else if (task.phase in setOf("transferring", "connecting", "verifying")) {
                            RemoteAction("暂停", Modifier.weight(1f), enabled = available) { controller.action("pause", task.id) }
                        }
                        RemoteAction("取消传输", Modifier.weight(1f), danger = true, enabled = available) { cancel = true }
                    }
                }
            }
        }
    }
    if (history) ReceiveHistorySheet { history = false }
    if (cancel && !task.terminal) RemoteConfirm("取消本次传输？",
        "将清除本次进度。想稍后接着传，可以返回并选择暂停。", "取消传输",
        { cancel = false }, danger = true) { controller.action("cancel", task.id) }
}
