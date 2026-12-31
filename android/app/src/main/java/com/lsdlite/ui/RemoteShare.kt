package com.lsdlite.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lsdlite.UiState
import com.lsdlite.model.PickedFile
import com.lsdlite.picker.FileCollector
import com.lsdlite.remote.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RemoteShare(state: UiState, controller: RemoteController, localShare: () -> Unit) {
    val service = state.remote
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ttl by remember { mutableIntStateOf(3600) }
    var times by remember { mutableIntStateOf(1) }
    var pin by remember { mutableStateOf(true) }
    var sending by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    val selected = state.files.filter { it.clipboardText == null }
    var chosen by remember { mutableStateOf<PickedFile?>(selected.singleOrNull()) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { FileCollector.fromSingle(context, uri) }.getOrNull() }
            if (file != null) { chosen = file; feedback = "" } else feedback = "无法读取所选文件，请重试。"
        }
    }
    FerryCard(padding = 4.dp) {
        RemoteRow(Icons.Outlined.Wifi, "局域网与临时热点", if (selected.isNotEmpty()) "分享已选的 " + selected.size + " 个文件"
            else "选择文件后可面对面分享", onTap = localShare)
    }
    if (!service.deployed || !state.remoteLocal.ready || service.emqxOnly) {
        RemoteHint("远程临时链接需要 Cloudflare。请在「设置 → 远程互传」配置，同一局域网仍可用上方的网页分享。")
        return
    }
    ProtectRemoteSecrets()
    var creating by remember { mutableStateOf(service.links.none { !it.terminal }) }
    val sorted = service.links.sortedWith(compareBy<RemoteLink> { it.terminal }.thenByDescending { it.expires })
    if (!service.enabled) {
        RemoteHint("远程互传已暂停。仍可撤销现有分享，在「设置 → 远程互传」重新开启后才能创建和下载。")
    } else if (!service.cloudAvailable) {
        RemoteHint("正在等待 Cloudflare 连接，连上后才能创建和下载。仍可撤销已有分享。")
    } else if (!creating) RemoteAction("新建临时链接", Modifier.fillMaxWidth()) { creating = true; feedback = "" }
    if (creating && service.enabled) {
        RemoteGroup("远程临时链接") {
            val file = chosen
            if (file != null) FileRow(file.displayName, if (file.size < 0) "准备时核对大小" else humanSize(file.size), null)
            if (selected.size > 1 && file == null) {
                SmallText("每个链接只分享一个文件，请从待发中选择。")
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(selected.size) { index ->
                        val candidate = selected[index]
                        RemoteAction(candidate.relativeName, Modifier.fillMaxWidth(), enabled = !sending) { chosen = candidate }
                    }
                }
            }
            RemoteAction(if (file == null) "选择分享文件" else "更换分享文件", Modifier.fillMaxWidth(), enabled = !sending) {
                if (file != null && selected.size > 1) chosen = null else picker.launch(arrayOf("*/*"))
            }
            SmallText("链接有效期")
            RemoteSegments(listOf(900 to "15 分钟", 3600 to "1 小时", 86400 to "24 小时"), ttl) { if (!sending) ttl = it }
            SmallText("允许下载")
            RemoteSegments(listOf(1 to "1 次", 3 to "3 次", 10 to "10 次"), times) { if (!sending) times = it }
            RemoteToggle("生成取件码", "建议将取件码与链接分开发送。", pin, !sending) { pin = it }
            RemoteAction(if (sending) "正在准备文件…" else "生成临时链接", Modifier.fillMaxWidth(),
                primary = true, enabled = file != null && !sending && !state.busy && service.cloudAvailable) {
                if (file != null) {
                    sending = true
                    feedback = ""
                    scope.launch {
                        try {
                            controller.share(file, ttl, times, pin)
                            creating = false
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            feedback = e.remoteHint("创建失败，请核对网络和文件后重试")
                        } finally { sending = false }
                    }
                }
            }
        }
    }
    if (feedback.isNotEmpty()) RemoteHint(feedback, true)
    if (sending && state.remoteLocal.preparing.isNotBlank()) {
        RemoteHint(state.remoteLocal.preparing)
        RemoteAction("取消准备", danger = true, onClick = controller::cancelPreparation)
    }
    if (service.active) RemoteHint("请保持发送设备在线。文件保留在本机，对方只能下载本次分享的文件。无法直连且未允许中转时，下载会暂停。")
    var shown by remember { mutableIntStateOf(8) }
    sorted.take(shown).forEach { link ->
        key(link.id) { LinkCard(link, service, controller) { creating = true } }
    }
    if (sorted.size > shown) RemoteAction("查看更多链接") { shown += 8 }
}

@Composable
private fun LinkCard(link: RemoteLink, service: RemoteState, controller: RemoteController, recreate: () -> Unit) {
    val context = LocalContext.current
    val now = nowUntil(link.expires)
    val active = service.cloudAvailable
    val ready = active && link.available(now, service.domain)
    var confirm by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    val label = when {
        link.state == "revoked" -> "分享已撤销"
        link.expires <= now || link.state == "expired" -> "链接已过期"
        link.state == "empty" && link.retainSource -> "为最后一次下载保留进度"
        link.state == "empty" -> "已达到下载次数"
        link.state == "failed" -> "链接创建失败"
        !active -> "分享已暂停"
        link.state == "downloading" -> "正在下载"
        ready -> "可以下载"
        else -> "正在准备链接"
    }
    RemoteGroup(label) {
        FileRow(link.name, humanSize(link.size), null)
        if (link.error.isNotBlank()) RemoteHint(link.error, true)
        if (active && link.reason.isNotBlank() && !link.terminal) RoutePermission(link.id, link.reason, link.size - link.done, controller)
        if (link.state == "downloading" || link.done > 0L) {
            MeterBar((link.done.toDouble() / link.size.coerceAtLeast(1L)).toFloat())
            SmallText(remoteChannel(link.route) + " · " + humanSize(link.done) + " / " + humanSize(link.size))
        }
        if (ready) {
            SmallText(link.url.substringBefore('#') + " · 复制时包含完整密钥")
            SmallText("有效期剩余 " + remaining(link.expires - now) + " · 剩余 " + link.left + " / " + link.times + " 次")
            if (link.pin.isNotEmpty()) Text("取件码　" + link.pin, color = Ferry.colors.onAccentSoft, fontWeight = FontWeight.Bold)
            else SmallText("无需取件码")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemoteAction("复制完整链接", Modifier.weight(1f), primary = true) {
                    feedback = if (copySensitive(context, "Ferry 临时链接", link.url)) "已复制完整链接" else "复制失败"
                }
                if (link.pin.isNotEmpty()) RemoteAction("复制取件码", Modifier.weight(1f)) {
                    feedback = if (copySensitive(context, "Ferry 取件码", link.pin)) "已复制取件码" else "复制失败"
                }
            }
            RemoteAction("预览接收网页", Modifier.fillMaxWidth()) {
                if (!openSecureLink(context, link.url, service.domain)) feedback = "无法打开链接，请检查浏览器"
            }
        }
        if (feedback.isNotBlank()) SmallText(feedback)
        if (!link.terminal) RemoteAction("撤销分享", Modifier.fillMaxWidth(), danger = true) { confirm = true }
        else if (active) RemoteAction("重新创建", onClick = recreate)
    }
    if (confirm) RemoteConfirm("撤销这个链接？", "链接将失效，进行中的下载也会停止。已保存的文件会保留。",
        "撤销分享", { confirm = false }, danger = true) { controller.action("revoke", link.id) }
}
