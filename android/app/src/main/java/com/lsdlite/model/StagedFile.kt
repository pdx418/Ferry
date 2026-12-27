package com.lsdlite.model

/**
 * 中转站里的一个文件。
 *
 * [path] 是**中转站自己的副本**在本机私有目录里的绝对路径，不是外部 uri。
 * 之所以拷贝一份而不是只记 uri：分享进来的 content:// 授权多半不可持久化，
 * 而且原文件被删掉、被移走之后，只记 uri 的条目就会变成死链——中转站的字面
 * 意思就是「先放我这儿」，所以认准了要存实体。
 */
data class StagedFile(
    val path: String,
    val relativeName: String,
    val size: Long,
    val addedAt: Long,
) {
    val displayName: String get() = relativeName.substringAfterLast('/')
}
