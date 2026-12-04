/*
 * Agent V2 · 内置流水线 Stage
 *
 * ① WhitelistStage  群聊必须 @ 或白名单；陌生人拦
 * ② RateLimitStage  单会话滑窗限流
 * ③ ContentSafetyStage 关键词拦截 + 超长截断
 * ④ PreProcessStage 拼系统提示词（人格 + 能力 + 工具 + 画像），做会话摘要压缩
 */
package com.qitong.gateway.agent.v2.pipeline.stages

import com.qitong.gateway.agent.v2.memory.RecallPolicy
import com.qitong.gateway.agent.v2.memory.SessionSummarizer
import com.qitong.gateway.agent.v2.pipeline.Perm
import com.qitong.gateway.agent.v2.pipeline.PipelineContext
import com.qitong.gateway.agent.v2.pipeline.Seg
import com.qitong.gateway.agent.v2.pipeline.Stage
import com.qitong.gateway.agent.v2.pipeline.StageOutcome
import com.qitong.gateway.agent.v2.tool.ToolRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * ① 白名单 / 唤醒判定
 * 群聊只在被 @ 或白名单群响应；陌生人直接忽略。
 */
class WhitelistStage(
    /** 允许不 @ 也响应的群（空 = 所有群都必须 @） */
    private val allowedGroups: Set<String> = emptySet(),
    /** 允许不 @ 也响应的「监听群」 */
    private val listenGroups: Set<String> = emptySet(),
) : Stage {
    override val name = "whitelist"

    override suspend fun handle(ctx: PipelineContext): StageOutcome {
        val e = ctx.event
        if (e.perm == Perm.OWNER || e.perm == Perm.ADMIN) return StageOutcome.Next

        if (e.isGroup) {
            val gid = e.groupId ?: ""
            val inWhitelist = allowedGroups.isNotEmpty() && gid in allowedGroups
            val inListen = listenGroups.isNotEmpty() && gid in listenGroups
            if (!e.isMentioned && !inWhitelist && !inListen) {
                return StageOutcome.Halt("") // 静默忽略
            }
        }
        if (e.perm == Perm.STRANGER) {
            return StageOutcome.Halt("你好，我是綦桐网关智能体。需要先绑定账号才能使用，发送「绑定账号」获取指引。")
        }
        return StageOutcome.Next
    }
}

/** ② 会话限流：单会话滑动窗口 */
class RateLimitStage(
    private val maxPerMinute: Int = 20,
) : Stage {
    override val name = "ratelimit"
    private val hits = ConcurrentHashMap<String, MutableList<Long>>()

    override suspend fun handle(ctx: PipelineContext): StageOutcome {
        val key = ctx.event.sessionKey
        val now = System.currentTimeMillis()
        val window = hits.computeIfAbsent(key) { mutableListOf() }
        synchronized(window) {
            window.removeAll { now - it > 60_000 }
            if (window.size >= maxPerMinute) {
                return StageOutcome.Halt("消息太频繁了，缓一缓再发～（每分钟最多 $maxPerMinute 条）")
            }
            window.add(now)
        }
        if (hits.size > 500) {
            val expired = hits.filterValues { w -> w.isEmpty() || now - (w.lastOrNull() ?: 0) > 600_000 }.keys
            expired.forEach { hits.remove(it) }
        }
        return StageOutcome.Next
    }
}

/** ③ 内容安全：关键词黑名单 + 超长截断（零外部依赖） */
class ContentSafetyStage(
    private val blockedPatterns: List<Regex> = DEFAULT_BLOCKED,
    private val maxInputChars: Int = 8000,
) : Stage {
    override val name = "safety"

    override suspend fun handle(ctx: PipelineContext): StageOutcome {
        val text = ctx.event.text
        if (text.length > maxInputChars) {
            val trimmed = ctx.event.copy(
                segments = ctx.event.segments.map { seg ->
                    if (seg is Seg.Text && seg.text.length > maxInputChars)
                        Seg.Text(seg.text.take(maxInputChars) + "…(已截断)")
                    else seg
                },
                text = text.take(maxInputChars),
            )
            return StageOutcome.Rewrite(trimmed)
        }
        val lower = text.lowercase()
        for (p in blockedPatterns) {
            if (p.containsMatchIn(lower)) {
                return StageOutcome.Halt("这个话题我没法处理，换个问题吧。")
            }
        }
        return StageOutcome.Next
    }

    companion object {
        /** 只挡最底线内容，避免误伤正常技术讨论 */
        private val DEFAULT_BLOCKED = listOf(
            Regex("(制作|合成|配方).{0,6}(炸弹|炸药|毒气|毒品)"),
            Regex("(儿童|未成年).{0,4}(色情|裸照|性)"),
        )
    }
}

/**
 * ④ 预处理：拼系统提示词 + 会话摘要压缩
 *
 * 系统提示词 = 身份规则 + 平台能力 + 用户权限 + 工具清单 + 画像
 * 这是「机器人脑内的 OS」—— 决定它是否真的会调工具、是否会乱承诺能力。
 */
class PreProcessStage(
    private val registry: ToolRegistry,
    private val summarizer: SessionSummarizer,
    private val recall: RecallPolicy,
    /** 额外人格设定（后台可配 / 群设定） */
    private val personaPrompt: String = "",
    /** 沙盒能力说明 */
    private val sandboxHint: () -> String = { "" },
) : Stage {
    override val name = "preprocess"

    override suspend fun handle(ctx: PipelineContext): StageOutcome {
        ctx.putAttr("caps", ctx.event.caps)
        val e = ctx.event

        runCatching { summarizer.summarizeIfNeeded(e.sessionKey) }

        val facts = runCatching {
            recall.recall(e.sessionKey, e.userId, e.text)
        }.getOrElse { emptyList() }
        val summary = runCatching { summarizer.currentSummary(e.sessionKey) }.getOrNull()

        val sb = StringBuilder()
        if (personaPrompt.isNotBlank()) {
            sb.appendLine(personaPrompt.trim())
            sb.appendLine()
        }
        sb.appendLine("你是綦桐AI网关的智能体，运行在 IM 里，不是一个只会聊天的窗口。")
        sb.appendLine("你的价值在于「把事办成」：会拆任务、会调工具、会给结果。")
        sb.appendLine()
        sb.appendLine("【平台能力】${e.caps.toPromptText()}")
        sb.appendLine("【当前身份】${e.perm.name}（${permHint(e.perm)}）")
        val sandboxText = runCatching { sandboxHint() }.getOrNull().orEmpty()
        if (sandboxText.isNotBlank()) sb.appendLine("【执行环境】$sandboxText")
        sb.appendLine()
        sb.appendLine("【可用工具清单（按你的权限过滤）】")
        sb.appendLine(registry.toPromptCatalog(e.perm))
        sb.appendLine()
        if (facts.isNotEmpty()) {
            sb.appendLine("【你记得这位用户】")
            facts.forEach { sb.appendLine(it) }
            sb.appendLine()
        }
        if (!summary.isNullOrBlank()) {
            sb.appendLine("【本会话早前摘要】")
            sb.appendLine(summary)
            sb.appendLine()
        }
        sb.appendLine("规则：能调工具解决的事，禁止只回「我帮你看看」；不确定就说不确定，禁止编造返回值。")

        ctx.systemPrompt = sb.toString()
        return StageOutcome.Rewrite(e)
    }

    private fun permHint(p: Perm): String = when (p) {
        Perm.OWNER -> "网关主人，全部权限"
        Perm.ADMIN -> "管理员，可用高危工具（需确认），不可见主人专属能力"
        Perm.MEMBER -> "普通用户，只可查询与低危操作"
        Perm.STRANGER -> "陌生人，只读且严限流"
    }
}