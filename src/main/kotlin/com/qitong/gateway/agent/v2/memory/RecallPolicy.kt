/*
 * Agent V2 · 召回策略
 *
 * 每轮按 (user, session) 召回：画像事实 + 会话摘要 + 最近若干条。
 * 原则：只灌摘要 + 事实 + 最近 6 条，别灌全量历史。
 */
package com.qitong.gateway.agent.v2.memory

class RecallPolicy(private val store: MemoryStore) {

    suspend fun loadProfile(userId: String): UserProfile =
        runCatching { store.loadProfile(userId) }.getOrElse { UserProfile(userId) }

    /**
     * 召回注入上下文的内容。
     * @return 事实列表（含从当前文本命中的高相关事实优先）
     */
    suspend fun recall(sessionKey: String, userId: String, currentText: String): List<String> {
        val profile = loadProfile(userId)
        val all = profile.facts.values.toList()
        if (all.isEmpty()) return emptyList()

        // 关键词命中优先：当前文本里出现的 key 或 value 片段排前面
        val lower = currentText.lowercase()
        val (hit, rest) = all.partition { f ->
            lower.contains(f.key.lowercase()) || lower.contains(f.value.lowercase().take(6))
        }
        return (hit + rest)
            .take(12)
            .map { "• ${it.key}: ${it.value}" }
    }

    /** 最近对话（给上下文用，不含摘要） */
    suspend fun recentContext(sessionKey: String, n: Int = 6): List<String> =
        runCatching { store.recentTurns(sessionKey, n) }.getOrElse { emptyList() }
}