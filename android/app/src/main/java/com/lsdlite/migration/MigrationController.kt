package com.lsdlite.migration

import android.content.Context
import android.net.Uri
import com.lsdlite.prefs.SettingsStore
import java.io.EOFException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface MigrationUi {
    data object Idle : MigrationUi
    data object Picking : MigrationUi
    data class Prompt(val source: Uri?) : MigrationUi
    data class Working(val export: Boolean) : MigrationUi
    data class Result(val title: String, val message: String) : MigrationUi
}

internal class MigrationController(
    private val app: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsStore,
    private val refresh: () -> Unit,
) {
    private val current = MutableStateFlow<MigrationUi>(MigrationUi.Idle)
    val state = current.asStateFlow()
    private var pendingPassword: CharArray? = null

    fun start(export: Boolean) {
        current.value = if (export) MigrationUi.Prompt(null) else MigrationUi.Picking
    }

    fun pickedImport(uri: Uri?) {
        current.value = if (uri == null) MigrationUi.Idle else MigrationUi.Prompt(uri)
    }

    fun chooseDestination(password: CharArray) {
        pendingPassword = password
        current.value = MigrationUi.Picking
    }

    fun pickedExport(uri: Uri?) {
        val password = pendingPassword
        pendingPassword = null
        when {
            uri == null -> {
                password?.fill('\u0000')
                dismiss()
            }
            password == null -> current.value = MigrationUi.Result("导出中断", "请重新设置密码并导出。")
            else -> run(uri, password, export = true)
        }
    }

    fun dismiss() {
        pendingPassword?.fill('\u0000')
        pendingPassword = null
        current.value = MigrationUi.Idle
    }

    fun pickerUnavailable() {
        dismiss()
        current.value = MigrationUi.Result("无法打开文件选择器", "请检查系统「文件」应用是否可用。")
    }

    fun restore(uri: Uri, password: CharArray) = run(uri, password, export = false)

    private fun run(uri: Uri, password: CharArray, export: Boolean) {
        current.value = MigrationUi.Working(export)
        scope.launch {
            try {
                require(uri.scheme == "content")
                val result = withContext(Dispatchers.IO) {
                    val resolver = app.contentResolver
                    if (export) {
                        val report = checkNotNull(resolver.openOutputStream(uri, "w")).use {
                            ManualMigration.export(app, it, password)
                        }
                        VerifiedImport(report, emptyList())
                    } else {
                        checkNotNull(resolver.openInputStream(uri)).use { ManualMigration.restore(app, it, password) }
                    }
                }
                current.value = if (export) {
                    MigrationUi.Result("已导出迁移包", result.report.describe() +
                        "\n请在另一版 Ferry 的设置里导入，核对完成前保留旧版和密码。")
                } else {
                    val report = result.mergeBookmarks(settings)
                    refresh()
                    MigrationUi.Result("导入完成", report.describe() +
                        "\n请重新记住设备并设置权限。接收历史只迁移记录，原文件保留在原位置。")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = when {
                    export -> "未能完成导出。请检查可用空间、文件是否还在以及保存位置，重新导出后再使用。"
                    e is GeneralSecurityException || e is IllegalArgumentException || e is EOFException ->
                        "密码不正确、迁移包不完整或版本不兼容。请检查后重试。"
                    else -> "请检查可用空间和文件读取权限。可以再次导入，已合并的记录会自动跳过。"
                }
                current.value = MigrationUi.Result(if (export) "导出失败" else "导入失败", message)
            } finally {
                password.fill('\u0000')
            }
        }
    }
}
