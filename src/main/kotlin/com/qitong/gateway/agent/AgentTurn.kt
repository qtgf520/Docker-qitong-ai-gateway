package com.qitong.gateway.agent

/**
 * ★ v1.282 Agent 单轮状态机（三层解耦第二层：轮内逻辑）
 *
 * 职责：管理"一次 Agent 运行"的累计状态与每轮的进出条件。
 * 它不负责调模型、不负责执行工具（那属于 AgentRunner 与外部注入的 lambda），
 * 只负责回答三个问题：
 *   1. 还该继续下一轮吗？（预算/轮数/超时/停止信号）
 *   2. 本次运行已经累计用了多少工具、跑了多久？
 *   3. 结束时该以什么理由结束？
 *
 * 这样做的价值：v1.281 时这些判断散落在 QQ 的 while 循环头和 17 个 break 里，
 * 微信要抄一遍、内置聊天要抄一遍，改一处忘两处。现在唯一真相源在这里。
 *
 * 线程安全：单次运行内只在一个线程上调用（并行工具执行时的子线程不回写状态）。
 */
class AgentTurn(
    private val config: AgentChannelConfig,
    private val stopSignal: (() -> Boolean)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    /** 已完成的轮数（每调用一次 beginRound 自增） */
    var roundsUsed: Int = 0
        private set

    /** 本次运行累计真实执行工具数 */
    var toolsUsed: Int = 0
        private set

    /** 本次运行已执行过的工具签名（跨轮去重） */
    private val executedSigs = mutableSetOf<String>()

    /** ★ v1.290 已失败过的签名 → 重试次数（失败后允许换参数重试，不无限重试） */
    private val retriedSigs = mutableMapOf<String, Int>()

    /** ★ v1.290 计划追问已用次数 */
    var planNudges: Int = 0
        private set

    /** 运行开始时间 */
    private val startedAt: Long = clock()

    /** 上一次心跳发出时间 */
    private var lastBeatAt: Long = startedAt

    /** 是否真正执行过至少一个工具（决定是否需要收敛总结） */
    var hasExecutedTools: Boolean = false
        private set

    /** 假调用引导已用次数 */
    var noCallGuides: Int = 0
        private set

    /** 最后一次工具是否失败（禁止把失败说成完成） */
    var lastToolFailed: Boolean = false
        private set
    var lastToolError: String = ""
        private set
    var lastToolName: String = ""
        private set
    var lastToolOutput: String = ""
        private set
    /** ★ v1.290 最后一次工具调用的签名（判断是否该放行重试用） */
    var lastToolSig: String = ""
        private set

    /** 跨轮累计的工具结果摘要（超时/兜底时给用户看阶段结果） */
    private val toolSummary = StringBuilder()

    val elapsedMillis: Long get() = clock() - startedAt

    /**
     * 是否还能开始下一轮。返回 null 表示可以继续，
     * 非 null 表示应该以该原因结束。
     */
    fun checkContinue(): AgentEndReason? {
        if (stopSignal?.invoke() == true) return AgentEndReason.USER_STOPPED
        if (roundsUsed >= config.maxRounds) return AgentEndReason.MAX_ROUNDS
        if (elapsedMillis > config.maxMillis) return AgentEndReason.TIMEOUT
        if (toolsUsed >= config.maxToolsPerRun) return AgentEndReason.TOOL_BUDGET
        return null
    }

    /** 开始新一轮，返回轮次号（从 1 开始） */
    fun beginRound(): Int {
        roundsUsed++
        return roundsUsed
    }

    /** 该工具签名是否已执行过（防重复执行） */
    fun isDuplicate(call: AgentToolCall): Boolean = executedSigs.contains(call.signature)

    /**
     * ★ v1.290 该签名是否可以再试一次。
     * 语义：只对「上次执行失败」的签名放行重试，且每个签名最多重试 1 次，
     * 防止模型失败后无限照抄同一个调用死循环；成功过的签名仍然严格去重。
     */
    fun canRetry(call: AgentToolCall): Boolean {
        if (lastToolFailed && lastToolSig == call.signature) {
            return (retriedSigs[call.signature] ?: 0) < 1
        }
        return false
    }

    /** 登记一次重试（真正放行执行时调用） */
    fun bumpRetry(call: AgentToolCall) {
        retriedSigs[call.signature] = (retriedSigs[call.signature] ?: 0) + 1
    }

    /** ★ v1.290 登记一次计划追问 */
    fun bumpPlanNudge() {
        planNudges++
    }

    /** 登记一次成功发起（无论成败都记签名，防模型下一轮照抄重试死循环） */
    fun recordToolStart(call: AgentToolCall) {
        executedSigs.add(call.signature)
        toolsUsed++
        hasExecutedTools = true
    }

    /** 登记工具执行结果 */
    fun recordToolResult(result: AgentToolResult) {
        lastToolName = result.call.name
        lastToolSig = result.call.signature
        lastToolOutput = result.output
        if (!result.success) {
            lastToolFailed = true
            lastToolError = result.output.take(300)
        } else {
            lastToolFailed = false
            lastToolError = ""
        }
        // 摘要累积：超时兜底时能给用户看"已经查到了啥"
        if (toolSummary.length < 4000) {
            toolSummary.append("\n【").append(result.call.name).append("】\n")
                .append(result.output.take(600)).append('\n')
        }
    }

    /** 累计的工具结果摘要（截断后给用户） */
    fun summaryText(maxLen: Int = 500): String = toolSummary.toString().trim().take(maxLen)

    /** 是否该发心跳了（超过配置间隔），发过返回 true 并重置计时 */
    fun shouldHeartbeat(): Boolean {
        val now = clock()
        if (now - lastBeatAt >= config.heartbeatMillis) {
            lastBeatAt = now
            return true
        }
        return false
    }

    /** 登记一次假调用引导，返回是否还有引导额度 */
    fun useNoCallGuide(): Boolean {
        return noCallGuides < config.maxNoCallGuides
    }

    /** 引导次数 +1（在真正发出引导请求时调用） */
    fun bumpNoCallGuide() {
        noCallGuides++
    }

    /**
     * 生成超时/预算耗尽时的兜底文案。
     * 有阶段结果就给结果，没有就诚实说明并给"继续"的钩子。
     */
    fun fallbackText(reason: AgentEndReason): String {
        val secs = config.maxMillis / 1000
        val partial = summaryText()
        return when (reason) {
            AgentEndReason.TIMEOUT ->
                if (partial.isBlank())
                    "⏱️ 这活儿跑了 ${secs} 秒还没收尾，我先停这儿。回一句「继续」我接着干。"
                else
                    "⏱️ 已跑 ${secs} 秒，先给阶段性结果：\n$partial\n\n回一句「继续」我接着做。"

            AgentEndReason.TOOL_BUDGET ->
                if (partial.isBlank())
                    "🧯 这次一口气调了 ${config.maxToolsPerRun} 次工具，先停一下防止死循环。回「继续」我接着干。"
                else
                    "🧯 已调 ${config.maxToolsPerRun} 次工具，先给当前进展：\n$partial\n\n回「继续」我接着做。"

            AgentEndReason.MAX_ROUNDS ->
                if (partial.isBlank())
                    "🔁 来回折腾 ${config.maxRounds} 轮了还没定论，先停这儿。你可以补充点信息我再试。"
                else
                    "🔁 已来回 ${config.maxRounds} 轮，当前手头的结果：\n$partial\n\n需要的话我继续。"

            AgentEndReason.USER_STOPPED -> "⏹️ 收到，已停止。"

            else -> partial
        }
    }
}