package com.lsdlite.remote

import android.content.Context
import com.lsdlite.Outbox
import com.lsdlite.Recipient
import com.lsdlite.model.PickedFile
import com.lsdlite.model.MessageSource
import com.lsdlite.prefs.SettingsStore
import com.lsdlite.realtime.PrivateText
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

data class RemoteLocal(
    val ready: Boolean = false,
    val fault: String = "",
    val action: String = "",
    val actionError: String = "",
    val deploying: Boolean = false,
    val reminder: Boolean = false,
    val autoAccept: Boolean = false,
    val receiveKeys: Set<String>? = null,
    val askFolder: Boolean = false,
    val preparing: String = "",
    val processing: Set<String> = emptySet(),
    val failures: Map<String, String> = emptyMap(),
    val verifyingEmqx: Boolean = false,
    val emqxSaved: Long = 0,
)

internal fun Throwable.remoteHint(fallback: String) = when (this) {
    is RemoteFailure -> message ?: fallback
    is SecurityException -> "没有读取或保存权限，请重新选择文件或目录"
    is java.io.IOException -> "无法读写文件，请检查可用空间和目录权限"
    else -> fallback
}

internal fun RemoteState.canAccept(task: RemoteTask, local: RemoteLocal): Boolean =
    active && task.direction == "receive" && task.phase == "incoming" &&
        taskPeer(task) != null &&
        (task.immediate || (!local.askFolder && (local.receiveKeys?.let { keys ->
            targets.any { it.id == task.peer && it.line == task.line && it.key in keys }
        } ?: local.autoAccept)))

internal fun RemoteState.needsManualReceive(task: RemoteTask, local: RemoteLocal): Boolean =
    active && local.ready && task.phase == "incoming" && task.direction == "receive" &&
        !task.immediate && task.id !in local.processing && taskPeer(task) != null &&
        !canAccept(task, local)

// 控制器刚收到点击时，后台还没有把部署交给原生组件。等原生进度出现后才能取消。
internal fun RemoteState.canCancelDeployment(local: RemoteLocal): Boolean =
    local.ready && local.deploying && local.action.isBlank() && (!deployed || emqxOnly) && deployStep.isNotBlank()

internal fun outboundKind(files: JsonArray, image: Boolean, source: MessageSource): String = when {
    image -> if (source == MessageSource.CLIPBOARD) "clipboardImage" else "realtimeImage"
    files.size == 1 && files[0].jsonObject["mime"]?.jsonPrimitive?.contentOrNull?.startsWith("image/") == true -> "image"
    files.isNotEmpty() -> "files"
    source == MessageSource.CLIPBOARD -> "clipboardText"
    source == MessageSource.TYPED -> "text"
    else -> "realtimeText"
}

/** 由 TransferRuntime 的唯一 MainViewModel 持有，界面和接收服务共用同一轮询和落盘队列。 */
internal class RemoteController(
    context: Context,
    private val owner: CoroutineScope,
    private val settings: SettingsStore,
    private val outbox: Outbox,
    private val fingerprint: String,
    private val notify: (String) -> Unit,
    private val api: RemoteProtocol = RemoteProtocol(),
    private val unlock: (File) -> String = { RemoteIdentity.master(it) },
) {
    private val files = RemoteFiles(context, settings)
    private val network = RemoteNetwork(context)
    private val current = MutableStateFlow(RemoteState())
    val state = current.asStateFlow()
    private val status = MutableStateFlow(RemoteLocal(
        reminder = settings.remoteRevokeReminder,
        askFolder = settings.remoteAskFolder,
    ))
    val local = status.asStateFlow()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val foreground = ConcurrentHashMap.newKeySet<Any>()
    private val workers = ConcurrentHashMap.newKeySet<String>()
    private val completed = ConcurrentHashMap<String, String>()
    private val releasedLinks = ConcurrentHashMap.newKeySet<String>()
    private val fileGate = Mutex()
    private val messageGate = Mutex()
    private val submissionGate = Mutex()
    private val preparation = AtomicReference<Job?>(null)
    private val failurePhases = ConcurrentHashMap<String, String>()
    private var polling: Job? = null
    private var warning = ""
    private var domesticWarning = ""

    fun visible(client: Any, visible: Boolean) {
        if (visible) foreground.add(client) else foreground.remove(client)
        wake.trySend(Unit)
    }

    fun start() {
        if (polling?.isActive == true) {
            wake.trySend(Unit)
            return
        }
        polling = owner.launch(Dispatchers.IO) {
            // 最后一个窗口退出后立即重开，必须等旧实例停妥，不能让迟到的 shutdown 关掉新实例。
            lifecycle.withLock {
                try {
                    status.update { it.copy(ready = false, fault = "") }
                    val master = unlock(files.root)
                    network.start()
                    val initial = parseRemoteState(api.call("init") {
                        put("root", files.engine.absolutePath)
                        put("name", settings.alias)
                        put("fingerprint", fingerprint)
                        put("master", master)
                    })
                    files.recover(initial)
                    outbox.load()
                    outbox.change { it.reconcileRemote(initial, recovering = true) }
                    var previousNetwork: RemoteNetworkState? = null
                    coroutineScope {
                        val monitor = launch { network.signal.collect { wake.trySend(Unit) } }
                        try {
                            while (isActive) {
                                try {
                                    val active = network.signal.value
                                    if (active != previousNetwork) {
                                        api.call("network") {
                                            put("online", active.online)
                                            put("mobile", active.mobile)
                                            put("excludedIps", buildJsonArray { active.excludedIps().forEach { add(it) } })
                                            put("changed", active.linkChangedSince(previousNetwork))
                                            if (active.routeChangedSince(previousNetwork)) put("routeChanged", true)
                                        }
                                        previousNetwork = active
                                    }
                                    val next = snapshot()
                                    publish(next)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    current.update { it.copy(connected = false) }
                                    status.update { it.copy(ready = false, fault = e.remoteHint("远程状态读取失败，正在重试")) }
                                }
                                val fast = foreground.isNotEmpty() || status.value.deploying || status.value.verifyingEmqx ||
                                    current.value.tasks.any { !it.terminal && it.phase != "failed" }
                                val interval = when {
                                    status.value.fault.isNotBlank() -> 3000L
                                    !current.value.deployed && current.value.pair == null && !status.value.deploying && !status.value.verifyingEmqx -> 12000L
                                    fast -> 500L
                                    else -> 2500L
                                }
                                withTimeoutOrNull(interval) { wake.receive() }
                            }
                        } finally {
                            monitor.cancel()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status.update { it.copy(ready = false, fault = e.remoteHint("远程身份暂时不可用，请解锁手机后重试")) }
                } finally {
                    network.stop()
                    runCatching { api.call("shutdown") }
                }
            }
        }
    }

    private fun snapshot() = api.state(current.value)

    private fun publish(next: RemoteState) {
        val before = current.value
        // 与轮询使用同一个 IO 协程，旧快照不得在用户刚确认的发送之后回写。
        if (before.peers != next.peers || before.tasks != next.tasks || before.deployed != next.deployed ||
            outbox.state.value.jobs.any { it.to.remote && it.remoteId.isNotBlank() }) {
            outbox.change { it.reconcileRemote(next) }
        }
        current.value = next
        status.update {
            val keys = allowedKeys(next)
            it.copy(ready = true, fault = "", receiveKeys = keys, autoAccept = next.targets.isNotEmpty() &&
                next.targets.all { peer -> peer.key in keys } && !settings.remoteAskFolder)
        }
        if (next.emqxHost.isNotBlank() && next.emqxRatio >= .8f) {
            val level = if (next.emqxUsage >= next.emqxLimit) "100" else "80"
            val key = next.month + ":" + next.emqxLimit + ":" + level
            if (domesticWarning != key) {
                domesticWarning = key
                notify(if (level == "100") "EMQX 本月估算用量已达上限，仍可尝试直连" else "EMQX 本月估算用量已达到上限的 80%")
            }
        } else domesticWarning = ""
        if (next.deployed && !next.emqxOnly && next.ratio >= 0.8f) {
            val level = if (next.usage >= next.limit) "100" else "80"
            val key = next.month + ":" + next.limit + ":" + level
            if (warning != key) {
                warning = key
                val name = if (next.personal) "个人自建" else "Cloudflare"
                notify(if (level == "100") "$name 本月中转额度已用完，直连仍可用" else "$name 本月中转已达到上限的 80%")
            }
        } else warning = ""
        if (listOf(false, true).any { domestic ->
            before.pairing(domestic) != null && next.pairing(domestic) == null &&
                next.targets.any { (it.line == "emqx") == domestic && before.find(it.key) == null }
        }) {
            notify("设备已绑定，可在「传文件」中选择")
        }
        val ids = next.tasks.mapTo(hashSetOf()) { it.id }
        for (task in before.tasks) {
            if (task.id !in ids && task.id !in workers) files.clearReceipt(task.id)
        }
        completed.keys.retainAll(ids)
        val linkIds = next.links.mapTo(hashSetOf()) { it.id }
        releasedLinks.retainAll(linkIds)
        if (failurePhases.isNotEmpty()) {
            val phases = next.tasks.associate { it.id to it.phase }
            failurePhases.forEach { (id, phase) ->
                if (phases[id] != phase && failurePhases.remove(id, phase)) {
                    status.update { it.copy(failures = it.failures - id) }
                }
            }
        }
        for (task in next.tasks.asReversed()) {
            if (task.id in status.value.failures || task.id in workers) continue
            if (completed[task.id] == task.phase) continue
            when {
                next.canAccept(task, status.value) -> accept(task)
                task.phase == "received" || task.terminal || task.phase == "failed" -> finish(task)
                else -> completed.remove(task.id)
            }
        }
        for (link in next.links) {
            if (link.terminal && releasedLinks.add(link.id)) files.clearSources(link.clientId)
        }
    }

    private fun allowedKeys(s: RemoteState): Set<String> {
        settings.receiveKeys?.let { return it }
        if (s.id.isBlank() || !s.deployed || settings.remoteAcceptFor != s.id || settings.remoteAskFolder) return emptySet()
        // Carry a legacy opt-in over only to the route on which the binding
        // was made. A second route or a later pairing must not inherit it.
        val keys = s.targets.filter { !it.inherited && (it.line.isBlank() || it.line == (if (it.emqxOnly) "emqx" else "cloud")) }
            .map { it.key }.toSet()
        settings.receiveKeys = keys
        settings.remoteAcceptFor = null
        return keys
    }

    fun setAccept(enabled: Boolean, line: String? = null) {
        val s = state.value
        if (!s.deployed || s.id.isBlank()) return
        val eligible = s.targets.filter { line == null || it.line == line }.map { it.key }.toSet()
        val keys = if (enabled) allowedKeys(s) + eligible else allowedKeys(s) - eligible
        settings.receiveKeys = keys
        settings.remoteAcceptFor = null
        if (enabled) settings.remoteAskFolder = false
        status.update { it.copy(autoAccept = s.targets.isNotEmpty() && s.targets.all { p -> p.key in keys },
            receiveKeys = keys, askFolder = settings.remoteAskFolder) }
        wake.trySend(Unit)
    }

    fun setAskFolder(ask: Boolean) {
        settings.remoteAskFolder = ask
        if (ask) {
            settings.remoteAcceptFor = null
            settings.receiveKeys = emptySet()
        }
        status.update { it.copy(askFolder = ask, autoAccept = !ask && it.autoAccept,
            receiveKeys = if (ask) emptySet() else it.receiveKeys) }
    }

    fun dismissReminder() {
        settings.remoteRevokeReminder = false
        status.update { it.copy(reminder = false) }
    }

    fun clearError() = status.update { it.copy(actionError = "") }

    fun identity(name: String) {
        if (!status.value.ready) return
        owner.launch(Dispatchers.IO) {
            runCatching { api.call("identity") { put("name", name); put("fingerprint", fingerprint) } }
                .onFailure { notify("远程名称更新失败，请稍后重试") }
            wake.trySend(Unit)
        }
    }

    suspend fun deploymentOptions(mode: DeploymentMode, token: String): DeploymentOptions = withContext(Dispatchers.IO) {
        api.deploymentOptions(mode, token)
    }

    @Synchronized
    fun deploy(token: String, target: DeploymentTarget, relay: Boolean): Boolean {
        val local = status.value
        val service = current.value
        if (!owner.isActive || !local.ready || local.deploying || local.action.isNotBlank() ||
            (service.deployed && !service.emqxOnly) || service.deployStep.isNotBlank() || service.pairing(false) != null || token.isBlank()) return false
        status.update { it.copy(deploying = true, actionError = "") }
        owner.launch(Dispatchers.IO) {
            try {
                // 在发起部署前记录提醒，应用中途被终止也不会遗漏撤销操作。
                settings.remoteRevokeReminder = true
                status.update { it.copy(reminder = true) }
                wake.trySend(Unit)
                api.createService(token, target, relay)
                // 保持部署锁直到轮询读到实际服务地址，避免成功后瞬间重现部署表单。
                wake.trySend(Unit)
                withTimeoutOrNull(5000) { current.first { it.deployed && !it.emqxOnly } }
                notify("部署完成，建议前往 Cloudflare 撤销部署凭证")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.update { it.copy(actionError = e.deploymentHint(token, "部署中断，请检查网络和部署权限，再粘贴 Token 重试。")) }
            } finally {
                status.update { it.copy(deploying = false) }
                wake.trySend(Unit)
            }
        }
        return true
    }

    @Synchronized
    fun configureEmqx(host: String, user: String, password: String): Boolean {
        val local = status.value
        if (!owner.isActive || !local.ready || local.verifyingEmqx ||
            local.action.isNotBlank() || current.value.pairing(true) != null) return false
        status.update { it.copy(verifyingEmqx = true, actionError = "") }
        owner.launch(Dispatchers.IO) {
            try {
                wake.trySend(Unit)
                api.verifyEmqx(host, user, password)
                wake.trySend(Unit)
                withTimeoutOrNull(5000) { current.first { it.emqxHost.equals(host.trim(), true) && !it.emqxChecking } }
                status.update { it.copy(emqxSaved = it.emqxSaved + 1) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.update { it.copy(actionError = e.remoteHint("国内线路验证失败，请核对地址和客户端认证")) }
            } finally {
                status.update { it.copy(verifyingEmqx = false) }
                wake.trySend(Unit)
            }
        }
        return true
    }

    @Synchronized
    fun command(op: String, payload: JsonObjectBuilder.() -> Unit = {}) {
        if (op == "cancelEmqx" && (!status.value.verifyingEmqx || !current.value.emqxChecking)) return
        if (op == "cancelDeploy" && !current.value.canCancelDeployment(status.value)) return
        if (!status.value.ready || status.value.action.isNotBlank() || (status.value.deploying && op in setOf("invite", "share"))) {
            notify("远程服务正在处理其他操作，请稍后再试")
            return
        }
        status.update { it.copy(action = op, actionError = "") }
        owner.launch(Dispatchers.IO) {
            try {
                if (op == "disconnect") {
                    submissionGate.withLock {
                        fileGate.withLock {
                            messageGate.withLock {
                                api.call(op, payload)
                                files.recover(snapshot())
                            }
                        }
                    }
                } else api.call(op, payload)
            } catch (e: Exception) {
                val reason = e.remoteHint("操作未完成，请稍后再试")
                status.update { it.copy(actionError = reason) }
                notify(reason)
            } finally {
                status.update { it.copy(action = "") }
                wake.trySend(Unit)
            }
        }
    }

    fun action(op: String, id: String) {
        if (op == "dismiss" && (id in workers || id in status.value.failures ||
                completed[id] != state.value.tasks.firstOrNull { it.id == id }?.phase)) {
            notify("请先完成保存或处理保存失败的任务")
            return
        }
        if (op == "retrySave") {
            failurePhases.remove(id)
            status.update { it.copy(failures = it.failures - id) }
            completed.remove(id)
            wake.trySend(Unit)
            return
        }
        command(op) { put("id", id) }
    }

    private fun handle(task: RemoteTask, work: suspend () -> Unit) {
        if (!workers.add(task.id)) return
        failurePhases.remove(task.id)
        status.update { it.copy(processing = it.processing + task.id, failures = it.failures - task.id) }
        owner.launch(Dispatchers.IO) {
            try {
                work()
                completed[task.id] = task.phase
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.remoteHint("操作未完成，请检查存储空间和文件权限后重试")
                failurePhases[task.id] = task.phase
                status.update { it.copy(failures = it.failures + (task.id to message)) }
                notify(message)
            } finally {
                workers.remove(task.id)
                status.update { it.copy(processing = it.processing - task.id) }
                wake.trySend(Unit)
            }
        }
    }

    fun accept(task: RemoteTask, folder: String? = settings.saveTreeUri) {
        handle(task) {
            val currentPeer = state.value.taskPeer(task)
                ?: throw RemoteFailure("发送设备已解绑")
            try {
                validateIncoming(task)
            } catch (_: IllegalArgumentException) {
                api.call("reject") { put("id", task.id) }
                throw RemoteFailure("收到的内容类型、大小或路径不符合要求，已拒绝")
            }
            val existing = if (task.chat) JsonArray(emptyList()) else fileGate.withLock { files.existing(task, folder) }
            if (snapshot().find(currentPeer.key) == null) throw RemoteFailure("接收前设备绑定已变化")
            api.call("accept") { put("id", task.id); put("existing", existing) }
        }
    }

    fun retryInFolder(task: RemoteTask, tree: String) {
        if (task.phase != "received" || task.sending || task.chat) return
        finish(task, tree)
    }

    private fun finish(task: RemoteTask, tree: String? = null) {
        handle(task) {
            val current = state.value
            val peer = current.taskPeer(task)
            val gate = if (task.chat) messageGate else fileGate
            if (!task.sending && task.phase == "received") {
                val saved = gate.withLock {
                    if (tree != null) files.changeDestination(task.id, tree)
                    files.publish(task, peer?.key)
                }
                api.call("saved") {
                    put("id", task.id)
                    putJsonArray("paths") { saved.forEach { add(it) } }
                }
            }
            if (task.sending && ((task.phase == "done" && (task.chat || task.text.isNotBlank())) ||
                    (task.phase == "failed" && task.chat))) {
                gate.withLock { files.publish(task, peer?.key) }
            }
            if (task.terminal) {
                if (task.sending) files.clearSources(task.clientId)
                if (!task.sending || task.phase != "done") files.clearReceipt(task.id)
                if (task.immediate && task.phase == "done") api.call("dismiss") { put("id", task.id) }
            }
        }
    }

    suspend fun send(
        to: Recipient, picked: List<PickedFile>, body: String, image: Boolean,
        clientId: String = newClientId(), source: MessageSource = MessageSource.REALTIME,
    ): String = withContext(Dispatchers.IO) {
        val text = body.trim()
        if (text.encodeToByteArray().size > MAX_TEXT_BYTES) throw RemoteFailure("远程文字超过 64 KB，请改用 Markdown 文件")
        if (picked.isEmpty() && text.isBlank()) throw RemoteFailure("请选择文件或输入文字")
        val initial = state.value.find(to.key) ?: throw RemoteFailure("原设备已解绑，请重新选择")
        val sensitive = PrivateText.detected(text)
        if (sensitive && ((!image && source == MessageSource.CLIPBOARD) || clientId.startsWith("out-") ||
                !state.value.ready(initial))) {
            throw RemoteFailure(PrivateText.QUEUE_HINT)
        }
        if (!state.value.active) throw RemoteFailure("请先在「设置 → 远程互传」开启总开关")
        submissionGate.withLock {
            // 上次响应丢失时，先查引擎再准备大文件。不得覆盖或清除仍被原任务持有的副本。
            if (clientId.startsWith("out-") || clientId.startsWith("retry-")) {
                val before = snapshot()
                before.tasks.firstOrNull { it.sending && it.clientId == clientId }?.let { existing ->
                    if (before.find(to.key) == null || existing.peer != initial.id ||
                        (initial.line.isNotEmpty() && initial.line != existing.line)) {
                        throw RemoteFailure("原任务关联的设备已变化，请重新确认")
                    }
                    wake.trySend(Unit)
                    return@withLock existing.id
                }
            }
            val entries = prepare(clientId, picked, image)
            try {
                val currentState = snapshot()
                if (sensitive && !currentState.ready(initial)) throw RemoteFailure("设备已离线，私密内容未发送")
                if (!currentState.active || currentState.find(initial.key) == null) {
                    throw RemoteFailure("远程设置或绑定已变化，发送已停止")
                }
                val kind = outboundKind(entries, image, source)
                api.call("send") {
                    put("clientId", clientId); put("peer", initial.id); put("binding", initial.binding)
                    if (initial.line.isNotEmpty()) put("line", initial.line)
                    put("kind", kind); put("text", text); put("files", entries)
                }.jsonPrimitive.content
            } catch (e: Exception) {
                // 若引擎已登记但回传被中断，保留源文件。待发送和重启按同一 clientId 找回任务。
                if (runCatching { snapshot().tasks.none { it.clientId == clientId } }.getOrDefault(false)) {
                    files.clearSources(clientId)
                }
                throw e
            } finally {
                wake.trySend(Unit)
            }
        }
    }

    suspend fun share(file: PickedFile, ttl: Int, times: Int, pin: Boolean) = withContext(Dispatchers.IO) {
        require(ttl in setOf(900, 3600, 86400) && times in setOf(1, 3, 10))
        if (file.clipboardText != null) throw RemoteFailure("文字请先存成 Markdown 文件再分享")
        if (!state.value.cloudAvailable) throw RemoteFailure("远程临时链接需要连接 Cloudflare 服务")
        val clientId = newClientId()
        val initial = state.value.id
        submissionGate.withLock {
            val entry = prepare(clientId, listOf(file), false).single().jsonObject
            try {
                if (snapshot().let { !it.cloudAvailable || it.id != initial }) throw RemoteFailure("远程设置已变化，请重新确认分享")
                api.call("share") {
                    put("clientId", clientId); put("path", entry.getValue("path"))
                    put("name", file.displayName); put("ttl", ttl); put("times", times); put("pin", pin)
                }.jsonPrimitive.content
            } catch (e: Exception) {
                if (runCatching { snapshot().links.none { it.clientId == clientId } }.getOrDefault(false)) {
                    files.clearSources(clientId)
                }
                throw e
            } finally {
                wake.trySend(Unit)
            }
        }
    }

    fun cancelPreparation() {
        preparation.getAndSet(null)?.cancel()
    }

    private suspend fun prepare(clientId: String, picked: List<PickedFile>, image: Boolean): JsonArray {
        val job = currentCoroutineContext().job
        preparation.set(job)
        try {
            val entries = files.prepare(clientId, picked, image) { line -> status.update { it.copy(preparing = line) } }
            preparation.compareAndSet(job, null)
            job.ensureActive()
            return entries
        } catch (e: Exception) {
            files.clearSources(clientId)
            throw e
        } finally {
            preparation.compareAndSet(job, null)
            status.update { it.copy(preparing = "") }
        }
    }

    private companion object {
        val lifecycle = Mutex()
    }
}
