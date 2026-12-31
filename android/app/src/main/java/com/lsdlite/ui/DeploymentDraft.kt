package com.lsdlite.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lsdlite.remote.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** 仅由部署页主线程使用，页面退出即清空，绝不写入 savedInstanceState。 */
internal class DeploymentDraft {
    var mode by mutableStateOf(DeploymentMode.WORKERS)
        private set
    var token by mutableStateOf("")
        private set
    var relay by mutableStateOf(false)
    var options by mutableStateOf<DeploymentOptions?>(null)
        private set
    var account by mutableStateOf<RemoteAccount?>(null)
        private set
    var zone by mutableStateOf<RemoteZone?>(null)
        private set
    var domainInput by mutableStateOf("ferry")
    var checking by mutableStateOf(false)
        private set
    var failure by mutableStateOf("")
    private var generation = 0L
    private var query: Job? = null

    val domain get() = zone?.let { serviceDomain(it, domainInput) }
    private val target: DeploymentTarget?
        get() = when (val result = options) {
            is RemoteAccounts -> account?.takeIf { it in result.accounts }?.let { DeploymentTarget.Workers(it.id) }
            is RemoteZones -> zone?.takeIf { it in result.zones }?.let { selected ->
                domain?.let { DeploymentTarget.Custom(selected, it) }
            }
            null -> null
        }
    val canSubmit get() = !checking && token.isNotBlank() && (options == null || target != null)

    fun switchMode(next: DeploymentMode) {
        if (next == mode) return
        clear()
        mode = next
    }

    fun changeToken(raw: String) {
        resetOptions()
        val value = raw.trim()
        if (value.length > 512 || value.any { it.isWhitespace() || it.isISOControl() }) {
            token = ""
            failure = "请只粘贴用户 API Token，不要包含其他文字。"
        } else token = value
    }

    fun select(selected: RemoteAccount) {
        if ((options as? RemoteAccounts)?.accounts?.contains(selected) == true) account = selected
    }

    fun select(selected: RemoteZone) {
        if ((options as? RemoteZones)?.zones?.contains(selected) == true) zone = selected
    }

    fun resetOptions() {
        generation++
        query?.cancel()
        query = null
        checking = false
        options = null
        account = null
        zone = null
        domainInput = "ferry"
        failure = ""
    }

    fun clear() {
        resetOptions()
        token = ""
        relay = false
    }

    /** 仅按钮可调用。免费地址只有一个可用账号时，沿用这一次明确确认。 */
    fun submit(
        scope: CoroutineScope,
        lookup: suspend (DeploymentMode, String) -> DeploymentOptions,
        deploy: (String, DeploymentTarget, Boolean) -> Boolean,
    ) {
        if (!canSubmit) return
        val requestedMode = mode
        val confirmedOptions = options
        val confirmedTarget = target
        val credential = token
        val allowRelay = relay
        val version = ++generation
        failure = ""
        checking = true
        query = scope.launch {
            try {
                val available = confirmedOptions ?: lookup(requestedMode, credential)
                // JNI 可能在退出页面、更换凭证或切换模式后才返回。
                ensureActive()
                if (generation != version) return@launch
                if (confirmedOptions !== options || confirmedTarget != target || allowRelay != relay) {
                    failure = "部署选项已变化，请核对后再部署。"
                    return@launch
                }
                if (confirmedOptions == null) {
                    available.validate(requestedMode)
                    options = available
                    when (available) {
                        is RemoteAccounts -> {
                            account = available.accounts.singleOrNull()
                            // 在创建任何资源前让用户决定是否继续。
                            if (available.networkWarning) return@launch
                        }
                        is RemoteZones -> {
                            zone = available.zones.singleOrNull()
                            return@launch
                        }
                    }
                }
                val destination = target ?: return@launch
                available.checkExpiry()
                if (deploy(credential, destination, allowRelay)) clear()
                else failure = "当前无法部署，请先结束其他操作再重试。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == version) {
                    resetOptions()
                    failure = e.deploymentHint(credential, "无法验证 Token，请检查网络和授权范围后重试。")
                }
            } finally {
                if (generation == version) {
                    query = null
                    checking = false
                }
            }
        }
    }
}
