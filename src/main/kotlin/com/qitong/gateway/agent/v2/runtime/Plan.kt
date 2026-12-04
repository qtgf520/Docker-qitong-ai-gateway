/*
 * Agent V2 · Plan / StepResult / AgentTrace
 *
 * 模型每步输出必须是这四者之一，用严格结构约束它别裸回文本 —— 这是
 * 「强执行」而非「问答壳」的关键。
 */
package com.qitong.gateway.agent.v2.runtime

/** AgentLoop 每一步的决策结果 */
sealed interface Plan {
    /** 调一个工具 */
    data class ToolCall(
        val id: String,
        val thought: String,       // 为什么调（进 trace，不直接给用户）
        val name: String,          // 工具名
        val args: Map<String, Any?>,
        val risk: Int = 0,         // 模型预估风险，>=2 会被强制沙箱
    ) : Plan

    /** 派一个子任务给子 Agent（独立上下文 + 预算） */
    data class SubAgent(
        val id: String,
        val thought: String,
        val goal: String,          // 子任务目标（自然语言）
        val budgetSteps: Int = 5,
    ) : Plan

    /** 结束，给出面向用户的最终回复 */
    data class Finish(
        val thought: String,
        val text: String,
    ) : Plan

    /** 信息不足，反问用户 */
    data class AskUser(
        val thought: String,
        val question: String,
    ) : Plan
}

/** 一步的执行观察结果，追加回上下文 */
data class StepResult(
    val planId: String,
    val toolName: String?,
    val observation: String,     // 工具输出 / 子代理摘要
    val ok: Boolean,
    val attempt: Int = 1,
)

/** 一次完整 Agent 运行的追踪记录（落 agent_traces 表） */
data class AgentTrace(
    val traceId: String,
    val sessionKey: String,
    val userId: String,
    val steps: MutableList<StepRecord> = mutableListOf(),
    var status: TraceStatus = TraceStatus.RUNNING,
    var totalTokens: Long = 0,
    var cost: Double = 0.0,
    val startedAt: Long = System.currentTimeMillis(),
    var endedAt: Long? = null,
) {
    fun step(record: StepRecord) {
        steps.add(record)
    }
}

data class StepRecord(
    val index: Int,
    val plan: Plan,
    var result: StepResult? = null,
    val ts: Long = System.currentTimeMillis(),
)

enum class TraceStatus { RUNNING, FINISHED, CANCELED, MAX_STEPS, ERROR, NEED_CONFIRM }

/** 一次 trace 的步骤摘要（给后台回放用） */
fun AgentTrace.toSummaryLine(): String =
    "#$traceId ${status.name} steps=${steps.size} tokens=$totalTokens cost=$cost"