/*
 * Agent V2 · LLM 规划器
 *
 * 把「上下文 + 工具 schema」变成下一步决策（Plan）。
 *
 * 走网关自身的 /v1/chat/completions（127.0.0.1:18889），这样：
 *   - 复用现有模型路由 / 故障转移 / 计费 / 测速调度
 *   - 不需要在 Agent 里再写一遍 HTTP 客户端 + 鉴权
 *   - 模型选择交给 operator 配的 qtai-sj，不硬编码
 *
 * 输出协议（严格 JSON，不要 markdown）：
 *   {"action":"tool","name":"gateway.listModels","args":{...},"thought":"..."}
 *   {"action":"finish","text":"给用户的最终回复","thought":"..."}
 *   {"action":"ask","question":"需要用户补充什么","thought":"..."}
 *   {"action":"subagent","goal":"子任务目标","budget":5,"thought":"..."}
 *
 * 容错：模型不按 JSON 输出 → 尝试从文本里抠 JSON → 仍失败则当成 finish（文本原文），
 *       保证永不因解析失败而「不说话」。
 */
package com.qitong.gateway.agent.v2.runtime

import com.qitong.gateway.agent.v2.tool.ToolSchema
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID

/** 上下文（一次性喂给规划器） */
data class ConversationContext(
    val sessionKey: String,
    val userId: String,
    val permName: String,
    val userText: String,
    val systemPrompt: String,
    val profileFacts: List<String>,
    val summary: String?,
    val recentTurns: List<String>,
    val toolSchemas: List<ToolSchema>,
    val history: MutableList<StepResult> = mutableListOf(),
) {
    fun lastThought(): String = history.lastOrNull()?.observation?.take(60) ?: "…"
}

/** AgentLoop 对 Pipeline 的返回 */
sealed interface AgentReply {
    data class Text(val content: String) : AgentReply
    data class Progress(val content: String) : AgentReply
    data class NeedConfirm(val tool: String, val args: Map<String, Any?>, val prompt: String) : AgentReply
    data object Silent : AgentReply
}

/**
 * 规划器接口。实现见 QtaiPlanner。
 */
interface AgentLlm {
    suspend fun plan(ctx: ConversationContext): Plan
    /** 通用文本补全（摘要 / 抽事实用） */
    suspend fun complete(systemPrompt: String, userContent: String, maxTokens: Int = 512): String
}

/**
 * 基于网关 /v1/chat/completions 的规划器实现。
 */
class QtaiPlanner(
    /** 网关本地端口（默认 18889） */
    private val gatewayPort: Int = 18889,
    /** 规划用模型；空则用 gateway 默认（请求里不带 model 时由网关回落） */
    private val plannerModel: String = "qtai-sj",
    /** 规划请求超时 */
    private val timeoutMs: Long = 60_000,
) : AgentLlm {

    private val client: okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder()
        .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        .writeTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    override suspend fun plan(ctx: ConversationContext): Plan =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val sys = buildPlannerSystemPrompt(ctx)
            val user = buildPlannerUserMessage(ctx)
            val raw = callModel(sys, user, maxTokens = 1024)
            parsePlan(raw)
        }

    override suspend fun complete(systemPrompt: String, userContent: String, maxTokens: Int): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            callModel(systemPrompt, userContent, maxTokens)
        }

    // ===== HTTP =====

    private fun callModel(system: String, user: String, maxTokens: Int): String {
        return try {
            val msgs = org.json.JSONArray()
                .put(org.json.JSONObject().put("role", "system").put("content", system))
                .put(org.json.JSONObject().put("role", "user").put("content", user))
            val bodyObj = org.json.JSONObject()
                .put("messages", msgs)
                .put("stream", false)
                .put("max_tokens", maxTokens)
                .put("temperature", 0.3)
            if (plannerModel.isNotBlank()) bodyObj.put("model", plannerModel)
            val req = okhttp3.Request.Builder()
                .url("http://127.0.0.1:$gatewayPort/v1/chat/completions")
                .addHeader("Content-Type", "application/json")
                .post(
                    bodyObj.toString()
                        .toRequestBody("application/json; charset=utf-8".toMediaType())
                )
                .build()
            client.newCall(req).execute().use { r ->
                val bodyStr = r.body?.string().orEmpty()
                if (!r.isSuccessful) return ""
                val content = org.json.JSONObject(bodyStr)
                    .optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content").orEmpty()
                if (content.isNotBlank()) return content
                // 推理模型可能只给 reasoning_content
                org.json.JSONObject(bodyStr)
                    .optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("reasoning_content").orEmpty()
            }
        } catch (_: Exception) {
            ""
        }
    }

    // ===== 提示词 =====

    private fun buildPlannerSystemPrompt(ctx: ConversationContext): String = buildString {
        appendLine("你是运行在 IM 里的强执行智能体（不是聊天窗口）。你每一步必须输出一个严格 JSON 决策对象。")
        appendLine()
        appendLine("## 可用工具")
        appendLine(ToolRegistryCatalog.render(ctx.toolSchemas))
        appendLine()
        appendLine("## 平台能力")
        appendLine(ctx.systemPrompt.substringAfter("【平台能力】", "").substringBefore("\n", "").ifBlank { "按 systemPrompt 中说明" })
        appendLine()
        appendLine("## 输出格式（只输出 JSON，不要 markdown 代码块，不要解释）")
        appendLine("""{"action":"tool","name":"工具名","args":{"参数":"值"},"thought":"为什么调"}""")
        appendLine("""{"action":"finish","text":"给用户的最终回复","thought":"结论"}""")
        appendLine("""{"action":"ask","question":"需要用户补充什么","thought":"信息不足"}""")
        appendLine("""{"action":"subagent","goal":"子任务目标","budget":5,"thought":"拆分理由"}""")
        appendLine()
        appendLine("## 铁律")
        appendLine("1. 能调工具解决的事，禁止只回「我帮你看看」。必须先 action=tool。")
        appendLine("2. 工具返回 ERROR 时，判断能否换参数重试；不能就如实告诉用户失败原因，禁止编造结果。")
        appendLine("3. 标 high / critical 的工具是高危操作，调用前先在 thought 里说清动作；系统会让用户确认。")
        appendLine("4. 信息不足且无法通过工具获得时，用 action=ask 反问，不要瞎猜。")
        appendLine("5. 任务完成用 action=finish，text 要简洁（群聊精简、私聊可展开）。")
        appendLine("6. 不要承诺平台不支持的能力。")
        appendLine("7. 用户说「停/取消」时立即 action=finish 并说明已停止。")
    }

    private fun buildPlannerUserMessage(ctx: ConversationContext): String = buildString {
        if (ctx.profileFacts.isNotEmpty()) {
            appendLine("## 用户画像")
            ctx.profileFacts.forEach { appendLine(it) }
            appendLine()
        }
        if (!ctx.summary.isNullOrBlank()) {
            appendLine("## 本会话早前摘要")
            appendLine(ctx.summary)
            appendLine()
        }
        if (ctx.recentTurns.isNotEmpty()) {
            appendLine("## 最近对话")
            ctx.recentTurns.forEach { appendLine(it) }
            appendLine()
        }
        if (ctx.history.isNotEmpty()) {
            appendLine("## 本轮已执行的步骤（观察结果）")
            ctx.history.forEachIndexed { i, s ->
                appendLine("${i + 1}. ${s.toolName ?: "unknown"} => ${s.observation.take(600)}")
            }
            appendLine()
        }
        appendLine("## 用户当前消息")
        appendLine(ctx.userText)
        appendLine()
        appendLine("请输出下一步 JSON 决策：")
    }

    // ===== 解析 =====

    /** 把模型文本解析成 Plan；解析不出来就当成 finish（保底不说话不行的原则：说原文） */
    internal fun parsePlan(raw: String): Plan {
        val text = raw.trim()
        if (text.isBlank()) return Plan.AskUser("模型无输出", "我这边思考超时了，能再说一次吗？")
        val json = extractJsonObject(text)
        if (json == null) {
            // 没 JSON：当作模型直接给了答案
            return Plan.Finish("模型未按 JSON 输出", cleanPlainText(text))
        }
        return try {
            val o = org.json.JSONObject(json)
            when (o.optString("action", "").lowercase()) {
                "tool", "" -> {
                    val name = o.optString("name", "").trim()
                    if (name.isBlank()) return Plan.Finish("无工具名", cleanPlainText(text))
                    Plan.ToolCall(
                        id = "p-" + UUID.randomUUID().toString().take(6),
                        thought = o.optString("thought", ""),
                        name = name,
                        args = jsonObjectToMap(o.optJSONObject("args")),
                    )
                }
                "finish" -> Plan.Finish(
                    thought = o.optString("thought", ""),
                    text = o.optString("text", "").ifBlank { "好了。" },
                )
                "ask" -> Plan.AskUser(
                    thought = o.optString("thought", ""),
                    question = o.optString("question", "").ifBlank { "能再说清楚一点吗？" },
                )
                "subagent" -> Plan.SubAgent(
                    id = "p-" + UUID.randomUUID().toString().take(6),
                    thought = o.optString("thought", ""),
                    goal = o.optString("goal", ""),
                    budgetSteps = o.optInt("budget", 5).coerceIn(1, 10),
                )
                else -> Plan.Finish("未知 action", cleanPlainText(text))
            }
        } catch (_: Exception) {
            Plan.Finish("解析异常", cleanPlainText(text))
        }
    }

    private fun jsonObjectToMap(o: org.json.JSONObject?): Map<String, Any?> {
        if (o == null) return emptyMap()
        val m = mutableMapOf<String, Any?>()
        o.keys().forEach { k ->
            m[k] = when (val v = o.opt(k)) {
                is org.json.JSONObject -> jsonObjectToMap(v)
                is org.json.JSONArray -> (0 until v.length()).map { v.opt(it) }
                org.json.JSONObject.NULL -> null
                else -> v
            }
        }
        return m
    }

    /** 从可能带 ```json 包裹的文本里抠第一个平衡的 JSON 对象 */
    internal fun extractJsonObject(raw: String): String? {
        val s = raw.indexOf('{')
        if (s < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in s until raw.length) {
            val c = raw[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return raw.substring(s, i + 1)
                }
            }
        }
        return null
    }

    /** 清掉模型可能输出的 markdown 装饰，避免用户看到 ```json */
    private fun cleanPlainText(t: String): String =
        t.replace(Regex("```[a-zA-Z]*\\n?"), "").replace("```", "").trim()
}

/** 工具清单渲染（给 prompt 用，保持精简） */
internal object ToolRegistryCatalog {
    fun render(schemas: List<ToolSchema>): String {
        if (schemas.isEmpty()) return "（无可用工具）"
        return schemas.joinToString("\n") { s ->
            val ps = s.params.entries.joinToString(", ") { (k, v) ->
                val t = v["type"] ?: "string"
                val req = v["required"] == true
                val en = (v["enum"] as? List<*>)?.joinToString("|")
                "$k:$t" + (if (en != null) "($en)" else "") + (if (req) "" else "?")
            }
            "- ${s.name}($ps) [${s.risk}] ${s.description}"
        }
    }
}