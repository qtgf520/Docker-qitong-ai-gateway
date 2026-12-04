package com.qitong.gateway.agent

/**
 * ★ v1.282 Agent 循环本体（三层解耦第三层：编排）
 *
 * 定位：这是 QQ / 微信 / 内置聊天三套 askModel 的「唯一真身」。
 * v1.281 之前，这三处各有一份 500~750 行的 while 循环，同一个语义写三遍：
 *   - 看门狗超时判断三份
 *   - 停止信号检查三份
 *   - 工具签名去重三份
 *   - 单轮/单次工具预算三份
 *   - 假调用引导 + 承诺兜底三份
 *   - 17 处 break 各写各的原因，日志里分不清「为什么断」
 * 于是出现「跑着跑着就断了，并且 QQ 断了微信不断、换个模型又不一定断」这种无法复现的问题。
 *
 * 本文件的做法：把循环抽出来，一切外部能力通过 lambda 注入（依赖倒置）。
 *   - 不 import OkHttp / Ktor / Database / SandboxEngine
 *   - 不持有任何渠道对象（QqBot / WeixinBot）
 *   - 调模型、执行工具、推送消息、读配置全部是函数参数
 * 这样做的收益：
 *   1. 三渠道接入是「平移」不是「重写」，行为不会漂移
 *   2. 断链根因收敛到 checkContinue() 一处，能统计各结束原因占比
 *   3. 本类可在 JVM 单测里跑通全流程（注入假模型/假工具），无需起服务
 *
 * 线程模型：全程同步阻塞，与现有代码 100% 一致（现有 QQ/微信就在阻塞线程里跑）。
 * 不做协程改造，因为改造会牵动连接池/停止信号/看门狗三条既有链路，风险大于收益。
 *
 * 本版本（v1.282）状态：**骨架，不接入任何渠道**。
 * 只定义结构 + 纯逻辑 + 完整循环，不做任何线上行为变更，确保编译通过、零回归。
 */
class AgentRunner(
    private val config: AgentChannelConfig,
    /** 模型调用：输入消息列表，返回模型原始输出（含工具标签）。失败返回 null。 */
    private val callModel: (List<AgentMessage>, String) -> String?,
    /** 工具执行：给一个调用，返回结果。内部自行做超时保护。 */
    private val executeTool: (AgentToolCall) -> AgentToolResult,
    /** 事件消费：所有推送/日志/看板都由外部在这里决定怎么落地。 */
    private val onEvent: (AgentEvent) -> Unit = {},
    /** 系统提示词（人设 + 工具清单 + 渠道规则）。本轮运行固定不变。 */
    private val systemPrompt: String = "",
    /** 运行身份标识（openid / 会话 id），用于日志与幂等。 */
    private val userKey: String = "",
    /** 用户原文 */
    private val userText: String = "",
    /** 停止信号：返回 true 表示用户已要求停止 */
    private val stopSignal: (() -> Boolean)? = null,
    /** 时钟注入，便于单测模拟超时 */
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    /**
     * 执行一次完整 Agent 运行，返回最终给用户的文本。
     *
     * 流程与 v1.281 的 QQ askModel 循环逐条对齐（不做任何行为变更）：
     *   1. 发 RunStart
     *   2. 循环：
     *      a. checkContinue() 判定是否该停（停止信号/轮数/超时/工具预算）
     *      b. 心跳判定
     *      c. 调模型
     *      d. 解析工具调用（去重 + 单轮预算）
     *      e. 无调用 → 假调用引导，引导失败 → 兜底结束
     *      f. 有调用 → 逐个执行 + 推送
     *      g. 把工具结果回灌进消息列表，进入下一轮
     *   3. 发 RunEnd（带明确 reason，可统计）
     *
     * @return 最终文本（保证非空：兜底文案兜住所有异常路径）
     */
    fun run(): String {
        val turn = AgentTurn(config, stopSignal, clock)
        val runId = clock()
        val messages = mutableListOf<AgentMessage>()
        // v1.291 P0 修复「听不懂用户讲话」（线上实测 2026-12-04）：
        //   原实现从未把本轮 userText 加入 messages，userText 仅供 planFirst 使用；
        //   用户话短（≤12字不走 planFirst）时模型只看到 system+旧历史，看不到用户本句话→答非所问。
        //   铁证：02:02:27「查一下终端状态」→回「我呀，主业是陪你唠嗑…」；02:03:13「查一下网关状态」→用上一条的「终端会话」。
        if (userText.isNotBlank()) messages.add(AgentMessage.user(userText))

        emit(AgentEvent.RunStart(runId, config.channel, userKey, userText))

        var finalText = ""
        var endReason: AgentEndReason? = null

        // ★ v1.290 工作模式运行时状态
        val mode = config.workMode
        var plan = ""
        var noProgressStreak = 0
        var emptyRetry = 0
        var lastSigs: Set<String> = emptySet()

        try {
            // ★ v1.290 计划先行：复杂需求先让模型出步骤清单（失败不影响主流程，纯增强）
            if (mode.planFirst && userText.length > 12) {
                val planRaw = runCatching {
                    callModel(
                        listOf(AgentMessage.user(
                            "开始执行前，请先把下面的需求拆成最多6步可执行计划，每步一行、带编号，只输出计划本身，不要解释也不要调用工具：\n\n$userText"
                        )),
                        "你是任务规划器。只输出编号步骤清单，不复述需求，不寒暄。"
                    )
                }.getOrNull()
                if (!planRaw.isNullOrBlank()) {
                    plan = stripTags(planRaw).take(1200)
                    emit(AgentEvent.HumanLine("📋 执行计划：\n$plan"))
                    messages.add(AgentMessage.user("【执行计划｜每轮请对照检查进度】\n$plan"))
                }
            }

            while (true) {
                // ---- a. 统一停止判定（v1.281 的看门狗 + 3 处 break 全部收敛到这里）----
                val stop = turn.checkContinue()
                if (stop != null) {
                    endReason = stop
                    finalText = turn.fallbackText(stop)
                    break
                }

                val round = turn.beginRound()

                // ---- b. 心跳：让用户知道还活着，而不是以为断了 ----
                if (turn.shouldHeartbeat()) {
                    emit(
                        AgentEvent.Heartbeat(
                            round = round,
                            elapsedMillis = turn.elapsedMillis,
                            lastAction = turn.lastToolName.ifBlank { "等模型回复" }
                        )
                    )
                }

                // ---- b2. ★ v1.290 阶段自检：每隔 N 轮强制对齐计划，防长任务漂移 ----
                if (mode.reflectEvery > 0 && plan.isNotBlank() && round > 1 &&
                    (round - 1) % mode.reflectEvery == 0
                ) {
                    messages.add(AgentMessage.user(
                        "【自检】对照上面的执行计划，先用一两句说明 ①已完成哪几步 ②还差哪几步 ③下一步做什么，" +
                            "然后立刻继续执行（要输出工具调用标签），不要停在这里等我回复。"
                    ))
                    emit(AgentEvent.HumanLine("🔍 第 $round 轮自检"))
                }

                // ---- c. 调模型 ----
                val raw = callModel(messages, systemPrompt)
                if (raw.isNullOrBlank()) {
                    endReason = AgentEndReason.EMPTY_REPLY
                    // v1.291 修复「空回复不重试」：单次空返回很多时候是上游抽风，直接告诉用户「我没想出来」就是不干活。
                    //   改为：尚未执行过工具且轮次<3 → 重试一次模型调用（不消耗额外轮次）
                    if (emptyRetry < 2) {
                        emptyRetry++
                        messages.add(AgentMessage.user("请直接回复用户上一条消息。要予以真实回复；需要查/改就输出工具调用标签。"))
                        continue
                    }
                    finalText = if (turn.hasExecutedTools) turn.summaryText() else "我这轮没拿到回复（上游返回空），要不要我再试一次？"
                    break
                }

                emit(AgentEvent.ModelReply(round, raw))
                messages.add(AgentMessage.assistant(raw))

                // ---- d. 解析工具调用（去重 + 单轮预算）----
                val parsed = ToolTagParser.parse(raw)
                // ★ v1.290 自愈：上次失败的签名允许换参数重试一次（原实现在此一律去重，导致失败任务直接放弃）
                val fresh = parsed.filterNot { call ->
                    if (!turn.isDuplicate(call)) false
                    else if (mode.selfHeal && turn.canRetry(call)) { turn.bumpRetry(call); emit(AgentEvent.HumanLine("🔁 重试 ${call.name}（换参数）")); false }
                    else true
                }
                val calls = if (fresh.size > config.maxToolsPerRound) {
                    emit(
                        AgentEvent.Warning(
                            "单轮工具预算 ${config.maxToolsPerRound} 用尽，跳过 ${fresh.size - config.maxToolsPerRound} 个",
                            cause = "round-budget"
                        )
                    )
                    fresh.take(config.maxToolsPerRound)
                } else fresh

                // ---- e. 无调用：假调用引导 / 自然结束 ----
                if (calls.isEmpty()) {
                    val canGuide = config.toolEnabled &&
                        turn.useNoCallGuide() &&
                        ToolTagParser.looksLikeAction(raw)

                    if (canGuide) {
                        turn.bumpNoCallGuide()
                        emit(
                            AgentEvent.NoCallGuide(
                                round = round,
                                attempt = turn.noCallGuides,
                                modelSaid = raw.take(200)
                            )
                        )
                        messages.add(AgentMessage.guide(ToolTagParser.GUIDE_PROMPT))
                        continue
                    }

                    // 说了要做但最终没做 → 不能假装完成（v1.218 承诺闭环语义）
                    if (ToolTagParser.looksLikeAction(raw) && !turn.hasExecutedTools) {
                        endReason = AgentEndReason.NO_CALL_FALLBACK
                        finalText = stripTags(raw)
                        break
                    }

                    // ★ v1.290 收敛增强：有计划但明显没做完时，追问一次再收工（原实现直接结束，任务半途而废）
                    if (mode.maxPlanNudges > 0 && plan.isNotBlank() && turn.hasExecutedTools &&
                        turn.planNudges < mode.maxPlanNudges && !looksFinished(raw)
                    ) {
                        turn.bumpPlanNudge()
                        messages.add(AgentMessage.user(
                            "【继续】任务还没完成。请直接执行下一步并输出工具调用标签；" +
                                "已做过的事不要重复，也不要说「已完成」。"
                        ))
                        emit(AgentEvent.HumanLine("↩️ 还有未完成步骤，继续推进"))
                        continue
                    }

                    endReason = AgentEndReason.COMPLETED
                    finalText = stripTags(raw)
                    break
                }

                // ---- f. 有调用：执行并推送 ----
                emit(AgentEvent.ToolsPlanned(round, calls))
                val results = mutableListOf<AgentToolResult>()

                for (call in calls) {
                    turn.recordToolStart(call)
                    emit(AgentEvent.ToolStart(call))

                    val result = try {
                        executeTool(call)
                    } catch (e: Exception) {
                        AgentToolResult(call, "工具执行异常：${e.message}", success = false)
                    }

                    turn.recordToolResult(result)
                    emit(AgentEvent.ToolDone(result))
                    if (!result.success) {
                        emit(AgentEvent.Warning("工具失败：${call.name}", cause = result.output.take(200)))
                    }
                    results.add(result)
                }

                // ---- g. 工具结果回灌，进入下一轮 ----
                // ★ v1.290 自愈：成功/失败分开描述，失败时明确告知「可换参数重试」，而不是丢一句"失败："就让模型自己猜
                val feed = results.joinToString("\n\n") { r ->
                    if (r.success) "✅ [${r.call.name}] 结果：\n" + r.output.take(3000)
                    else "❌ [${r.call.name}] 失败 参数=${r.call.args}\n原因：${r.output.take(800)}\n" +
                        "→ 请分析原因，修正参数或换调用方式重试（同函数允许再试一次，但参数必须变化）。"
                }
                messages.add(AgentMessage.tool(feed))

                // ★ v1.290 无进展检测：连续两轮同样调用且无新结果 → 提示换思路，避免原地空转烧额度
                val sigs = results.map { it.call.signature }.toSet()
                if (sigs.isNotEmpty() && sigs == lastSigs) {
                    noProgressStreak++
                    if (noProgressStreak >= 2 && mode.selfHeal) {
                        messages.add(AgentMessage.user(
                            "【换思路】你连续重复了相同的调用且没有新进展。请换一种方法（换工具/换参数/先读更多上下文）再试。"
                        ))
                        emit(AgentEvent.HumanLine("🔄 检测到原地打转，提示换思路"))
                        noProgressStreak = 0
                    }
                } else {
                    noProgressStreak = 0
                }
                lastSigs = sigs
            }
        } catch (e: Exception) {
            // 致命异常也必须给出产物，绝不抛给调用方（v1.281 偶发整轮无回复的根因之一）
            endReason = AgentEndReason.ERROR
            finalText = if (turn.hasExecutedTools) turn.summaryText() else "😥 处理时出了点问题：${e.message ?: e.javaClass.simpleName}"
            emit(AgentEvent.Error(e.message ?: "unknown", e.javaClass.simpleName))
        }

        val reason = endReason ?: AgentEndReason.ERROR
        if (finalText.isBlank()) finalText = turn.fallbackText(reason)

        emit(
            AgentEvent.RunEnd(
                reason = reason,
                finalText = finalText,
                roundsUsed = turn.roundsUsed,
                toolsUsed = turn.toolsUsed,
                elapsedMillis = turn.elapsedMillis
            )
        )
        return finalText
    }

    private fun emit(ev: AgentEvent) {
        try {
            onEvent(ev)
        } catch (_: Exception) {
            // 监听者自己的异常不允许影响循环（推送挂了不代表任务挂了）
        }
    }

    /** 从模型输出里剥掉工具标签，得到给用户看的人话 */
    private fun stripTags(text: String): String =
        text.replace(Regex("\\[\\[\\s*沙盒\\s*:[^\\]]*\\]\\]"), "").trim()

    /**
     * ★ v1.290 判断模型这段话是否表达了「事情已经全部做完」。
     * 用途：有计划时区分「真的收工」与「半途自嗨说完了」，后者要追问继续。
     * 逻辑：出现完成类词且不出现待办类词 → 视为做完。
     */
    private fun looksFinished(text: String): Boolean {
        if (text.isBlank()) return false
        val doneWords = listOf("完成", "搞定", "已全部", "都做完", "全部结束", "已完成", "处理完毕", "done", "finished")
        val todoWords = listOf("接下来", "下一步", "还需要", "再试", "继续", "还没", "稍后", "仍然", "似乎")
        val hasDone = doneWords.any { text.contains(it, ignoreCase = true) }
        val hasTodo = todoWords.any { text.contains(it, ignoreCase = true) }
        return hasDone && !hasTodo
    }
}

/** 统一消息结构，避免 AgentRunner 依赖任何 HTTP 层的 message 类 */
data class AgentMessage(val role: String, val content: String) {
    companion object {
        fun system(s: String) = AgentMessage("system", s)
        fun user(s: String) = AgentMessage("user", s)
        fun assistant(s: String) = AgentMessage("assistant", s)
        fun tool(s: String) = AgentMessage("tool", s)

        /** 假调用引导用的指令消息（对齐 v1.191 引导话术） */
        fun guide(s: String) = AgentMessage("guide", s)
    }
}

/**
 * 工具标签解析器。
 *
 * v1.282 阶段先做纯逻辑实现，不依赖 SandboxEngine，便于单测。
 * v1.283 接入渠道时，把这里换成对 SandboxEngine.parseCalls() 的委托，
 * 保持语义完全一致（含 executedSigs 去重）。
 */
object ToolTagParser {

    /** 引导模型输出标准标签的指令（对齐 v1.191 文案） */
    const val GUIDE_PROMPT: String =
        "我看到你说要调用工具，但没有输出标准的沙盒函数调用标签。" +
            "请严格按这个格式输出你要调用的工具（一次输出一个即可，不要解释）：\n" +
            "[[沙盒:函数名(参数=值)]]\n可用函数见上面的知识库清单。"

    /** 匹配 [[沙盒:fn(a=1,b=2)]] 形式（保留作为兜底，主解析走 SandboxEngine） */
    private val CALL_RE = Regex("\\[\\[\\s*沙盒\\s*:\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^)]*)\\)\\s*\\]\\]")

    /**
     * 解析一次模型输出里的所有调用。
     *
     * ★ v1.284 关键修复：主解析委托给 `SandboxEngine.parseCalls`，与 v1 渠道循环完全同源，
     * 支持全部 8 种线上真实格式（[[沙盒:...]] / <dots_function_call> / <function_call> /
     * <invoke> / 内嵌 JSON / 全角字符 / 竖线畸形标签 / 自然语言调用描述）。
     * 原纯正则实现只认 [[沙盒:...]] 一种，直接接入会漏解析绝大多数工具调用（严重回归）。
     *
     * 注意：SandboxEngine 未初始化（离线单测场景）时反射失败，回退到本地正则兜底。
     */
    fun parse(text: String): List<AgentToolCall> {
        if (text.isBlank()) return emptyList()
        // 主路径：委托渠道同源解析器
        val delegated = runCatching {
            com.qitong.gateway.sandbox.SandboxEngine.parseCalls(text)
                .map { (fn, args) -> AgentToolCall(fn, args) }
        }.getOrNull()
        if (delegated != null) return delegated
        // 兜底路径：本地正则（仅 [[沙盒:...]]）
        return CALL_RE.findAll(text).mapNotNull { m ->
            val name = m.groupValues[1].trim()
            if (name.isEmpty()) return@mapNotNull null
            AgentToolCall(name, parseArgs(m.groupValues[2]))
        }.toList()
    }

    private fun parseArgs(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split(",").mapNotNull { seg ->
            val idx = seg.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val k = seg.substring(0, idx).trim()
            val v = seg.substring(idx + 1).trim().trim('"', '\'')
            if (k.isEmpty()) null else k to v
        }.toMap()
    }

    /** 关键词表：模型表达"我要干活"的意图（对齐 v1.191，只保留判定，不做推送） */
    private val ACTION_WORDS = listOf(
        "正在调用", "调用沙盒", "准备调用", "我需要调用", "我来调用",
        "我来", "我去", "我查", "我看", "稍等", "正在", "这就",
        "帮你", "继续", "再试", "看一下", "查一下", "试试", "马上",
        "处理", "重新", "抓取", "查看", "检查"
    )

    /** 模型是否表达了"要做某事"的意图（用于假调用引导判定） */
    fun looksLikeAction(text: String): Boolean {
        if (text.isBlank()) return false
        return ACTION_WORDS.any { text.contains(it, ignoreCase = true) }
    }
}
