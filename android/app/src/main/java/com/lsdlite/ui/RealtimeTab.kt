package com.lsdlite.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lsdlite.UiState
import com.lsdlite.model.MessageSource
import com.lsdlite.protocol.TextShareHelper
import com.lsdlite.realtime.RealtimeDirection
import com.lsdlite.realtime.PrivateText
import com.lsdlite.realtime.RealtimeImageExport
import com.lsdlite.realtime.RealtimeMessage
import com.lsdlite.realtime.RealtimeStore
import com.lsdlite.realtime.RealtimeType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private val FENCE_LANG_RE = Regex("^[a-zA-Z0-9_+-]+\\n")
private val INLINE_CODE_RE = Regex("`([^`\\n]+)`")
private val TIME_FORMAT = ThreadLocal.withInitial { SimpleDateFormat("HH:mm", Locale.US) }
private val STAMP_FORMAT = ThreadLocal.withInitial { SimpleDateFormat("MMdd-HHmmss", Locale.US) }

internal fun SendTarget.recipientKey(): String = when (this) {
    is SendTarget.Remote -> lan?.let { "wifi:" + it.key } ?: key
    is SendTarget.Lan -> "wifi:" + device.key
    is SendTarget.Fav -> "wifi:" + online?.key
    is SendTarget.Bt -> key
}

private enum class RealtimeFilter(val label: String) {
    All("全部"), Text("文字"), Image("图片")
}

class RealtimeDraft {
    var text by mutableStateOf("")
    var image by mutableStateOf<RealtimeDraftImage?>(null)

    fun appendShared(content: String) {
        if (content.isBlank()) return
        text += if (text.isEmpty() || text.endsWith('\n')) content else "\n$content"
    }
}

data class RealtimeDraftImage(
    val uri: Uri,
    val name: String,
    val size: Long,
    val source: MessageSource = MessageSource.REALTIME,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RealtimeTab(
    state: UiState,
    onSendText: (String, SendTarget) -> Unit,
    onSendImage: (Uri, String, String, SendTarget) -> Unit,
    onResend: (RealtimeMessage, SendTarget) -> Unit,
    onCopy: (RealtimeMessage) -> Unit,
    onSaveMd: (String) -> Unit,
    onSaveImage: (RealtimeMessage) -> Unit,
    onSaveMdToUri: (String, Uri) -> Unit = { _, _ -> },
    onSaveImageToUri: (RealtimeMessage, Uri) -> Unit = { _, _ -> },
    onOpenUrl: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClearAll: () -> Unit,
    onToggleAutoCopy: (Boolean) -> Unit,
    onSelectTarget: (String?) -> Unit = {},
    onEnterRealtime: () -> Unit = {},
    onMessage: (String) -> Unit,
    draft: RealtimeDraft = remember { RealtimeDraft() },
    visible: Boolean = true,
    onRemoteMessage: (SendTarget.Remote, String, RealtimeDraftImage?, () -> Unit) -> Unit,
    onRemoteTasks: () -> Unit,
) {
    val c = Ferry.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val targets = remember(state.devices, state.favorites, state.btLink, state.remote.targets,
        state.remote.active, state.remote.connected, state.remote.online) {
        val online = buildTargets(state).filter { t ->
            when (t) {
                is SendTarget.Remote -> true
                is SendTarget.Lan -> true
                is SendTarget.Fav -> t.online != null
                is SendTarget.Bt -> t.connected
            }
        }
        sortRealtimeTargets(online)
    }
    val activeTarget = remember(targets, state.realtimeManualTargetKey) {
        pickRealtimeTarget(targets, state.realtimeManualTargetKey)
    }
    val reselect = activeTarget == null && !state.realtimeManualTargetKey.isNullOrBlank()
    val remoteTask = state.remote.tasks.firstOrNull { it.chat && it.sending && !it.terminal }

    LaunchedEffect(Unit) {
        onEnterRealtime()
    }

    var filter by remember { mutableStateOf(RealtimeFilter.All) }
    var searchOpen by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var onlyStars by remember { mutableStateOf(false) }
    var draftText by draft::text
    var draftImage by draft::image
    val guarded = rememberPrivateSend(targets, onMessage)
    val sensitive = remember(draftText) { PrivateText.detected(draftText) }
    if (sensitive) ProtectRemoteSecrets()
    var showOutbox by remember { mutableStateOf(false) }
    if (showOutbox) {
        val img = draftImage
        val body = draftText
        val picked = listOfNotNull(img?.let { com.lsdlite.model.PickedFile(it.uri, -1, it.name) })
        OutgoingSheet(androidx.lifecycle.viewmodel.compose.viewModel(), state, picked, body.trim(), img != null, onSaved = {
            if (draftText == body && draftImage == img) { draftText = ""; draftImage = null }
            showOutbox = false
        }, onDismiss = { showOutbox = false }, source = img?.source ?: MessageSource.REALTIME)
    }
    var inputFocused by remember { mutableStateOf(false) }

    var showTargetSheet by remember { mutableStateOf(false) }
    var showClearSheet by remember { mutableStateOf(false) }
    var actionSheetMessage by remember { mutableStateOf<RealtimeMessage?>(null) }
    var previewMessage by remember { mutableStateOf<RealtimeMessage?>(null) }
    var errorDetailMessage by remember { mutableStateOf<RealtimeMessage?>(null) }
    var confirmRetry by remember { mutableStateOf<Pair<RealtimeMessage, SendTarget>?>(null) }

    fun resend(msg: RealtimeMessage) {
        val target = activeTarget
        when {
            target == null -> if (reselect) showTargetSheet = true else onMessage("当前没有在线设备，无法重发")
            msg.failed && msg.targetKey != target.recipientKey() -> confirmRetry = msg to target
            else -> guarded(target, msg.text) { onResend(msg, it) }
        }
    }

    var expandedIds by remember { mutableStateOf(setOf<String>()) }
    var preparingShare by remember { mutableStateOf(false) }
    var pendingSaveMdText by remember { mutableStateOf<String?>(null) }
    var pendingSaveImageMsg by remember { mutableStateOf<RealtimeMessage?>(null) }

    val createMdDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        val txt = pendingSaveMdText
        pendingSaveMdText = null
        if (uri != null && txt != null) {
            onSaveMdToUri(txt, uri)
        }
    }
    val createImgDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/*")
    ) { uri ->
        val imgMsg = pendingSaveImageMsg
        pendingSaveImageMsg = null
        if (uri != null && imgMsg != null) {
            onSaveImageToUri(imgMsg, uri)
        }
    }

    fun requestSaveMd(text: String) {
        if (state.realtimeUseDefaultDir) {
            onSaveMd(text)
        } else {
            val stamp = STAMP_FORMAT.get()?.format(Date()).orEmpty()
            val suggested = TextShareHelper.suggestMarkdownFileName(text, stamp)
            pendingSaveMdText = text
            createMdDoc.launch(suggested)
        }
    }

    fun requestSaveImage(msg: RealtimeMessage) {
        if (state.realtimeUseDefaultDir) {
            onSaveImage(msg)
        } else {
            val ext = msg.imagePath?.substringAfterLast('.', "")?.ifBlank { "png" } ?: "png"
            val suggested = msg.imageName?.takeIf { it.isNotBlank() } ?: "Ferry-${System.currentTimeMillis()}.$ext"
            pendingSaveImageMsg = msg
            createImgDoc.launch(suggested)
        }
    }

    val matchesFilter = remember(filter, search, onlyStars) {
        val query = search.trim()
        val kind = filter
        val starred = onlyStars
        val predicate: (RealtimeMessage) -> Boolean = { m ->
            (!starred || m.starred) && m.matches(query) && when (kind) {
                RealtimeFilter.All -> true
                RealtimeFilter.Text -> m.type == RealtimeType.TEXT
                RealtimeFilter.Image -> m.type == RealtimeType.IMAGE
            }
        }
        predicate
    }
    val owner = LocalLifecycleOwner.current
    val unobstructed = visible && !showOutbox && !showTargetSheet && !showClearSheet &&
        actionSheetMessage == null && previewMessage == null && errorDetailMessage == null && confirmRetry == null
    LaunchedEffect(owner, unobstructed, matchesFilter) {
        if (unobstructed) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val viewer = Any()
            RealtimeStore.setVisibleFilter(viewer, matchesFilter)
            try { awaitCancellation() } finally { RealtimeStore.setVisibleFilter(viewer, null) }
        }
    }
    val filtered = remember(state.realtimeMessages, matchesFilter) {
        state.realtimeMessages.filter(matchesFilter)
    }
    val reversedFiltered = remember(filtered) { filtered.asReversed() }
    val groupHeaders = remember(filtered) {
        BooleanArray(filtered.size) { i -> startsNewGroup(filtered, i) }
    }

    val listState = rememberLazyListState()
    var prevCount by remember { mutableStateOf(filtered.size) }
    LaunchedEffect(filtered.size) {
        if (filtered.size > prevCount && prevCount > 0) {
            listState.animateScrollToItem(0)
        }
        prevCount = filtered.size
    }

    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            draftImage = readDraftImageMeta(context, uri)
        }
    }

    fun shareImage(msg: RealtimeMessage) {
        if (preparingShare) return
        preparingShare = true
        val fromPreview = previewMessage?.id == msg.id
        scope.launch {
            try {
                val chooser = withContext(Dispatchers.IO) { RealtimeImageExport.shareChooser(context, msg) }
                if (fromPreview && previewMessage?.id != msg.id) return@launch
                if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) context.startActivity(chooser)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val error = "无法分享图片，请确认图片可用后重试"
                if (previewMessage != null) Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
                else onMessage(error)
            } finally {
                preparingShare = false
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(c.bg)
            .imePadding(),
    ) {
        if (remoteTask != null) {
            Row(Modifier.fillMaxWidth().clickable(onClick = onRemoteTasks).background(c.fill).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(remoteTask.name + " · " + if (remoteTask.phase == "blocked") blockedReason(remoteTask.reason)
                    else remoteTask.title(), color = c.text2, fontSize = 12.sp, modifier = Modifier.weight(1f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("查看任务", color = c.onAccentSoft, fontSize = 12.sp)
            }
        }
        // ---- 单行无框轻条：筛选胶囊 + 自动剪贴小开关 + 淡灰清空按钮 ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // 单一弹簧滑块筛选胶囊（全部 / 文字 / 图片），切换丝滑无双框闪烁
            val density = LocalDensity.current
            val chipBounds = remember { mutableStateMapOf<RealtimeFilter, Pair<Float, Float>>() }
            var chipHeightPx by remember { mutableIntStateOf(0) }
            var rowWidthPx by remember { mutableIntStateOf(0) }
            val activeBounds = chipBounds[filter]
            val pillColor = if (c.isDark) Color(0xFF1A231F) else Color.White
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(c.fill)
                    .padding(3.dp),
            ) {
                if (activeBounds != null && chipHeightPx > 0 && rowWidthPx > 0) {
                    // Start at the measured bounds, never animate from a zero-width tab.
                    val targetX = with(density) { activeBounds.first.toDp() }
                    val targetW = with(density) { activeBounds.second.toDp() }
                    val pillH = with(density) { chipHeightPx.toDp() }
                    val slideX by ferrySlide(
                        targetValue = targetX,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                        ),
                        label = "rtFilterSlideX",
                    )
                    val slideW by ferrySlide(
                        targetValue = targetW,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                        ),
                        label = "rtFilterSlideW",
                    )
                    val rowWidth = with(density) { rowWidthPx.toDp() }
                    val width = slideW.coerceIn(0.dp, rowWidth)
                    Box(
                        Modifier
                            .offset(x = slideX.coerceIn(0.dp, rowWidth - width))
                            .size(width = width, height = pillH)
                            .clip(CircleShape)
                            .background(pillColor),
                    )
                }
                Row(
                    modifier = Modifier.onSizeChanged {
                        rowWidthPx = it.width
                        chipHeightPx = it.height
                    },
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RealtimeFilter.entries.forEach { f ->
                        val active = f == filter
                        val labelColor by ferryInk(
                            targetValue = if (active) c.text else c.text2,
                            animationSpec = tween(150),
                            label = "rtFilterTextColor",
                        )
                        Box(
                            Modifier
                                .onGloballyPositioned { coords ->
                                    val x = coords.positionInParent().x
                                    val w = coords.size.width.toFloat()
                                    val prev = chipBounds[f]
                                    if (prev == null || kotlin.math.abs(prev.first - x) > 0.5f || kotlin.math.abs(prev.second - w) > 0.5f) {
                                        chipBounds[f] = x to w
                                    }
                                }
                                .clip(CircleShape)
                                .background(
                                    if (active && activeBounds == null) pillColor else Color.Transparent,
                                )
                                .ferryChoice(active, CircleShape) { filter = f }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                f.label,
                                color = labelColor,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            // 自动剪贴小胶囊开关
            val autoBg by ferryInk(
                targetValue = if (state.realtimeAutoCopy) c.accentSoft else c.fill,
                animationSpec = tween(150),
                label = "autoCopyBg",
            )
            Row(
                Modifier
                    .clip(CircleShape)
                    .background(autoBg)
                    .border(
                        width = 1.dp,
                        color = if (state.realtimeAutoCopy) c.accent.copy(alpha = 0.35f) else Color.Transparent,
                        shape = CircleShape,
                    )
                    .clickable { onToggleAutoCopy(!state.realtimeAutoCopy) }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (state.realtimeAutoCopy) c.accent else c.text3.copy(alpha = 0.55f)),
                )
                Text(
                    "自动剪贴",
                    color = if (state.realtimeAutoCopy) c.onAccentSoft else c.text2,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            CircleIconButton(
                icon = if (searchOpen) Icons.Outlined.Close else Icons.Outlined.Search,
                contentDescription = "搜索与收藏", size = 30.dp, bg = c.fill, tint = c.text2, bordered = false,
                onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) { search = ""; onlyStars = false }
                },
            )
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(enabled = state.realtimeMessages.isNotEmpty()) { showClearSheet = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.DeleteOutline,
                    contentDescription = "清空记录",
                    tint = if (state.realtimeMessages.isEmpty()) c.text3.copy(alpha = 0.45f) else c.text3,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // ---- 消息对话流 ----
        if (searchOpen) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicTextField(
                    value = search, onValueChange = { search = it }, singleLine = true,
                    textStyle = TextStyle(fontSize = 14.sp, color = c.text), cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.weight(1f).background(c.surface, CircleShape).padding(horizontal = 14.dp, vertical = 10.dp),
                    decorationBox = { input ->
                        Box {
                            if (search.isEmpty()) Text("搜索消息、文件名、设备", fontSize = 13.sp, color = c.text3, maxLines = 1)
                            input()
                        }
                    },
                )
                PillButton("收藏", { onlyStars = !onlyStars },
                    icon = if (onlyStars) Icons.Rounded.Star else Icons.Outlined.StarOutline,
                    style = if (onlyStars) PillStyle.Accent else PillStyle.Neutral)
            }
        }
        if (filtered.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Text(
                        if (search.isNotBlank()) "没有匹配的消息"
                        else if (onlyStars) "没有符合条件的收藏"
                        else when (filter) {
                            RealtimeFilter.All -> "还没有实时消息"
                            RealtimeFilter.Text -> "还没有文字记录"
                            RealtimeFilter.Image -> "还没有图片记录"
                        },
                        color = c.text2,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (searchOpen) "在消息的更多操作中选择「收藏」" else "在下方输入文字、读取剪贴板，或附加图片直接发给电脑",
                        color = c.text3,
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                itemsIndexed(
                    items = reversedFiltered,
                    key = { _, m -> m.id },
                    contentType = { _, m -> m.type },
                ) { idx, msg ->
                    val origIdx = filtered.lastIndex - idx
                    val showHeader = groupHeaders[origIdx]
                    Column {
                        if (origIdx > 0) {
                            Spacer(Modifier.height(if (showHeader) 15.dp else 7.dp))
                        }
                        RealtimeBubbleRow(
                            msg = msg,
                            showHeader = showHeader,
                            expanded = expandedIds.contains(msg.id),
                            copied = state.realtimeCopyFeedback?.let { it.messageId == msg.id && it.success } == true,
                            onToggleExpand = {
                                expandedIds = if (expandedIds.contains(msg.id)) expandedIds - msg.id else expandedIds + msg.id
                            },
                            onCopy = { onCopy(msg) },
                            onMore = { actionSheetMessage = msg },
                            onErrorTap = { errorDetailMessage = msg },
                            onPreviewImage = { previewMessage = msg },
                        )
                    }
                }
            }
        }

        // ---- 底部两行不拥挤输入区（位于 4-Tab 底部导航上方）----
        Column(
            Modifier
                .fillMaxWidth()
                .background(c.bg)
                .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            // 上层工具微条：左侧目标胶囊（点击弹 BottomSheet） + 右侧「剪贴板」「图片」
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val isBt = activeTarget is SendTarget.Bt
                val tagColor = if (activeTarget == null || (activeTarget is SendTarget.Remote && !activeTarget.online))
                    c.text3 else (if (isBt) c.bt else c.wifi)
                val channel = if (activeTarget is SendTarget.Remote) activeTarget.route else if (isBt) "蓝牙" else "局域网"
                Row(
                    Modifier
                        .weight(1f, fill = false)
                        .height(30.dp)
                        .clip(CircleShape)
                        .background(if (c.isDark) Color(0xFF1A231F) else Color.White)
                        .border(1.dp, c.border, CircleShape)
                        .clickable { showTargetSheet = true }
                        .padding(start = 9.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        Modifier
                            .size(6.5.dp)
                            .clip(CircleShape)
                            .background(tagColor),
                    )
                    Text(
                        if (activeTarget == null) "选择设备" else "${targetDeviceName(activeTarget)} · $channel",
                        color = if (activeTarget == null) c.text3 else c.text,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).widthIn(max = 165.dp),
                    )
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        null,
                        tint = c.text2,
                        modifier = Modifier.size(15.dp),
                    )
                }

                MicroToolChip(
                    label = "剪贴板",
                    icon = Icons.Outlined.ContentPaste,
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = runCatching { cm?.primaryClip }.getOrNull()
                        if (clip == null || clip.itemCount == 0) {
                            onMessage("系统剪贴板是空的")
                            return@MicroToolChip
                        }
                        val item = clip.getItemAt(0)
                        val uri = item.uri
                        if (uri != null && runCatching { context.contentResolver.getType(uri) }.getOrNull()?.startsWith("image/") == true) {
                            draftImage = readDraftImageMeta(context, uri).copy(source = MessageSource.CLIPBOARD)
                        } else {
                            val txt = runCatching { item.coerceToText(context)?.toString() }.getOrNull().orEmpty()
                            if (txt.isBlank()) {
                                onMessage("剪贴板里没有可用的文字或图片")
                            } else if (PrivateText.detected(txt)) {
                                onMessage(PrivateText.CLIP_HINT)
                            } else {
                                draftText = txt
                            }
                        }
                    },
                )
                MicroToolChip(
                    label = "图片",
                    icon = Icons.Outlined.Image,
                    onClick = {
                        pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                )
            }

            // 两层之间：可移除待发送图片缩略图芯片
            draftImage?.let { img ->
                DraftImageStrip(
                    image = img,
                    onRemove = { draftImage = null },
                )
                if (activeTarget is SendTarget.Bt && img.size > TextShareHelper.BT_IMAGE_SLOW_HINT_BYTES) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(if (c.isDark) 0x29FBBF24 else 0xFFFDF1DF))
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    ) {
                        Text(
                            "当前走蓝牙通道，图片较大传输会较慢，建议切回局域网",
                            color = Color(if (c.isDark) 0xFFFBBF24 else 0xFFB86E18),
                            fontSize = 11.sp,
                        )
                    }
                }
            }

            // 下层主输入行：自适应多行圆角输入框 + 独立森绿主按钮「发送」
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val inputShape = RoundedCornerShape(16.dp)
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 42.dp, max = 108.dp)
                        .clip(inputShape)
                        .background(if (c.isDark) Color(0xFF1A231F) else Color.White)
                        .border(
                            width = if (inputFocused) 1.3.dp else 1.dp,
                            color = if (inputFocused) c.accent.copy(alpha = 0.72f) else c.border,
                            shape = inputShape,
                        )
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicTextField(
                        value = draftText,
                        onValueChange = { draftText = it },
                        textStyle = TextStyle(
                            color = c.text,
                            fontSize = 14.5.sp,
                            lineHeight = 20.sp,
                        ),
                        cursorBrush = SolidColor(c.accent),
                        maxLines = 4,
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { inputFocused = it.isFocused },
                        decorationBox = { innerTextField ->
                            Box(
                                Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (draftText.isEmpty()) {
                                    Text(
                                        "输入或粘贴文字…",
                                        color = c.text3,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                innerTextField()
                            }
                        },
                    )
                }

                CircleIconButton(icon = Icons.Outlined.Schedule, contentDescription = "待发送", size = 36.dp,
                        bg = c.fill, tint = c.text2, bordered = false, onClick = { showOutbox = true })
                val canSend = (draftText.isNotBlank() || draftImage != null) && !state.busy
                val needTarget = reselect || (sensitive && activeTarget?.onlineForPrivateSend() != true)
                Box(
                    Modifier
                        .height(42.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (canSend) c.accent else c.fill)
                        .clickable(enabled = canSend) {
                            if (needTarget) {
                                if (sensitive) onMessage(PrivateText.QUEUE_HINT)
                                showTargetSheet = true
                                return@clickable
                            }
                            val t = activeTarget ?: run {
                                showOutbox = true
                                return@clickable
                            }
                            val img = draftImage
                            val txt = draftText.trim()
                            val original = draftText
                            guarded(t, txt) { chosen ->
                                if (draftText != original || draftImage != img) {
                                    onMessage("草稿已变化，请重新确认")
                                } else if (chosen is SendTarget.Remote) {
                                    onRemoteMessage(chosen, txt, img) {
                                        if (draftText == original && draftImage == img) {
                                            draftText = ""
                                            draftImage = null
                                        }
                                    }
                                } else if (img != null) {
                                    onSendImage(img.uri, img.name, txt, chosen)
                                    draftImage = null
                                    draftText = ""
                                } else if (txt.isNotEmpty()) {
                                    onSendText(txt, chosen)
                                    draftText = ""
                                }
                            }
                        }
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (needTarget) "重选" else if (activeTarget == null ||
                            (activeTarget is SendTarget.Remote && !activeTarget.online)) "暂存" else "发送",
                        color = if (!canSend) c.text3 else c.onAccent,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }

    // ---- 设备/通道选择 ModalBottomSheet ----
    if (showTargetSheet) {
        FerrySheet(onDismiss = { showTargetSheet = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp, start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("选择发送目标", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Text("${targets.size} 台设备", color = c.text3, fontSize = 12.sp)
                }
                if (targets.isEmpty()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(c.fill)
                            .padding(vertical = 22.dp, horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("请连接同一局域网、蓝牙，或在「设置 → 绑定设备」配对。", color = c.text2, fontSize = 13.sp)
                    }
                } else {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        targets.forEach { t ->
                            TargetSheetRow(
                                target = t,
                                selected = t.key == activeTarget?.key,
                                onClick = {
                                    onSelectTarget(t.selectionKey())
                                    showTargetSheet = false
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- 清空确认 ModalBottomSheet ----
    if (showClearSheet) {
        FerrySheet(onDismiss = { showClearSheet = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("清空未收藏的记录？", color = c.text, fontSize = 16.5.sp, fontWeight = FontWeight.Bold)
                Text(
                    "清空所有未收藏的文字和图片副本，收藏内容会保留。",
                    color = c.text2,
                    fontSize = 13.5.sp,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(c.dangerSoft)
                        .clickable {
                            showClearSheet = false
                            onClearAll()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("确认清空", color = c.danger, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(c.fill)
                        .clickable { showClearSheet = false },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("取消", color = c.text2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    // ---- 单条消息次级操作 ModalBottomSheet（Forest Sage 统一卡片配色）----
    actionSheetMessage?.let { msg ->
        val isUrl = msg.type == RealtimeType.TEXT && TextShareHelper.isHttpUrl(msg.text)
        val isImage = msg.type == RealtimeType.IMAGE
        val headerTitle = if (isImage) (msg.imageName?.takeIf { it.isNotBlank() } ?: "图片消息") else msg.text.trim()
        val directionLabel = if (msg.direction == RealtimeDirection.INCOMING) "来自 ${msg.peerAlias}" else "发给 ${msg.peerAlias}"
        FerrySheet(onDismiss = { actionSheetMessage = null }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 顶部消息摘要卡（森绿柔底徽章 + 文件名/摘要 + 通道元信息）
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(c.bg)
                        .border(1.dp, c.border, RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(c.accentSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (isImage) Icons.Outlined.Image else Icons.Outlined.Description,
                            contentDescription = null,
                            tint = c.accent,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            headerTitle,
                            color = c.text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "$directionLabel · ${msg.channel}",
                            color = c.text3,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // 主操作分组卡（与设置面板同源青黛森林绿卡片）
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(c.bg)
                        .border(1.dp, c.border, RoundedCornerShape(18.dp)),
                ) {
                    SheetActionRow(
                        icon = if (msg.starred) Icons.Rounded.Star else Icons.Outlined.StarOutline,
                        label = if (msg.starred) "取消收藏" else "收藏",
                        iconTint = c.accent, iconBg = c.accentSoft,
                        onClick = { actionSheetMessage = null; RealtimeStore.toggleStar(msg.id) },
                    )
                    HorizontalDivider(color = c.fill, modifier = Modifier.padding(start = 62.dp, end = 14.dp))
                    if (isUrl) {
                        SheetActionRow(
                            icon = Icons.AutoMirrored.Outlined.OpenInNew,
                            label = "打开链接",
                            iconTint = c.bt,
                            iconBg = c.btSoft,
                            onClick = {
                                actionSheetMessage = null
                                onOpenUrl(msg.text.trim())
                            },
                        )
                        HorizontalDivider(
                            color = c.fill,
                            thickness = 1.dp,
                            modifier = Modifier.padding(start = 62.dp, end = 14.dp),
                        )
                    }
                    if (isImage) {
                        SheetActionRow(
                            icon = Icons.Outlined.Share,
                            label = "分享图片",
                            iconTint = c.accent,
                            iconBg = c.accentSoft,
                            onClick = {
                                actionSheetMessage = null
                                shareImage(msg)
                            },
                        )
                        HorizontalDivider(color = c.fill, modifier = Modifier.padding(start = 62.dp, end = 14.dp))
                    }
                    SheetActionRow(
                        icon = if (isImage) Icons.Outlined.Download else Icons.Outlined.Description,
                        label = if (isImage) "保存原图" else "导出为 .md",
                        iconTint = c.accent,
                        iconBg = c.accentSoft,
                        onClick = {
                            actionSheetMessage = null
                            if (isImage) requestSaveImage(msg)
                            else requestSaveMd(msg.text)
                        },
                    )
                    HorizontalDivider(
                        color = c.fill,
                        thickness = 1.dp,
                        modifier = Modifier.padding(start = 62.dp, end = 14.dp),
                    )
                    SheetActionRow(
                        icon = Icons.Outlined.Refresh,
                        label = "重新发送",
                        iconTint = c.bt,
                        iconBg = c.btSoft,
                        onClick = {
                            actionSheetMessage = null
                            resend(msg)
                        },
                    )
                }

                // 独立柔和危险操作按钮（仅此处使用警示红）
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(c.dangerSoft)
                        .border(1.dp, c.danger.copy(alpha = 0.22f), RoundedCornerShape(16.dp))
                        .clickable {
                            actionSheetMessage = null
                            onDelete(msg.id)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.Outlined.DeleteOutline,
                        contentDescription = null,
                        tint = c.danger,
                        modifier = Modifier.size(19.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "删除此条记录",
                        color = c.danger,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }

    confirmRetry?.let { (msg, requested) ->
        AlertDialog(
            onDismissRequest = { confirmRetry = null },
            containerColor = c.surface,
            title = { Text("确认重发对象", color = c.text) },
            text = {
                Text(
                    "原发送目标为 ${msg.peerAlias}（${msg.channel}）。确认改发给 ${targetDeviceName(requested)}（${targetSubtitle(requested)}）？",
                    color = c.text2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRetry = null
                    val current = targets.singleOrNull { it.key == requested.key && it.recipientKey() == requested.recipientKey() }
                    if (current == null) onMessage("所选设备已离线") else guarded(current, msg.text) { onResend(msg, it) }
                }) { Text("确认发送", color = c.accent) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRetry = null }) { Text("取消", color = c.text2) }
            },
        )
    }

    errorDetailMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { errorDetailMessage = null },
            containerColor = c.surface,
            title = { Text("发送失败", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    msg.errorMessage?.takeIf { it.isNotBlank() } ?: "发送过程中出现未知错误，请检查对方设备是否在线。",
                    color = c.text2,
                    fontSize = 13.5.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    errorDetailMessage = null
                    resend(msg)
                }) { Text("重发", color = c.accent, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { errorDetailMessage = null }) { Text("关闭", color = c.text2) }
            },
        )
    }

    previewMessage?.let { msg ->
        RealtimeImageLightbox(
            msg = msg,
            onDismiss = { previewMessage = null },
            copySuccess = state.realtimeCopyFeedback?.takeIf { it.messageId == msg.id }?.success,
            onCopy = { onCopy(msg) },
            onShare = { shareImage(msg) },
            onSave = { requestSaveImage(msg) },
        )
    }
}

/** 默认依次为局域网、已绑定的在线设备、蓝牙及可暂存的离线设备。 */
internal fun sortRealtimeTargets(targets: List<SendTarget>): List<SendTarget> {
    return targets.sortedBy { target ->
        when (target) {
            is SendTarget.Lan, is SendTarget.Fav -> 0
            is SendTarget.Remote -> if (target.lan != null) 0 else if (target.online) 1 else 3
            is SendTarget.Bt -> 2
        }
    }
}

private val individualPin = Regex("[a-fA-F0-9]{64}")

/** 已绑定设备始终使用包含绑定代次的键。只有独立的 HTTPS 指纹能在手选局域网设备后跨通道认回。 */
internal fun SendTarget.selectionKey(): String {
    val device = when (this) {
        is SendTarget.Lan -> this.device
        is SendTarget.Fav -> online
        else -> null
    }
    if (device != null && device.isHttps && !device.hasSharedIdentity && device.fingerprint.matches(individualPin)) {
        return "pinned:" + device.fingerprint.lowercase()
    }
    return if (this is SendTarget.Fav) key + "@" + online?.key else key
}

/** 手动选过的设备消失时保留草稿，不能把发送目标改成碰巧在线的另一台。 */
internal fun pickRealtimeTarget(targets: List<SendTarget>, manualKey: String?): SendTarget? {
    if (manualKey.isNullOrBlank()) return targets.firstOrNull()
    return targets.singleOrNull {
        it.key == manualKey || it.selectionKey() == manualKey ||
            (it is SendTarget.Remote && it.peer.line.isBlank() && it.peer.verified && it.peer.fingerprint.matches(individualPin) &&
                !it.peer.fingerprint.equals(com.lsdlite.model.LEGACY_SHARED_FINGERPRINT, ignoreCase = true) &&
                manualKey == "pinned:" + it.peer.fingerprint.lowercase())
    }
}

private fun startsNewGroup(list: List<RealtimeMessage>, index: Int): Boolean {
    if (index == 0) return true
    val prev = list[index - 1]
    val cur = list[index]
    if (prev.direction != cur.direction) return true
    if (prev.peerAlias != cur.peerAlias) return true
    if (prev.channel != cur.channel) return true
    return abs(cur.timestampMs - prev.timestampMs) > 60_000L
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RealtimeBubbleRow(
    msg: RealtimeMessage,
    showHeader: Boolean,
    expanded: Boolean,
    copied: Boolean,
    onToggleExpand: () -> Unit,
    onCopy: () -> Unit,
    onMore: () -> Unit,
    onErrorTap: () -> Unit,
    onPreviewImage: () -> Unit,
) {
    val c = Ferry.colors
    val isMe = msg.direction == RealtimeDirection.OUTGOING
    val isBt = msg.channel == "蓝牙"
    val isUrl = msg.type == RealtimeType.TEXT && TextShareHelper.isHttpUrl(msg.text)
    val isLongText = msg.type == RealtimeType.TEXT && (msg.text.count { it == '\n' } >= 5 || msg.text.length > 180)

    // 严格对齐主题气泡色：对方纯白 / 深灰，本机浅森绿 / 深森绿
    val bubbleBg = if (isMe) {
        if (c.isDark) Color(0xFF17372B) else Color(0xFFE3F2EB)
    } else {
        if (c.isDark) Color(0xFF1A231F) else Color.White
    }
    val bubbleBorder = when {
        isMe && msg.failed -> c.danger.copy(alpha = 0.6f)
        isMe -> if (c.isDark) Color(0x4738A881) else Color(0x261D6A52)
        else -> c.border
    }
    val shape = RoundedCornerShape(
        topStart = if (isMe) 15.dp else (if (showHeader) 5.dp else 15.dp),
        topEnd = if (isMe) (if (showHeader) 5.dp else 15.dp) else 15.dp,
        bottomStart = 15.dp,
        bottomEnd = 15.dp,
    )

    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (isMe) Alignment.End else Alignment.Start,
    ) {
        if (showHeader || msg.starred) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 5.dp),
            ) {
                Text(
                    if (isMe) "我 → ${msg.peerAlias}" else msg.peerAlias,
                    color = c.text2,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text("·", color = c.text3, fontSize = 11.sp)
                Row(
                    Modifier
                        .clip(CircleShape)
                        .background(if (isBt) c.btSoft else c.wifiSoft)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Box(
                        Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(if (isBt) c.bt else c.wifi),
                    )
                    Text(
                        if (isBt) "蓝牙" else "局域网",
                        color = if (isBt) c.bt else c.wifi,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text("·", color = c.text3, fontSize = 11.sp)
                if (msg.starred) Icon(Icons.Rounded.Star, "已收藏", tint = c.accent, modifier = Modifier.size(15.dp))
                Text(formatRealtimeTime(msg.timestampMs), color = c.text3, fontSize = 11.sp)
            }
        }

        // 外侧紧凑横向操作组（高 28dp，短消息垂直居中、长消息/图片贴底对齐，不超高不悬空）
        val isTallBubble = msg.type == RealtimeType.IMAGE || msg.text.contains('\n') || msg.text.length > 26
        val copyPill: @Composable () -> Unit = {
            val pillBg = if (copied) c.accent else if (c.isDark) Color(0xFF1A231F) else Color.White
            Row(
                Modifier
                    .height(28.dp)
                    .clip(CircleShape)
                    .background(pillBg)
                    .border(1.dp, if (copied) c.accent else c.border, CircleShape)
                    .clickable(onClick = onCopy)
                    .padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    if (copied) Icons.Rounded.Check else Icons.Outlined.ContentCopy,
                    contentDescription = if (copied) "已复制" else "复制",
                    tint = if (copied) c.onAccent else c.accent,
                    modifier = Modifier.size(12.5.dp),
                )
                Text(
                    if (copied) "已复制" else "复制",
                    color = if (copied) c.onAccent else c.accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        val moreButton: @Composable () -> Unit = {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onMore),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.MoreHoriz,
                    contentDescription = "更多操作",
                    tint = c.text3,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        val actionBar: @Composable () -> Unit = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (isMe) {
                    moreButton()
                    copyPill()
                } else {
                    copyPill()
                    moreButton()
                }
            }
        }

        val bubbleBox: @Composable () -> Unit = {
            Column(
                Modifier
                    .widthIn(max = 264.dp)
                    .clip(shape)
                    .background(bubbleBg)
                    .border(1.dp, bubbleBorder, shape)
                    .combinedClickable(
                        onClick = {
                            if (msg.type == RealtimeType.IMAGE) onPreviewImage()
                        },
                        onLongClick = onMore,
                    )
                    .padding(
                        if (msg.type == RealtimeType.IMAGE && msg.text.isBlank()) {
                            PaddingValues(5.dp)
                        } else {
                            PaddingValues(horizontal = 13.dp, vertical = 9.dp)
                        },
                    ),
            ) {
                if (msg.type == RealtimeType.IMAGE) {
                    val bmp by loadThumbnailBitmap(msg.imagePath, maxDim = 640)
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(c.fill)
                            .combinedClickable(
                                onClick = onPreviewImage,
                                onLongClick = onMore,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (bmp != null) {
                            Image(
                                bitmap = bmp!!,
                                contentDescription = msg.imageName,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .widthIn(min = 90.dp, max = 210.dp)
                                    .heightIn(max = 240.dp),
                            )
                        } else {
                            Box(
                                Modifier.size(width = 150.dp, height = 100.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("加载图片…", color = c.text3, fontSize = 12.sp)
                            }
                        }
                    }
                    if (msg.text.isNotBlank()) {
                        Spacer(Modifier.height(7.dp))
                        MessageTextContent(
                            text = msg.text,
                            isUrl = false,
                            expanded = true,
                        )
                    }
                } else {
                    MessageTextContent(
                        text = msg.text,
                        isUrl = isUrl,
                        expanded = !isLongText || expanded,
                    )
                    if (isLongText) {
                        Text(
                            if (expanded) "收起" else "展开全文",
                            color = c.accent,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .clickable(onClick = onToggleExpand),
                        )
                    }
                }
            }
        }

        Row(
            verticalAlignment = if (isTallBubble) Alignment.Bottom else Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isMe) {
                actionBar()
                if (msg.failed) {
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(c.danger)
                            .clickable(onClick = onErrorTap),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.PriorityHigh,
                            contentDescription = "发送失败，点击查看原因",
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                Box(Modifier.weight(1f, fill = false), contentAlignment = Alignment.CenterEnd) {
                    bubbleBox()
                }
            } else {
                Box(Modifier.weight(1f, fill = false), contentAlignment = Alignment.CenterStart) {
                    bubbleBox()
                }
                actionBar()
            }
        }
    }
}

@Composable
private fun MessageTextContent(
    text: String,
    isUrl: Boolean,
    expanded: Boolean,
) {
    val c = Ferry.colors
    if (isUrl) {
        Text(
            text = text,
            color = c.accent,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 21.sp,
            textDecoration = TextDecoration.Underline,
            maxLines = if (expanded) Int.MAX_VALUE else 6,
            overflow = TextOverflow.Ellipsis,
        )
        return
    }

    if (text.contains("```")) {
        val parts = text.split("```")
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            parts.forEachIndexed { i, raw ->
                val chunk = raw.trim()
                if (chunk.isNotEmpty()) {
                    if (i % 2 == 1) {
                        val cleaned = raw.replaceFirst(FENCE_LANG_RE, "").trimEnd()
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (c.isDark) Color(0xFF101714) else Color(0xFFEDF3F0))
                                .border(1.dp, c.border, RoundedCornerShape(8.dp))
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = cleaned,
                                color = c.text,
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 19.sp,
                            )
                        }
                    } else {
                        Text(
                            text = chunk,
                            color = c.text,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            lineHeight = 21.sp,
                        )
                    }
                }
            }
        }
        return
    }

    if (text.contains('`')) {
        val annotated = buildAnnotatedString {
            var cursor = 0
            INLINE_CODE_RE.findAll(text).forEach { m ->
                if (m.range.first > cursor) {
                    append(text.substring(cursor, m.range.first))
                }
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.5.sp,
                        background = if (c.isDark) Color(0x33FFFFFF) else Color(0x14132820),
                    ),
                ) {
                    append(m.groupValues[1])
                }
                cursor = m.range.last + 1
            }
            if (cursor < text.length) {
                append(text.substring(cursor))
            }
        }
        Text(
            text = annotated,
            color = c.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 21.sp,
            maxLines = if (expanded) Int.MAX_VALUE else 6,
            overflow = TextOverflow.Ellipsis,
        )
        return
    }

    Text(
        text = text,
        color = c.text,
        fontSize = 15.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 21.sp,
        maxLines = if (expanded) Int.MAX_VALUE else 6,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun MicroToolChip(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    val c = Ferry.colors
    Row(
        Modifier
            .height(30.dp)
            .clip(CircleShape)
            .background(c.fill)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, null, tint = c.text2, modifier = Modifier.size(14.dp))
        Text(label, color = c.text2, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun TargetSheetRow(
    target: SendTarget,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = Ferry.colors
    val isBt = target is SendTarget.Bt
    val accent = if (isBt) c.bt else c.wifi
    val accentBg = if (isBt) c.btSoft else c.wifiSoft
    val rowShape = RoundedCornerShape(14.dp)

    Row(
        Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(if (selected) c.accentSoft else c.fill)
            .border(
                1.dp,
                if (selected) c.accent.copy(alpha = 0.3f) else Color.Transparent,
                rowShape,
            )
            .ferryChoice(selected, rowShape, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (selected) c.surface else accentBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (isBt) Icons.Outlined.Bluetooth else if (target is SendTarget.Remote) Icons.Outlined.Public else Icons.Outlined.Wifi,
                null,
                tint = accent,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(
                targetDeviceName(target),
                color = if (selected) c.onAccentSoft else c.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                targetSubtitle(target),
                color = c.text3,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Icon(Icons.Rounded.Check, null, tint = c.accent, modifier = Modifier.size(19.dp))
        }
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    label: String,
    iconTint: Color,
    iconBg: Color,
    onClick: () -> Unit,
) {
    val c = Ferry.colors
    Row(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = iconTint, modifier = Modifier.size(19.dp))
        }
        Text(
            label,
            color = c.text,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
        Icon(
            Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = c.text3,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun DraftImageStrip(image: RealtimeDraftImage, onRemove: () -> Unit) {
    val c = Ferry.colors
    val context = LocalContext.current
    val bmp by produceState<ImageBitmap?>(null, image.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(image.uri)?.use { inp ->
                    BitmapFactory.decodeStream(inp, null, bounds)
                }
                var sample = 1
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > 160) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                context.contentResolver.openInputStream(image.uri)?.use { inp ->
                    BitmapFactory.decodeStream(inp, null, opts)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }
    Row(
        Modifier
            .clip(RoundedCornerShape(11.dp))
            .background(if (c.isDark) Color(0xFF1A231F) else Color.White)
            .border(1.dp, c.border, RoundedCornerShape(11.dp))
            .padding(5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(c.fill),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) {
                Image(bmp!!, image.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Icon(Icons.Outlined.Image, null, tint = c.text3, modifier = Modifier.size(19.dp))
            }
        }
        Column(Modifier.weight(1f, fill = false)) {
            Text(image.name, color = c.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(humanSize(image.size), color = c.text3, fontSize = 10.5.sp)
        }
        Box(
            Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(c.fill)
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Close, "移除图片", tint = c.text2, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
fun RealtimeIncomingToast(
    msg: RealtimeMessage,
    onCopy: () -> Unit,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Ferry.colors
    val isBt = msg.channel == "蓝牙"
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(c.surface)
            .border(1.dp, c.border, RoundedCornerShape(15.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(if (isBt) c.bt else c.wifi))
            Spacer(Modifier.width(6.dp))
            Text(
                "来自 ${PrivateText.display(msg.peerAlias, "已连接设备")} · ${msg.channel}",
                color = c.text2,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                Icons.Outlined.Close,
                "关闭提醒",
                tint = c.text3,
                modifier = Modifier.size(18.dp).clickable(onClick = onDismiss),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            if (PrivateText.detected(msg.text)) PrivateText.HIDDEN_PREVIEW else if (msg.type == RealtimeType.IMAGE) {
                if (msg.text.isNotBlank()) "[图片] ${msg.text}"
                else "[图片] " + PrivateText.display(msg.imageName ?: "收到一张图片", "文件名已隐藏")
            } else msg.text,
            color = c.text,
            fontSize = 12.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(7.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (msg.type == RealtimeType.IMAGE) "复制图片" else "复制",
                color = c.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .clickable(onClick = onCopy)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.accent)
                    .clickable(onClick = onOpen)
                    .padding(horizontal = 11.dp, vertical = 4.dp),
            ) {
                Text("查看实时", color = c.onAccent, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun RealtimeImageLightbox(
    msg: RealtimeMessage,
    onDismiss: () -> Unit,
    copySuccess: Boolean?,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
) {
    val bmp by loadThumbnailBitmap(msg.imagePath, maxDim = 2048)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val meta = listOfNotNull(msg.imageDims, humanSize(msg.imageSize)).joinToString(" · ")

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xEB0D1512))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 84.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp!!,
                        contentDescription = msg.imageName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offset.x,
                                translationY = offset.y,
                            )
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onTap = { onDismiss() },
                                    onDoubleTap = {
                                        if (scale > 1.1f) {
                                            scale = 1f
                                            offset = Offset.Zero
                                        } else {
                                            scale = 2.4f
                                        }
                                    },
                                )
                            }
                            .pointerInput(Unit) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    val nextScale = (scale * zoom).coerceIn(1f, 4f)
                                    scale = nextScale
                                    offset = if (nextScale <= 1.02f) Offset.Zero else offset + pan
                                }
                            },
                    )
                } else {
                    Text("加载大图…", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
                }
            }

            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        msg.imageName ?: "图片",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (meta.isNotBlank()) {
                        Text(
                            meta,
                            color = Color.White.copy(alpha = 0.68f),
                            fontSize = 11.5.sp,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0x52FFFFFF))
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.Close, "关闭", tint = Color.White, modifier = Modifier.size(19.dp))
                }
            }

            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, bottom = 24.dp)
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(Color(0xCC1A2622))
                    .border(1.dp, Color(0x33FFFFFF), CircleShape)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LightboxCapsuleAction(
                    label = when (copySuccess) {
                        true -> "已复制"
                        false -> "复制失败"
                        null -> "复制图片"
                    },
                    icon = if (copySuccess == true) Icons.Rounded.Check else Icons.Outlined.ContentCopy,
                    onClick = onCopy,
                )
                Box(Modifier.width(1.dp).height(16.dp).background(Color(0x2EFFFFFF)))
                LightboxCapsuleAction("分享图片", Icons.Outlined.Share, onShare)
                Box(Modifier.width(1.dp).height(16.dp).background(Color(0x2EFFFFFF)))
                LightboxCapsuleAction(
                    label = "另存为",
                    icon = Icons.Outlined.Download,
                    onClick = onSave,
                )
            }
        }
    }
}

@Composable
private fun RowScope.LightboxCapsuleAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    BoxWithConstraints(
        Modifier
            .weight(1f)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .heightIn(min = 42.dp),
        contentAlignment = Alignment.Center,
    ) {
        val roomForIcon = maxWidth >= 29.dp + with(LocalDensity.current) { 52.sp.toDp() }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (roomForIcon) Icon(icon, null, tint = Color.White, modifier = Modifier.size(15.dp))
            Text(label, color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun loadThumbnailBitmap(path: String?, maxDim: Int) = produceState<ImageBitmap?>(
    initialValue = if (path.isNullOrBlank()) null else RealtimeStore.getCachedThumbnail(path, maxDim),
    key1 = path,
    key2 = maxDim,
) {
    if (path.isNullOrBlank()) {
        value = null
        return@produceState
    }
    RealtimeStore.getCachedThumbnail(path, maxDim)?.let { cached ->
        value = cached
        return@produceState
    }
    value = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(path)
            if (!file.exists()) return@runCatching null
            RealtimeStore.getCachedThumbnail(path, maxDim)?.let { return@runCatching it }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sample > maxDim) sample *= 2
            val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return@runCatching null
            RealtimeStore.putCachedThumbnail(path, maxDim, decoded)
        }.getOrNull()
    }
}

@Composable
private fun targetDeviceName(target: SendTarget?): String {
    val context = LocalContext.current
    val prefs = remember(context) { com.lsdlite.prefs.SettingsStore(context) }
    return target?.label(prefs) ?: "无在线设备"
}

private fun targetSubtitle(target: SendTarget): String = when (target) {
    is SendTarget.Remote -> target.route + " · 已绑定 · " + target.peer.id.takeLast(6)
    is SendTarget.Bt -> "蓝牙 SPP · 已连接"
    is SendTarget.Lan -> "局域网 Wi-Fi · ${target.device.ip}"
    is SendTarget.Fav -> "局域网 Wi-Fi · ${target.fav.ip}"
}

private fun formatRealtimeTime(ms: Long): String =
    TIME_FORMAT.get()?.format(Date(ms)).orEmpty()

internal fun readDraftImageMeta(context: Context, uri: Uri): RealtimeDraftImage {
    var name = "image.png"
    var size = -1L
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
            }
        }
    }
    return RealtimeDraftImage(uri, name, size)
}
