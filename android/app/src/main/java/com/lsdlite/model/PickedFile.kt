package com.lsdlite.model

import android.net.Uri
import kotlinx.serialization.Serializable

/** 文件、实时消息与单独发出的文字使用不同的接收确认策略。 */
@Serializable
enum class MessageSource { REALTIME, CLIPBOARD, TYPED }

/**
 * 用户选中、准备发送的一个文件。
 *
 * [relativeName] 是发给对方的文件名。从文件夹里收集来的文件会带上相对路径
 * （形如 "照片/2026/a.jpg"），这样对方落地时能还原出目录结构 —— 官方 LocalSend
 * 就是这么做的，它只靠 fileName 这一个字段表达层级。
 */
data class PickedFile(
    val uri: Uri,
    val size: Long,
    val relativeName: String,
    /** 来源：单个文件还是某个文件夹展开出来的。仅用于 UI 分组显示。 */
    val fromFolder: String? = null,
    /** 非空表示这是一条纯文字剪贴板（发往对端时直接弹窗，不存成文件）。 */
    val clipboardText: String? = null,
    val textSource: MessageSource = MessageSource.CLIPBOARD,
) {
    /** 展示用：取最后一段，避免长路径把列表撑破。 */
    val displayName: String
        get() = when {
            clipboardText == null -> relativeName.substringAfterLast('/')
            textSource == MessageSource.TYPED -> "文字"
            else -> "剪贴板内容"
        }
}
