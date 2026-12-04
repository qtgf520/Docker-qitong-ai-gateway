/*
 * Agent V2 · 子代理运行器
 *
 * 把复杂目标拆给独立上下文的子任务，各自有独立预算，跑完只回一段 digest。
 *
 * 例：主代理收到「巡检网关并修好最慢的模型」
 *   → 子代理A：查所有模型测速，找出最慢的（只读，预算3步）
 *   → 子代理B：停用该模型并切到次优（ADMIN，预算3步）
 *   → 主代理汇总成一句话回用户
 *
 * 安全：子代理继承父 trace 的 perm，不提升权限；超时/异常不炸主流程。
 */
package com.qitong.gateway.agent.v2.runtime

import com.qitong.gateway.agent.v2.pipeline.Perm
import com.qitong.gateway.agent.v2.pipeline.UnifiedBotEvent
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

data class SubAgentResult(val ok: Boolean, val digest: String)

class SubAgentRunner(
    private val llm: AgentLlm,
    /** 子代理执行工具的能力（由 AgentLoop 侧注入，复用同一执行器） */
    private val executor: suspend (name: String, args: Map<String, Any?>, perm: Perm, traceId: String) -> com.qitong.gateway.agent.v2.tool.ToolResult,
    /** 子代理可见工具 schema（按父任务 perm 过滤后的子集） */
    private val registrySchemas: (Perm) -> List<com.qitong.gateway.agent.v2.tool.ToolSchema>,
    /** 单子代理硬超时 */
    private val timeoutMs: Long = 45_000,
) {

    suspend fun spawn(
        goal: String,
        budget: Int,
        parentTrace: AgentTrace,
        perm: Perm,
        event: UnifiedBotEvent? = null,
    ): SubAgentResult {
        val steps = budget.coerceIn(1, 10)
        val subTraceId = "${parentTrace.traceId}-sub${UUID.randomUUID().toString().take(4)}"

        val sys = buildString {
            appendLine("你是子代理，只负责完成下面这一个目标，不要做目标之外的事。")
            appendLine("目标：$goal")
            appendLine("最多 $steps 步，完成就立刻 action=finish 给出结论摘要。")
            appendLine("只输出 JSON 决策对象（action/thought/name/args 或 action=finish/text）。")
            appendLine("可用工具：")
            appendLine(ToolRegistryCatalog.render(registrySchemas(perm)))
        }

        val result = withTimeoutOrNull(timeoutMs) {
            val ctx = ConversationContext(
                sessionKey = parentTrace.sessionKey,
                userId = parentTrace.userId,
                permName = perm.name,
                userText = goal,
                systemPrompt = sys,
                profileFacts = emptyList(),
                summary = null,
                recentTurns = emptyList(),
                toolSchemas = registrySchemas(perm),
            )
            var step = 0
            var lastObs = ""
            while (step < steps) {
                step++
                when (val plan = llm.plan(ctx)) {
                    is Plan.Finish -> return@withTimeoutOrNull SubAgentResult(true, plan.text.ifBlank { "完成" })
                    is Plan.AskUser -> return@withTimeoutOrNull SubAgentResult(true, "需要补充：${plan.question}")
                    is Plan.ToolCall -> {
                        val r = executor(plan.name, plan.args, perm, subTraceId)
                        lastObs = r.observe().take(400)
                        ctx.history.add(StepResult(plan.id, plan.name, lastObs, r.ok))
                    }
                    is Plan.SubAgent -> {
                        // 子代理不再嵌套子代理（防无限递归）
                        ctx.history.add(StepResult(plan.id, "subagent", "子代理不支持再嵌套", false))
                    }
                }
            }
            SubAgentResult(false, "子任务达步数上限。最后观察：$lastObs")
        }
        return result ?: SubAgentResult(false, "子任务超时（${timeoutMs}ms）")
    }
}