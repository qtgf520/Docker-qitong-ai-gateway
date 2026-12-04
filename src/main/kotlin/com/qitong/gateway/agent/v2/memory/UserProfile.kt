/*
 * Agent V2 · 用户画像 + 记忆存储接口
 *
 * 记忆策略（治「废物感」的核心，不做全量灌上下文）：
 *   1. 会话内：滑动窗口 + 超 4k token 压成 200 字摘要续接
 *   2. 跨会话：每轮结束抽 1~3 条事实落 user_facts
 *   3. 召回：只灌「摘要 + 事实 + 最近 6 条」，绝不灌全部历史
 */
package com.qitong.gateway.agent.v2.memory

/** 用户画像 —— 让机器人「记得你是谁」 */
data class UserProfile(
    val userId: String,
    val facts: Map<String, Fact> = emptyMap(),
) {
    data class Fact(
        val key: String,
        val value: String,
        val confidence: Double = 1.0,
        val updatedAt: Long = System.currentTimeMillis(),
    )

    /** 拼成注入 system prompt 的画像段 */
    fun toPromptFacts(max: Int = 20): List<String> =
        facts.values.sortedByDescending { it.confidence }
            .take(max)
            .map { "• ${it.key}: ${it.value}" }
}

/**
 * 记忆存储接口 —— 由 SQLite 实现（AgentV2Store），内部通过 Database 写表。
 */
interface MemoryStore {
    suspend fun loadProfile(userId: String): UserProfile
    suspend fun upsertFacts(userId: String, facts: List<UserProfile.Fact>)
    suspend fun getLatestSummary(sessionKey: String): String?
    suspend fun saveSummary(sessionKey: String, summary: String, tokenBefore: Int)
    suspend fun estimateSessionTokens(sessionKey: String): Int
    suspend fun recentTurns(sessionKey: String, n: Int): List<String>

    /** 追加一条对话（供摘要器统计与最近记录用） */
    suspend fun appendTurn(sessionKey: String, role: String, content: String)
}