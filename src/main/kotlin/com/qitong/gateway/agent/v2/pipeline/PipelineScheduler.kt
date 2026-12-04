/*
 * Agent V2 · 九段流水线编排
 *
 *  Wake/Whitelist → Session/RateLimit → ContentSafety → PreProcess
 *  → ★AgentLoop★ → ResultDecorate → Respond → PostHook
 *
 * 两条硬约束：
 *  1. 全程 suspend —— 绝不在 Ktor 事件循环里 runBlocking（会卡死整个网关）
 *  2. 中断词在 Agent 之前就拦掉 —— 用户发「停」不该排队等前面的任务跑完
 */
package com.qitong.gateway.agent.v2.pipeline

import com.qitong.gateway.agent.v2.adapter.OutboundMessage
import com.qitong.gateway.agent.v2.adapter.PlatformAdapter
import com.qitong.gateway.agent.v2.db.AgentV2Store
import com.qitong.gateway.agent.v2.runtime.AgentLoop
import com.qitong.gateway.agent.v2.runtime.AgentReply
import com.qitong.gateway.agent.v2.runtime.InterruptController
import com.qitong.gateway.agent.v2.runtime.Plan
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("AgentV2Pipeline")

class PipelineScheduler(
    private val adapters: Map<String, PlatformAdapter>,
    /** 前 8 段（AgentLoop 在中间显式调，不放进 stages） */
    private val stages: List<Stage>,
    private val agentLoop: AgentLoop,
    private val interrupt: InterruptController,
    private val store: AgentV2Store?,
    /** 整体超时（一次用户请求最多多久） */
    private val timeoutMs: Long = 180_000,
    /** 结果装饰（分段 / 精简），默认按 caps.maxMsgLength 切 */
    private val decorate: (String, UnifiedBotEvent) -> List<String> = { text, ev ->
        splitChunks(text, ev.caps.maxMsgLength)
    },
    /** 后置钩子：抽事实 / 统计（异步 fire-and-forget，失败不影响用户） */
    private val postHook: suspend (UnifiedBotEvent, String) -> Unit = { _, _ -> },
    /** 需要确认的高危调用缓存：sessionKey -> (toolName, args) */
    private val pendingConfirm: MutableMap<String, PendingConfirm> = java.util.concurrent.ConcurrentHashMap(),
) {

    data class PendingConfirm(
        val tool: String,
        val args: Map<String, Any?>,
        /** ★ v1.301：记住原请求的 traceId，确认重入时续跑同一条轨迹 */
        val traceId: String = "",
        val ts: Long = System.currentTimeMillis(),
    )

    /**
     * 派发一条统一事件。这是 Adapter 与 Pipeline 之间的唯一入口。
     */
    suspend fun dispatch(event: UnifiedBotEvent) {
        val ctx = PipelineContext(event)

        // ===== 中断指令短路（最高优先级，不排队）=====
        if (interrupt.isStopCommand(event.text)) {
            val canceled = interrupt.cancelBySession({ agentLoop.activeTraceOf(it) }, event.sessionKey)
            pendingConfirm.remove(event.sessionKey)
            respond(event, if (canceled) "已停止当前任务。" else "当前没有正在执行的任务。")
            return
        }

        // ===== 高危确认重入 =====
        val pending = pendingConfirm[event.sessionKey]
        val confirmText = event.text.trim()
        val isConfirm = confirmText in setOf("确认", "确认执行", "执行", "yes", "y", "好", "可以", "同意")
        val isCancel = confirmText in setOf("不", "取消", "算了", "别", "no", "n")

        // ===== 前段流水线 =====
        for (stage in stages) {
            try {
                when (val outcome = stage.handle(ctx)) {
                    is StageOutcome.Next -> Unit
                    is StageOutcome.Halt -> {
                        if (outcome.reply.isNotEmpty()) respond(ctx.event, outcome.reply)
                        return
                    }
                    is StageOutcome.Rewrite -> ctx.event = outcome.event
                }
            } catch (e: Exception) {
                log.warn("[stage:{}] 异常: {}", stage.name, e.message)
                // 单段异常不整条挂掉，继续往下走（除非是安全段）
                if (stage.name == "safety") return
            }
        }

        // ===== 确认/取消（发生在预处理好之后，但 Agent 之前）=====
        if (pending != null) {
            if (isCancel) {
                pendingConfirm.remove(event.sessionKey)
                respond(ctx.event, "好的，已取消这次操作。")
                return
            }
            if (isConfirm) {
                pendingConfirm.remove(event.sessionKey)
                // ★ resume=true：复用上一轮轨迹与 history，模型才知道自己刚被拦一次、参数错在哪
                //   同时把 traceId 换成原请求的，让轨迹接续到同一条
                val resumedEvent = if (pending.traceId.isNotBlank()) {
                    event.copy(traceId = pending.traceId)
                } else event
                val resumedCtx = PipelineContext(resumedEvent).also {
                    it.systemPrompt = ctx.systemPrompt
                    it.attrs.putAll(ctx.attrs)
                }
                val reply = runAgent(resumedCtx, forceConfirmTool = pending.tool, resume = true)
                finishReply(resumedCtx, reply)
                return
            }
            // 不是确认/取消，当作新请求继续（并丢弃待确认）
            pendingConfirm.remove(event.sessionKey)
        }

        // ===== Agent 核心（带整体超时）=====
        val reply = runAgent(ctx, forceConfirmTool = null)
        finishReply(ctx, reply)
    }

    private suspend fun runAgent(
        ctx: PipelineContext,
        forceConfirmTool: String?,
        resume: Boolean = false,
    ): AgentReply {
        return try {
            withTimeout(timeoutMs) {
                agentLoop.run(
                    event = ctx.event,
                    perm = ctx.event.perm,
                    systemPrompt = ctx.systemPrompt,
                    forceConfirmTool = forceConfirmTool,
                    resume = resume,
                )
            }
        } catch (_: TimeoutCancellationException) {
            AgentReply.Text("这次想太久了，先停一下。可以把问题拆小一点再问我。")
        } catch (e: Exception) {
            log.warn("[agent] 异常: {}", e.message)
            AgentReply.Text("处理出错了：${e.message ?: "未知异常"}")
        }
    }

    private suspend fun finishReply(ctx: PipelineContext, reply: AgentReply) {
        when (reply) {
            is AgentReply.Text -> {
                val chunks = decorate(reply.content, ctx.event)
                chunks.forEach { respond(ctx.event, it) }
                runCatching { postHook(ctx.event, reply.content) }
            }
            is AgentReply.Progress -> respond(ctx.event, reply.content)
            is AgentReply.NeedConfirm -> {
                pendingConfirm[ctx.event.sessionKey] = PendingConfirm(
                    tool = reply.tool,
                    args = reply.args,
                    traceId = ctx.event.traceId,   // ★ 记住 traceId，确认重入才能续跑同一轨迹
                )
                respond(ctx.event, reply.prompt)
                // 待确认缓存 10 分钟过期（防内存涨 + 防误确认陈旧操作）
                val now = System.currentTimeMillis()
                pendingConfirm.entries.removeIf { now - it.value.ts > 600_000 }
            }
            is AgentReply.Silent -> Unit
        }
    }

    private suspend fun respond(event: UnifiedBotEvent, text: String) {
        if (text.isBlank()) return
        val adapter = adapters[event.platform.keyPrefix] ?: run {
            log.warn("[respond] 无适配器: {}", event.platform.keyPrefix)
            return
        }
        val chunks = splitChunks(text, event.caps.maxMsgLength)
        for (c in chunks) {
            val r = runCatching {
                adapter.send(OutboundMessage(sessionKey = event.sessionKey, segments = listOf(Seg.Text(c))))
            }.getOrNull()
            if (r == null || !r.ok) {
                log.warn("[respond] 发送失败 {}: {}", event.sessionKey, r?.error ?: "exception")
            }
        }
        // 落库（用户可见的回复也记进事件流，供下次召回）
        runCatching { store?.appendEvent("", event.platform.keyPrefix, event.sessionKey, "agent", text) }
    }

    private fun chunk(text: String, max: Int): List<String> {
        if (max <= 0 || text.length <= max) return listOf(text)
        // 优先按换行切，避免把句子切两半
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            val cut = rest.lastIndexOf('\n', max).takeIf { it > max / 3 } ?: max
            out.add(rest.substring(0, cut).trimEnd())
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotBlank()) out.add(rest)
        return out
    }

    /** 待确认操作（后台/调试用） */
    fun pendingOf(sessionKey: String): PendingConfirm? = pendingConfirm[sessionKey]

    companion object {
        /** 按平台长度限制切分文本（优先按换行，避免把句子切两半） */
        fun splitChunks(text: String, max: Int): List<String> {
            if (max <= 0 || text.length <= max) return listOf(text)
            val out = mutableListOf<String>()
            var rest = text
            while (rest.length > max) {
                val cut = rest.lastIndexOf('\n', max).takeIf { it > max / 3 } ?: max
                out.add(rest.substring(0, cut).trimEnd())
                rest = rest.substring(cut).trimStart()
            }
            if (rest.isNotBlank()) out.add(rest)
            return out
        }

        /** 把 Plan 渲染成人话（日志/调试用） */
        fun planToText(p: Plan): String = when (p) {
            is Plan.ToolCall -> "${p.name}(${p.args})"
            is Plan.SubAgent -> "subagent:${p.goal}"
            is Plan.Finish -> "finish:${p.text.take(60)}"
            is Plan.AskUser -> "ask:${p.question}"
        }
    }
}