/*
 * 实时「正在调用中」模型追踪（v1.315.0）
 *
 * ── 为什么需要它 ───────────────────────────────────────────────
 * 首页原先只有「最近一次成功命中」（lastServedKey），且只在**成功之后**才写。
 * 用户在请求跑着的时候看不到到底在用哪个模型、走的哪个服务商；
 * 请求结束也没有「消失」的语义（一直挂着上一个模型名）。
 *
 * ── 做法 ───────────────────────────────────────────────────────
 * 转发循环每开始一次上游尝试就 register() 一条在途记录（含 providerId/名称/modelId/开始时间/是否 qtai-sj），
 * 结束（成功/失败/异常）一律 complete()。首页按快照渲染：
 *   · 有在途记录 → 显示「服务商 / 模型」，并随 elapsedMs 走秒；
 *   · 全部结束 → 记录自然消失（不再显示），不残留。
 *
 * 线程/协程安全：只用 ConcurrentHashMap，key 是请求唯一 id，不做加锁遍历。
 */
package com.qitong.gateway.http

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object InFlightTracker {

    /** 单条在途调用 */
    class Entry(
        val reqId: String,
        val providerId: Long,
        val providerName: String,
        val modelId: String,
        val key: String,
        val isQtaiSj: Boolean,
        val userId: Long,
        val startedAt: Long,
        @Volatile var attemptNo: Int = 1,
    )

    private val inflight = ConcurrentHashMap<String, Entry>()
    private val seq = AtomicLong(0)

    /** 生成请求内的唯一 id（同一请求内每次上游尝试各自一条，attemptNo 递增） */
    fun newReqId(): String = "r" + seq.incrementAndGet() + "-" + System.currentTimeMillis()

    /** 登记一次上游尝试开始 */
    fun register(
        reqId: String,
        providerId: Long,
        providerName: String,
        modelId: String,
        isQtaiSj: Boolean,
        userId: Long,
        attemptNo: Int = 1,
    ): Entry {
        val e = Entry(
            reqId = reqId,
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            key = GatewayScheduler.routeKey(providerId, modelId),
            isQtaiSj = isQtaiSj,
            userId = userId,
            startedAt = System.currentTimeMillis(),
            attemptNo = attemptNo,
        )
        inflight[reqId] = e
        return e
    }

    /** 结束一次尝试（无论成功、失败还是抛异常，调用方必须放在 finally 里） */
    fun complete(reqId: String) {
        inflight.remove(reqId)
    }

    /** 清空全部（进程重启/手动清理用） */
    fun clear() = inflight.clear()

    /**
     * 快照：按开始时间倒序（最新在前的在途调用）。
     * 顺手剔除超过 maxAgeMs（默认 10 分钟）的僵尸记录，防止异常路径漏 complete 导致永久挂灯。
     */
    fun snapshot(maxAgeMs: Long = 600_000L, userId: Long? = null): List<Map<String, Any?>> {
        val now = System.currentTimeMillis()
        inflight.entries.removeIf { now - it.value.startedAt > maxAgeMs }
        return inflight.values
            .asSequence()
            .filter { userId == null || userId <= 0L || it.userId == userId || it.userId <= 0L }
            .sortedByDescending { it.startedAt }
            .map { e ->
                mapOf(
                    "reqId" to e.reqId,
                    "providerId" to e.providerId,
                    "providerName" to e.providerName,
                    "modelId" to e.modelId,
                    "key" to e.key,
                    "isQtaiSj" to e.isQtaiSj,
                    "attemptNo" to e.attemptNo,
                    "startedAt" to e.startedAt,
                    "elapsedMs" to (now - e.startedAt),
                ) as Map<String, Any?>
            }
            .toList()
    }

    /** 正在跑的条数（首页徽标/轻量判断用，不做全量序列化） */
    fun count(userId: Long = 0L): Int =
        if (userId <= 0L) inflight.size
        else inflight.values.count { it.userId == userId || it.userId <= 0L }
}
