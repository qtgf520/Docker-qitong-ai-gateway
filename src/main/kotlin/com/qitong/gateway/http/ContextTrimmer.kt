/*
 * 输入上下文裁剪（v1.316.0）
 *
 * ── 为什么必须要有它 ─────────────────────────────────────────────
 * 之前只有「排序时把装不下的模型剔掉」（CapabilityRouter.contextFits），
 * 但**请求体本身从不裁剪**：用户带着 20 万 token 的历史发过来，网关原样转发，
 * 上游直接 400：
 *   This model's maximum context length is 200000 tokens.
 *   However, your prompt contains at least 200001 input tokens ...
 * 这不是「选错模型」，是「明明装不下还硬发」。所以在转发前必须按
 * 「模型上下文 − 预留输出」把消息裁剪到能装下的长度。
 *
 * ── 裁剪策略（从最不重要的开始丢，尽量保住语义）──────────────────
 *  1. 先算预算：budget = 模型上下文 × 安全系数(0.90) − 预留输出(max_tokens)
 *  2. system 消息永远保留（人格/规则丢了回答会变形），但过长也要截断
 *  3. 保留最后一条 user 消息（这次请求的主体）
 *  4. 中间历史从**最旧**开始丢，直到装得下
 *  5. 实在还是超（单条 user 就爆）→ 截断那条 user 的文本尾部
 *  6. 每次裁剪都打日志，方便定位「为什么模型没看到前面的话」
 *
 * ── 不做什么 ─────────────────────────────────────────────────
 *   · 不裁剪图片/音频等结构化内容块（删了会破坏请求结构，只按文本估）
 *   · 不改非 chat 接口（embeddings 等没有 messages，原样放行）
 */
package com.qitong.gateway.http

import com.qitong.gateway.model.AiModel
import kotlinx.serialization.json.*

object ContextTrimmer {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 安全系数：给 tokenizer 误差留余量（估算是粗略的，不能用满） */
    private const val SAFETY = 0.90

    /** 单条消息裁剪后的最小长度，低于它就别再截了（否则等于删掉） */
    private const val MIN_TEXT = 64

    data class Result(
        val body: String,
        val trimmed: Boolean = false,
        val droppedMessages: Int = 0,
        val estBefore: Int = 0,
        val estAfter: Int = 0,
        val budget: Int = 0,
        val note: String = "",
        // ★ v1.318.6 超出的消息不再删除，而是排队（延迟队列）—— 对齐 APP 版「不删历史，只延后」
        val queuedMessages: Int = 0,
        val queueId: String = "",
    )

    /**
     * ★ v1.318.6 【与 APP 版对齐的核心：超出的 token 排队提交，不删除】
     *
     * 旧行为：超出预算就把最旧的消息直接丢弃 → 用户的对话记忆被永久删除，
     *   下一轮再问「刚才说的那个」模型已经不知道了。APP 版从不删历史，所以「APP 不断、记忆还在」。
     *
     * 新行为：被挤出的消息**不丢弃**，而是压进按 (用户/会话) 隔离的延迟队列里；
     *   队列上限可配（默认 200 条），按先进先出在后续请求里挑合适时机补回去。
     *   队列只在内存里滚动，重启清空（对齐 APP 行为，不做持久化膨胀）。
     *
     * 开关：context_limit_enabled
     *   - false（默认）= 不限制，既不裁剪也不排队，原样转发（真正「不拦 token」）
     *   - true        = 按模型/服务商上下文窗口裁剪，超出的进延迟队列
     */
    private val deferredQueues = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<JsonElement>>()
    private const val MAX_QUEUE = 200

    /** 延迟队列是否为空（供排障/展示） */
    fun queueSize(scopeKey: String): Int = deferredQueues[scopeKey]?.size ?: 0

    /** 取出并清空某作用域的延迟队列（供「回滚/重置」用） */
    fun drainQueue(scopeKey: String): Int {
        val q = deferredQueues.remove(scopeKey) ?: return 0
        return q.size
    }

    /** ★ v1.318.6 清空全部延迟队列（点灯换模型时用：旧模型的排队上下文已无意义） */
    fun clearAllQueues(): Int {
        val n = deferredQueues.values.sumOf { it.size }
        deferredQueues.clear()
        return n
    }

    /** ★ v1.318.6 当前延迟队列的作用域数量（供 /api/status 观测） */
    fun queueKeyCount(): Int = deferredQueues.size

    private fun enqueueDeferred(scopeKey: String, items: List<JsonElement>) {
        if (scopeKey.isBlank() || items.isEmpty()) return
        val q = deferredQueues.getOrPut(scopeKey) { ArrayDeque() }
        synchronized(q) {
            for (it in items) {
                q.addLast(it)
                while (q.size > MAX_QUEUE) q.removeFirst()
            }
        }
    }

    /** 粗略估 token：中文 0.65 / 其他 0.25 每字符（偏保守，宁多算） */
    fun estTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var chinese = 0
        for (c in text) if (c in '\u4e00'..'\u9fa5') chinese++
        val other = text.length - chinese
        return (chinese * 0.65 + other / 4.0).toInt().coerceAtLeast(0)
    }

    /**
     * 按模型上下文裁剪请求体。
     *
     * @param bodyStr  原始请求体 JSON
     * @param model    即将转发的真实模型（拿 contextWindow 与 provider 的上限）
     * @param providerCtxCap 服务商级上下文上限（0=未配，仅在没有模型上下文时兜底用）
     * @param maxOutputTokens 预留输出 token（0=按 1024 预留）
     */
    fun trim(
        bodyStr: String,
        model: AiModel,
        providerCtxCap: Long = 0L,
        maxOutputTokens: Int = 0,
        // ★ v1.318.6 延迟队列作用域（用户/会话标识），空=不排队（老调用方兼容）
        queueScope: String = "",
    ): Result {
        // 模型上下文优先；模型没填才用服务商上限（v1.316 起服务商只保留一个字段）
        // ★ v1.318.1 【重要修正】模型窗口明显小于服务商上限时，取服务商上限。
        //   真实事故：deepseek-flash 的 context_window 被配成 4096，而它所在服务商上限是 256000，
        //   于是裁剪按 4096 算预算（2662），把 8.5 万 token 的历史砍掉 233 条 —— 等于把用户的对话记忆全丢了。
        //   这不是"配置该改"就能解决的：全库有大量模型沿用默认 4096，逐个改不现实，
        //   所以在这里做兜底：只要服务商声明了更大的窗口，就按服务商的来（宁可少裁，也不要瞎裁）。
        val declared = model.contextWindow.toLong()
        val upper = if (providerCtxCap > 0) providerCtxCap else 0L
        // ★ v1.318.22 context_window=4096 视为「未声明」占位值（AiModel 默认值）：
        //   线上 7 条模型仍是 4096 占位（Agnes 服务商上限 256000、英伟达服务商未配上限）。
        //   若照 4096 算预算，长对话会被砍到 ~1600 token，等于把用户记忆全删。
        //   策略：占位值 + 服务商有上限 → 按服务商上限；占位值 + 服务商也没上限 → 视为未知，跳过裁剪（宁可不裁，也不瞎裁）。
        val placeholder = declared == 4096L
        val window = when {
            placeholder && upper > 0 -> {
                println("[ContextTrim] ${model.modelId} context_window=4096 为占位值，改用服务商上限($upper)")
                upper
            }
            placeholder -> 0L
            declared > 0 && upper > declared * 4 -> {
                println("[ContextTrim] ${model.modelId} 模型窗口($declared)远小于服务商上限($upper)，按服务商上限计算预算")
                upper
            }
            declared > 0 -> declared
            upper > 0 -> upper
            else -> 0L
        }
        val estBefore = estTokens(bodyStr)
        // 没有上下文信息 → 不知道该裁到多少，原样放行（并提示一次）
        if (window <= 0) {
            return Result(bodyStr, estBefore = estBefore, note = "模型未声明上下文，跳过裁剪")
        }
        val reserve = if (maxOutputTokens > 0) maxOutputTokens else 1024
        val budget = (window * SAFETY).toInt() - reserve
        if (budget <= 0) {
            return Result(bodyStr, estBefore = estBefore, budget = 0, note = "预算<=0（上下文 ${window} 太小或 max_tokens 过大）")
        }
        // 装得下就不动
        if (estBefore <= budget) {
            return Result(bodyStr, estBefore = estBefore, estAfter = estBefore, budget = budget)
        }

        val root = runCatching { json.parseToJsonElement(bodyStr).jsonObject }.getOrNull()
            ?: return Result(bodyStr, estBefore = estBefore, note = "请求体不是 JSON 对象，跳过裁剪")
        val msgs = runCatching { root["messages"]?.jsonArray }.getOrNull()
            ?: return Result(bodyStr, estBefore = estBefore, note = "非 messages 接口，跳过裁剪")

        val items = msgs.map { it }.toMutableList()
        val keep = BooleanArray(items.size) { true }
        fun hasSystem(i: Int) = runCatching {
            items[i].jsonObject["role"]?.jsonPrimitive?.contentOrNull == "system"
        }.getOrDefault(false)
        fun sizeOf(i: Int): Int = estTokens(items[i].toString())

        var total = items.indices.filter { keep[it] }.sumOf { sizeOf(it) }
        var dropped = 0
        val lastIdx = items.size - 1
        // ★ v1.318.6 【不删历史，只延后】被挤出的消息不再丢弃，而是进延迟队列。
        //   旧实现直接 keep[i]=false → 用户的对话记忆被永久删除，下一轮再问「刚才说的那个」
        //   模型已经不知道了。APP 版从不删历史，所以「APP 不断、记忆还在」。
        val deferred = java.util.ArrayList<JsonElement>()

        // ★ v1.318.1 【关键修复】"No user query found in messages."
        //   上一版只保「最后一条消息」，但如果最后一条是 assistant/tool（工具调用轮次很常见），
        //   而前面的 user 全被当"中间历史"丢光，上游就会 400「消息里找不到用户提问」。
        //   修法：显式锚定「最后一条 user」永不丢弃，并保证最终至少留一条 user。
        fun roleOf(i: Int): String = runCatching {
            items[i].jsonObject["role"]?.jsonPrimitive?.contentOrNull ?: ""
        }.getOrDefault("")
        val lastUserIdx = (items.size - 1 downTo 0).firstOrNull { roleOf(it) == "user" } ?: -1
        val protectedIdx = setOf(lastIdx, lastUserIdx).filter { it >= 0 }.toSet()

        // 从最旧的非 system、非受保护消息开始丢
        var cursor = 0
        while (total > budget && cursor < items.size) {
            if (!protectedIdx.contains(cursor) && !hasSystem(cursor) && keep[cursor]) {
                keep[cursor] = false
                total -= sizeOf(cursor)
                // ★ v1.318.6 挤出的消息留档进延迟队列，绝不丢弃
                deferred.add(items[cursor])
                dropped++
            }
            cursor++
            if (cursor >= items.size) break
        }

        // 还不够（通常是最后一条 user 自己就爆了）→ 截断最后一条的文本
        var note = ""
        if (total > budget && lastIdx >= 0) {
            val over = total - budget
            val lastText = runCatching {
                items[lastIdx].jsonObject["content"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            if (!lastText.isNullOrEmpty()) {
                // 每字符大致 0.25~0.65 token，按 0.4 反推要砍多少字符
                val cutChars = (over / 0.4).toInt().coerceAtLeast(0)
                val newLen = (lastText.length - cutChars).coerceAtLeast(MIN_TEXT)
                if (newLen < lastText.length) {
                    val newText = lastText.take(newLen) + "\n\n…（内容过长，已按模型上下文上限自动截断）"
                    val newLast = runCatching {
                        val obj = items[lastIdx].jsonObject.toMutableMap()
                        obj["content"] = JsonPrimitive(newText)
                        JsonObject(obj)
                    }.getOrNull()
                    if (newLast != null) {
                        items[lastIdx] = newLast
                        note = "最后一条消息文本已截断 ${lastText.length - newLen} 字符"
                    }
                }
            }
        }

        val keptList0 = items.filterIndexed { i, _ -> keep[i] }
        // ★ v1.318.1 兜底：如果丢完之后一条 user 都不剩（最后一条是 assistant/tool 且 user 被丢光），
        //   就把「最后一条 user」补回去。上游（DeepSeek/OpenAI）没有 user 会 400「No user query found in messages」。
        val keptList = if (keptList0.any { runCatching { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "user" }.getOrDefault(false) }) {
            keptList0
        } else if (lastUserIdx >= 0) {
            // 插到最前面（system 之后的位置由上游自行处理），保证顺序上 user 在 assistant 之前
            listOf(items[lastUserIdx]) + keptList0
        } else keptList0
        val rebuilt = runCatching {
            val m = root.toMutableMap()
            if (keptList.isEmpty()) {
                // 极端情况：一条都不剩 → 至少塞回最后一条，否则上游会报 messages 为空
                m["messages"] = JsonArray(listOf(items[lastIdx]))
            } else {
                m["messages"] = JsonArray(keptList)
            }
            JsonObject(m).toString()
        }.getOrElse { return Result(bodyStr, estBefore = estBefore, note = "重建请求体失败，原样放行") }

        val estAfter = estTokens(rebuilt)
        // ★ v1.318.6 把挤出的消息压入延迟队列（不删除，后续可补发）
        var queued = 0
        if (deferred.isNotEmpty() && queueScope.isNotBlank()) {
            enqueueDeferred(queueScope, deferred)
            queued = deferred.size
        }
        return Result(
            body = rebuilt,
            trimmed = true,
            droppedMessages = dropped,
            estBefore = estBefore,
            estAfter = estAfter,
            budget = budget,
            note = note,
            queuedMessages = queued,
            queueId = queueScope,
        )
    }

    /**
     * 强制裁到指定 token 上限（供「上游报上下文超限后重试一次」用）。
     * 与 [trim] 的区别：不看模型声明窗口，直接按 budgetCap 做，保守系数更低（0.5），
     * 因为此时已知上游的真实限制比我们声明的更小。
     */
    fun forceFit(bodyStr: String, budgetCap: Long): String? = runCatching {
        if (budgetCap <= 0) return@runCatching null
        val budget = (budgetCap * 0.5).toInt()
        if (budget <= 0) return@runCatching null
        val root = json.parseToJsonElement(bodyStr).jsonObject
        val msgs = root["messages"]?.jsonArray ?: return@runCatching null
        val items = msgs.map { it }.toMutableList()
        if (items.isEmpty()) return@runCatching null
        val lastIdx = items.size - 1
        fun isSystem(i: Int) = runCatching {
            items[i].jsonObject["role"]?.jsonPrimitive?.contentOrNull == "system"
        }.getOrDefault(false)
        fun sizeOf(i: Int) = estTokens(items[i].toString())

        val keep = BooleanArray(items.size) { true }
        var total = items.indices.sumOf { sizeOf(it) }
        // ★ v1.318.1 同 trim：锚定「最后一一条 user」与「最后一条」，都不许丢
        fun roleAt(i: Int) = runCatching {
            items[i].jsonObject["role"]?.jsonPrimitive?.contentOrNull ?: ""
        }.getOrDefault("")
        val lastUserAt = (items.size - 1 downTo 0).firstOrNull { roleAt(it) == "user" } ?: -1
        val protect = setOf(lastIdx, lastUserAt).filter { it >= 0 }.toSet()
        // 先按最旧优先丢掉中间历史
        for (i in items.indices) {
            if (total <= budget) break
            if (!protect.contains(i) && !isSystem(i)) {
                keep[i] = false
                total -= sizeOf(i)
            }
        }
        // 仍超 → 硬截最后一条文本（按 0.4 token/字符倒推，再加 10% 余量）
        if (total > budget) {
            val txt = runCatching { items[lastIdx].jsonObject["content"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            if (!txt.isNullOrEmpty()) {
                val over = total - budget
                val cutChars = ((over / 0.4).toInt() * 1.1).toInt()
                val newLen = (txt.length - cutChars).coerceAtLeast(MIN_TEXT)
                if (newLen < txt.length) {
                    val obj = items[lastIdx].jsonObject.toMutableMap()
                    obj["content"] = JsonPrimitive(txt.take(newLen) + "\n\n…（上游上下文超限，已强制截断）")
                    items[lastIdx] = JsonObject(obj)
                }
            }
        }
        // system 一条都不剩时补回第一条 system，否则人格会丢
        val kept = items.filterIndexed { i, _ -> keep[i] }
        // ★ v1.318.1 兜底：强裁后也必须留一条 user，否则上游报「找不到用户提问」
        val keptWithUser = if (kept.any { runCatching { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "user" }.getOrDefault(false) }) kept
            else if (lastUserAt >= 0) listOf(items[lastUserAt]) + kept else kept
        val finalList = if (keptWithUser.isEmpty()) listOf(items[lastIdx]) else {
            val hasSys = keptWithUser.any { runCatching { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "system" }.getOrDefault(false) }
            if (hasSys) keptWithUser else {
                val firstSys = items.firstOrNull { runCatching { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull == "system" }.getOrDefault(false) }
                if (firstSys != null) listOf(firstSys) + keptWithUser else keptWithUser
            }
        }
        val m = root.toMutableMap()
        m["messages"] = JsonArray(finalList)
        JsonObject(m).toString()
    }.getOrNull()
}
