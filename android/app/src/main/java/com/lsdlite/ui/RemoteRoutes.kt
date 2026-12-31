package com.lsdlite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.UiState
import com.lsdlite.remote.RemoteController
import kotlinx.coroutines.delay
import kotlinx.serialization.json.put

private const val PROJECT = "https://github.com/pdx418/Ferry"
private const val GUIDE_PATH = "desktop/packages/ferry_remote/REMOTE.md"
private const val CONNECTION = "设备通过 EMQX 或 Cloudflare 交换连接信息，再用 WebRTC 尝试加密直连。在线只代表双方能联系上。校园网、多层路由和移动网络下，直连成功率可能较低。"
private const val COST = "支持断点续传。EMQX 文件中转默认关闭，双方开启后仍需发送方按次同意。Cloudflare 按你的授权执行。应用内用量是估算，不能保证不产生费用。"

@Composable
internal fun RemoteFirstUse(cancel: () -> Unit, accept: () -> Unit) {
    var seconds by remember { mutableIntStateOf(3) }
    LaunchedEffect(Unit) {
        while (seconds > 0) {
            delay(1000)
            seconds--
        }
    }
    AlertDialog(onDismissRequest = cancel, containerColor = Ferry.colors.surface,
        title = { Text("远程互传 · 实验性功能", fontSize = 19.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallText(CONNECTION)
                RemoteHint(COST, true)
                SmallText("可在「远程互传 → 使用说明」离线查看详情。GitHub 文档见 $GUIDE_PATH。")
                GuideButton()
            }
        },
        confirmButton = {
            RemoteAction(if (seconds > 0) "我知道了（$seconds 秒）" else "我知道了",
                primary = true, enabled = seconds == 0, onClick = accept)
        },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } })
}

@Composable
private fun GuideButton() {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    TextButton(onClick = { failed = !openSecureLink(context, PROJECT, "github.com") }) { Text("打开 GitHub 仓库") }
    if (failed) SmallText("浏览器暂时不可用，可以在应用内查看说明。")
}

@Composable
internal fun RemoteGuide() {
    RemoteGroup("连接与配对") {
        SmallText(CONNECTION)
        SmallText("国内和国外线路分别配对，顺序不限。已有绑定会保留，新增或移除一条线路的设备不会改变另一条。配对、改名和移除都在「设置 → 绑定设备」。")
        SmallText("局域网和蓝牙独立使用。免确认发送仅跳过本机发送确认，不代表允许中转。")
    }
    RemoteGroup("用量与费用") {
        SmallText(COST)
        SmallText("按 UTC 自然月统计。EMQX 估算本机观察到的消息上下行和加密开销，无法覆盖其他设备的独立用量。Cloudflare 显示当前私人服务的密文中转统计。实际账单请到各自控制台核对。")
        SmallText("关闭中转不会关闭配对和在线消息。直连失败后保留进度，可换网重试。")
    }
    RemoteGroup("个人自建") {
        SmallText("使用兼容 Ferry 的服务或将其通过 Cloudflare Tunnel 发布为 HTTPS 域名。需要支持 /v1/ws、一次性配对和设备认证。域名本身不提供传输服务，速度和费用由网络、主机及服务商决定。")
        SmallText("GitHub · $GUIDE_PATH")
        GuideButton()
    }
}

@Composable
internal fun RemoteRoutes(state: UiState, controller: RemoteController, go: (RemotePage) -> Unit) {
    val service = state.remote
    val cloud = service.deployed && !service.emqxOnly
    val canAct = state.remoteLocal.action.isBlank()
    val cloudStatus = when {
        !cloud -> "未配置"
        !service.enabled || service.cloudPaused -> "已暂停"
        service.cloudAvailable -> "已连接"
        else -> "未连接"
    }
    RemoteHero("实验性功能", "跨网络传文件", "先配置线路，再到「设置 → 绑定设备」分别配对。")
    if (service.error.isNotBlank()) RemoteHint(service.error, true)
    if (service.deployed || !service.enabled) {
        RemoteGroup {
            RemoteToggle("启用远程互传", "局域网和蓝牙可独立使用。", service.enabled, canAct) {
                controller.command("settings") { put("enabled", it) }
            }
        }
    }
    FerryCard(padding = 0.dp) {
        Column {
            SettingsLink(Icons.Outlined.SwapHoriz, "国内线路 · EMQX",
                "使用自己的 EMQX 服务。直连失败可以按次授权加密中转。",
                when {
                    service.emqxHost.isBlank() -> "未配置"
                    !service.enabled || service.emqxPaused -> "已暂停"
                    service.emqxAvailable -> "已连接"
                    else -> "未连接"
                }) { go(RemotePage.EMQX) }
            SettingsLink(Icons.Outlined.Public, "国外线路 · Cloudflare",
                "部署免费地址或使用自有域名，支持网页链接分享。",
                if (service.personal) "未配置" else cloudStatus) { go(RemotePage.CLOUD) }
            SettingsLink(Icons.Outlined.Dns, "个人自建",
                "用自己的服务器或 Cloudflare Tunnel 接入兼容服务。",
                if (service.personal) cloudStatus else "配置", last = true) { go(RemotePage.PERSONAL) }
        }
    }
    FerryCard(padding = 0.dp) {
        Column {
            SettingsLink(Icons.Outlined.Info, "使用说明", "实验性功能、用量估算和 GitHub 文档", last = true) { go(RemotePage.GUIDE) }
        }
    }
}

@Composable
internal fun CloudSettings(state: UiState, controller: RemoteController, personal: Boolean, go: (RemotePage) -> Unit) {
    val service = state.remote
    val existing = service.deployed && !service.emqxOnly
    val canAct = state.remoteLocal.action.isEmpty()
    val name = if (personal) "个人自建" else "国外线路"
    if (existing && service.personal != personal) {
        RemoteGroup("已有私人服务") {
            if (personal) SmallText("1　准备支持 /v1/ws 的 Ferry 服务。使用 Cloudflare Tunnel 时，将自己的 HTTPS 子域名指向该服务。\n2　在未绑定其他服务的设备上核对域名，使用一次性配对码加入。")
            SmallText("Cloudflare 与自建服务共用一个 HTTPS 服务位置。本机已接入另一项，不会覆盖现有绑定。EMQX 可以同时使用。")
        }
        return
    }
    if (personal) {
        RemoteGroup("接入已有服务") {
            SmallText("1　部署兼容 Ferry 的服务，使用自己的 HTTPS 子域名。使用 Tunnel 时，将已发布的主机名指向该服务，并支持 /v1/ws。")
            SmallText("2　从已连接的设备获取一次性邀请码。地址和邀请域名必须完全一致。")
            RemoteHint("普通网页、代理订阅或裸域名不能直接用来传文件。速度与用量受主机和服务商限制。")
        }
    } else if (!existing) {
        RemoteGroup("在这台设备创建服务") {
            SmallText("还没有私人服务时，在一台设备上部署一次。已有 EMQX 绑定会保留。")
            RemoteAction("开始部署", Modifier.fillMaxWidth(), primary = true,
                enabled = canAct && service.pairing(false) == null) { go(RemotePage.DEPLOY) }
        }
    }
    if (existing) {
        RemoteGroup(service.domain) {
            RemoteToggle("启用$name", if (service.cloudAvailable) "已连接" else service.cloudError.ifBlank { "等待连接" },
                !service.cloudPaused, canAct) { value -> controller.command("settings") { put("cloudPaused", !value) } }
            var diagnostics by remember { mutableStateOf(false) }
            RemoteAction("检测连接", Modifier.fillMaxWidth()) { diagnostics = true }
            if (diagnostics) Diagnostics(service) { diagnostics = false }
        }
    }
    SmallText("配对请到「设置 → 绑定设备」。国内和国外线路可以同时使用。")
}
