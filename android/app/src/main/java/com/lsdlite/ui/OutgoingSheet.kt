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
import com.lsdlite.UiState
import com.lsdlite.model.PickedFile
import com.lsdlite.recipients

@Composable
internal fun OutgoingSheet(
    vm: MainViewModel, state: UiState, files: List<PickedFile>, text: String = "", image: Boolean = false,
    onSaved: () -> Unit, onDismiss: () -> Unit,
) {
    val box = state.outbox
    val c = Ferry.colors
    val draft = files.isNotEmpty() || text.isNotBlank()
    var choosing by remember { mutableStateOf(draft && box.jobs.isEmpty()) }
    val peers = (state.recipients() + box.jobs.map { it.to } + box.automatic).distinctBy { it.key }
    FerrySheet(onDismiss) {
        SheetHeader(if (choosing) "选择原设备" else "待发送 · ${box.jobs.size}",
            if (choosing) "保留本机副本，发送成功或撤销后移除" else "默认上线提醒，失败后只手动重试", onDismiss)
        LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (draft) item {
                PillButton(if (choosing) "查看待发送" else "＋ 加入当前内容", { choosing = !choosing })
            }
            if (!choosing) {
                if (box.jobs.isEmpty()) item { Text("选择文件或输入消息后，可以在这里暂存。", color = c.text2) }
                items(box.jobs, key = { it.id }) { job ->
                    val online = job.to.key in state.readyKeys
                    val sending = job.id == state.outgoingId
                    FerryCard {
                        Text(job.label, maxLines = 3, color = c.text)
                        Text("${job.to.name} · ${job.to.channel} · " + when {
                            sending -> "正在发送"
                            online -> "已上线"
                            else -> "等待上线"
                        }, color = c.text2, fontSize = 13.sp)
                        if (!sending && job.error.isNotEmpty()) Text(job.error, color = c.text2, maxLines = 2, fontSize = 13.sp)
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PillButton(if (job.error.isBlank()) "确认发送" else "重试全部失败项",
                                { vm.sendQueued(job) }, enabled = !state.busy && online)
                            PillButton("撤销", { vm.revoke(job) }, enabled = !state.busy, style = PillStyle.Neutral)
                        }
                    }
                }
                item { Text("按设备设置上线自动发送", color = c.text2, fontSize = 13.sp) }
            }
            if (peers.isEmpty()) item { Text("请先连接一次电脑，或在系统里配对蓝牙。", color = c.text2) }
            items(peers, key = { it.key }) { to ->
                FerryCard {
                    Text("${to.name} · ${to.channel}", color = c.text)
                    Text((if (to.bt) to.key.removePrefix("bt:") else "${to.ip} · ${to.key.takeLast(8)}") +
                        if (box.auto(to)) " · 已开启自动发送" else "", color = c.text2, fontSize = 12.sp)
                    if (choosing) {
                        PillButton(if (box.auto(to)) "加入后上线自动发送" else "加入待发送", {
                            vm.enqueue(to, files, text, image, onSaved)
                        }, enabled = !state.busy)
                    } else if (to.canAuto) {
                        Switch(checked = box.auto(to), onCheckedChange = { vm.setAutomatic(to, it) }, enabled = !state.busy)
                    } else Text("此连接仅支持手动发送", color = c.text2, fontSize = 12.sp)
                }
            }
        }
    }
}
