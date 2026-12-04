/*
 * Agent V2 · 平台适配器 SPI
 *
 * 职责边界严格限定：只做「协议 ↔ Unified」双向翻译，业务一律在 Pipeline。
 * 这样一个新平台接入 = 写一个 Adapter，主流程零改动。
 */
package com.qitong.gateway.agent.v2.adapter

import com.qitong.gateway.agent.v2.pipeline.Seg
import com.qitong.gateway.agent.v2.pipeline.UnifiedBotEvent

/** 适配器回写给平台的统一回复结构 */
data class OutboundMessage(
    val sessionKey: String,
    val segments: List<Seg>,
    val quoteTraceId: String? = null, // 引用/回复哪条
    val revokeAfterMs: Long? = null,  // 定时撤回
) {
    val text: String get() = segments.filterIsInstance<Seg.Text>().joinToString("") { it.text }
}

data class SendResult(
    val ok: Boolean,
    val messageId: String? = null,
    val error: String? = null,
)

/**
 * 平台适配器 SPI。
 */
interface PlatformAdapter {
    val platform: Platform
    val caps: PlatformCapability

    /** 把平台原始入站事件解析成统一事件；解析不了返回 null（忽略该事件） */
    fun parseInbound(raw: Any): UnifiedBotEvent?

    /** 被动 / 主动发送消息到该平台 */
    suspend fun send(msg: OutboundMessage): SendResult

    /** 撤回消息（平台不支持则 no-op） */
    suspend fun recall(sessionKey: String, messageId: String): Boolean = false

    /** 适配器是否可发消息（未配置 token 等返回 false，主流程据此跳过） */
    fun isReady(): Boolean = true
}