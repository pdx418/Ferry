package com.lsdlite.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.lsdlite.UiState
import com.lsdlite.remote.RemoteController
import kotlinx.serialization.json.put

@Composable
internal fun EmqxSettings(state: UiState, controller: RemoteController) {
    val service = state.remote
    val local = state.remoteLocal
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val busy = local.verifyingEmqx
    val available = !busy && local.action.isBlank() && service.pairing(true) == null
    val configured = service.emqxHost.isNotBlank()
    var edit by remember(local.emqxSaved) { mutableStateOf(false) }
    if (!configured || edit || busy) {
        ProtectRemoteSecrets()
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            var host by remember { mutableStateOf(service.emqxHost) }
            var user by remember { mutableStateOf("") }
            var password by remember { mutableStateOf("") }
            var warning by remember { mutableStateOf("") }
            fun clear() {
                warning = ""
                controller.clearError()
            }
            RemoteGroup(if (configured) "修改连接配置" else "连接我的 EMQX") {
                SmallText("1　注册或登录 EMQX 中国站 → 部署列表 → Serverless → 概览 → 连接地址")
                OutlinedTextField(host, { clear(); host = it }, Modifier.fillMaxWidth(), singleLine = true,
                    enabled = !busy, label = { Text("连接地址（不含端口）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next))
                SmallText("2　访问控制 → 客户端认证 → 添加用户 → 用户名")
                OutlinedTextField(user, { clear(); user = it }, Modifier.fillMaxWidth(), singleLine = true,
                    enabled = !busy, label = { Text("客户端用户名") },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next))
                SmallText("3　填写该用户的客户端密码，请勿填写控制台密码或 API Key。")
                OutlinedTextField(password, { clear(); password = it }, Modifier.fillMaxWidth(), singleLine = true,
                    enabled = !busy, label = { Text("客户端密码") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }))
                if (local.actionError.isNotBlank()) RemoteHint(local.actionError, true)
                if (warning.isNotBlank()) RemoteHint(warning, true)
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Ferry.colors.accent, trackColor = Ferry.colors.fill)
                    SmallText("正在验证安全连接、客户端认证和消息收发…")
                    RemoteAction("取消验证", Modifier.fillMaxWidth(), enabled = service.emqxChecking && local.action.isBlank()) {
                        controller.command("cancelEmqx")
                    }
                } else {
                    RemoteAction("验证并保存", Modifier.fillMaxWidth(), primary = true, enabled = available) {
                        focus.clearFocus()
                        if (host.isBlank() || user.isBlank() || password.isBlank()) {
                            warning = "请填写连接地址、客户端用户名和密码。"
                        } else if (controller.configureEmqx(host, user, password)) {
                            password = ""
                            warning = ""
                        } else warning = "正在处理其他操作，请稍后再试。"
                    }
                    if (configured) RemoteAction("取消修改", Modifier.fillMaxWidth()) { clear(); edit = false }
                }
                SmallText("验证成功后只在本机加密保存，配对码不含客户端账号和密码。")
            }
            RemoteGroup("如何填写") {
                SmallText("在 EMQX 中国站创建 Serverless 部署，复制概览里的连接地址。到「访问控制 → 客户端认证」添加用户。两台设备都要配置同一个部署。")
                RemoteAction("打开 EMQX 中国站", Modifier.fillMaxWidth(), enabled = !busy) {
                    if (!openSecureLink(context, "https://cloud.emqx.com/console/", "cloud.emqx.com")) {
                        warning = "无法打开控制台，请检查默认浏览器。"
                    }
                }
            }
        }
    } else {
        if (local.actionError.isNotBlank()) RemoteHint(local.actionError, true)
        RemoteGroup("国内线路") {
            Text(service.emqxHost, color = Ferry.colors.text)
            RemoteToggle("启用国内线路", "可单独暂停，不删除现有绑定。", !service.emqxPaused, available) { value ->
                controller.command("settings") { put("emqxPaused", !value) }
            }
            RemoteHint(service.emqxStatus, warning = service.emqxError.isNotBlank())
            when {
                service.emqxAvailable -> SmallText("已通过安全连接、客户端认证和消息收发检查。两台设备都上线后才能直连。")
                !service.enabled -> SmallText("请在「远程互传」开启总开关。")
                service.online && !service.emqxPaused -> RemoteAction("重新连接", Modifier.fillMaxWidth(), enabled = available) {
                    controller.command("retryEmqx")
                }
            }
            SmallText("两台设备连接同一部署后，到「设置 → 绑定设备」进行国内线路配对。国外线路的绑定不受影响。")
            RemoteAction("修改连接配置", Modifier.fillMaxWidth(), enabled = available) { controller.clearError(); edit = true }
        }
    }
    RemoteHint("EMQX 默认只用于配对、在线和连接协商。双方开启加密中转后，直连失败仍需发送方按次授权。网页临时链接需兼容的 HTTPS 服务。")
}
