package com.lsdlite

import com.lsdlite.net.LsException
import com.lsdlite.net.ReceivePinRequired
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** 凭据只用于眼前的请求。后台自动发送遇到 PIN 时保留原任务，等待本人确认。 */
internal class ReceivePinPrompt {
    class Request(val alias: String, val invalid: Boolean) {
        internal val result = CompletableDeferred<String?>()
        fun answer(value: String?) { result.complete(value) }
    }

    private val pending = MutableStateFlow<Request?>(null)
    val request = pending.asStateFlow()

    suspend fun <T> send(alias: String, automatic: Boolean = false, attempt: (String?) -> T): T {
        var pin: String? = null
        while (true) {
            try {
                return attempt(pin)
            } catch (_: ReceivePinRequired) {
                if (automatic) throw LsException("对方需要 PIN，请手动重试")
                val prompt = Request(alias, invalid = pin != null)
                check(pending.compareAndSet(null, prompt)) { "正在等待其他接收 PIN" }
                try {
                    pin = withTimeoutOrNull(180_000L) { prompt.result.await() }
                        ?.takeIf { it.isNotBlank() } ?: throw LsException("已取消输入 PIN")
                } finally {
                    pending.compareAndSet(prompt, null)
                }
            }
        }
    }
}
