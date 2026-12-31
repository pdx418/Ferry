package com.lsdlite.webshare

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.LaptopWindows
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.model.PickedFile
import com.lsdlite.realtime.WechatPaste
import com.lsdlite.ui.Ferry
import com.lsdlite.ui.FerryCard
import com.lsdlite.ui.ferryChoice
import com.lsdlite.ui.ferrySlide
import com.lsdlite.ui.ferryInk
import com.lsdlite.ui.PillButton
import com.lsdlite.ui.PillStyle
import com.lsdlite.ui.PrimaryButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

private enum class HotspotUiState { Starting, Active, Error, LanFallback }
private enum class PeerMode { Phone, Pc }

private fun generateFourDigitPin(): String {
    val rng = SecureRandom()
    return (0 until 4).joinToString("") { rng.nextInt(10).toString() }
}

@Composable
fun WebShareScreen(
    files: List<PickedFile>,
    onToast: (String) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = Ferry.colors

    var pinEnabled by remember { mutableStateOf(true) }
    var currentPin by remember { mutableStateOf(generateFourDigitPin()) }
    var autoAccept by remember { mutableStateOf(true) }
    var peerMode by remember { mutableStateOf(PeerMode.Phone) }
    var showPassword by remember { mutableStateOf(false) }

    var hotspotState by remember { mutableStateOf(HotspotUiState.Starting) }
    var hotspotSession by remember { mutableStateOf<AndroidHotspotSession?>(null) }
    var hotspotError by remember { mutableStateOf<String?>(null) }
    var lanIp by remember { mutableStateOf<String?>(null) }
    var serverPort by remember { mutableIntStateOf(53318) }
    var serverError by remember { mutableStateOf<String?>(null) }

    val server = remember(files) {
        WebShareServer(
            context = context.applicationContext,
            files = files,
            initialPin = currentPin,
            initialAutoAccept = autoAccept,
        )
    }

    val sessions by server.sessions.collectAsState()

    fun copyText(text: String, tip: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        WechatPaste.clear()
        cm.setPrimaryClip(ClipData.newPlainText("Ferry", text))
        onToast(tip)
    }

    fun startHotspotFlow() {
        scope.launch {
            hotspotState = HotspotUiState.Starting
            hotspotError = null
            hotspotSession?.close()
            hotspotSession = null
            try {
                val sess = LocalHotspotHelper.startLocalOnlyHotspot(context)
                hotspotSession = sess
                hotspotState = HotspotUiState.Active
            } catch (e: Exception) {
                hotspotError = e.message ?: "启动临时热点失败"
                lanIp = withContext(Dispatchers.IO) { LocalHotspotHelper.findBestLanIp() }
                hotspotState = HotspotUiState.Error
            }
        }
    }

    val askHotspotPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (LocalHotspotHelper.requiredPermissions().all { granted[it] == true }) {
            startHotspotFlow()
        } else {
            hotspotError = if (Build.VERSION.SDK_INT >= 33) {
                "未授予附近 Wi-Fi 设备权限，可点击「改用局域网」或重新授权"
            } else {
                "此系统开启临时热点需要精确位置权限，可改用局域网或重新授权"
            }
            scope.launch {
                lanIp = withContext(Dispatchers.IO) { LocalHotspotHelper.findBestLanIp() }
                hotspotState = HotspotUiState.Error
            }
        }
    }

    fun requestAndStartHotspot() {
        if (LocalHotspotHelper.hasPermissions(context)) {
            startHotspotFlow()
        } else {
            askHotspotPerm.launch(LocalHotspotHelper.requiredPermissions())
        }
    }

    LaunchedEffect(Unit) {
        try {
            serverPort = withContext(Dispatchers.IO) { server.start() }
            if (Build.VERSION.SDK_INT < 33) {
                // On legacy systems only an explicit hotspot action should request location.
                lanIp = withContext(Dispatchers.IO) { LocalHotspotHelper.findBestLanIp() }
                hotspotState = HotspotUiState.LanFallback
            } else {
                requestAndStartHotspot()
            }
        } catch (e: Exception) {
            serverError = e.message ?: "无法启动网页快传服务"
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            server.stop()
            hotspotSession?.close()
            hotspotSession = null
        }
    }

    BackHandler(onBack = onClose)

    val activeIp = when (hotspotState) {
        HotspotUiState.Active -> hotspotSession?.gatewayIp
        HotspotUiState.LanFallback -> lanIp
        else -> null
    }
    val activePin = if (pinEnabled) currentPin else null
    val baseUrl = activeIp?.let { "http://$it:$serverPort" }
    val urlWithPin = baseUrl?.let { u ->
        if (activePin != null) "$u/?pin=$activePin" else u
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top AppBar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.surface)
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = c.text)
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = "网页链接分享",
                color = c.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "${files.size} 项",
                color = c.onAccentSoft,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .padding(end = 10.dp)
                    .clip(CircleShape)
                    .background(c.accentSoft)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (serverError != null) {
                FerryCard {
                    Text("网页服务启动失败", color = c.danger, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(serverError!!, color = c.text2, fontSize = 13.sp)
                }
                return@Column
            }

            // 1. 热点托管状态卡
            FerryCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (hotspotState == HotspotUiState.Error) c.dangerSoft else c.accentSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Outlined.WifiTethering,
                            contentDescription = null,
                            tint = if (hotspotState == HotspotUiState.Error) c.danger else c.accent,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (hotspotState == HotspotUiState.LanFallback) "局域网分享" else "面对面临时热点",
                                color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(8.dp))
                            val (pillText, pillBg, pillFg) = when (hotspotState) {
                                HotspotUiState.Starting -> Triple("启动中…", c.accentSoft, c.onAccentSoft)
                                HotspotUiState.Active -> Triple("已开启", c.wifiSoft, c.wifi)
                                HotspotUiState.Error -> Triple("启动失败", c.dangerSoft, c.danger)
                                HotspotUiState.LanFallback -> Triple("局域网", c.fill, c.text2)
                            }
                            Text(
                                text = pillText,
                                color = pillFg,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(pillBg)
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (hotspotState == HotspotUiState.LanFallback) {
                                "使用当前局域网分享；对方需与本机连同一 Wi-Fi"
                            } else {
                                "免同一 Wi-Fi、零流量；返回上一页时自动关闭热点"
                            },
                            color = c.text3,
                            fontSize = 12.sp,
                        )
                    }
                }

                if (hotspotState == HotspotUiState.Error && hotspotError != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = hotspotError!!,
                        color = c.danger,
                        fontSize = 12.5.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(c.dangerSoft)
                            .padding(10.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton("重试热点", { requestAndStartHotspot() }, style = PillStyle.Accent)
                        PillButton("改用局域网", {
                            scope.launch {
                                lanIp = withContext(Dispatchers.IO) { LocalHotspotHelper.findBestLanIp() }
                                hotspotState = HotspotUiState.LanFallback
                            }
                        }, style = PillStyle.Neutral)
                    }
                } else if (hotspotState == HotspotUiState.LanFallback) {
                    Spacer(Modifier.height(10.dp))
                    PillButton("开启临时热点", { requestAndStartHotspot() }, style = PillStyle.Soft)
                }
            }

            // 2. 启动中 / 双二维码 / 电脑直连卡
            if (hotspotState == HotspotUiState.Starting) {
                FerryCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(color = c.accent, strokeWidth = 3.dp, modifier = Modifier.size(32.dp))
                        Spacer(Modifier.height(12.dp))
                        Text("正在自动拉起临时热点并生成连接码…", color = c.text, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text("退出本页时将自动关闭热点", color = c.text3, fontSize = 12.sp)
                    }
                }
            } else if (urlWithPin != null) {
                FerryCard {
                    WebSharePeerPicker(pc = peerMode == PeerMode.Pc) { pc ->
                        peerMode = if (pc) PeerMode.Pc else PeerMode.Phone
                    }

                    Spacer(Modifier.height(14.dp))

                    val sess = hotspotSession
                    if (peerMode == PeerMode.Phone) {
                        if (hotspotState == HotspotUiState.Active && sess != null) {
                            StepQrBlock(
                                step = "第 1 步 · 扫码连上临时热点",
                                subtitle = "Wi-Fi：${sess.ssid}",
                                qrData = LocalHotspotHelper.buildWifiQrPayload(sess.ssid, sess.passphrase),
                            )
                            Spacer(Modifier.height(12.dp))
                        }
                        StepQrBlock(
                            step = if (hotspotState == HotspotUiState.Active) "第 2 步 · 扫码打开下载页" else "扫码打开下载页",
                            subtitle = baseUrl.orEmpty(),
                            qrData = urlWithPin,
                        )
                    } else {
                        if (hotspotState == HotspotUiState.Active && sess != null) {
                            BigInfoRow(
                                label = "1. 电脑连接临时 Wi-Fi",
                                value = sess.ssid,
                                onCopy = { copyText(sess.ssid, "已复制 Wi-Fi 名称") },
                            )
                            Spacer(Modifier.height(10.dp))
                            BigInfoRow(
                                label = "热点密码",
                                value = if (showPassword) LocalHotspotHelper.formatPassphraseForDisplay(sess.passphrase) else "•••• ••••",
                                trailingIcon = if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                onTrailingClick = { showPassword = !showPassword },
                                onCopy = { copyText(sess.passphrase, "已复制热点密码") },
                            )
                            Spacer(Modifier.height(10.dp))
                        }
                        BigInfoRow(
                            label = if (hotspotState == HotspotUiState.Active) "2. 电脑浏览器打开网址" else "浏览器打开网址",
                            value = baseUrl.orEmpty(),
                            onCopy = { copyText(urlWithPin, "已复制下载链接") },
                        )
                        if (activePin != null) {
                            Spacer(Modifier.height(10.dp))
                            BigInfoRow(
                                label = "PIN 验证码（手输网址时使用）",
                                value = activePin,
                                onCopy = { copyText(activePin, "已复制 PIN 码") },
                            )
                        }
                        Spacer(Modifier.height(14.dp))
                        PrimaryButton(
                            text = "复制电脑连接卡片",
                            onClick = {
                                val lines = buildList {
                                    add("【Ferry 网页快传】")
                                    if (hotspotState == HotspotUiState.Active && sess != null) {
                                        add("1. 连接 Wi-Fi：${sess.ssid}  密码：${sess.passphrase}")
                                        add("2. 浏览器打开：$urlWithPin")
                                    } else {
                                        add("浏览器打开：$urlWithPin")
                                    }
                                    if (activePin != null) add("（若手输网址 $baseUrl，PIN 码为 $activePin）")
                                }
                                copyText(lines.joinToString("\n"), "已复制电脑连接卡片")
                            },
                            icon = Icons.Outlined.ContentCopy,
                        )
                    }
                }
            } else if (hotspotState == HotspotUiState.LanFallback) {
                FerryCard {
                    Text("未检测到局域网 Wi-Fi 地址", color = c.danger, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                    Spacer(Modifier.height(4.dp))
                    Text("请先连接 Wi-Fi 或切换回临时热点", color = c.text3, fontSize = 12.5.sp)
                }
            }

            // 3. 请求列表卡
            FerryCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("请求", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Text(
                        text = "${sessions.size} 台",
                        color = c.text2,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.fill)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (sessions.isEmpty()) {
                    Text("等待对方连接，扫码或打开网址后会自动出现在这里", color = c.text3, fontSize = 12.5.sp)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        sessions.forEach { peer ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(c.fill)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(peer.deviceInfo, color = c.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                                    Text(peer.ip, color = c.text3, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                                }
                                if (peer.pending) {
                                    PillButton("放行", { server.acceptSession(peer.sessionId) }, style = PillStyle.Accent, icon = Icons.Outlined.Check)
                                    Spacer(Modifier.width(6.dp))
                                    PillButton("拒绝", { server.declineSession(peer.sessionId) }, style = PillStyle.Neutral, icon = Icons.Outlined.Close)
                                } else {
                                    Text(
                                        text = "已放行",
                                        color = c.wifi,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(c.wifiSoft)
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. 放行设置卡
            FerryCard {
                Text("放行设置", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.fill)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("PIN 码保护", color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            if (pinEnabled) {
                                Spacer(Modifier.width(8.dp))
                                Row(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(c.accentSoft)
                                        .clickable {
                                            currentPin = generateFourDigitPin()
                                            server.pin = currentPin
                                            onToast("已刷新 PIN：$currentPin")
                                        }
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(currentPin, color = c.onAccentSoft, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                    Spacer(Modifier.width(3.dp))
                                    Icon(Icons.Outlined.Refresh, contentDescription = "换一个", tint = c.onAccentSoft, modifier = Modifier.size(13.dp))
                                }
                            }
                        }
                        Text("扫码自动携带，手输网址需验证", color = c.text3, fontSize = 11.5.sp)
                    }
                    Switch(
                        checked = pinEnabled,
                        onCheckedChange = {
                            pinEnabled = it
                            server.pin = if (it) currentPin else null
                        },
                        colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = c.accent),
                    )
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.fill)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("自动放行下载", color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("验证 PIN 后直接放行，无需再回手机点确认", color = c.text3, fontSize = 11.5.sp)
                    }
                    Switch(
                        checked = autoAccept,
                        onCheckedChange = {
                            autoAccept = it
                            server.autoAccept = it
                        },
                        colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = c.accent),
                    )
                }
            }
        }
    }
}

/** This control can be exercised without creating a hotspot. */
@Composable
internal fun WebSharePeerPicker(pc: Boolean, onChanged: (Boolean) -> Unit) {
    val c = Ferry.colors
    // 单一弹簧滑块分段切换（手机接收 / 电脑接收）
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup()
            .clip(RoundedCornerShape(12.dp))
            .background(c.fill)
            .padding(4.dp),
    ) {
        val gap = 4.dp
        val segWidth = ((maxWidth - gap) / 2f).coerceAtLeast(0.dp)
        // Both labels have a four-character title and a four-character detail.
        // Let the button and its indicator grow together on small screens.
        val density = LocalDensity.current
        val wrap = segWidth < 34.dp + with(density) { 120.sp.toDp() }
        val height = maxOf(36.dp, with(density) { (if (wrap) 30.sp else 15.sp).toDp() } + 10.dp)
        val slideX by ferrySlide(
            targetValue = if (!pc) 0.dp else segWidth + gap,
            animationSpec = spring(
                dampingRatio = 0.78f,
                stiffness = Spring.StiffnessMedium,
            ),
            label = "webShareModeSlide",
        )
        Box(
            modifier = Modifier
                .offset(x = slideX.coerceIn(0.dp, segWidth + gap))
                .width(segWidth)
                .height(height)
                .clip(RoundedCornerShape(9.dp))
                .background(c.surface),
        )
        Row(
            modifier = Modifier.fillMaxWidth().height(height),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SegmentChip(
                label = "手机接收（双二维码）",
                icon = Icons.Outlined.PhoneAndroid,
                selected = !pc,
                wrap = wrap,
                onClick = { onChanged(false) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            SegmentChip(
                label = "电脑接收（大字直连）",
                icon = Icons.Outlined.LaptopWindows,
                selected = pc,
                wrap = wrap,
                onClick = { onChanged(true) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun SegmentChip(
    label: String,
    wrap: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Ferry.colors
    val iconColor by ferryInk(
        targetValue = if (selected) c.accent else c.text2,
        animationSpec = tween(160),
        label = "segIconColor",
    )
    val textColor by ferryInk(
        targetValue = if (selected) c.text else c.text2,
        animationSpec = tween(160),
        label = "segTextColor",
    )
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .ferryChoice(selected, RoundedCornerShape(9.dp), onClick = onClick)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(
            text = if (wrap) label.substringBefore('（') + "\n" + label.substringAfter('（').removeSuffix("）") else label,
            modifier = Modifier.clearAndSetSemantics { text = AnnotatedString(label) },
            color = textColor,
            textAlign = TextAlign.Center,
            lineHeight = 15.sp,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = if (wrap) 2 else 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StepQrBlock(
    step: String,
    subtitle: String,
    qrData: String,
) {
    val c = Ferry.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.fill)
            .border(1.dp, c.border, RoundedCornerShape(14.dp))
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(step, color = c.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, color = c.text2, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(10.dp))
        QrCodeBox(data = qrData, modifier = Modifier.size(196.dp))
    }
}

@Composable
private fun BigInfoRow(
    label: String,
    value: String,
    trailingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onTrailingClick: (() -> Unit)? = null,
    onCopy: () -> Unit,
) {
    val c = Ferry.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(c.fill)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = c.text3, fontSize = 11.5.sp)
            Spacer(Modifier.height(3.dp))
            Text(
                text = value,
                color = c.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (trailingIcon != null && onTrailingClick != null) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onTrailingClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(trailingIcon, contentDescription = null, tint = c.text2, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(4.dp))
        }
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(c.accentSoft)
                .clickable(onClick = onCopy),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = "复制", tint = c.onAccentSoft, modifier = Modifier.size(16.dp))
        }
    }
}
