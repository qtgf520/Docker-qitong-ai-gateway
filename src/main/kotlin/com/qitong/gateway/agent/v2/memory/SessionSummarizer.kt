/*
 * Agent V2 · 记忆策略（摘要器 / 事实抽取 / 召回）
 */
package com.qitong.gateway.agent.v2.memory

/**
 * 会话摘要器 —— 会话超长时把早期对话压成 200 字摘要续接，
 * 不把整段聊天灌进上下文（省 token、防跑偏）。
 */
class SessionSummarizer(
    private val store: MemoryStore,
    /** 粗略 token 估算（1 token ≈ 中文字 0.6 / 英文字 0.25，取 len 粗算） */
    private val maxCharsBeforeSummarize: Int = 3200,
    /** 压缩用的 LLM：把 turns 压成一段摘要；null 时用规则截断兜底 */
    private val llm: (suspend (sessionKey: String, turns: List<String>) -> String)? = null,
) {
    suspend fun currentSummary(sessionKey: String): String? =
        store.getLatestSummary(sessionKey)

    /** 超窗就压缩；调不到 LLM 时用「最近 6 条」截断兜底，保证一定有摘要可用 */
    suspend fun summarizeIfNeeded(sessionKey: String) {
        val tokens = store.estimateSessionTokens(sessionKey)
        if (tokens * 20 < maxCharsBeforeSummarize) return
        val recent = store.recentTurns(sessionKey, 40)
        if (recent.isEmpty()) return
        val summary = try {
            llm?.invoke(sessionKey, recent) ?: ruleSummary(recent)
        } catch (_: Exception) {
            ruleSummary(recent)
        }
        if (summary.isNotBlank()) {
            store.saveSummary(sessionKey, summary, tokens)
        }
    }

    /** 规则兜底摘要（LLM 不可用也不至于崩） */
    private fun ruleSummary(turns: List<String>): String =
        turns.takeLast(6).joinToString("\n") { it.take(80) }
}