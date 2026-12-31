package com.lsdlite.ui

import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.MainViewModel
import com.lsdlite.UiState
import com.lsdlite.remote.*
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val CF_HOST = "dash.cloudflare.com"

@Composable
internal fun RemotePanel(
    state: UiState, vm: MainViewModel, page: RemotePage,
    go: (RemotePage) -> Unit, back: () -> Unit,
    nameOf: (RemotePeer) -> String, rename: (RemotePeer) -> Unit, localShare: () -> Unit,
) {
    val controller = vm.remote
    val status = state.remoteLocal
    val leave = {
        if (page == RemotePage.EMQX && status.verifyingEmqx) {
            if (state.remote.emqxChecking) controller.command("cancelEmqx")
        } else back()
    }
    BackHandler(onBack = leave)
    key(page) {
        RemoteBody(page.label, leave) {
            if (status.fault.isNotBlank()) {
                RemoteHint(status.fault, true)
                if (!status.ready) RemoteAction("重试") { controller.start() }
            }
            if (status.actionError.isNotBlank() && page != RemotePage.EMQX) RemoteHint(status.actionError, true)
            if (!status.ready && status.fault.isBlank()) SmallText("正在解锁本机远程身份…")
            if (!status.ready && page != RemotePage.SHARE) return@RemoteBody
            when (page) {
                RemotePage.HOME -> {
                    if (status.reminder) RevokeReminder(controller)
                    RemoteRoutes(state, controller, go)
                }
                RemotePage.MANAGE -> BindingDevices(state, controller, go, nameOf, rename)
                RemotePage.GUIDE -> RemoteGuide()
                RemotePage.CLOUD, RemotePage.PERSONAL ->
                    CloudSettings(state, controller, page == RemotePage.PERSONAL, go)
                RemotePage.PERSONAL_JOIN -> PairContent(state, controller, false, back, personal = true)
                RemotePage.DEPLOY -> if (!state.remote.deployed || state.remote.emqxOnly || status.deploying) {
                    Deployment(state, controller)
                } else {
                    if (status.reminder) RevokeReminder(controller)
                    CloudSettings(state, controller, false, go)
                }
                RemotePage.EMQX -> EmqxSettings(state, controller)
                RemotePage.EMQX_INVITE, RemotePage.EMQX_JOIN ->
                    PairContent(state, controller, page == RemotePage.EMQX_INVITE, back, domestic = true)
                RemotePage.TRAFFIC -> Traffic(state, controller)
                RemotePage.INVITE, RemotePage.JOIN -> PairContent(state, controller, page == RemotePage.INVITE, back)
                RemotePage.SHARE -> RemoteShare(state, controller, localShare)
                RemotePage.TASKS -> RemoteTasks(state, controller, go, compact = false)
            }
        }
    }
}

@Composable
private fun RelayConfirmation(dismiss: () -> Unit, agree: () -> Unit) {
    RemoteConfirm("允许使用加密中转？",
        "仅在无法直连时启用。中转流量计入你的 Cloudflare 账号，超过免费额度可能收费。可在「线路用量与限制」中设置月上限。",
        "同意并开启", dismiss, onConfirm = agree)
}

@Composable
internal fun Deployment(
    state: UiState, controller: RemoteController,
    form: DeploymentDraft = remember { DeploymentDraft() },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deploying = state.remoteLocal.deploying
    val canCancel = state.remote.canCancelDeployment(state.remoteLocal)
    var chooseZone by remember { mutableStateOf(false) }
    var allowRelay by remember { mutableStateOf(false) }
    var cancel by remember { mutableStateOf(false) }
    ProtectRemoteSecrets()
    DisposableEffect(form) { onDispose { form.clear() } }
    LaunchedEffect(deploying) {
        if (deploying) {
            form.clear()
            chooseZone = false
            allowRelay = false
        } else cancel = false
    }
    BackHandler(enabled = deploying || form.checking || form.options != null) {
        if (deploying) cancel = canCancel else form.resetOptions()
    }
    if (deploying) {
        RemoteGroup("正在部署") {
            SmallText(state.remote.deployStep.ifBlank { "正在连接 Cloudflare…" })
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Ferry.colors.accent, trackColor = Ferry.colors.fill)
            RemoteHint("部署完成后会清除本机 Token。请保持网络连接。")
            RemoteAction("取消部署", danger = true, enabled = canCancel) { cancel = true }
        }
        if (cancel && canCancel) RemoteConfirm("取消本次部署？", "取消将中止后续步骤。请前往 Cloudflare 核对已创建的资源并撤销本次 Token。",
            "取消部署", { cancel = false }, danger = true) { controller.command("cancelDeploy") }
        return
    }

    val mode = form.mode
    val workers = mode == DeploymentMode.WORKERS
    val options = form.options
    // 短屏或大字体先留出粘贴与部署的位置，避免主操作落在底部导航之后。
    val artThreshold = with(LocalDensity.current) { (740.dp * fontScale.coerceAtLeast(1f)).roundToPx() }
    if (options == null && LocalWindowInfo.current.containerSize.height >= artThreshold) {
        RemoteHero("国外线路", "创建私人连接", "一台设备部署 Cloudflare，其他设备通过配对码加入。")
    }
    RemoteGroup {
        RemoteSegments(listOf(0 to "免费地址", 1 to "自有域名"), if (workers) 0 else 1) { index ->
            controller.clearError()
            form.switchMode(if (index == 0) DeploymentMode.WORKERS else DeploymentMode.CUSTOM)
        }
        if (options == null) {
            SmallText(if (workers) "无需购买域名。首次开通 workers.dev 会自动分配随机前缀，已有地址保持不变。"
                else "使用已接入 Cloudflare 的域名。验证 Token 后选择域名，再填写子域名前缀或完整地址。")
            SmallText("1　注册或登录 Cloudflare → 个人资料 → API 令牌 → 创建令牌")
            RemoteAction("前往 Cloudflare 创建 Token", Modifier.fillMaxWidth(), enabled = !form.checking) {
                val url = form.mode.tokenUrl(state.remote)
                if (!openSecureLink(context, url, CF_HOST)) form.failure = "无法打开授权页，请检查浏览器和网络。"
            }
            SmallText("2　核对账号与权限 → 设定短有效期 → 创建并复制令牌")
            DeploymentCredential(form, controller::clearError)
        } else {
            when (options) {
                is RemoteAccounts -> {
                    if (options.networkWarning) RemoteHint(
                        "当前网络未能访问 workers.dev，部署后可能连不上。尚未创建服务，可以换个网络重试或改用自有域名。",
                        warning = true,
                    )
                    if (options.accounts.size > 1) SmallText("请选择用于部署的 Cloudflare 账号。")
                    options.accounts.forEach { option ->
                        RemoteRow(Icons.Outlined.AccountCircle, option.name.ifBlank { "Cloudflare 账号" },
                            "账号 ID 尾号 " + option.id.takeLast(8), if (option == form.account) "已选择" else "",
                            enabled = !form.checking) {
                            form.select(option)
                        }
                    }
                }
                is RemoteZones -> {
                    val zone = form.zone
                    RemoteRow(Icons.Outlined.Language, zone?.name ?: "选择域名",
                        zone?.accountName?.ifBlank { "Cloudflare 已接入域名" } ?: "选择一个已接入 Cloudflare 的域名",
                        enabled = !form.checking) {
                        chooseZone = true
                    }
                    if (zone != null) {
                        SmallText("3　Cloudflare 控制台 → 已激活的域名 → 填写未占用的子域名")
                        val domain = form.domain
                        OutlinedTextField(value = form.domainInput, onValueChange = { form.domainInput = it }, enabled = !form.checking,
                            isError = domain == null, label = { Text("子域名前缀或完整地址") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                            modifier = Modifier.fillMaxWidth())
                        if (domain != null) SmallText("服务地址　" + domain + "。部署前会检查占用情况。")
                        else SmallText("请输入 1 至 40 位字母、数字或短横线，首尾不能是短横线。也可以填写 ferry." + zone.name + " 这样的完整地址。")
                    }
                }
            }
            val expires = options.expiresOn?.let { raw -> runCatching {
                Instant.parse(raw).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            }.getOrNull() }
            if (expires == null) RemoteHint("未检测到 Token 到期时间，请在部署后尽快撤销。", true)
            else SmallText("部署 Token 到期时间　" + expires)
        }
        if (workers || options != null) {
            RemoteToggle("允许加密中转", "直连失败时使用，可能收费。", form.relay, enabled = !form.checking) {
                if (it) allowRelay = true else form.relay = false
            }
        }
        if (form.failure.isNotBlank()) RemoteHint(form.failure, true)
        val action = when {
            form.checking -> if (workers) "正在检查网络和账号…" else "正在读取域名…"
            options is RemoteAccounts && options.networkWarning -> "继续部署"
            workers || options != null -> "一键部署"
            else -> "验证并选择域名"
        }
        RemoteAction(action, Modifier.fillMaxWidth(), primary = true, enabled = form.canSubmit && state.remoteLocal.action.isBlank()) {
            controller.clearError()
            // 只确认当前这一步，上一屏的快速连点不能代替域名选择后的部署确认。
            if (form.options === options && form.mode == mode) {
                form.submit(scope, controller::deploymentOptions, controller::deploy)
            }
        }
        if (options == null) SmallText("权限已预填，请设置较短的有效期。Token 仅用于本次部署，完成后请在 Cloudflare 撤销。")
        if (form.checking || options != null) TextButton(onClick = form::resetOptions) {
            Text(if (form.checking) "取消验证" else "返回授权")
        }
    }
    if (state.remoteLocal.reminder) RevokeReminder(controller)
    if (chooseZone && options is RemoteZones) FerrySheet({ chooseZone = false }) {
        SheetHeader("选择域名", onClose = { chooseZone = false })
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
            options.zones.forEach { option ->
                RemoteRow(Icons.Outlined.Language, option.name, option.accountName,
                    if (option == form.zone) "已选择" else "") { form.select(option); chooseZone = false }
            }
        }
    }
    if (allowRelay) RelayConfirmation({ allowRelay = false }) { form.relay = true }
}

@Composable
private fun DeploymentCredential(form: DeploymentDraft, clearError: () -> Unit) {
    val context = LocalContext.current
    // 同时禁止底层输入组件通过 Compose 状态恢复机制保存凭证或编辑历史。
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        OutlinedTextField(
            value = form.token, onValueChange = { clearError(); form.changeToken(it) },
            label = { Text("部署 Token") }, singleLine = true, enabled = !form.checking,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            trailingIcon = {
                TextButton(enabled = !form.checking, onClick = {
                    val pasted = runCatching {
                        context.getSystemService(ClipboardManager::class.java)?.primaryClip
                            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    }.getOrNull()
                    clearError()
                    form.changeToken(pasted.orEmpty())
                    if (pasted.isNullOrBlank()) form.failure = "剪贴板没有可用文字，请先复制用户 API Token。"
                }) { Text("粘贴") }
            },
        )
    }
}

@Composable
private fun RevokeReminder(controller: RemoteController) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    RemoteGroup("部署凭证") {
        SmallText("日常收发无需部署 Token。请到 Cloudflare 的个人 API Tokens 页面，按名称和创建时间核对，只删除本次部署用的凭证。已部署的服务不受影响。")
        RemoteAction("前往 Cloudflare 撤销", Modifier.fillMaxWidth(), primary = true) {
            failed = !openSecureLink(context, "https://dash.cloudflare.com/profile/api-tokens", CF_HOST)
        }
        if (failed) RemoteHint("无法打开 Cloudflare，请检查默认浏览器。", true)
        TextButton(onClick = controller::dismissReminder) { Text("已在 Cloudflare 处理，关闭提醒") }
    }
}

@Composable
internal fun BindingDevices(
    state: UiState, controller: RemoteController, go: (RemotePage) -> Unit,
    nameOf: (RemotePeer) -> String, rename: (RemotePeer) -> Unit,
) {
    val service = state.remote
    val local = state.remoteLocal
    var remove by remember { mutableStateOf<RemotePeer?>(null) }
    var revokeMember by remember { mutableStateOf<RemoteMember?>(null) }
    var leave by remember { mutableStateOf<Pair<String, String>?>(null) }
    val available = local.action.isBlank()
    SmallText("两条线路分别配对，移除和退出互不影响。")
    if (!service.enabled) SmallText("远程互传已暂停，请在「远程互传」开启总开关。")
    for (domestic in listOf(true, false)) key(domestic) {
        val line = if (domestic) "emqx" else "cloud"
        val title = if (domestic) "国内线路" else if (service.personal) "个人自建" else "国外线路"
        val id = if (domestic) service.emqxId else service.cloudId
        val configured = if (domestic) service.emqxHost.isNotBlank() else service.deployed && !service.emqxOnly
        val online = if (domestic) service.emqxAvailable else service.cloudAvailable
        val pair = service.pairing(domestic)
        val peers = service.targets.filter { if (it.line.isBlank()) it.emqxOnly == domestic else it.line == line }
        val ready = available && !(if (domestic) local.verifyingEmqx else local.deploying)
        val canJoin = ready && service.enabled
        val held = service.tasks.any { !it.terminal && (it.line.isEmpty() || it.line == line) } ||
            (!domestic && service.links.any { !it.terminal })
        val host = if (domestic) RemotePage.EMQX_INVITE else RemotePage.INVITE
        val join = if (domestic) RemotePage.EMQX_JOIN else if (service.personal) RemotePage.PERSONAL_JOIN else RemotePage.JOIN
        RemoteGroup {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title + "设备", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ferry.colors.text)
                    if (configured) SmallText((if (online) "在线" else "未连接") + " · " +
                        (if (domestic) service.emqxHost else service.domain))
                }
                if (configured) TextButton(onClick = { leave = line to id },
                    enabled = ready && !held && pair == null && id.isNotBlank()) {
                    Text("退出" + title, fontSize = 12.sp)
                }
            }
            for (peer in peers) key(peer.key) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(nameOf(peer), fontWeight = FontWeight.Bold, color = Ferry.colors.text)
                        SmallText((if (peer.owner) "管理员 · " else "") + peer.channel +
                            (if (peer.online) " · 在线" else " · 离线") + " · " + peer.id.takeLast(8))
                    }
                    IconButton(onClick = { rename(peer) }) {
                        Icon(Icons.Outlined.Edit, "改名 · " + title + " · " + nameOf(peer), tint = Ferry.colors.onAccentSoft)
                    }
                    IconButton(onClick = { remove = peer }, enabled = ready) {
                        Icon(Icons.Outlined.LinkOff, "移除 · " + title + " · " + nameOf(peer),
                            tint = if (ready) Ferry.colors.danger else Ferry.colors.text3)
                    }
                }
            }
            when {
                pair != null -> RemoteAction("继续" + title + "配对", Modifier.fillMaxWidth(), primary = true) {
                    go(if (pair.role == "join") join else host)
                }
                domestic && !configured -> SmallText("请先在两台设备的「远程互传」中配置同一个 EMQX 服务。")
                configured -> {
                    if (!online) SmallText("连接此线路后即可配对。")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RemoteAction("出示配对码", Modifier.weight(1f), primary = true, enabled = ready && online) {
                            controller.command(if (domestic) "inviteEmqx" else "invite") { put("line", line) }
                            go(host)
                        }
                        if (domestic) RemoteAction("加入配对", Modifier.weight(1f), enabled = ready && online) { go(join) }
                    }
                }
                else -> {
                    SmallText("请在已连接的设备上出示配对码。新建 Cloudflare 服务请到「远程互传」。")
                    RemoteAction("加入国外线路配对", Modifier.fillMaxWidth(), primary = true, enabled = canJoin) { go(join) }
                    RemoteAction("加入个人自建配对", Modifier.fillMaxWidth(), enabled = canJoin) { go(RemotePage.PERSONAL_JOIN) }
                }
            }
            if (configured && held) SmallText("请先完成或取消此线路的传输和分享，再退出。")
        }
    }
    val members = service.members
    if (members.isNotEmpty()) RemoteGroup("服务内其他设备 · " + members.size + " 台") {
        SmallText("这些设备由其他设备邀请加入。你可以撤销其服务资格，不能直接向它们发送内容。")
        members.forEach { member ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(member.displayName, fontWeight = FontWeight.Bold, color = Ferry.colors.text)
                SmallText((if (member.online) "在线" else "离线") + " · " + member.id.takeLast(8))
                RemoteAction("移出服务", danger = true, enabled = available) { revokeMember = member }
            }
        }
    }
    revokeMember?.let { member ->
        RemoteConfirm("将「" + member.displayName + "」移出服务？",
            "这台设备将失去服务和临时分享权限。其他设备的权限保持不变。",
            "确认移出", { revokeMember = null }, danger = true) {
            controller.command("remove") {
                put("line", "cloud")
                put("peer", member.id)
                put("member", true)
            }
        }
    }
    remove?.let { peer ->
        val line = peer.line.ifBlank { if (peer.emqxOnly) "emqx" else "cloud" }
        RemoteConfirm("移除「" + nameOf(peer) + "」？",
            "只解除" + peer.channel + "的绑定。该线路上与此设备的未完成传输会取消，其他线路不受影响。",
            "确认移除", { remove = null }, danger = true) {
            controller.command("remove") {
                put("line", line)
                put("peer", peer.id)
                put("binding", peer.binding)
            }
        }
    }
    leave?.let { (line, id) ->
        val title = if (line == "emqx") "国内线路" else if (service.personal) "个人自建" else "国外线路"
        RemoteConfirm("退出" + title + "？",
            "将清除此线路的本机配置和绑定。已保存的文件、接收历史和其他线路会保留。服务端资源不会删除。",
            "退出线路", { leave = null }, danger = true) {
            controller.command("disconnect") { put("line", line); put("id", id) }
        }
    }
}

@Composable
internal fun Diagnostics(service: RemoteState, close: () -> Unit) {
    var results by remember(service.domain) { mutableStateOf<List<Pair<String, String>>?>(null) }
    LaunchedEffect(service.domain) { results = checkRemoteService(service.domain) }
    AlertDialog(onDismissRequest = close, containerColor = Ferry.colors.surface, shape = RoundedCornerShape(23.dp),
        title = { Text("连接检测", fontSize = 18.sp) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallText(service.domain)
                val observed = results
                if (observed == null) SmallText("正在检测…") else {
                    val rows = observed + listOf(
                        "Cloudflare 消息通道" to if (service.cloudAvailable) "已连接" else "未连接",
                        "设备间直连" to if (service.tasks.any { it.line != "emqx" && it.phase == "transferring" && it.route == "direct" })
                            "正在使用" else "传输时检测",
                        "加密中转" to when {
                            !service.allowRelay -> "未开启"
                            service.usage >= service.limit -> "已达上限"
                            else -> "已允许"
                        },
                    )
                    rows.forEach { (label, result) ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(label, modifier = Modifier.weight(1f))
                            Text(result, color = Ferry.colors.onAccentSoft)
                        }
                    }
                    if (service.emqxHost.isNotBlank()) SmallText("国内线路 · " + service.emqxStatus)
                    if (!service.cloudAvailable && service.active && service.online) {
                        RemoteHint(service.cloudError.ifBlank { "本机还未连接 Cloudflare，网页临时链接暂不可用。" }, warning = true)
                    }
                }
            }
        }, confirmButton = { RemoteAction("知道了", onClick = close) })
}

@Composable
internal fun MeterBar(value: Float, warning: Boolean = false) {
    LinearProgressIndicator(progress = { value.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(7.dp),
        color = if (warning) androidx.compose.ui.graphics.Color(0xFFD39338) else Ferry.colors.accent,
        trackColor = Ferry.colors.fill, drawStopIndicator = {})
}

@Composable
internal fun Traffic(state: UiState, controller: RemoteController) {
    val service = state.remote
    val allows = state.remoteLocal.ready && state.remoteLocal.action.isBlank()
    var confirm by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    val cloudName = if (service.personal) "个人自建" else "国外线路 · Cloudflare"
    val cloud = service.deployed && !service.emqxOnly
    val domestic = service.emqxHost.isNotEmpty()
    SmallText("每月 1 日按 UTC 重置 · " + service.month.ifBlank { "本月" })
    for (id in listOf("emqx", "cloud")) {
        val mqtt = id == "emqx"
        val usage = if (mqtt) service.emqxUsage else service.usage
        val budget = if (mqtt) service.emqxLimit else service.limit
        val ratio = (usage.toDouble() / budget.coerceAtLeast(1)).coerceIn(0.0, 1.0).toFloat()
        val configured = if (mqtt) domestic else cloud
        val adjustable = mqtt || (service.owner && cloud)
        RemoteGroup(if (mqtt) "国内线路 · EMQX" else cloudName) {
            Text(trafficSize(usage) + " / " + trafficSize(budget) + " 每月",
                color = Ferry.colors.text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            MeterBar(ratio, ratio >= .8f)
            SmallText(if (mqtt) "本机估算消息上下行。中转文件通常占两倍左右，另有加密、重传和配对等开销。"
                else "本服务统计的中转密文，包含重传。直连文件不计入中转额度。")
            if (adjustable) {
                RemoteRow(Icons.Outlined.PieChart, "调整月限额", if (mqtt) "本机生效 · MB" else "整个服务生效 · GB",
                    enabled = allows) { editing = id }
            } else SmallText(if (cloud) "请在部署设备上调整本服务的月限额。" else "新服务默认每月 5 GB，部署后可调整。")
            RemoteToggle("允许加密中转", when {
                !configured -> "配置此线路后可开启。"
                mqtt -> "双方均需开启，直连失败后仍需发送方按次授权。"
                else -> "开启后允许直连失败时中转，关闭后仅可按次授权。"
            }, if (mqtt) service.emqxRelay else service.allowRelay, allows && configured) { on ->
                if (on) confirm = id
                else controller.command("settings") { put(if (mqtt) "emqxRelay" else "allowRelay", false) }
            }
            if (ratio >= 1) RemoteHint("本月中转已暂停。仍可配对和尝试直连。", true)
            else if (ratio >= .8f) RemoteHint("已达到 80% 提醒线，还剩 " + trafficSize(budget - usage) + "。", true)
        }
    }
    RemoteGroup("其他用量") {
        SmallText("远程直连　" + trafficSize(service.directBytes))
        SmallText("本机移动或计费网络　" + trafficSize(service.mobileBytes))
        RemoteToggle("允许手机移动数据", "关闭时暂停，可对单次任务放行。计费 Wi-Fi 也受此开关保护。",
            service.allowMobile, allows) { controller.command("settings") { put("allowMobile", it) } }
    }
    RemoteHint("这些限制只控制 Ferry 文件中转。其他设备、同账号服务及协议开销可能另外计费，请以服务商控制台为准。")
    if (confirm == "cloud") RelayConfirmation({ confirm = null }) {
        confirm = null
        controller.command("settings") { put("allowRelay", true) }
    }
    if (confirm == "emqx") RemoteConfirm("启用 EMQX 加密中转？",
        "接收和发送都消耗 EMQX 配额，可能产生费用。只在直连失败且发送方本次同意后传输。",
        "启用", { confirm = null }) {
        confirm = null
        controller.command("settings") { put("emqxRelay", true) }
    }
    editing?.let { id ->
        val mqtt = id == "emqx"
        val unit = if (mqtt) "MB" else "GB"
        var input by remember(id) { mutableStateOf((if (mqtt) service.emqxLimit / 1_000_000 else service.limit / GB).toString()) }
        val valid = if (mqtt) input.toLongOrNull()?.takeIf { it in 1..10_000_000L }?.times(1_000_000L)
            else parseTrafficLimit(input)
        AlertDialog(onDismissRequest = { editing = null }, containerColor = Ferry.colors.surface,
            title = { Text((if (mqtt) "EMQX" else cloudName) + " 月限额", fontSize = 18.sp) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(input, { next -> if (next.length <= 8 && next.all { it in '0'..'9' }) input = next },
                        label = { Text(if (mqtt) "1 至 10000000 $unit" else "1 至 10000 $unit") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true, isError = valid == null)
                    SmallText("当月用量不会随改限额清零。低于已用量时立即暂停中转，直连仍可用。")
                }
            }, confirmButton = {
                RemoteAction("保存", primary = true, enabled = allows && valid != null) {
                    if (mqtt || controller.state.value.owner) valid?.let {
                        controller.command("settings") { put(if (mqtt) "emqxLimit" else "limit", it) }
                    }
                    editing = null
                }
            }, dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } })
    }
}
