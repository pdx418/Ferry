package com.lsdlite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.MainViewModel
import com.lsdlite.Outgoing
import com.lsdlite.Recipient
import com.lsdlite.UiState
import com.lsdlite.batchCandidates
import com.lsdlite.model.PickedFile
import com.lsdlite.model.MessageSource
import com.lsdlite.recipients
import com.lsdlite.realtime.PrivateText

@Composable
internal fun OutgoingSheet(
    vm: MainViewModel, state: UiState, files: List<PickedFile>, text: String = "", image: Boolean = false,
    onSaved: () -> Unit, onDismiss: () -> Unit,
    source: MessageSource = MessageSource.REALTIME,
) {
    val restricted = PrivateText.detected(text) || files.any { PrivateText.detected(it.clipboardText.orEmpty()) }
    val draft = !restricted && (files.isNotEmpty() || text.isNotBlank())
    FerrySheet(onDismiss, maxFraction = .5f) {
        OutgoingContent(state, draft, restricted, onDismiss, vm::retryFailed, vm::stopRetryBatch,
            { vm.sendQueued(it) }, vm::revoke, vm::setAutomatic) { to ->
            vm.enqueue(to, files, text, image, onSaved, source)
        }
    }
}

@Composable
internal fun OutgoingContent(
    state: UiState, draft: Boolean, restricted: Boolean, onDismiss: () -> Unit,
    retry: (List<Outgoing>) -> Unit, stop: () -> Unit, send: (Outgoing) -> Unit,
    revoke: (Outgoing) -> Unit, auto: (Recipient, Boolean) -> Unit, enqueue: (Recipient) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { com.lsdlite.prefs.SettingsStore(context) }
    fun Recipient.label() = prefs.peerLabel(key).ifBlank { name }
    val box = state.outbox
    val c = Ferry.colors
    var choosing by remember(draft) { mutableStateOf(draft && box.jobs.isEmpty()) }
    val peers = (state.recipients() + box.jobs.map { it.to } + box.automatic).distinctBy { it.key }
        .filter { !it.remote || state.remote.find(it.key) != null }
    var cancel by remember { mutableStateOf<Outgoing?>(null) }
    var confirmBatch by remember { mutableStateOf<List<Outgoing>?>(null) }
    val candidates = remember(box.jobs, state.remote.tasks, state.remote.peers, state.remoteLocal.ready, state.outgoingId) {
        box.batchCandidates(state.remote).filter { it.id != state.outgoingId && (!it.to.remote || state.remoteLocal.ready) }
    }
    Column(Modifier.fillMaxWidth()) {
        SheetHeader(if (choosing) "选择原设备" else "待发送 · ${box.jobs.size}",
            if (choosing) "保留本机副本，发送成功或撤销后移除" else "默认上线提醒，失败后只手动重试", onDismiss)
        LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (restricted) item { RemoteHint(PrivateText.QUEUE_HINT, true) }
            if (draft) item {
                PillButton(if (choosing) "查看待发送" else "＋ 加入当前内容", { choosing = !choosing })
            }
            if (!choosing) {
                if (box.jobs.isEmpty()) item { Text("选择文件或输入消息后，可以在这里暂存。", color = c.text2) }
                if (state.approvedRetryIds.isNotEmpty()) item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        RemoteHint("还有 ${state.approvedRetryIds.size} 项等候重试，原设备上线后依次发送。")
                        RemoteAction("停止后续重试", Modifier.fillMaxWidth(), onClick = stop)
                    }
                } else if (candidates.isNotEmpty()) item {
                    RemoteAction("批量重试失败项 · ${candidates.size}", Modifier.fillMaxWidth(), primary = true) {
                        confirmBatch = candidates
                    }
                }
                items(box.jobs, key = { it.id }) { job ->
                    val unbound = job.to.remote && state.remoteLocal.ready && state.remote.find(job.to.key) == null
                    val online = !unbound && job.to.key in state.readyKeys
                    val sending = job.id == state.outgoingId || (job.remoteId.isNotBlank() && job.error.isBlank())
                    val scheduled = job.id in state.approvedRetryIds
                    FerryCard {
                        Text(job.label, maxLines = 3, color = c.text)
                        Text("${job.to.label()} · ${job.to.channel} · " + when {
                            unbound -> "原设备已解绑"
                            sending -> "正在传输 · 进度见传文件页"
                            scheduled -> if (online) "已确认重试 · 正在排队" else "已确认重试 · 等待原设备"
                            online -> "已上线"
                            else -> "等待上线"
                        }, color = c.text2, fontSize = 13.sp)
                        if (!sending && job.error.isNotEmpty()) Text(job.error, color = c.text2, maxLines = 2, fontSize = 13.sp)
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!unbound && !sending && !scheduled && !job.restricted) PillButton(if (job.error.isBlank()) "确认发送" else "重试",
                                { send(job) }, enabled = !state.busy && online)
                            PillButton("撤销", { cancel = job }, enabled = !state.busy, style = PillStyle.Neutral)
                        }
                    }
                }
                item { Text("按设备设置上线自动发送", color = c.text2, fontSize = 13.sp) }
            }
            if (peers.isEmpty()) item { Text("请先连接一次电脑，或在系统里配对蓝牙。", color = c.text2) }
            items(peers, key = { it.key }) { to ->
                FerryCard {
                    Text("${to.label()} · ${to.channel}", color = c.text)
                    Text((when {
                        to.remote -> "已绑定 · " + to.key.substringAfter(':').substringBefore(':').takeLast(8)
                        to.bt -> to.key.removePrefix("bt:")
                        else -> "${to.ip} · ${to.key.takeLast(8)}"
                    }) +
                        if (box.auto(to)) " · 已开启自动发送" else "", color = c.text2, fontSize = 12.sp)
                    if (choosing) {
                        PillButton(if (box.auto(to)) "加入后上线自动发送" else "加入待发送", {
                            enqueue(to)
                        }, enabled = !state.busy)
                    } else if (to.canAuto) {
                        Switch(checked = box.auto(to), onCheckedChange = { auto(to, it) }, enabled = !state.busy)
                    } else Text("此连接仅支持手动发送", color = c.text2, fontSize = 12.sp)
                }
            }
        }
    }
    cancel?.let { job ->
        RemoteConfirm("撤销待发送？", "将移除本次任务和专用副本，原文件会保留。", "撤销任务", { cancel = null },
            danger = true) { revoke(job) }
    }
    confirmBatch?.let { jobs ->
        val targets = jobs.groupBy { it.to.key }.values.joinToString("\n") { items ->
            val to = items.first().to
            val identity = if (to.remote) to.key.substringAfter(':').substringBefore(':').takeLast(8) else to.key.takeLast(8)
            "「${PrivateText.display(to.label(), "已连接设备")}」· ${to.channel} · ${identity} · ${items.size} 项"
        }
        RemoteConfirm("重试 ${jobs.size} 项失败任务？",
            "已有传输结束后依次重试，离线时等待原设备上线。状态变化或需要单独确认的任务会跳过。" +
                "本次确认不会开启自动发送。\n\n" + targets,
            "确认重试", { confirmBatch = null }) { retry(jobs) }
    }
}
