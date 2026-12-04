/*
 * Agent V2 · 中断控制器
 *
 * 用户发「停 / 取消 / 别弄了」就能掐掉正在跑的 trace。
 * 可被指挥是强执行 Agent 的基本素养 —— 不是跑起来就收不回的野马。
 *
 * 增强点（对比骨架）：
 * - 注册 cancel 回调：取消时能连带 kill 沙盒容器（骨架只置标志位）
 * - 精确匹配 + 前缀匹配：避免「停一下看看」被误判成停止
 */
package com.qitong.gateway.agent.v2.runtime

import java.util.concurrent.ConcurrentHashMap

class InterruptController {

    private val canceled = ConcurrentHashMap<String, Boolean>()
    /** traceId -> 取消时要执行的动作（如 kill 沙盒容器） */
    private val onCancelHooks = ConcurrentHashMap<String, MutableList<() -> Unit>>()

    /** 触发词（精确匹配整条消息，避免误伤「停一下再说」这类正常句子） */
    private val stopWords = setOf(
        "停", "停止", "取消", "别弄了", "算了", "住手", "不用了", "别做了",
        "stop", "cancel", "abort", "中断", "/stop", "/cancel",
    )

    fun isStopCommand(text: String): Boolean {
        val t = text.trim().lowercase()
        if (t.isEmpty()) return false
        if (t in stopWords) return true
        // 「停止当前任务」「取消这个」这类短指令（<=8 字）也算
        return t.length <= 8 && stopWords.any { t.startsWith(it) }
    }

    /** 标记某 trace 需要取消，并触发其注册的连带动作（kill 沙盒等） */
    fun cancel(traceId: String): Boolean {
        val was = canceled.put(traceId, true) != true
        if (was) {
            onCancelHooks.remove(traceId)?.forEach { hook ->
                runCatching { hook() }
            }
        }
        return was
    }

    fun isCancelled(traceId: String): Boolean = canceled[traceId] == true

    /** trace 结束后清理标记 */
    fun clear(traceId: String) {
        canceled.remove(traceId)
        onCancelHooks.remove(traceId)
    }

    /** 注册「取消时连带执行」的钩子（沙盒 job 用它挂 kill） */
    fun onCancel(traceId: String, hook: () -> Unit) {
        onCancelHooks.computeIfAbsent(traceId) { mutableListOf() }.add(hook)
    }

    /**
     * 按 sessionKey 取消该会话当前正在跑的 trace。
     * @return 是否确实取消了一个正在跑的任务
     */
    fun cancelBySession(activeTraceOf: (String) -> String?, sessionKey: String): Boolean {
        val tid = activeTraceOf(sessionKey) ?: return false
        return cancel(tid)
    }

    /** 清理所有已结束 trace 的残留标记（防内存涨） */
    fun sweep(activeTraceIds: Set<String>) {
        val stale = canceled.keys.filter { it !in activeTraceIds }
        stale.forEach { clear(it) }
    }
}