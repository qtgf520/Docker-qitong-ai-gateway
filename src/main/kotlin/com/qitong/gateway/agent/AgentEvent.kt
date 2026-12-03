package com.qitong.gateway.agent

/**
 * ★ v1.282 Agent 运行时统一事件模型（三层解耦第一层：事件）
 *
 * 背景与目标：
 *   v1.281 之前，QQ / 微信 / 内置聊天三套 Agent 循环各自实现，同一个语义
 *   （"模型要调工具了""工具执行完了""我在想"）在三个文件里各写一遍，
 *   17 处 break 退出路径语义漂移，超时链五层互相不知道对方在干嘛，
 *   导致"跑着跑着就断了"且断点各不相同、无法统一排查。
 *
 *   本文件把一次 Agent 运行中所有"发生的事"抽象成 AgentEvent，
 *   循环只负责产生事件，推送/日志/看板/前端全部作为监听者消费事件。
 *   好处：新增渠道不再改循环、断链问题收敛到一处、可回放可追踪。
 *
 * 设计约束（务必遵守）：
 *   1. 本包只定义结构与纯逻辑，绝不持有 OkHttp / Ktor / Database 引用，
 *      保持零依赖，避免和现有代码形成循环依赖。
 *   2. 全部为不可变 data class，可安全跨线程传递（并行工具执行时用）。
 *   3. 不引入协程挂起语义，保持同步调用风格，与现有三渠道代码零摩擦。
 */

/** 渠道标识：决定限额、提示词风格、推送方式 */
enum class AgentChannel(val id: String) {
    QQ("qq"),
    WX("weixin"),
    CHAT("chat"),
    /** 未来扩展：TG / 企微 / API 直连等 */
    API("api")
}

/**
 * ★ v1.290 智能体工作模式（进化层配置）
 *
 * 为什么单独抽出来：v1.282~v1.289 的 AgentRunner 只有「一轮一轮调模型 → 有工具就执行」，
 * 缺三样让智能体「像人干活」的东西：
 *   1. 干之前不想清楚（没有计划，长任务跑着跑着就漂移）
 *   2. 失败了不换路（工具一次失败就放弃，或原地照抄重试被去重挡掉）
 *   3. 干到一半不自省（不知道自己做到哪了，容易自嗨空转）
 * 本配置把这三样做成开关，默认全开但可单独关，便于排查与灰度。
 */
data class AgentWorkMode(
    /** 复杂需求先产出执行计划（多一步模型调用，换来长任务不跑偏） */
    val planFirst: Boolean = true,
    /** 工具失败后允许换参数重试 + 结构化回灌失败原因 */
    val selfHeal: Boolean = true,
    /** 每隔几轮注入一次自检提示（0=关闭） */
    val reflectEvery: Int = 4,
    /** 计划未完成时最多追问几次（防止提前收工） */
    val maxPlanNudges: Int = 2
) {
    companion object {
        val off = AgentWorkMode(planFirst = false, selfHeal = false, reflectEvery = 0, maxPlanNudges = 0)
        val standard = AgentWorkMode()
    }
}

/**
 * 一次 Agent 运行的配置。由调用方（渠道）构造后交给 AgentRunner，
 * 循环本体不再出现任何渠道判断分支（这是 v1.281 之前最大的耦合源）。
 */
data class AgentChannelConfig(
    val channel: AgentChannel,
    /** 最大循环轮数 */
    val maxRounds: Int,
    /** 单次运行最大时长（毫秒），看门狗用 */
    val maxMillis: Long,
    /** 单轮最多执行工具数 */
    val maxToolsPerRound: Int = 8,
    /** 单次运行累计工具数上限 */
    val maxToolsPerRun: Int = 24,
    /** 单工具执行超时（毫秒） */
    val toolTimeoutMillis: Long = 30_000L,
    /** 长任务心跳间隔（毫秒） */
    val heartbeatMillis: Long = 20_000L,
    /** 假调用引导最大次数（模型说要做但没输出标签，最多纠正几次） */
    val maxNoCallGuides: Int = 2,
    /** 是否启用工具（内置聊天 v1.281 前是简化版，可能不需要） */
    val toolEnabled: Boolean = true,
    /** ★ v1.290 工作模式（计划/自愈/自检） */
    val workMode: AgentWorkMode = AgentWorkMode.standard
) {
    companion object {
        fun forQq() = AgentChannelConfig(
            channel = AgentChannel.QQ,
            maxRounds = 30,
            maxMillis = 900_000L,
            // ★ v1.290 工作模式：QQ 长任务多，计划+自愈+自检全开
            workMode = AgentWorkMode.standard
        )

        fun forWx() = AgentChannelConfig(
            channel = AgentChannel.WX,
            maxRounds = 30,
            maxMillis = 900_000L,
            workMode = AgentWorkMode.standard
        )

        fun forChat() = AgentChannelConfig(
            channel = AgentChannel.CHAT,
            maxRounds = 8,
            maxMillis = 600_000L,
            // 内置聊天轮数少，关掉规划（多一步调用不划算），保留自愈
            workMode = AgentWorkMode(planFirst = false, selfHeal = true, reflectEvery = 0, maxPlanNudges = 0)
        )
    }
}

/** 工具调用请求（从模型输出里解析出的一个 [[沙盒:fn(args)]]） */
data class AgentToolCall(
    val name: String,
    val args: Map<String, String>
) {
    /** 执行签名：用于跨轮去重，防模型照抄标签导致同一工具跑两遍 */
    val signature: String get() = name + "#" + args.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }
}

/** 工具执行结果 */
data class AgentToolResult(
    val call: AgentToolCall,
    val output: String,
    val success: Boolean,
    val elapsedMillis: Long = 0L
)

/**
 * Agent 运行过程中的所有事件。
 * 用 sealed interface 保证 when 穷尽，新增事件类型编译期强制处理。
 */
sealed interface AgentEvent {
    /** 运行开始 */
    data class RunStart(
        val runId: Long,
        val channel: AgentChannel,
        val userKey: String,
        val userText: String
    ) : AgentEvent

    /** 模型首包/整包回复到达 */
    data class ModelReply(
        val round: Int,
        val content: String,
        val reasoning: String = ""
    ) : AgentEvent

    /** 模型流式过渡话术（"嗯让我看看"这类真实人话，非框架拼接） */
    data class HumanLine(val text: String) : AgentEvent

    /** 本轮解析出的工具调用（执行前） */
    data class ToolsPlanned(
        val round: Int,
        val calls: List<AgentToolCall>
    ) : AgentEvent

    /** 单个工具开始执行 */
    data class ToolStart(
        val call: AgentToolCall
    ) : AgentEvent

    /** 单个工具执行完成 */
    data class ToolDone(
        val result: AgentToolResult
    ) : AgentEvent

    /** 长任务心跳（让用户知道还活着，不是断了） */
    data class Heartbeat(
        val round: Int,
        val elapsedMillis: Long,
        val lastAction: String
    ) : AgentEvent

    /** 模型说要调工具但没输出标签，准备引导纠正 */
    data class NoCallGuide(
        val round: Int,
        val attempt: Int,
        val modelSaid: String
    ) : AgentEvent

    /** 运行结束 */
    data class RunEnd(
        val reason: AgentEndReason,
        /** 给用户的最终文本（可能是阶段性结果） */
        val finalText: String,
        val roundsUsed: Int,
        val toolsUsed: Int,
        val elapsedMillis: Long
    ) : AgentEvent

    /** 运行期可恢复异常（工具失败等，不中断整个运行） */
    data class Warning(
        val message: String,
        val cause: String = ""
    ) : AgentEvent

    /** 致命异常（运行终止） */
    data class Error(
        val message: String,
        val cause: String = ""
    ) : AgentEvent
}

/**
 * 运行结束原因。这是 v1.282 的核心价值：
 * v1.281 的 17 个 break 全部收敛到这里，每一处都能分清"为什么断"。
 */
enum class AgentEndReason {
    /** 模型给出了最终答案，任务自然完成 */
    COMPLETED,

    /** 达到轮数上限 */
    MAX_ROUNDS,

    /** 看门狗超时 */
    TIMEOUT,

    /** 用户主动停止 */
    USER_STOPPED,

    /** 工具预算耗尽（单次运行累计工具数超限） */
    TOOL_BUDGET,

    /** 模型反复假调用/空承诺，引导无效后兜底结束 */
    NO_CALL_FALLBACK,

    /** 模型空回复 */
    EMPTY_REPLY,

    /** 不可恢复异常 */
    ERROR;

    /** 是否属于"正常完成"（可用于日志统计断链率） */
    val isHealthy: Boolean get() = this == COMPLETED
}
