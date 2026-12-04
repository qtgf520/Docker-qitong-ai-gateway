/*
 * Agent V2 · 事实抽取器
 *
 * 每轮结束异步从对话里抽 1~3 条长期事实落 user_facts。
 * 例：「用户用 Operit 开发」/「讨厌废话注释」/「QQ 群要 @ 才回」
 *
 * 设计约束：
 * - 只抽「稳定事实」，不抽一次性话题（避免噪声污染画像）
 * - LLM 不可用时静默跳过，绝不阻塞主流程
 * - 同 key 低置信度不覆盖高置信度
 */
package com.qitong.gateway.agent.v2.memory

class FactExtractor(
    private val store: MemoryStore,
    /** 抽事实的 LLM；返回 JSON 数组 [{key,value,confidence}]，失败返回空串 */
    private val llm: (suspend (recentTurns: List<String>) -> String)? = null,
) {
    suspend fun extractAndStore(sessionKey: String, userId: String, recentTurns: List<String>) {
        if (recentTurns.isEmpty() || llm == null) return
        val raw = try {
            llm.invoke(recentTurns.takeLast(8))
        } catch (_: Exception) {
            return
        }
        if (raw.isBlank()) return
        val facts = parseFacts(raw)
        if (facts.isEmpty()) return

        // 与已有画像合并：同 key 只在置信度不降级时覆盖
        val existing = runCatching { store.loadProfile(userId) }.getOrNull()?.facts ?: emptyMap()
        val toWrite = facts.filter { f ->
            val old = existing[f.key]
            old == null || f.confidence >= old.confidence
        }
        if (toWrite.isNotEmpty()) {
            runCatching { store.upsertFacts(userId, toWrite) }
        }
    }

    /** 解析 LLM 返回的 JSON 数组；容错 markdown 代码块包裹 */
    internal fun parseFacts(raw: String): List<UserProfile.Fact> {
        val json = extractJsonArray(raw) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = o.optString("key", "").trim()
                val value = o.optString("value", "").trim()
                if (key.isBlank() || value.isBlank()) return@mapNotNull null
                UserProfile.Fact(
                    key = key.take(40),
                    value = value.take(300),
                    confidence = o.optDouble("confidence", 0.8).coerceIn(0.0, 1.0),
                )
            }.take(3)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 从可能带 ```json 包裹的文本里抠出数组 */
    private fun extractJsonArray(raw: String): String? {
        val s = raw.indexOf('[')
        val e = raw.lastIndexOf(']')
        if (s < 0 || e <= s) return null
        return raw.substring(s, e + 1)
    }

    companion object {
        /** 抽取用的系统提示 */
        fun promptFor(turns: List<String>): String = buildString {
            appendLine("从下面的对话中，抽取关于「用户」的稳定长期事实（性格偏好、技术栈、习惯、忌讳、时区等）。")
            appendLine("只抽稳定信息，不要抽一次性话题（如「今天问了天气」）。没有就返回 []。")
            appendLine("严格只输出 JSON 数组，不要任何解释文字：")
            appendLine("""[{"key":"偏好","value":"讨厌废话注释","confidence":0.9}]""")
            appendLine()
            appendLine("对话：")
            turns.forEach { appendLine("- $it") }
        }
    }
}