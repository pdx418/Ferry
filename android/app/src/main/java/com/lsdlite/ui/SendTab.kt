package com.lsdlite.ui

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.LaptopWindows
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.WifiFind
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.MainViewModel
import com.lsdlite.UiState
import com.lsdlite.bt.BtTransfer
import com.lsdlite.model.Device
import com.lsdlite.model.Favorite
import com.lsdlite.model.PickedFile
import com.lsdlite.remote.RemotePeer

/** 设备列表里的一行目标：常用电脑 / 局域网发现的电脑 / 蓝牙配对的电脑。 */
sealed interface SendTarget {
    val key: String

    /** 记住的常用电脑。[online] 非空表示这次扫描也发现了它。 */
    data class Fav(val fav: Favorite, val online: Device?) : SendTarget {
        override val key get() = "fav:" + fav.address
    }

    data class Lan(val device: Device) : SendTarget {
        override val key get() = "lan:" + device.key
    }

    data class Remote(val peer: RemotePeer, val connected: Boolean, val lan: Device? = null) : SendTarget {
        override val key get() = peer.key
        val online get() = connected || lan != null
        val route get() = when {
            lan != null -> "局域网"
            peer.line.isNotBlank() -> peer.channel
            connected -> "远程互传"
            else -> "离线"
        }
    }

    data class Bt(val name: String, val address: String, val connected: Boolean) : SendTarget {
        override val key get() = "bt:" + address.ifBlank { name }
    }
}

/** 把常用电脑、发现的电脑、蓝牙电脑合成一张列表；在线的排前面，同一台不重复出现。 */
fun buildTargets(state: UiState): List<SendTarget> {
    val out = ArrayList<SendTarget>()
    val claimed = HashSet<String>()
    val peers = state.remote.targets.map { peer ->
        val local = if (peer.line.isEmpty()) state.devices.firstOrNull(peer::matches) else null
        if (local != null) claimed += local.key
        SendTarget.Remote(peer, state.remote.ready(peer), local)
    }
    // 1. 蓝牙已连上的那台（能立刻发）
    val link = state.btLink
    if (link.connected) {
        out += SendTarget.Bt(link.peerName.ifBlank { "蓝牙电脑" }, link.peerAddress, connected = true)
    }
    // 2. 在线的常用电脑
    val favs = state.favorites.filterNot { fav ->
        peers.any { it.lan != null && fav.matches(it.lan) }
    }.map { fav ->
        val dev = state.devices.firstOrNull(fav::matches)
        if (dev != null) claimed += dev.key
        SendTarget.Fav(fav, dev)
    }
    out += favs.filter { it.online != null }
    // 3. 新发现、还没记住的
    out += state.devices.filter { it.key !in claimed }.map { SendTarget.Lan(it) }
    out += peers.filter { it.online }
    out += peers.filterNot { it.online }
    // 4. 离线的常用电脑（点了会先握手再发）
    out += favs.filter { it.online == null }
    // 5. 已配对但没连上的蓝牙电脑
    if (link.supported) {
        out += link.pairedComputers
            .filterNot { link.connected && it.name == link.peerName }
            .map { SendTarget.Bt(it.name, it.address, connected = false) }
    }
    return out
}

// ======================================================================
// 「传文件」Tab
// ======================================================================

@Composable
fun SendTab(
    state: UiState,
    manualIpOpen: Boolean,
    onToggleManualIp: () -> Unit,
    onConnectIp: (String) -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onSendText: () -> Unit,
    onRemoveFile: (PickedFile) -> Unit,
    onClearFiles: () -> Unit,
    onShowAll: () -> Unit,
    onRescan: () -> Unit,
    onTarget: (SendTarget) -> Unit,
    onLongPressTarget: (SendTarget) -> Unit,
    onCancelLan: () -> Unit,
    onDismissLan: () -> Unit,
    onCancelBt: () -> Unit,
    onDismissBt: () -> Unit,
    onForgetOffline: () -> Unit,
    onWebShare: () -> Unit = {},
    remoteTasks: @Composable () -> Unit = {},
    receipts: @Composable () -> Unit = {},
    targetName: (SendTarget) -> String = { it.recipient.name },
) {
    var showOutbox by remember { mutableStateOf(false) }
    if (showOutbox) {
        val vm: com.lsdlite.MainViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
        OutgoingSheet(vm, state, state.files, onSaved = {
            showOutbox = false
            if (vm.state.value.files == state.files) onClearFiles()
        }, onDismiss = { showOutbox = false })
    }
    var showHistory by remember { mutableStateOf(false) }
    if (showHistory) ReceiveHistorySheet { showHistory = false }
    val targets = buildTargets(state)
    val btSend = state.btTransfer?.takeIf { it.direction == BtTransfer.Direction.SEND }
    val sending = state.busy ||
        state.transfer?.let { !it.done && !it.failed } == true ||
        btSend?.let { !it.done && !it.failed } == true

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        remoteTasks()
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val waiting = state.outbox.jobs
            val label = if (waiting.any { it.error.isNotEmpty() }) "待发送 / 重试" else "待发送"
            PillButton("$label · ${waiting.size}", { showOutbox = true }, style = PillStyle.Neutral)
            PillButton("接收历史", { showHistory = true }, style = PillStyle.Neutral)
        }
        PendingCard(
            state = state,
            locked = sending,
            onPickFiles = onPickFiles,
            onPickFolder = onPickFolder,
            onSendText = onSendText,
            onWebShare = onWebShare,
            onRemove = onRemoveFile,
            onClear = onClearFiles,
            onShowAll = onShowAll,
        )

        // ---- 实时进度（发送时插入到待发区和设备列表之间）----
        AnimatedVisibility(
            visible = state.transfer != null || btSend != null,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            val lan = state.transfer
            if (lan != null) {
                ProgressCard(
                    key = lan.targetAlias + lan.total + lan.fileCount,
                    target = lan.targetAlias,
                    count = lan.fileCount,
                    summary = lan.summary,
                    currentName = lan.fileName,
                    sent = lan.sent,
                    total = lan.total,
                    fraction = lan.fraction,
                    phase = lan.phase,
                    channel = "局域网直连",
                    done = lan.done,
                    failed = lan.failed,
                    cancelled = lan.phase == MainViewModel.CANCELLED,
                    onCancel = onCancelLan,
                    onDismiss = onDismissLan,
                )
            } else if (btSend != null) {
                ProgressCard(
                    key = btSend.peerAlias + btSend.total + btSend.fileCount,
                    target = btSend.peerAlias,
                    count = btSend.fileCount,
                    currentName = btSend.current?.name.orEmpty(),
                    sent = btSend.transferred,
                    total = btSend.total,
                    fraction = btSend.fraction,
                    phase = btSend.phase,
                    channel = "蓝牙通道",
                    done = btSend.done,
                    failed = btSend.failed,
                    cancelled = btSend.phase == "已取消",
                    onCancel = onCancelBt,
                    onDismiss = onDismissBt,
                )
            }
        }

        // ---- 附近电脑 ----
        Column {
            SectionHeader(title = "我的设备", count = targets.size.takeIf { it > 0 }) {
                PillButton(
                    "IP",
                    onToggleManualIp,
                    style = if (manualIpOpen) PillStyle.Soft else PillStyle.Neutral,
                    icon = Icons.Outlined.Add,
                    height = 32.dp,
                )
                ScanButton(scanning = state.scanning, onClick = onRescan)
            }
            AnimatedVisibility(
                visible = manualIpOpen,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                ManualIpBar(enabled = !state.busy, onConnect = onConnectIp)
            }
            Spacer(Modifier.height(8.dp))

            if (targets.isEmpty()) {
                EmptyDevices(scanning = state.scanning)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    targets.forEach { t ->
                        DeviceCard(
                            target = t,
                            display = targetName(t),
                            hasFiles = state.files.isNotEmpty(),
                            btEnabled = state.btLink.enabled,
                            btAdapterOn = state.btLink.adapterOn,
                            enabled = !sending && !state.collecting,
                            onClick = { onTarget(t) },
                            onLongClick = if (t is SendTarget.Remote) null else ({ onLongPressTarget(t) }),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "长按局域网设备可记为常用或改名",
                        color = Ferry.colors.text3,
                        fontSize = 11.5.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (targets.any { it is SendTarget.Fav && it.online == null }) {
                        Text(
                            "清掉离线常用",
                            color = Ferry.colors.text2,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(enabled = !state.busy, onClick = onForgetOffline)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        receipts()
    }
}

// ---------------------------------------------------------------- 待发内容卡片

@Composable
private fun PendingCard(
    state: UiState,
    locked: Boolean,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onSendText: () -> Unit,
    onWebShare: () -> Unit,
    onRemove: (PickedFile) -> Unit,
    onClear: () -> Unit,
    onShowAll: () -> Unit,
) {
    val c = Ferry.colors
    val files = state.files
    val actionsEnabled = !locked && !state.collecting
    FerryCard(modifier = Modifier.animateContentSize(tween(220))) {
        if (files.isEmpty()) {
            Text("选择要发送的内容", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(3.dp))
            Text(
                if (state.collecting) "正在读取文件夹…" else "选好内容，再选设备或创建分享链接",
                color = c.text3,
                fontSize = 12.5.sp,
            )
            Spacer(Modifier.height(14.dp))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "已选 " + files.size + " 项内容",
                        color = c.text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                    Text(
                        if (state.collecting) "正在读取文件夹…" else "共 " + humanSize(state.totalBytes),
                        color = c.text3,
                        fontSize = 12.sp,
                        maxLines = 1,
                    )
                }
                PillButton("清空", onClear, style = PillStyle.Neutral, enabled = !locked)
            }
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                files.take(3).forEach { f ->
                    val clip = f.clipboardText
                    if (clip != null) {
                        ClipboardQueueRow(
                            text = clip,
                            onDelete = if (locked) null else ({ onRemove(f) }),
                        )
                    } else {
                        FileRow(
                            name = f.displayName,
                            subtitle = fileSubtitle(f),
                            onDelete = if (locked) null else ({ onRemove(f) }),
                        )
                    }
                }
            }
            if (files.size > 3) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .dashedBorder(c.accent.copy(alpha = 0.45f), 14.dp)
                        .clickable(onClick = onShowAll),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "查看并管理全部 " + files.size + " 项内容",
                        color = c.accent,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(Icons.Outlined.ChevronRight, null, tint = c.accent, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionTile("选文件", Icons.AutoMirrored.Outlined.NoteAdd, primary = true, enabled = actionsEnabled, onClick = onPickFiles, modifier = Modifier.weight(1f))
                ActionTile("文件夹", Icons.Outlined.CreateNewFolder, primary = false, enabled = actionsEnabled, onClick = onPickFolder, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionTile("发文本", Icons.AutoMirrored.Outlined.Notes, primary = false, enabled = actionsEnabled, onClick = onSendText, modifier = Modifier.weight(1f))
                ActionTile("网页链接分享", Icons.Outlined.Link, primary = false, enabled = actionsEnabled, onClick = onWebShare, modifier = Modifier.weight(1f))
            }
        }
    }
}

fun fileSubtitle(f: PickedFile): String {
    val base = if (f.displayName.endsWith(".md", ignoreCase = true)) {
        "Markdown · " + humanSize(f.size)
    } else {
        humanSize(f.size)
    }
    return if (f.fromFolder != null || f.relativeName.contains('/')) {
        base + " · " + f.relativeName.substringBeforeLast('/', "")
    } else {
        base
    }
}

@Composable
internal fun ClipboardQueueRow(
    text: String,
    onDelete: (() -> Unit)?,
) {
    val c = Ferry.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.accentSoft)
            .border(1.dp, c.accent.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
            .padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Tag("剪贴板 · 对方直接弹窗", c.onAccentSoft, c.surface)
            }
            Spacer(Modifier.height(5.dp))
            Text(
                text.replace(Regex("\\s+"), " ").trim(),
                color = c.text,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onDelete != null) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.Delete, "移除", tint = c.danger, modifier = Modifier.size(20.dp))
            }
        } else {
            Spacer(Modifier.width(12.dp))
        }
    }
}

@Composable
fun AddMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onSendText: () -> Unit,
    onClipboard: () -> Unit = {},
) {
    val c = Ferry.colors
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(14.dp),
        containerColor = c.surface,
    ) {
        listOf(
            Triple("选文件", Icons.AutoMirrored.Outlined.NoteAdd, onPickFiles),
            Triple("文件夹", Icons.Outlined.CreateNewFolder, onPickFolder),
            Triple("发文本", Icons.AutoMirrored.Outlined.Notes, onSendText),
            Triple("剪贴板", Icons.Outlined.ContentPaste, onClipboard),
        ).forEach { (label, icon, action) ->
            DropdownMenuItem(
                text = { Text(label, color = c.text, fontSize = 14.sp) },
                leadingIcon = { Icon(icon, null, tint = c.accent, modifier = Modifier.size(20.dp)) },
                onClick = { onDismiss(); action() },
            )
        }
    }
}

@Composable
private fun ActionTile(
    label: String,
    icon: ImageVector,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Ferry.colors
    val bg = if (primary) c.accent else c.bg
    val fg = if (!primary) c.text else c.onAccent
    Row(
        modifier = modifier
            .heightIn(min = 58.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(bg)
            .then(if (primary) Modifier else Modifier.border(1.dp, c.border, RoundedCornerShape(15.dp)))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = if (primary) fg else c.accent, modifier = Modifier.size(21.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

// ---------------------------------------------------------------- 进度卡片

/** 用最近 3 秒的采样估算速率，不受「等待对方接受」那段空等的影响。 */
@Composable
private fun rememberSpeed(key: Any, bytes: Long): Long {
    var speed by remember(key) { mutableLongStateOf(0L) }
    val samples = remember(key) { ArrayDeque<Pair<Long, Long>>() }
    LaunchedEffect(key, bytes) {
        val now = SystemClock.elapsedRealtime()
        if (bytes == 0L) samples.clear()
        samples.addLast(now to bytes)
        while (samples.size > 2 && now - samples.first().first > 3000) samples.removeFirst()
        val (t0, b0) = samples.first()
        if (now - t0 >= 300) speed = (bytes - b0) * 1000 / (now - t0)
    }
    return speed
}

@Composable
private fun ProgressCard(
    key: Any,
    target: String,
    count: Int,
    summary: String = "已发送 $count 项至 $target",
    currentName: String,
    sent: Long,
    total: Long,
    fraction: Float,
    phase: String,
    channel: String,
    done: Boolean,
    failed: Boolean,
    cancelled: Boolean,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Ferry.colors
    val settled = done || failed
    val speed = rememberSpeed(key, sent)
    val animated by animateFloatAsState(fraction, tween(250), label = "progress")

    // 成功的卡片停留几秒后自动收起；失败/取消要用户看一眼再关。
    if (done && !failed) {
        LaunchedEffect(key) {
            kotlinx.coroutines.delay(4000)
            onDismiss()
        }
    }

    val barColor = when {
        cancelled -> c.text3
        failed -> c.danger
        else -> c.accent
    }
    FerryCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        cancelled -> "已取消发送"
                        failed -> "发送失败"
                        done -> summary
                        else -> "正在发送 $count 项至 $target"
                    },
                    color = c.text,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (settled) phase.takeIf { cancelled || failed }?.let { "$target · $it" } ?: channel
                    else currentName.ifBlank { phase },
                    color = c.text3,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            when {
                done && !failed -> Icon(Icons.Outlined.CheckCircle, null, tint = c.wifi, modifier = Modifier.size(28.dp))
                settled -> PillButton("好", onDismiss, style = PillStyle.Neutral)
                else -> Text(
                    (fraction * 100).toInt().toString() + "%",
                    color = c.accent,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
                .background(c.fill),
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(if (settled && !failed) 1f else animated.coerceIn(0f, 1f))
                    .clip(CircleShape)
                    .background(barColor),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (settled) humanSize(total) + " · " + channel
                else if (sent == 0L) phase + " · " + channel
                // 速率还没算出来（不足 300ms 采样）时先显示已发字节，别闪一个「0 B/s」。
                else if (speed <= 0L) humanSize(sent) + " / " + humanSize(total) + " · " + channel
                else humanSpeed(speed) + " · " + channel,
                color = c.text2,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!settled) {
                PillButton("取消", onCancel, style = PillStyle.Danger, height = 32.dp)
            } else if (failed && !cancelled) {
                Icon(Icons.Outlined.ErrorOutline, null, tint = c.danger, modifier = Modifier.size(20.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- 设备列表

@Composable
private fun ScanButton(scanning: Boolean, onClick: () -> Unit) {
    val c = Ferry.colors
    Row(
        Modifier
            .height(32.dp)
            .clip(CircleShape)
            .background(if (scanning) c.accentSoft else c.fill)
            .clickable(enabled = !scanning, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (scanning) {
            SpinningSyncIcon(c.onAccentSoft)
        } else {
            Icon(Icons.Outlined.Sync, null, tint = c.text2, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(4.dp))
        Text(
            if (scanning) "扫描中" else "扫描",
            color = if (scanning) c.onAccentSoft else c.text2,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * 只在扫描时才进入组合：InfiniteTransition 一旦存在就每帧都在跑，
 * 常驻在首页会让界面永远停不下来重绘（耗电）。
 */
@Composable
private fun SpinningSyncIcon(tint: Color) {
    val transition = rememberInfiniteTransition(label = "scan")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = -360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "scanAngle",
    )
    Icon(Icons.Outlined.Sync, null, tint = tint, modifier = Modifier.size(16.dp).rotate(angle))
}

@Composable
private fun ManualIpBar(enabled: Boolean, onConnect: (String) -> Unit) {
    val c = Ferry.colors
    var text by remember { mutableStateOf("") }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(c.surface)
            .border(1.dp, c.border, RoundedCornerShape(14.dp))
            .padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty()) {
                Text("电脑 IP，如 192.168.1.5", color = c.text3, fontSize = 14.sp, maxLines = 1)
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it.trim() },
                singleLine = true,
                enabled = enabled,
                textStyle = androidx.compose.ui.text.TextStyle(
                    color = c.text,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace,
                ),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { if (text.isNotBlank()) onConnect(text) }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        PillButton(
            "连接",
            { onConnect(text) },
            style = PillStyle.Accent,
            enabled = enabled && text.isNotBlank(),
            height = 36.dp,
        )
    }
}

@Composable
private fun EmptyDevices(scanning: Boolean) {
    val c = Ferry.colors
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .dashedBorder(c.text3.copy(alpha = 0.5f), 20.dp)
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (scanning) {
            CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.5.dp, color = c.accent)
        } else {
            Icon(Icons.Outlined.WifiFind, null, tint = c.text3, modifier = Modifier.size(30.dp))
        }
        Spacer(Modifier.height(10.dp))
        Text(
            if (scanning) "正在寻找附近的电脑…" else "还没发现电脑",
            color = c.text2,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "确认手机和电脑在同一 Wi-Fi、电脑上开着 Ferry；\n也可以点「+ IP」手动连接，或在「通道」里开启蓝牙。",
            color = c.text3,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceCard(
    target: SendTarget,
    display: String,
    hasFiles: Boolean,
    btEnabled: Boolean,
    btAdapterOn: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
) {
    val c = Ferry.colors
    val name = display
    val sub: String
    val isBt: Boolean
    val live: Boolean
    var star = false
    when (target) {
        is SendTarget.Remote -> {
            sub = when {
                target.lan != null -> "本地优先"
                target.connected -> "已绑定 · 在线"
                else -> "已绑定 · 离线"
            }
            isBt = false
            live = target.online
        }
        is SendTarget.Fav -> {
            sub = shortAddr(target.fav.ip, target.fav.port)
            isBt = false
            live = target.online != null
            star = true
        }
        is SendTarget.Lan -> {
            sub = shortAddr(target.device.ip, target.device.port)
            isBt = false
            live = true
        }
        is SendTarget.Bt -> {
            sub = when {
                target.connected -> "已连接 · 免 Wi-Fi"
                !btAdapterOn -> "系统蓝牙未开启"
                btEnabled -> "等待电脑连入"
                else -> "蓝牙通道未开启"
            }
            isBt = true
            live = target.connected
        }
    }
    val action = when {
        target is SendTarget.Remote && !target.online && hasFiles -> "待发送"
        target is SendTarget.Bt && !target.connected -> if (btEnabled && btAdapterOn) "等待" else "开启"
        hasFiles -> "发送"
        else -> "选文件"
    }
    val iconTint = when {
        !live -> c.text3
        isBt -> c.bt
        else -> c.wifi
    }
    val iconBg = when {
        !live -> c.fill
        isBt -> c.btSoft
        else -> c.wifiSoft
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .shadow1(c.isDark)
            .clip(RoundedCornerShape(18.dp))
            .background(c.surface)
            .border(1.dp, c.border, RoundedCornerShape(18.dp))
            .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(
            if (isBt) Icons.Outlined.Bluetooth else if (target is SendTarget.Remote) Icons.Outlined.Public else Icons.Outlined.LaptopWindows,
            tint = iconTint,
            bg = iconBg,
            size = 44.dp,
            corner = 14.dp,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    color = if (live) c.text else c.text2,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (star) {
                    Spacer(Modifier.width(6.dp))
                    Tag("常用", fg = c.onAccentSoft, bg = c.accentSoft)
                }
            }
            Spacer(Modifier.height(4.dp))
            FlowRow(verticalArrangement = Arrangement.spacedBy(3.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                when {
                    target is SendTarget.Remote -> Tag(target.route, if (live) c.onAccentSoft else c.text2,
                        if (live) c.accentSoft else c.fill)
                    isBt -> Tag("蓝牙配对", fg = if (live) c.bt else c.text3, bg = if (live) c.btSoft else c.fill)
                    live -> Tag("局域网", fg = c.wifi, bg = c.wifiSoft)
                    else -> Tag("离线", fg = c.text3, bg = c.fill)
                }
                Text(
                    sub,
                    color = c.text3,
                    fontSize = 11.5.sp,
                    fontFamily = if (isBt || target is SendTarget.Remote) FontFamily.Default else FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        val strong = action == "发送" && live
        Row(
            Modifier
                .height(34.dp)
                .clip(CircleShape)
                .background(
                    when {
                        !enabled -> c.fill
                        strong -> c.accent
                        else -> c.accentSoft
                    },
                )
                .padding(start = 12.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val fg = when {
                !enabled -> c.text3
                strong -> c.onAccent
                else -> c.onAccentSoft
            }
            Text(action, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Icon(Icons.Outlined.ChevronRight, null, tint = fg, modifier = Modifier.size(18.dp))
        }
    }
}

/** 默认端口不显示，省下的宽度留给 IP（等宽字体很占地方）。 */
private fun shortAddr(ip: String, port: Int): String =
    if (port == com.lsdlite.protocol.Proto.DEFAULT_PORT) ip else "$ip:$port"

private fun Modifier.shadow1(dark: Boolean): Modifier =
    if (dark) this else this.then(
        Modifier.shadow(
            elevation = 1.dp,
            shape = RoundedCornerShape(18.dp),
            ambientColor = Color(0x14142E24),
            spotColor = Color(0x1A142E24),
        ),
    )
