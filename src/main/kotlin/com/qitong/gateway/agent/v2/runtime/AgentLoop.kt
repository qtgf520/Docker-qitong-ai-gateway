/*
 * Agent V2 · ReAct 主循环
 *
 * Plan → ToolCall → Observe → Replan → Finish。
 *
 * 强执行的核心约定：
 *   - 不许裸答「我帮你看看」然后不调工具
 *   - 每步 thought → tool → args，观察后再决定下一步
 *   - 超步数 / 被打断 / 高危待确认，三种收尾都要能干净退出
 *   - 长任务超 N 步主动汇报进度（用户可发「停」打断）
 *
 * 并发安全：active 映射用 ConcurrentHashMap，多会话并行互不干扰。
 */
package com.qitong.gateway.agent.v2.runtime

import com.qitong.gateway.agent.v2.db.AgentV2Store
import com.qitong.gateway.agent.v2.memory.RecallPolicy
import com.qitong.gateway.agent.v2.memory.SessionSummarizer
import com.qitong.gateway.agent.v2.pipeline.Perm
import com.qitong.gateway.agent.v2.pipeline.UnifiedBotEvent
import com.qitong.gateway.agent.v2.sandbox.SandboxPool
import com.qitong.gateway.agent.v2.tool.ToolExecutor
import com.qitong.gateway.agent.v2.tool.ToolRegistry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Agent 运行配置 */
data class AgentConfig(
    val maxSteps: Int = 12,
    val progressReportEvery: Int = 8,
)

class AgentLoop(
    private val registry: ToolRegistry,
    private val executor: ToolExecutor,
    private val llm: AgentLlm,
    private val summarizer: SessionSummarizer,
    private val recall: RecallPolicy,
    private val interrupt: InterruptController,
    private val store: AgentV2Store,
    private val sandbox: SandboxPool,
    private val subAgentRunner: SubAgentRunner? = null,
    private val config: AgentConfig = AgentConfig(),
    /** 进度事件回调（QQ/微信推 💭 用） */
    private val onProgress: suspend (UnifiedBotEvent, String) -> Unit = { _, _ -> },
) {

    /** sessionKey → 当前 traceId（供中断定位） */
    private val active = ConcurrentHashMap<String, String>()
    /** traceId → trace（供 NeedConfirm 重入与后台查询） */
    private val traces = ConcurrentHashMap<String, AgentTrace>()

    fun activeTraceOf(sessionKey: String): String? = active[sessionKey]
    fun traceOf(traceId: String): AgentTrace? = traces[traceId]
    fun activeSessions(): Set<String> = active.keys

    /**
     * 执行一次完整 Agent 运行。
     * @param forceConfirmTool 上一次因高危工具停下的那次，用户已确认；null 表示全新请求
     */
    suspend fun run(
        event: UnifiedBotEvent,
        perm: Perm,
        systemPrompt: String,
        forceConfirmTool: String? = null,
        /**
         * ★ v1.301 修复：允许续跑同一 traceId 的已有轨迹。
         *
         * 高危工具「确认」重入时，必须带上上一轮的 history，否则模型会丢掉
         * 「我已经调用过 sandbox.exec、已经被拦一次」的上下文，重新试错——
         * 实测表现为确认后又被拦一次、甚至漏传参数。
         */
        resume: Boolean = false,
    ): AgentReply {
        val traceId = event.traceId.ifBlank {
            "${event.platform.keyPrefix}-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(4)}"
        }
        // 续跑：复用旧 trace / 步骤列表，保证轨迹与 history 连续
        val prevTrace = if (resume) traces[traceId] else null
        val trace = prevTrace ?: AgentTrace(
            traceId = traceId,
            sessionKey = event.sessionKey,
            userId = event.userId,
        )
        trace.status = TraceStatus.RUNNING
        active[event.sessionKey] = traceId
        traces[traceId] = trace
        // 中断联动：取消 trace 时连带杀该 trace 的沙盒 job
        interrupt.onCancel(traceId) { sandbox.killByTrace(traceId) }
        // 步骤序号从已有轨迹接着数
        var step = trace.steps.size

        try {
            // 预处理：画像 + 摘要 + 最近对话 + 工具 schema
            val facts = recall.recall(event.sessionKey, event.userId, event.text)
            val summary = summarizer.currentSummary(event.sessionKey)
            val recent = recall.recentContext(event.sessionKey, 6)
            val schemas = registry.schemasFor(perm)

            val ctx = ConversationContext(
                sessionKey = event.sessionKey,
                userId = event.userId,
                permName = perm.name,
                userText = event.text,
                systemPrompt = systemPrompt,
                profileFacts = facts,
                summary = summary,
                recentTurns = recent,
                toolSchemas = schemas,
            )

            // ★ 续跑时把历史步骤回灌进上下文，模型才知道「我已经调过什么、被拦过什么」
            if (prevTrace != null) {
                for (r in prevTrace.steps) {
                    val res = r.result ?: continue
                    ctx.history.add(res)
                }
            }
            // ★ v1.301 关键：用户已确认时，必须显式告诉模型「可以执行了」
            //   否则它只看到历史里的「⚠️ 高危操作…请回复确认」，会重新问一遍用户（实测踩坑）
            if (resume && forceConfirmTool != null) {
                ctx.history.add(
                    StepResult(
                        planId = "user-confirm",
                        toolName = forceConfirmTool,
                        observation = "[系统提示] 用户已确认「$forceConfirmTool」的高危操作，" +
                            "现已获准执行。请立刻再次调用该工具完成原任务（参数照旧或按需修正），" +
                            "不要再询问确认、也不要让用户重复确认。",
                        ok = true,
                    )
                )
            }

            // 记录用户消息（供记忆/摘要统计）
            runCatching { store.appendEvent(traceId, event.platform.keyPrefix, event.sessionKey, "user", event.text) }
            runCatching { store.markOutboundSeen(event.sessionKey, event.platform.keyPrefix) }

            var confirmedOnce = false
            while (step < config.maxSteps) {
                if (interrupt.isCancelled(traceId)) {
                    trace.status = TraceStatus.CANCELED
                    return AgentReply.Text("已停止当前任务。")
                }
                step++
                val plan = llm.plan(ctx)
                val rec = StepRecord(step, plan)
                trace.step(rec)

                when (plan) {
                    is Plan.Finish -> {
                        trace.status = TraceStatus.FINISHED
                        val text = decorate(plan.text, event)
                        runCatching {
                            store.appendEvent(traceId, event.platform.keyPrefix, event.sessionKey, "agent", text)
                        }
                        return AgentReply.Text(text)
                    }

                    is Plan.AskUser -> {
                        trace.status = TraceStatus.FINISHED
                        return AgentReply.Text(plan.question)
                    }

                    is Plan.ToolCall -> {
                        // ★ v1.301 修复：用户确认后，本轮内对**该工具**持续放行，不再只放一次。
                        //   原逻辑 `!confirmedOnce` 导致：模型第一次带 confirmed 执行失败（参数错），
                        //   第二次修正参数重调同名工具时 confirmed=false → 又被拦，陷入确认死循环。
                        //   放行范围严格限定在 forceConfirmTool 这**一个**工具名上，其他高危工具照拦。
                        val confirmed = forceConfirmTool != null && forceConfirmTool == plan.name
                        // 供调试：记录本次是否走了「已确认」通道
                        if (confirmed && !confirmedOnce) confirmedOnce = true

                        val res = executor.call(
                            name = plan.name,
                            args = plan.args,
                            perm = perm,
                            event = event,
                            traceId = traceId,
                            confirmed = confirmed,
                        )
                        val sr = StepResult(
                            planId = plan.id,
                            toolName = plan.name,
                            observation = res.observe(),
                            ok = res.ok,
                        )
                        rec.result = sr
                        ctx.history.add(sr)

                        if (!res.ok && res.error?.startsWith("⚠️") == true) {
                            // 高危待确认：停下等用户回「确认」
                            trace.status = TraceStatus.NEED_CONFIRM
                            return AgentReply.NeedConfirm(plan.name, plan.args, res.error)
                        }
                    }

                    is Plan.SubAgent -> {
                        val runner = subAgentRunner
                        val digest = if (runner != null) {
                            runCatching {
                                runner.spawn(plan.goal, plan.budgetSteps, trace, perm)
                            }.getOrElse { SubAgentResult(false, "子任务失败：${it.message}") }
                        } else {
                            SubAgentResult(false, "子代理未启用")
                        }
                        val sr = StepResult(plan.id, "subagent", digest.digest, digest.ok)
                        rec.result = sr
                        ctx.history.add(sr)
                    }
                }

                // 长任务主动汇报进度（用户能中途喊停）
                if (step >= config.progressReportEvery && step % config.progressReportEvery == 0) {
                    runCatching {
                        onProgress(event, "已执行 $step 步，仍在处理：${ctx.lastThought()}")
                    }
                }
            }

            trace.status = if (interrupt.isCancelled(traceId)) TraceStatus.CANCELED else TraceStatus.MAX_STEPS
            return AgentReply.Text(
                if (trace.status == TraceStatus.CANCELED) "已停止。"
                else "任务步数超限（${config.maxSteps} 步），已暂停。可以让我「继续」接着跑，或者告诉我换个更具体的做法。"
            )
        } catch (e: Exception) {
            trace.status = TraceStatus.ERROR
            return AgentReply.Text("处理出错：${e.message ?: "未知异常"}")
        } finally {
            trace.endedAt = System.currentTimeMillis()
            active.remove(event.sessionKey)
            interrupt.clear(traceId)
            // 落库（trace + steps）/ 抽事实（异步不阻塞回复）
            runCatching { store.saveTrace(trace) }
            runCatching { summarizer.summarizeIfNeeded(event.sessionKey) }
            // traces 缓存留给 NeedConfirm 重入用，LRU 简单裁剪
            if (traces.size > 200) {
                traces.keys.take(traces.size - 200).forEach { traces.remove(it) }
            }
        }
    }

    /** 群聊精简、私聊展开 */
    private fun decorate(text: String, event: UnifiedBotEvent): String {
        val max = event.caps.maxMsgLength
        return if (text.length <= max) text
        else text.take(max - 12) + "…（完整内容私聊我拿）"
    }
}