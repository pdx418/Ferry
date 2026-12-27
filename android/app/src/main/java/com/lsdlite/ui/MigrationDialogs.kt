package com.lsdlite.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lsdlite.migration.MigrationController
import com.lsdlite.migration.MigrationUi

/** Register outside the sheet so rotation and the external file picker cannot lose the result. */
@Composable
internal fun rememberMigrationAction(controller: MigrationController): (Boolean) -> Unit {
    val ui by controller.state.collectAsStateWithLifecycle()
    val create = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"), controller::pickedExport
    )
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), controller::pickedImport)
    val c = Ferry.colors
    when (val step = ui) {
        is MigrationUi.Prompt -> {
            val export = step.source == null
            // Passwords must not enter savedInstanceState.
            var first by remember(step) { mutableStateOf("") }
            var repeat by remember(step) { mutableStateOf("") }
            val valid = first.isNotBlank() && first.length >= 8 && (!export || first == repeat)
            AlertDialog(
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                onDismissRequest = controller::dismiss, containerColor = c.surface,
                title = { Text(if (export) "导出迁移包" else "导入迁移包", color = c.text) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(if (export) "实时消息、图片、收藏、中转站文件、接收记录和常用电脑将加密保存。请记住密码，忘记后只能重新导出。"
                            else "将合并记录并保留本机内容。重复项和超出容量的旧记录会跳过。仅导入自己导出的迁移包。",
                            color = c.text2)
                        Text("不迁移设备身份、自动信任、授权、待发送任务或接收文件本身。", color = c.text2)
                        PasswordField(first, if (export) "设置密码，至少 8 位" else "输入迁移包密码") { first = it }
                        if (export) {
                            PasswordField(repeat, "再输入一次密码") { repeat = it }
                            if (repeat.isNotEmpty() && first != repeat) Text("两次密码不一致", color = c.text2)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val password = first.toCharArray()
                        first = ""
                        repeat = ""
                        if (step.source != null) controller.restore(step.source, password)
                        else {
                            controller.chooseDestination(password)
                            try {
                                create.launch("Ferry-迁移.ferry")
                            } catch (_: RuntimeException) {
                                controller.pickerUnavailable()
                            }
                        }
                    }, enabled = valid) { Text(if (export) "选择保存位置" else "确认导入") }
                },
                dismissButton = { TextButton(controller::dismiss) { Text("取消") } },
            )
        }
        is MigrationUi.Working -> AlertDialog(
            onDismissRequest = {}, containerColor = c.surface,
            title = { Text(if (step.export) "正在导出" else "正在校验并导入", color = c.text) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent)
                    Text("文件较多时需要一些时间，请保持 Ferry 打开。", color = c.text2)
                }
            },
            confirmButton = {},
        )
        is MigrationUi.Result -> AlertDialog(
            onDismissRequest = controller::dismiss, containerColor = c.surface,
            title = { Text(step.title, color = c.text) },
            text = { Text(step.message, color = c.text2, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(controller::dismiss) { Text("知道了") } },
        )
        else -> Unit
    }
    return { export ->
        if (controller.state.value == MigrationUi.Idle) {
            controller.start(export)
            if (!export) {
                try {
                    open.launch(arrayOf("*/*"))
                } catch (_: RuntimeException) {
                    controller.pickerUnavailable()
                }
            }
        }
    }
}

@Composable
private fun PasswordField(value: String, title: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text(title) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(),
    )
}
