package com.lsdlite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.LaptopWindows
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.UiState
import com.lsdlite.Recipient
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.model.PickedFile
import com.lsdlite.model.StagedFile

internal val SendTarget.line: String get() = when (this) {
    is SendTarget.Remote -> if (lan != null) "lan" else peer.line
    is SendTarget.Bt -> "bt"
    else -> "lan"
}

internal val SendTarget.recipient: Recipient get() = when (this) {
    is SendTarget.Remote -> peer.recipient
    is SendTarget.Bt -> Recipient(key, name)
    is SendTarget.Lan -> Recipient.lan(device)
    is SendTarget.Fav -> online?.let(Recipient::lan)
        ?: Recipient("wifi:" + fav.fingerprint, fav.label, fav.ip, fav.port)
}

internal val SendTarget.available get() = when (this) {
    is SendTarget.Remote -> online
    is SendTarget.Bt -> connected
    is SendTarget.Lan -> true
    is SendTarget.Fav -> online != null
}

internal fun SendTarget.label(store: SettingsStore) = when (this) {
    is SendTarget.Fav -> fav.label
    is SendTarget.Lan -> device.alias
    else -> store.peerLabel(key).ifBlank { recipient.name }
}

internal data class FileSendRequest(val target: SendTarget, val files: List<PickedFile>, val staged: StagedFile? = null)

@Composable
internal fun RemoteSendDialog(
    target: SendTarget, label: String, files: List<PickedFile>, busy: Boolean, dismiss: () -> Unit, submit: (Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss, containerColor = Ferry.colors.surface, shape = RoundedCornerShape(24.dp),
        title = { Text("发送到「" + label + "」", fontWeight = FontWeight.Bold, fontSize = 17.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                files.firstOrNull()?.let { first ->
                    FileRow(first.displayName, "共 " + files.size + " 项 · " + humanSize(files.sumOf { it.size.coerceAtLeast(0L) }), null)
                }
                if (target is SendTarget.Remote) SmallText("设备标识 · " + target.peer.id.takeLast(8))
                RemoteHint(when {
                    !target.available -> "设备暂时离线，可先保留本机副本。"
                    target is SendTarget.Remote && target.lan == null -> "本次使用${target.route}。移动数据和加密中转仍受用量与授权限制。"
                    target is SendTarget.Bt -> "本次使用蓝牙发送。"
                    else -> "本次使用局域网发送。"
                })
            }
        },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (target.available) RemoteAction("确认发送", Modifier.fillMaxWidth(), primary = true,
                    enabled = !busy && files.isNotEmpty()) { submit(false) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteAction("加入待发送", Modifier.weight(1.6f), primary = !target.available,
                        enabled = !busy && files.isNotEmpty() && target.recipient.key.substringAfter(':').isNotBlank()) { submit(true) }
                    RemoteAction("取消", Modifier.weight(1f), onClick = dismiss)
                }
            }
        },
    )
}

@Composable
internal fun StagedDestination(
    item: StagedFile, state: UiState, dismiss: () -> Unit, send: (SendTarget) -> Unit,
) {
    val store = SettingsStore(androidx.compose.ui.platform.LocalContext.current)
    val targets = buildTargets(state).filterNot { it is SendTarget.Bt && !it.connected }
    FerrySheet(dismiss) {
        SheetHeader("选择发送设备", item.displayName, dismiss)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp)) {
            if (targets.isEmpty()) RemoteHint("请先连接电脑，或在「设置 → 绑定设备」配对。也可以将文件带到传文件页暂存。")
            targets.forEach { target ->
                val icon = when (target) {
                    is SendTarget.Remote -> Icons.Outlined.Public
                    is SendTarget.Bt -> Icons.Outlined.Bluetooth
                    else -> Icons.Outlined.LaptopWindows
                }
                val (_, description) = when (target) {
                    is SendTarget.Remote -> target.peer.displayName to target.route
                    is SendTarget.Lan -> target.device.alias to "局域网 · " + target.device.ip
                    is SendTarget.Fav -> target.fav.label to target.fav.address
                    is SendTarget.Bt -> target.name to "蓝牙"
                }
                RemoteRow(icon, target.label(store), description, enabled = !state.busy) { send(target) }
            }
        }
    }
}
