/*
 * Agent V2 · 流水线 Stage 抽象
 *
 * 九段串联：Wake/Whitelist → Session/RateLimit → ContentSafety
 *          → PreProcess → AgentLoop → ResultDecorate → Respond → PostHook
 * 每段独立可替换、可开关；拦截就返回 Halt。
 */
package com.qitong.gateway.agent.v2.pipeline

import com.qitong.gateway.agent.v2.runtime.AgentTrace

/** 流水线的一站 */
interface Stage {
    val name: String
    suspend fun handle(ctx: PipelineContext): StageOutcome
}

sealed interface StageOutcome {
    /** 继续下一段 */
    data object Next : StageOutcome
    /** 拦截，直接回这条消息；reply 为空串表示「静默忽略，不回话」 */
    data class Halt(val reply: String) : StageOutcome
    /** 改写事件后继续（预处理注入上下文 / 清理文本等） */
    data class Rewrite(val event: UnifiedBotEvent) : StageOutcome
}

/** 贯穿整条流水线 + AgentLoop 的上下文包 */
class PipelineContext(
    var event: UnifiedBotEvent,
    val startedAt: Long = System.currentTimeMillis(),
    /** 各段往里塞东西，AgentLoop / 装饰段来取 */
    val attrs: MutableMap<String, Any> = mutableMapOf(),
) {
    /** 当前 trace（AgentLoop 段写入，PostHook 取） */
    var trace: AgentTrace? = null
    /** 拼好的系统提示词（PreProcess 段写入） */
    var systemPrompt: String = ""
    /** 回复是否已被某段直接给出 */
    var replied: Boolean = false

    inline fun <reified T> attr(key: String): T? = attrs[key] as? T

    fun putAttr(key: String, value: Any) {
        attrs[key] = value
    }
}