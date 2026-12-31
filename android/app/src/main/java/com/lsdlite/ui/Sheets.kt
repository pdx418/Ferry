package com.lsdlite.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LaptopWindows
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lsdlite.UiState
import com.lsdlite.model.PickedFile
import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.realtime.PrivateText
import com.lsdlite.realtime.WechatPaste
import com.lsdlite.receive.ClipboardIncoming

private val SheetShape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)

// Measure the hosting window before entering the dialog's own layout.
@Composable
internal fun ferryWindowHeight() = with(LocalDensity.current) {
    LocalWindowInfo.current.containerSize.height.toDp()
}

/** 统一外观的底部弹窗：自绘拖拽条，背景走卡片表面色，直接全展开。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FerrySheet(
    onDismiss: () -> Unit,
    maxFraction: Float = 2f / 3f,
    content: @Composable () -> Unit,
) {
    FerrySheet(onDismiss, maxFraction, rememberModalBottomSheetState(skipPartiallyExpanded = true), content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FerrySheet(
    onDismiss: () -> Unit,
    maxFraction: Float,
    state: androidx.compose.material3.SheetState,
    content: @Composable () -> Unit,
) {
    val c = Ferry.colors
    // Material needs the full viewport to place its drag anchors. Limit only the
    // content and reserve the space used by the handle and system bottom insets.
    val maxHeight = ferryWindowHeight() * maxFraction
    val bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    val bodyHeight = (maxHeight - 20.dp - bottom).coerceAtLeast(1.dp)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        shape = SheetShape,
        containerColor = c.surface,
        contentColor = c.text,
        scrimColor = androidx.compose.ui.graphics.Color.Black.copy(alpha = if (c.isDark) 0.55f else 0.32f),
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 38.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(c.text3.copy(alpha = 0.45f)),
            )
        },
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = bodyHeight)) { content() }
    }
}

@Composable
internal fun SheetHeader(
    title: String,
    subtitle: String? = null,
    onClose: () -> Unit,
    action: (@Composable () -> Unit)? = null,
) {
    val c = Ferry.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            if (subtitle != null) {
                Text(subtitle, color = c.text3, fontSize = 12.5.sp)
            }
        }
        if (action != null) {
            action()
            Spacer(Modifier.width(10.dp))
        }
        CircleIconButton(
            icon = Icons.Outlined.Close,
            contentDescription = "关闭",
            onClick = onClose,
            size = 36.dp,
            bg = c.fill,
            tint = c.text2,
            bordered = false,
        )
    }
}

// ---------------------------------------------------------------- 设置

@Composable
fun SettingsSheet(
    state: UiState,
    onDismiss: () -> Unit,
    onSave: (alias: String, autoAccept: Boolean) -> Unit,
    onAutoAccept: (Boolean) -> Unit,
    onPickDir: () -> Unit,
    onClearDir: () -> Unit,
    onRealtimeUseDefaultDir: (Boolean) -> Unit = {},
    onPickRealtimeDir: () -> Unit = {},
    onClearRealtimeDir: () -> Unit = {},
    onAutoStartReceive: (Boolean) -> Unit = {},
    onMigrate: ((Boolean) -> Unit)? = null,
    onRemote: () -> Unit = {},
    onTraffic: () -> Unit = {},
    onQueue: () -> Unit = {},
    onTheme: () -> Unit = {},
    onRemoteReceive: (String, Boolean) -> Unit = { _, _ -> },
    onPair: () -> Unit = {},
    onAskFolder: (Boolean) -> Unit = {},
) {
    FerrySheet(onDismiss) {
        SettingsContent(
            state = state,
            onDismiss = onDismiss,
            onSave = onSave,
            onAutoAccept = onAutoAccept,
            onPickDir = onPickDir,
            onClearDir = onClearDir,
            onRealtimeUseDefaultDir = onRealtimeUseDefaultDir,
            onPickRealtimeDir = onPickRealtimeDir,
            onClearRealtimeDir = onClearRealtimeDir,
            onAutoStartReceive = onAutoStartReceive,
            onMigrate = onMigrate,
            onRemote = onRemote, onTraffic = onTraffic, onQueue = onQueue, onTheme = onTheme,
            onRemoteReceive = onRemoteReceive, onPair = onPair, onAskFolder = onAskFolder,
        )
    }
}

/** 设置弹窗的内容（拆出来方便截图测试单独渲染）。 */
@Composable
internal fun SettingsContent(
    state: UiState,
    onDismiss: () -> Unit,
    onSave: (alias: String, autoAccept: Boolean) -> Unit,
    onAutoAccept: (Boolean) -> Unit,
    onPickDir: () -> Unit,
    onClearDir: () -> Unit,
    onRealtimeUseDefaultDir: (Boolean) -> Unit = {},
    onPickRealtimeDir: () -> Unit = {},
    onClearRealtimeDir: () -> Unit = {},
    onAutoStartReceive: (Boolean) -> Unit = {},
    onMigrate: ((Boolean) -> Unit)? = null,
    onRemote: () -> Unit = {},
    onTraffic: () -> Unit = {},
    onQueue: () -> Unit = {},
    onTheme: () -> Unit = {},
    onRemoteReceive: (String, Boolean) -> Unit = { _, _ -> },
    onPair: () -> Unit = {},
    onAskFolder: (Boolean) -> Unit = {},
) {
    val c = Ferry.colors
    val focusManager = LocalFocusManager.current
    var showChangelog by remember { mutableStateOf(false) }
    var alias by remember { mutableStateOf(state.alias) }
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(PrefPage.ROOT) }
    val back = { page = PrefPage.ROOT }
    androidx.activity.compose.BackHandler(page != PrefPage.ROOT && !showChangelog, back)
    val auto = state.autoAccept
    var autoStartRecv by remember(state.autoStartReceive) { mutableStateOf(state.autoStartReceive) }
    var rtUseDefault by remember(state.realtimeUseDefaultDir) { mutableStateOf(state.realtimeUseDefaultDir) }
    androidx.compose.runtime.key(page) {
        Column(Modifier.fillMaxWidth().imePadding()) {
            SheetHeader(page.title, onClose = if (page == PrefPage.ROOT) onDismiss else back) {
                if (page != PrefPage.ROOT) PillButton("返回", back, style = PillStyle.Neutral)
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
                if (page == PrefPage.ROOT) {
                    SettingsHome(state, { page = it }, onQueue, onRemote, onPair, onTraffic, onTheme, { showChangelog=true })
                } else if (page == PrefPage.RULES) {
                    PermissionChoices(state, onAutoAccept, onRemoteReceive)
                } else {
                    Column(
                        Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(c.bg)
                        .border(1.dp, c.border, RoundedCornerShape(18.dp)),
                    ) {
                        if (page == PrefPage.DEVICE) {
                            SettingRow("本机名称", "电脑端看到的名字") {
                                NameField(
                                    value = alias,
                                    onValueChange = { alias = it.take(32) },
                                )
                            }
                            HorizontalDivider(color = c.fill, thickness = 1.dp, modifier = Modifier.padding(start = 16.dp))
                            SettingRow("启动默认开启局域网接收", "打开 Ferry 时自动开启 53317 端口接收") {
                                FerrySwitch(checked = autoStartRecv, onCheckedChange = {
                                        autoStartRecv = it
                                        onAutoStartReceive(it)
                                    })
                            }
                            HorizontalDivider(color = c.fill)
                            SettingRow("蓝牙状态", "自动接收和直接发送请在「免确认设置」中调整") {
                                SmallText(if (state.btLink.connected) "已连接" else "未连接")
                            }
                        }
                        if (page == PrefPage.STORAGE) {
                            SettingRow(
                                label = "保存位置",
                                descContent = {
                                    FolderTagSubtitle(
                                        text = state.saveLabel.ifBlank { "默认下载目录" },
                                        highlighted = state.customSaveDir,
                                    )
                                },
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (state.customSaveDir) {
                                        PillButton("默认", onClearDir, style = PillStyle.Neutral)
                                    }
                                    PillButton("更改", onPickDir, style = PillStyle.Soft)
                                }
                            }
                            HorizontalDivider(color = c.fill, thickness = 1.dp, modifier = Modifier.padding(start = 16.dp))
                            SettingRow("远程接收时询问目录", "开启后会关闭两条远程线路的自动接收") {
                                FerrySwitch(checked = state.remoteLocal.askFolder, onCheckedChange = onAskFolder)
                            }
                            HorizontalDivider(color = c.fill, thickness = 1.dp, modifier = Modifier.padding(start = 16.dp))
                            SettingRow("实时保存用默认文件夹", "关闭时每次手动选路径；开启后直存下方文件夹") {
                                FerrySwitch(checked = rtUseDefault, onCheckedChange = {
                                        rtUseDefault = it
                                        onRealtimeUseDefaultDir(it)
                                    })
                            }
                            HorizontalDivider(color = c.fill, thickness = 1.dp, modifier = Modifier.padding(start = 16.dp))
                            SettingRow(
                                label = "实时默认文件夹",
                                descContent = {
                                    FolderTagSubtitle(
                                        text = state.realtimeSaveLabel.ifBlank { "跟随接收目录" },
                                        highlighted = state.realtimeCustomSaveDir,
                                    )
                                },
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (state.realtimeCustomSaveDir) {
                                        PillButton("默认", onClearRealtimeDir, style = PillStyle.Neutral)
                                    }
                                    PillButton("更改", onPickRealtimeDir, style = PillStyle.Soft)
                                }
                            }
                            HorizontalDivider(color = c.fill)
                            HistoryLimitField()
                        }
                        if (page == PrefPage.TOOLS) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                val context = LocalContext.current
                                val connected by WechatPaste.connected.collectAsStateWithLifecycle()
                                HorizontalDivider(color = c.fill, thickness = 1.dp, modifier = Modifier.padding(start = 16.dp))
                                SettingRow(
                                    "微信贴上与 QQ 拖图",
                                    if (connected) "已开启。微信点输入框贴上，QQ 拖图松手即发"
                                    else "在系统无障碍设置中开启 Ferry",
                                ) {
                                    PillButton(if (connected) "管理" else "去开启", onClick = {
                                            focusManager.clearFocus()
                                            try {
                                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                            } catch (_: ActivityNotFoundException) {
                                                Toast.makeText(context, "请在系统设置中搜索「无障碍」", Toast.LENGTH_LONG).show()
                                            }
                                        }, style = PillStyle.Soft)
                                }
                            }
                            if (onMigrate != null) {
                                HorizontalDivider(color = c.fill, thickness = 1.dp, modifier = Modifier.padding(start = 16.dp))
                                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                                    Text("数据迁移", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                    Text("旧版导出，新版导入。核对后再卸载旧版。", color = c.text2, fontSize = 12.sp)
                                    Spacer(Modifier.height(10.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PillButton("导出迁移包", { focusManager.clearFocus(); onMigrate(true) }, Modifier.weight(1f))
                                        PillButton("导入迁移包", { focusManager.clearFocus(); onMigrate(false) }, Modifier.weight(1f))
                                    }
                                }
                            }
                            SettingsLink(Icons.Outlined.History, "版本信息", "查看更新记录", last = true) { showChangelog=true }
                        }
                    }
                    if (page == PrefPage.DEVICE) {
                        Spacer(Modifier.height(18.dp))
                        Text(
                            "$FerryVersionLabel · 局域网与蓝牙点对点直连，不经任何服务器",
                            color = c.text3,
                            fontSize = 11.5.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                        )
                        Spacer(Modifier.height(14.dp))
                        PrimaryButton(
                            "保存设置",
                            onClick = { onSave(alias.trim(), auto) },
                            enabled = alias.isNotBlank(),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }
        }
    }

    if (showChangelog) {
        val close = { showChangelog = false }
        FerrySheet(onDismiss = close) { ChangelogContent(onClose = close) }
    }
}

/**
 * 设置里的「本机名称」输入框。
 *
 * 三个要点：
 *  - 文字左对齐（之前是 TextAlign.End + Alignment.CenterEnd，名字贴右边）
 *  - 点击获得焦点时，光标放到**文字末尾**（旧版因为右对齐，光标停在右边）
 *  - 聚焦时边框变 accent 色 + 一圈淡色光晕，跟原型一致
 *
 * 用 TextFieldValue 而不是普通 String：只有它能控制光标位置。
 */
@Composable
private fun NameField(
    value: String,
    onValueChange: (String) -> Unit,
) {
    val c = Ferry.colors
    // 记住光标位置。只要 value 变了就同步尾部（用户打字时光标自然跟着走）；
    // 点击获得焦点时用 setSelection 把光标移到末尾。
    var field by remember {
        mutableStateOf(TextFieldValue(value, selection = TextRange(value.length)))
    }
    var focused by remember { mutableStateOf(false) }

    // 外部改了 value（比如换了 state）但光标没在这 — 同步过来
    if (field.text != value) {
        field = TextFieldValue(value, selection = TextRange(value.length))
    }

    Box(
        Modifier
            .width(150.dp)
            .height(40.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(c.surface)
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = if (focused) c.accent else c.border,
                shape = RoundedCornerShape(11.dp),
            )
            // 聚焦高亮：淡 accent 外圈（模拟原型里的 focus ring）
            .then(
                if (focused) {
                    Modifier.border(
                        width = 2.dp,
                        color = c.accent.copy(alpha = 0.18f),
                        shape = RoundedCornerShape(13.dp),
                    ).padding(2.dp)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            value = field,
            onValueChange = { new ->
                // 限制 32 个字符；光标位置跟着用户输入走
                val text = new.text.take(32)
                field = new.copy(
                    text = text,
                    selection = new.selection.takeIf { it.end <= text.length }
                        ?: TextRange(text.length),
                )
                onValueChange(text)
            },
            singleLine = true,
            textStyle = TextStyle(
                color = c.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Start,
            ),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { state ->
                    focused = state.isFocused
                    if (state.isFocused) {
                        // 点击获得焦点 → 光标移到文字末尾
                        val n = field.text.length
                        field = field.copy(selection = TextRange(n, n))
                    }
                },
        )
    }
}

@Composable
private fun FolderTagSubtitle(text: String, highlighted: Boolean) {
    val c = Ferry.colors
    Row(
        Modifier
            .padding(top = 3.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (highlighted) c.accentSoft else c.fill)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            Icons.Outlined.Folder,
            contentDescription = null,
            tint = if (highlighted) c.accent else c.text2,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = text,
            color = if (highlighted) c.onAccentSoft else c.text2,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SettingRow(
    label: String,
    desc: String = "",
    descContent: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit,
) {
    val c = Ferry.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (descContent != null) {
                descContent()
            } else if (desc.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(desc, color = c.text3, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

// ---------------------------------------------------------------- 发文本

@Composable
fun SendTextSheet(onDismiss: () -> Unit, onAdd: (String) -> Unit, onDirect: (String) -> Unit) {
    val c = Ferry.colors
    var text by remember { mutableStateOf("") }
    var warning by remember { mutableStateOf("") }
    val sensitive = remember(text) { PrivateText.detected(text) }
    val focus = remember { FocusRequester() }
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    FerrySheet(onDismiss) {
        if (sensitive) ProtectRemoteSecrets()
        val suggestedName = remember(text) {
            if (sensitive || text.isBlank()) "笔记.md" else TextShareHelper.suggestMarkdownFileName(text, "0000")
        }
        val byteLen = remember(text) { text.trim().toByteArray(Charsets.UTF_8).size.toLong() }
        Column(
            Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 12.dp),
        ) {
            SheetHeader("发送文字", "直接发送文字，或保存为 Markdown 文件", onClose = onDismiss)
            Box(
                Modifier
                    .padding(horizontal = 16.dp)
                    .fillMaxWidth()
                    .heightIn(min = 140.dp, max = 240.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.bg)
                    .border(1.dp, c.border, RoundedCornerShape(16.dp))
                    .padding(14.dp),
            ) {
                if (text.isEmpty()) {
                    Text("支持 Markdown，首行将自动作为文件名…", color = c.text3, fontSize = 15.sp)
                }
                BasicTextField(
                    value = text,
                    onValueChange = { text = it; warning = "" },
                    textStyle = TextStyle(color = c.text, fontSize = 15.sp, lineHeight = 22.sp),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 112.dp)
                        .focusRequester(focus),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier
                    .padding(horizontal = 16.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.fill)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (sensitive) "私密内容仅可在线确认发送" else "将存为：$suggestedName",
                    color = c.text2,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(humanSize(byteLen), color = c.text3, fontSize = 11.5.sp)
            }
            Spacer(Modifier.height(12.dp))
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RemoteAction("直接发文字", Modifier.fillMaxWidth(), primary = true, enabled = text.isNotBlank()) { onDirect(text.trim()) }
                if (warning.isNotBlank()) RemoteHint(warning, true)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    RemoteAction("粘贴", Modifier.weight(1f)) {
                        val content = runCatching { clipboard.getText()?.text }.getOrNull().orEmpty()
                        when {
                            content.isBlank() -> warning = "剪贴板里没有可用的文字"
                            PrivateText.detected(content) -> warning = PrivateText.CLIP_HINT
                            else -> { text += content; warning = "" }
                        }
                    }
                    RemoteAction("存为 .md", Modifier.weight(1f), enabled = text.isNotBlank() && !sensitive) { onAdd(text) }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 发送剪贴板（极速直发）

private data class PrivateConfirmation(val target: SendTarget, val send: (SendTarget) -> Unit)

private fun SendTarget.privateLabel(): String {
    val suffix = when (this) {
        is SendTarget.Remote -> peer.id.takeLast(8)
        is SendTarget.Lan -> device.ip
        is SendTarget.Fav -> online?.ip.orEmpty()
        is SendTarget.Bt -> address
    }
    val name = PrivateText.display(targetTitle(this), "已连接设备")
    return "「$name」\n" + targetChannel(this) + " · " + suffix
}

internal fun SendTarget.onlineForPrivateSend(): Boolean = when (this) {
    is SendTarget.Remote -> online && peer.verified
    is SendTarget.Lan -> true
    is SendTarget.Fav -> online != null
    is SendTarget.Bt -> connected && address.isNotBlank()
}

/** 确认框停留时设备有可能下线或重新绑定，只有同一身份才能继续。 */
internal fun resolvePrivateTarget(chosen: SendTarget, targets: List<SendTarget>): SendTarget? =
    targets.singleOrNull { current ->
        current.key == chosen.key && current.onlineForPrivateSend() && when {
            current is SendTarget.Remote && chosen is SendTarget.Remote -> true
            current is SendTarget.Lan && chosen is SendTarget.Lan -> current.device.isHttps == chosen.device.isHttps
            current is SendTarget.Fav && chosen is SendTarget.Fav ->
                current.online?.key == chosen.online?.key && current.online?.isHttps == chosen.online?.isHttps
            else -> current is SendTarget.Bt && chosen is SendTarget.Bt
        }
    }

@Composable
internal fun rememberPrivateSend(targets: List<SendTarget>, notice: (String) -> Unit):
    (SendTarget, String, (SendTarget) -> Unit) -> Unit {
    var pending by remember { mutableStateOf<PrivateConfirmation?>(null) }
    pending?.let { approval ->
        RemoteConfirm("确认发送私密内容？",
            "这段文字可能含部署凭证、邀请码或带密钥的链接。接收人可能用它访问你的服务或文件。" +
                "本机不会把这段文字写入实时历史。请核对本次接收设备。\n\n" +
                approval.target.privateLabel(), "确认发送",
            { pending = null }, danger = true) {
            val current = resolvePrivateTarget(approval.target, targets)
            if (current == null) notice("接收设备已变化，请重新选择") else approval.send(current)
        }
    }
    return { target, body, send ->
        when {
            !PrivateText.detected(body) -> send(target)
            !target.onlineForPrivateSend() -> notice(PrivateText.QUEUE_HINT)
            else -> pending = PrivateConfirmation(target, send)
        }
    }
}

@Composable
fun ClipboardSendSheet(
    text: String,
    targets: List<SendTarget>,
    onDismiss: () -> Unit,
    onSendNow: (SendTarget) -> Unit,
    onAddToQueue: () -> Unit,
    typed: Boolean = false,
) {
    FerrySheet(onDismiss) {
        ClipboardSendContent(text, targets, onDismiss, onSendNow, onAddToQueue, typed)
    }
}

@Composable
internal fun ClipboardSendContent(
    text: String,
    targets: List<SendTarget>,
    onDismiss: () -> Unit,
    onSendNow: (SendTarget) -> Unit,
    onAddToQueue: () -> Unit,
    typed: Boolean = false,
) {
    val c = Ferry.colors
    val sensitive = remember(text) { PrivateText.detected(text) }
    var warning by remember(text) { mutableStateOf("") }
    val guarded = rememberPrivateSend(targets) { warning = it }
    if (sensitive) ProtectRemoteSecrets()
    val readyTargets = remember(targets, sensitive) {
        targets
            .filter {
                if (sensitive) it.onlineForPrivateSend() else when (it) {
                    is SendTarget.Remote -> it.online
                    is SendTarget.Lan -> true
                    is SendTarget.Fav -> it.online != null
                    is SendTarget.Bt -> it.connected
                }
            }
            .sortedBy { if (it is SendTarget.Bt) 1 else 0 }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 14.dp),
    ) {
        SheetHeader(if (typed) "发送文字" else "发送剪贴板", if (typed) "选择接收设备，直接发送文字内容"
            else "作为实时消息发送文字，不保存为文件", onClose = onDismiss)
        Box(
            Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
                .heightIn(min = 72.dp, max = 160.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(c.bg)
                .border(1.dp, c.border, RoundedCornerShape(16.dp))
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
        ) {
            Text(if (sensitive) "检测到私密内容，预览已隐藏。请核对接收设备。" else text,
                color = c.text, fontSize = 14.sp, lineHeight = 20.sp)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "共 ${text.length} 字",
            color = c.text3,
            fontSize = 11.5.sp,
            modifier = Modifier.padding(horizontal = 18.dp),
        )
        Spacer(Modifier.height(14.dp))

        if (sensitive) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (readyTargets.isEmpty()) RemoteHint(PrivateText.QUEUE_HINT, true)
                if (warning.isNotBlank()) RemoteHint(warning, true)
                readyTargets.forEach { target ->
                    RemoteAction("发送到 " + target.privateLabel(), Modifier.fillMaxWidth(), primary = true) {
                        guarded(target, text, onSendNow)
                    }
                }
            }
            return@Column
        }
        if (readyTargets.isNotEmpty()) {
            val primary = readyTargets.first()
            PrimaryButton(
                text = "发送到 ${targetTitle(primary)}（${targetChannel(primary)}）",
                icon = Icons.AutoMirrored.Outlined.Send,
                onClick = { onSendNow(primary) },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            if (readyTargets.size > 1) {
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    readyTargets.drop(1).forEach { t ->
                        PillButton(
                            text = "发给 ${targetTitle(t)}（${targetChannel(t)}）",
                            icon = if (t is SendTarget.Bt) Icons.Outlined.Bluetooth else Icons.Outlined.LaptopWindows,
                            onClick = { onSendNow(t) },
                            style = PillStyle.Soft,
                            height = 42.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        } else {
            Text(
                "没有在线设备，可以先放入待发区，再选择接收设备。",
                color = c.text3,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }

        targets.filterIsInstance<SendTarget.Remote>().filterNot { it.online }.forEach { target ->
            RemoteAction("暂存给 " + target.peer.displayName, Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
                onSendNow(target)
            }
            Spacer(Modifier.height(8.dp))
        }
        PillButton(
            text = "放入待发区",
            onClick = onAddToQueue,
            style = PillStyle.Neutral,
            height = 44.dp,
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth(),
        )
    }
}

private fun targetTitle(t: SendTarget): String = when (t) {
    is SendTarget.Remote -> t.peer.displayName
    is SendTarget.Fav -> t.fav.label
    is SendTarget.Lan -> t.device.alias
    is SendTarget.Bt -> t.name
}

private fun targetChannel(t: SendTarget): String = when (t) {
    is SendTarget.Remote -> t.route
    is SendTarget.Bt -> "蓝牙"
    else -> "Wi-Fi"
}

// ---------------------------------------------------------------- 收到剪贴板弹窗

@Composable
fun ClipboardReceiveSheet(
    clip: ClipboardIncoming,
    onDismiss: () -> Unit,
    onCopyAndClose: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onSaveMd: () -> Unit,
) {
    FerrySheet(onDismiss) {
        ClipboardReceiveContent(clip, onDismiss, onCopyAndClose, onOpenUrl, onSaveMd)
    }
}

@Composable
internal fun ClipboardReceiveContent(
    clip: ClipboardIncoming,
    onDismiss: () -> Unit,
    onCopyAndClose: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onSaveMd: () -> Unit,
) {
    val c = Ferry.colors
    val isUrl = remember(clip.text) { TextShareHelper.isHttpUrl(clip.text) }
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 14.dp),
    ) {
        SheetHeader(
            title = "来自 ${clip.senderAlias} 的剪贴板",
            subtitle = "${clip.channel} 直达 · 未生成临时文档",
            onClose = onDismiss,
        )
        Box(
            Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
                .heightIn(min = 96.dp, max = 240.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(c.bg)
                .border(1.dp, c.border, RoundedCornerShape(16.dp))
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
        ) {
            SelectionContainer {
                Text(clip.text, color = c.text, fontSize = 14.5.sp, lineHeight = 21.sp)
            }
        }
        Spacer(Modifier.height(14.dp))
        PrimaryButton(
            text = "一键复制",
            icon = Icons.Outlined.ContentPaste,
            onClick = onCopyAndClose,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isUrl) {
                PillButton(
                    text = "打开链接",
                    icon = Icons.AutoMirrored.Outlined.OpenInNew,
                    onClick = { onOpenUrl(clip.text.trim()) },
                    style = PillStyle.Soft,
                    height = 42.dp,
                    modifier = Modifier.weight(1f),
                )
            }
            PillButton(
                text = "存为 .md",
                icon = Icons.Outlined.Description,
                onClick = onSaveMd,
                style = PillStyle.Neutral,
                height = 42.dp,
                modifier = Modifier.weight(1f),
            )
            PillButton(
                text = "关闭",
                onClick = onDismiss,
                style = PillStyle.Neutral,
                height = 42.dp,
            )
        }
    }
}

// ---------------------------------------------------------------- 全部待发

@Composable
fun AllPendingSheet(
    files: List<PickedFile>,
    totalBytes: Long,
    locked: Boolean,
    onDismiss: () -> Unit,
    onRemove: (PickedFile) -> Unit,
    onClear: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onSendText: () -> Unit,
    onClipboard: () -> Unit = {},
) {
    LaunchedEffect(files.isEmpty()) { if (files.isEmpty()) onDismiss() }
    FerrySheet(onDismiss, maxFraction = .5f) {
        AllPendingContent(files, totalBytes, locked, onDismiss, onRemove, onClear, onPickFiles, onPickFolder, onSendText, onClipboard)
    }
}

@Composable
internal fun AllPendingContent(
    files: List<PickedFile>,
    totalBytes: Long,
    locked: Boolean,
    onDismiss: () -> Unit,
    onRemove: (PickedFile) -> Unit,
    onClear: () -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onSendText: () -> Unit,
    onClipboard: () -> Unit = {},
) {
    var addMenu by remember { mutableStateOf(false) }
    run {
        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            SheetHeader("全部待发", files.size.toString() + " 项 · 共 " + humanSize(totalBytes), onClose = onDismiss)
            Row(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box {
                    PillButton("继续添加", { addMenu = true }, icon = Icons.Outlined.Add, enabled = !locked)
                    AddMenu(addMenu, { addMenu = false }, onPickFiles, onPickFolder, onSendText, onClipboard)
                }
                PillButton("全部清空", onClear, style = PillStyle.Danger, enabled = !locked)
            }
            Spacer(Modifier.height(12.dp))
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 不给 key：同一个文件被选两次时 uri 相同，重复 key 会直接崩。
                items(files) { f ->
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
        }
    }
}
