package com.lsdlite.realtime

import android.text.InputType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 微信贴上与 QQ 拖图共用一次手动复制。只在内存中暂存 Ferry 自己生成的缓存文件名。 */
internal object WechatPaste {
    const val WECHAT = "com.tencent.mm"
    const val QQ = "com.tencent.mobileqq"
    const val TIMEOUT_MS = 120_000L

    // 按实例区分连续两次复制，即使同一毫秒也不能让旧按钮用掉下一张图。
    class Request(val expiresAt: Long, val imageName: String)

    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()
    private val _pending = MutableStateFlow<Request?>(null)
    val pending = _pending.asStateFlow()

    @Synchronized
    fun setConnected(value: Boolean) {
        _connected.value = value
        if (!value) clear()
    }

    @Synchronized
    fun imageCopied(now: Long, imageName: String) {
        if (_connected.value) _pending.value = Request(now + TIMEOUT_MS, imageName)
    }

    fun clear() {
        _pending.value = null
    }

    fun discard(request: Request) {
        _pending.compareAndSet(request, null)
    }

    fun take(request: Request, now: Long): Boolean =
        _pending.compareAndSet(request, null) && now < request.expiresAt

    fun accepts(packageName: String?, inputType: Int, types: Array<out String>?): Boolean {
        if (packageName != WECHAT) return false
        if ((inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        when (inputType and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> return false
        }
        return types?.any { it.startsWith("image/") && it.length > 6 } == true
    }
}
