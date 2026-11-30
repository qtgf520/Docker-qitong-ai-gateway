package com.qitong.gateway.agent

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * ★ v1.283 Agent 运行统计（三层解耦的"可观测层"，纯逻辑零依赖）
 *
 * 解决的问题：
 *   v1.281 之前"跑着跑着就断了"，但断在哪一环、各渠道断法是否有共性，
 *   日志里只有 System.err.println，翻起来靠肉眼数，永远算不出断链率。
 *
 * 本类做的事：
 *   把每次 Agent 运行的结束原因（AgentEndReason）按「渠道 + 原因」维度累计，
 *   提供总数、健康率、各原因占比。后台看板/接口可据此一眼看出：
 *     - QQ 是不是超时断得多（→ 预算太小）
 *     - 微信是不是空回复断得多（→ 模型/提示词问题）
 *     - NO_CALL_FALLBACK 占比高（→ 引导话术或工具清单有问题）
 *
 * 线程安全：全部使用 ConcurrentHashMap + AtomicLong，可在工具子线程安全调用。
 * 依赖：无（不 import 任何 HTTP / DB / Sandbox）。
 */
object AgentStats {

    /** key = "channel|reason"，value = 累计次数 */
    private val counters = ConcurrentHashMap<String, AtomicLong>()

    /** 各渠道总运行次数 */
    private val totals = ConcurrentHashMap<String, AtomicLong>()

    /** 各渠道健康结束（COMPLETED）次数 */
    private val healthy = ConcurrentHashMap<String, AtomicLong>()

    /** 各渠道累计耗时（毫秒），用于算平均单轮时长 */
    private val totalElapsed = ConcurrentHashMap<String, AtomicLong>()

    /** 各渠道累计工具调用次数 */
    private val totalTools = ConcurrentHashMap<String, AtomicLong>()

    /** 各渠道累计轮数 */
    private val totalRounds = ConcurrentHashMap<String, AtomicLong>()

    private fun key(channel: AgentChannel, reason: AgentEndReason) = "${channel.id}|${reason.name}"

    /**
     * 登记一次运行结束。
     * 渠道侧在循环收尾处调用（QQ / 微信老循环与 AgentRunner 的 RunEnd 都可调）。
     */
    fun recordEnd(
        channel: AgentChannel,
        reason: AgentEndReason,
        roundsUsed: Int = 0,
        toolsUsed: Int = 0,
        elapsedMillis: Long = 0L
    ) {
        try {
            counters.computeIfAbsent(key(channel, reason)) { AtomicLong(0) }.incrementAndGet()
            totals.computeIfAbsent(channel.id) { AtomicLong(0) }.incrementAndGet()
            if (reason.isHealthy) {
                healthy.computeIfAbsent(channel.id) { AtomicLong(0) }.incrementAndGet()
            }
            if (elapsedMillis > 0) {
                totalElapsed.computeIfAbsent(channel.id) { AtomicLong(0) }.addAndGet(elapsedMillis)
            }
            if (toolsUsed > 0) {
                totalTools.computeIfAbsent(channel.id) { AtomicLong(0) }.addAndGet(toolsUsed.toLong())
            }
            if (roundsUsed > 0) {
                totalRounds.computeIfAbsent(channel.id) { AtomicLong(0) }.addAndGet(roundsUsed.toLong())
            }
        } catch (_: Exception) {
            // 统计失败绝不影响业务主流程
        }
    }

    /** 便捷重载：直接消费 AgentRunner 的 RunEnd 事件 */
    fun recordEnd(channel: AgentChannel, e: AgentEvent.RunEnd) =
        recordEnd(channel, e.reason, e.roundsUsed, e.toolsUsed, e.elapsedMillis)

    /** 某渠道某原因的累计次数 */
    fun countOf(channel: AgentChannel, reason: AgentEndReason): Long =
        counters[key(channel, reason)]?.get() ?: 0L

    /** 某渠道总运行次数 */
    fun totalRuns(channel: AgentChannel): Long = totals[channel.id]?.get() ?: 0L

    /** 某渠道健康结束率（0.0 ~ 1.0），无数据返回 1.0 避免误报 */
    fun healthyRate(channel: AgentChannel): Double {
        val t = totalRuns(channel)
        if (t <= 0L) return 1.0
        return (healthy[channel.id]?.get() ?: 0L).toDouble() / t.toDouble()
    }

    /** 某渠道平均轮数 */
    fun avgRounds(channel: AgentChannel): Double {
        val t = totalRuns(channel)
        if (t <= 0L) return 0.0
        return (totalRounds[channel.id]?.get() ?: 0L).toDouble() / t.toDouble()
    }

    /** 某渠道平均工具数 */
    fun avgTools(channel: AgentChannel): Double {
        val t = totalRuns(channel)
        if (t <= 0L) return 0.0
        return (totalTools[channel.id]?.get() ?: 0L).toDouble() / t.toDouble()
    }

    /** 某渠道平均单次运行时长（毫秒） */
    fun avgElapsedMillis(channel: AgentChannel): Long {
        val t = totalRuns(channel)
        if (t <= 0L) return 0L
        return (totalElapsed[channel.id]?.get() ?: 0L) / t
    }

    /**
     * 输出一份可读报表（后台看板 / 日志排查用）。
     * 示例：
     *   [Agent统计] QQ 总运行 120 次 · 健康率 82.5% · 平均 3.2 轮/2.1 工具/45.3s
     *     TIMEOUT=12(10.0%) MAX_ROUNDS=5(4.2%) ...
     */
    fun report(): String {
        if (totals.isEmpty()) return "[Agent统计] 暂无数据"
        val sb = StringBuilder()
        for (ch in AgentChannel.values()) {
            val t = totalRuns(ch)
            if (t <= 0L) continue
            sb.append(
                "[Agent统计] ${ch.name} 总运行 $t 次 · 健康率 ${
                    String.format("%.1f", healthyRate(ch) * 100)
                }% · 平均 ${String.format("%.1f", avgRounds(ch))} 轮/${
                    String.format("%.1f", avgTools(ch))
                } 工具/${String.format("%.1f", avgElapsedMillis(ch) / 1000.0)}s\n"
            )
            for (r in AgentEndReason.values()) {
                val c = countOf(ch, r)
                if (c <= 0L) continue
                sb.append("    ${r.name}=$c(${String.format("%.1f", c * 100.0 / t)}%)\n")
            }
        }
        return sb.toString().trimEnd()
    }

    /** 清空统计（调试/重置用） */
    fun reset() {
        counters.clear(); totals.clear(); healthy.clear()
        totalElapsed.clear(); totalTools.clear(); totalRounds.clear()
    }
}
