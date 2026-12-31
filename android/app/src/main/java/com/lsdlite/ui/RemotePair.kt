package com.lsdlite.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.lsdlite.UiState
import com.lsdlite.remote.RemoteController
import com.lsdlite.remote.RemoteState
import kotlinx.serialization.json.put

internal fun invitationQr(value: String): Bitmap {
    require(value.isNotBlank() && value.length <= 4096)
    val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 1, 1, mapOf(
        EncodeHintType.CHARACTER_SET to "UTF-8",
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 4,
    ))
    val pixels = IntArray(matrix.width * matrix.height) {
        if (matrix[it % matrix.width, it / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

@Composable
private fun CameraPreviewPane(onCode: (String) -> Unit, onError: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val result by rememberUpdatedState(onCode)
    val failed by rememberUpdatedState(onError)
    val scanner = remember(context) {
        BarcodeView(context).apply {
            isUseTextureView = true
            setMarginFraction(.07)
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
        }
    }
    DisposableEffect(owner, scanner) {
        var attached = true
        var reading = false
        scanner.addStateListener(object : CameraPreview.StateListener {
            override fun previewSized() = Unit
            override fun previewStarted() = Unit
            override fun previewStopped() = Unit
            override fun cameraClosed() = Unit
            override fun cameraError(error: Exception) {
                if (attached && reading) failed()
            }
        })
        fun pause() {
            reading = false
            scanner.stopDecoding()
            scanner.pause()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                        PackageManager.PERMISSION_GRANTED) {
                        failed()
                    } else runCatching {
                        reading = true
                        scanner.decodeSingle { decoded ->
                            if (attached && reading) {
                                pause()
                                result(decoded.text.orEmpty())
                            }
                        }
                        scanner.resume()
                    }.onFailure { failed() }
                }
                Lifecycle.Event.ON_PAUSE -> pause()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            attached = false
            owner.lifecycle.removeObserver(observer)
            pause()
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(18.dp)).background(Color.Black)) {
        AndroidView(factory = { scanner }, modifier = Modifier.matchParentSize())
        Box(Modifier.align(Alignment.Center).fillMaxSize(.86f).border(2.dp, Color.White, RoundedCornerShape(15.dp)))
    }
}

private fun RemoteState.pairConnected(domestic: Boolean) = when {
    domestic -> emqxConnected
    emqxHost.isNotBlank() -> cloudConnected
    else -> connected
}

internal fun RemoteState.pairWaitTitle(domestic: Boolean = pair?.emqx == true) = when {
    !online -> "等待网络恢复"
    !pairConnected(domestic) -> if (domestic) "正在连接国内线路" else "正在连接私人服务"
    else -> "正在等待原设备"
}

@Composable
internal fun PairContent(state: UiState, controller: RemoteController, host: Boolean, back: () -> Unit, domestic: Boolean = false, personal: Boolean = false) {
    ProtectRemoteSecrets()
    val service = state.remote
    val pair = service.pairing(domestic)
    val emqx = domestic
    val line = if (domestic) "emqx" else "cloud"
    val peers = service.targets.filter { it.line == line }
    fun pairingCommand(op: String) = controller.command(op) { put("line", line) }
    val invite = if (emqx) "inviteEmqx" else "invite"
    val lineError = if (emqx) service.emqxError else service.cloudError.ifBlank { service.error }
    val context = LocalContext.current
    val active = state.remoteLocal.action.isNotEmpty()
    val expires = pair?.expires ?: 0L
    val now = nowUntil(expires)
    val expired = pair?.phase == "expired" || (expires > 0L && now >= expires)
    var code by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var tunnel by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    var waiting by remember { mutableStateOf(false) }
    val initialKeys = remember { peers.map { it.key }.toSet() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scanning = granted
        if (!granted) hint = "未获得相机权限，可以在下方粘贴原设备的邀请码。"
    }
    val complete = pair == null && waiting && peers.any { it.key !in initialKeys }
    LaunchedEffect(pair, complete) {
        if (pair != null) waiting = true
        if (complete) back()
    }
    if (complete) return
    fun join(input: String) {
        val clean = input.trim()
        scanning = false
        hint = ""
        if (clean.isEmpty() || clean.length > 4096 || clean.any { it < ' ' }) {
            hint = "二维码内容无效，请使用 Ferry 的一次性邀请码。"
            return
        }
        if (clean.startsWith("ferry://join/emqx/") != emqx) {
            hint = "配对码属于另一条线路，请返回选择对应的线路。"
            return
        }
        val expected = address.trim()
        if (personal && expected.isBlank()) {
            hint = "请先输入兼容服务的域名。"
            return
        }
        code = ""
        controller.command("join") {
            put("line", line)
            put("code", clean)
            if (personal) put("privateHost", expected)
        }
    }
    when {
        pair?.phase == "activating" -> RemoteGroup("正在完成绑定") {
            SmallText("正在等待「" + pair.name.ifBlank { "另一台设备" } + "」确认连接。请保持两端在线，切换网络后会继续。")
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Ferry.colors.accent, trackColor = Ferry.colors.fill)
            RemoteAction("取消配对", Modifier.fillMaxWidth(), danger = true, enabled = !active) {
                pairingCommand("deny"); back()
            }
        }
        expired || pair?.phase == "error" -> RemoteGroup(if (expired) "邀请码已过期" else "配对未完成") {
            SmallText(pair?.error?.takeIf { it.isNotBlank() } ?: "请在原设备上生成新的邀请码。")
            RemoteAction(if (host) "刷新邀请码" else "重新扫码", Modifier.fillMaxWidth(), primary = true, enabled = !active) {
                pairingCommand(if (host) invite else "deny")
            }
        }
        pair?.phase == "confirm" -> RemoteGroup(if (pair.role == "host") "核对配对信息" else "等待原设备确认") {
            SmallText("正在与「" + pair.name.ifBlank { "新设备" } + "」配对。请在两台设备上核对下方六位数字。")
            val valid = pair.digits.matches(Regex("[0-9]{6}"))
            if (valid) Text(pair.digits.chunked(3).joinToString(" "), color = Ferry.colors.onAccentSoft,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 30.sp,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp))
            if (pair.role == "host") RemoteAction("数字一致，确认绑定", Modifier.fillMaxWidth(),
                primary = true, enabled = !active && valid) { pairingCommand("confirm") }
            else SmallText("请在原设备上确认绑定。")
            RemoteAction("拒绝本次绑定", Modifier.fillMaxWidth(), danger = true, enabled = !active) {
                pairingCommand("deny"); back()
            }
        }
        host -> RemoteGroup("用另一台设备扫码") {
            SmallText(if (emqx) "另一台设备也要连接同一个 EMQX 部署，再选择「设置 → 绑定设备 → 国内线路设备 → 加入配对」。"
                else if (service.personal) "在另一台设备选择「设置 → 绑定设备 → 加入个人自建配对」，并核对域名。"
                else "在另一台设备打开「设置 → 绑定设备 → 加入国外线路配对」。")
            if (!pair?.code.isNullOrBlank()) {
                val invitation = requireNotNull(pair).code
                val matrix = remember(invitation) { runCatching { invitationQr(invitation).asImageBitmap() }.getOrNull() }
                if (matrix != null) Image(matrix, "一次性配对码",
                    Modifier.align(Alignment.CenterHorizontally).widthIn(max = 248.dp).fillMaxWidth()
                        .aspectRatio(1f).clip(RoundedCornerShape(12.dp)), filterQuality = FilterQuality.None)
                SmallText((if (emqx) service.emqxHost else service.domain) + " · " + remaining(expires - now) + " 后失效")
                RemoteAction("复制一次性邀请码", Modifier.fillMaxWidth()) {
                    hint = if (copySensitive(context, "Ferry 一次性邀请码", invitation)) "已复制邀请码" else "复制失败，请重试"
                }
                RemoteAction("取消本次邀请", Modifier.fillMaxWidth(), danger = true, enabled = !active) {
                    pairingCommand("deny"); back()
                }
            } else RemoteAction(if (active) "正在生成邀请码…" else "生成邀请码", Modifier.fillMaxWidth(), primary = true,
                enabled = service.active && !active) { pairingCommand(invite) }
        }
        pair != null || active -> RemoteGroup(service.pairWaitTitle(emqx)) {
            when {
                !service.online -> RemoteHint("网络已断开，恢复后会自动重连。", warning = true)
                !service.pairConnected(emqx) && lineError.isNotBlank() -> RemoteHint(lineError, warning = true)
                !service.pairConnected(emqx) -> SmallText("连接成功后，原设备才能收到配对请求。")
                else -> SmallText("两端出现验证数字后，请先确认数字一致。")
            }
            RemoteAction("取消配对", enabled = !active) { pairingCommand("deny"); back() }
        }
        else -> RemoteGroup("扫描配对码") {
            if (scanning) {
                CameraPreviewPane(onCode = ::join, onError = {
                    scanning = false
                    hint = "相机暂时不可用。请检查权限或粘贴原设备的邀请码。"
                })
                RemoteAction("关闭相机", Modifier.fillMaxWidth()) { scanning = false }
            } else {
                Icon(Icons.Outlined.QrCodeScanner, null, tint = Ferry.colors.onAccentSoft,
                    modifier = Modifier.align(Alignment.CenterHorizontally).size(68.dp))
                if (personal) {
                    if (!active) RemoteSegments(listOf(0 to "个人服务器", 1 to "域名 + Tunnel"), if (tunnel) 1 else 0) { index ->
                        if ((index == 1) != tunnel) {
                            tunnel = index == 1
                            address = ""
                            code = ""
                            hint = ""
                        }
                    }
                    SmallText(if (tunnel)
                        "1　在运行 Ferry 服务的主机上连接 cloudflared，发布支持 WebSocket 的 HTTPS 子域名。Tunnel 会经 Cloudflare 转发。"
                        else "1　在自己的服务器部署兼容 Ferry 的服务，启用 HTTPS、WebSocket 和设备认证。")
                    SmallText(if (tunnel) "2　Cloudflare 控制台 → Tunnel → 已发布的应用 → 公开主机名"
                        else "2　服务器管理 → Ferry 服务 → HTTPS 入口")
                    OutlinedTextField(value = address, enabled = !active, onValueChange = { if (it.length <= 265) address = it },
                        label = { Text("服务域名") }, placeholder = { Text("ferry.example.org") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                }
                SmallText(when {
                    personal -> "3　已授权设备 → 个人自建 → 出示配对码。核对服务域名与双方显示的数字。"
                    emqx -> "已绑定设备 → 国内线路 · EMQX → 出示配对码"
                    else -> "已绑定设备 → 国外线路 · Cloudflare → 出示配对码"
                })
                RemoteAction("扫码配对", Modifier.fillMaxWidth(), primary = true, enabled = !active && (!personal || address.isNotBlank())) {
                    hint = ""
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED) scanning = true
                    else permission.launch(Manifest.permission.CAMERA)
                }
                SmallText("无法扫码时，在另一台设备选择「复制一次性邀请码」。")
                OutlinedTextField(
                    value = code, enabled = !active, onValueChange = { if (it.length <= 4096) code = it },
                    label = { Text("或粘贴一次性邀请码") }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                )
                RemoteAction("用邀请码加入", Modifier.fillMaxWidth(), enabled = !active && code.isNotBlank() && (!personal || address.isNotBlank())) { join(code) }
            }
        }
    }
    if (hint.isNotBlank()) RemoteHint(hint)
    RemoteHint(if (emqx) "仅限同一 EMQX 部署的设备。配对码不含客户端密码，请勿公开分享。"
        else "只绑定自己信任的设备。邀请码仅可使用一次，加入已有服务无需提供 Cloudflare Token。")
}
