/*
 * Agent V2 · 统一事件模型
 *
 * 设计要点：
 * - 整个 V2 流水线唯一业务输入，Adapter 只做「协议 ↔ Unified」翻译，业务不写在适配器里
 * - sessionKey 稳定可寻址（主动消息、定时提醒、记忆召回都靠它定位会话）
 * - perm 决定可见工具集，从源头杜绝「群友调管理员工具」
 */
package com.qitong.gateway.agent.v2.pipeline

import com.qitong.gateway.agent.v2.adapter.Platform
import com.qitong.gateway.agent.v2.adapter.PlatformCapability

/** 消息段：一条 IM 消息由文本 / @ / 引用 / 图片 / 语音组合而成 */
sealed interface Seg {
    data class Text(val text: String) : Seg
    data class At(val targetId: String, val targetName: String? = null) : Seg
    data class Quote(val quotedId: String, val quotedText: String? = null) : Seg
    data class Image(val url: String, val caption: String? = null) : Seg
    data class Voice(val url: String, val text: String? = null) : Seg
}

/** 调用方权限等级：决定能看见 / 能调用哪些工具 */
enum class Perm {
    OWNER,      // 网关主人，全权限
    ADMIN,      // 管理员，可用高危工具（可配免二次确认）
    MEMBER,     // 群成员 / 普通用户
    STRANGER;   // 陌生人，只读 + 最严限流

    /** this 权限是否足以调用需要 minPerm 的工具 */
    fun atLeast(other: Perm): Boolean = ordinal <= other.ordinal
}

/**
 * 跨平台统一事件 —— Pipeline 唯一业务输入。
 */
data class UnifiedBotEvent(
    val platform: Platform,
    /** 稳定会话键：platform:group:xxx 或 platform:private:yyy */
    val sessionKey: String,
    val userId: String,
    val userNick: String? = null,
    val groupId: String? = null,
    val perm: Perm,
    val segments: List<Seg>,
    /** 纯文本快捷视图（拼接所有 Text 段） */
    val text: String = segments.filterIsInstance<Seg.Text>().joinToString("") { it.text },
    val caps: PlatformCapability,
    /** 链路追踪 ID，一条入站消息一个，串起整条 trace */
    val traceId: String,
    /** 平台侧原始消息 ID（撤回 / 引用用） */
    val messageId: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
) {
    val isGroup: Boolean get() = groupId != null
    val isPrivate: Boolean get() = groupId == null
    /** 群聊里是否被 @（判断该不该响应） */
    val isMentioned: Boolean get() = segments.any { it is Seg.At }
}
