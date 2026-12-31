package com.lsdlite.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.UiState
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.receive.ReceiveHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class PrefPage(val title: String) {
    ROOT("设置"), RULES("免确认设置"), STORAGE("接收与保存"), DEVICE("本机与蓝牙"), TOOLS("应用与数据"),
}

@Composable
internal fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val c = Ferry.colors
    Text(title, color = c.text2, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 8.dp))
    val shape = RoundedCornerShape(18.dp)
    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(shape)
        .background(c.surface).border(1.dp, c.border, shape), content = content)
}

/** Hit area includes the gutters. Only the group clips the first and last row. */
@Composable
internal fun SettingsLink(icon: ImageVector, title: String, hint: String, value: String = "",
                          last: Boolean = false, click: () -> Unit) {
    val c = Ferry.colors
    val input = remember { MutableInteractionSource() }
    val pressed by input.collectIsPressedAsState()
    val hover by input.collectIsHoveredAsState()
    val focus by input.collectIsFocusedAsState()
    val color = when {
        pressed -> c.text.copy(alpha = if (c.isDark) .13f else .09f)
        hover || focus -> c.text.copy(alpha = if (c.isDark) .09f else .045f)
        else -> Color.Transparent
    }
    Column(Modifier.fillMaxWidth().background(color)
        .clickable(input, indication = null, role = Role.Button, onClick = click)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 66.dp).padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val shape = RoundedCornerShape(11.dp)
            Box(Modifier.size(36.dp).background(c.accentSoft, shape)
                .then(if (focus) Modifier.border(2.dp, c.accent, shape) else Modifier), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = c.onAccentSoft, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.text)
                if (hint.isNotEmpty()) Text(hint, fontSize = 12.sp, lineHeight = 17.sp, color = c.text2)
            }
            if (value.isNotBlank()) Text(value, fontSize = 12.sp, color = c.text2)
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = c.text2, modifier = Modifier.size(17.dp))
        }
        if (!last) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = c.border)
    }
}

private val lines = listOf("lan" to "局域网", "bt" to "蓝牙", "cloud" to "Cloudflare 直连", "emqx" to "EMQX 直连")

private fun UiState.receives(line: String, store: SettingsStore) = when (line) {
    "lan" -> autoAccept
    "bt" -> store.bluetoothAccept
    else -> remote.targets.filter { it.line == line }.let { peers ->
        peers.isNotEmpty() && !remoteLocal.askFolder &&
            peers.all { it.key in remoteLocal.receiveKeys.orEmpty() }
    }
}

@Composable
internal fun SettingsHome(state: UiState, sub: (PrefPage) -> Unit, queue: () -> Unit,
                          remote: () -> Unit, pair: () -> Unit, meter: () -> Unit, theme: () -> Unit, about: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { SettingsStore(ctx) }
    val send = lines.count { prefs.directSend(it.first) }
    val receive = lines.count { state.receives(it.first, prefs) }
    SettingsGroup("收发与保存") {
        SettingsLink(Icons.Outlined.Bolt, "免确认设置", "直接发送 $send/4 · 自动接收 $receive/4") { sub(PrefPage.RULES) }
        SettingsLink(Icons.Outlined.Folder, "接收与保存", "保存位置、接收历史保留数量") { sub(PrefPage.STORAGE) }
        SettingsLink(Icons.Outlined.Schedule, "待发送", "管理待发任务和上线自动发送", "${state.outbox.jobs.size} 项", true, queue)
    }
    SettingsGroup("设备与连接") {
        SettingsLink(Icons.Outlined.Public, "远程互传", "国内线路、国外线路、个人自建", click = remote)
        SettingsLink(Icons.Outlined.Devices, "绑定设备", "分线路配对、改名和移除设备",
            "${state.remote.targets.size} 个绑定", click = pair)
        SettingsLink(Icons.Outlined.PieChart, "线路用量与限制",
            state.remote.monthlyLimits, click = meter)
        SettingsLink(Icons.Outlined.Wifi, "本机与蓝牙", "设备名称、局域网接收和蓝牙状态", last = true) { sub(PrefPage.DEVICE) }
    }
    SettingsGroup("偏好") {
        SettingsLink(Icons.Outlined.Brightness6, "外观", "切换浅色和深色", if (Ferry.colors.isDark) "深色" else "浅色", click = theme)
        SettingsLink(Icons.Outlined.Settings, "应用与数据", "系统集成、数据迁移") { sub(PrefPage.TOOLS) }
        SettingsLink(Icons.Outlined.Info, "关于 Ferry", "版本信息与更新记录", last = true, click = about)
    }
}

@Composable
internal fun PermissionChoices(state: UiState, lan: (Boolean) -> Unit, remote: (String, Boolean) -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { SettingsStore(ctx) }
    var bt by remember { mutableStateOf(prefs.bluetoothAccept) }
    val c = Ferry.colors
    val choices = lines.map { if (it.first == "cloud" && state.remote.personal) "cloud" to "个人自建直连" else it }
    val send = remember { mutableStateMapOf(*lines.map { it.first to prefs.directSend(it.first) }.toTypedArray()) }
    var confirming by remember { mutableStateOf<String?>(null) }
    fun change(line: String, value: Boolean) {
        when (line) {
            "lan" -> lan(value)
            "bt" -> { prefs.bluetoothAccept = value; bt = value }
            else -> remote(line, value)
        }
    }
    SettingsGroup("按线路设置") {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp)) {
            Text("传输方式", Modifier.weight(1f), color = c.text2, fontSize = 12.sp)
            for (title in listOf("直接发送", "自动接收")) {
                Box(Modifier.width(68.dp), contentAlignment = Alignment.Center) { Text(title, fontSize = 12.sp, color = c.text2) }
            }
        }
        for ((id, label) in choices) {
            val available = id == "lan" || id == "bt" || state.remote.targets.any { it.line == id }
            HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = c.border)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(label, color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    if (!available) Text("尚未绑定", color = c.text2, fontSize = 11.sp)
                }
                Box(Modifier.width(68.dp).semantics { contentDescription = "$label 直接发送" }, contentAlignment = Alignment.Center) {
                    FerrySwitch(send[id] == true, { prefs.setDirectSend(id, it); send[id] = it })
                }
                Box(Modifier.width(68.dp).semantics { contentDescription = "$label 自动接收" }, contentAlignment = Alignment.Center) {
                    FerrySwitch(if (id == "bt") bt else state.receives(id, prefs),
                        { if (it) confirming = id else change(id,false) }, available)
                }
            }
        }
    }
    Text("直接发送仅跳过选定设备后的确认。中转和计费网络仍按各自授权执行。远程自动接收仅限当前绑定的设备。实时消息沿用实时设置。",
        color = c.text2, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(20.dp))
    confirming?.let { id ->
        val name = choices.first { it.first == id }.second
        RemoteConfirm("允许$name 自动接收？", when (id) {
            "lan" -> "同一网络的设备可直接保存文件到你的接收目录。请仅在可信网络开启。"
            "bt" -> "已连接的蓝牙设备发来文件时，将直接保存。"
            else -> "当前已绑定的这条线路将直接保存文件。每次询问目录会关闭。"
        }, "允许", { confirming = null }) { change(id, true) }
    }
}

@Composable
internal fun HistoryLimitField() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var limit by remember { mutableIntStateOf(ReceiveHistory.limit(ctx)) }
    var draft by remember { mutableStateOf(limit.toString()) }
    var open by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    SettingsLink(Icons.Outlined.History, "接收历史", "超出条数时只移除最早的记录，保留文件", "$limit 条", true) {
        draft = limit.toString()
        open = true
    }
    if (open) {
        val n = draft.toIntOrNull()?.takeIf { it in 1..ReceiveHistory.MAX_LIMIT }
        AlertDialog(onDismissRequest = { if (!saving) open = false }, title = { Text("保留多少条接收历史？") },
            text = { OutlinedTextField(draft, { draft = it.filter(Char::isDigit).take(5) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = n == null,
                label = { Text("保留条数") }, supportingText = { Text("可填 1 到 5000。保存后立即移除超出数量的旧记录，文件保留。") }) },
            dismissButton = { TextButton({ open = false }, enabled = !saving) { Text("取消") } },
            confirmButton = { TextButton({
                val count = n ?: return@TextButton
                saving = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { runCatching { ReceiveHistory.setLimit(ctx, count) }.isSuccess }
                    if (ok) { limit = count; open = false }
                    else Toast.makeText(ctx,"历史设置保存失败，请重试", Toast.LENGTH_SHORT).show()
                    saving = false
                }
            }, enabled = n != null && !saving) { Text("保存") } })
    }
}
