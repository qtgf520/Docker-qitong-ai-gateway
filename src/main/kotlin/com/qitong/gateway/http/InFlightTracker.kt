/*
 * 实时「正在调用中」模型追踪（v1.315.0 / 重构 v1.318.3）
 *
 * ── v1.318.3 关键重构：从「按尝试」改为「按请求」 ─────────────────
 * 旧实现每条上游尝试各占一条记录，每次尝试结束都 remove —— 于是故障转移期间
 * 首页卡片「消失 → 再出现 → 消失」反复闪（綦桐反馈「请求一次显示一次」）。
 * 正确的语义是：一个请求从头到尾只有一条记录，
 *   · 切换模型时只更新这条记录的 modelId/provider（attemptNo 递增）
 *   · 只有整个请求真正结束（成功返回 / 全部失败 / 客户端断开）才 remove
 * 这样「等待上游回字」的整段时间灯都亮着，不会断线消失。
 *
 * ── 状态语义 ─────────────────────────────────────────────────
 *   WAITING   = 请求已发出，还没拿到上游首字节（等待中）
 *   STREAMING = 已开始推数据（调用中）
 * 前端据此显示「⏳ 等待上游响应」或「🟢 正在调用」，两者都不消失。
 */
package com.qitong.gateway.http

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object InFlightTracker {

    /** 单条在途调用（一个请求一条，切换模型只更新字段） */
    class Entry(
        val reqId: String,
        @Volatile var providerId: Long,
        @Volatile var providerName: String,
        @Volatile var modelId: String,
        @Volatile var key: String,
        val isQtaiSj: Boolean,
        val userId: Long,
        val startedAt: Long,
        @Volatile var attemptNo: Int = 1,
        @Volatile var phase: String = "WAITING",
        @Volatile var lastDataAt: Long = System.currentTimeMillis(),
    )

    private val inflight = ConcurrentHashMap<String, Entry>()
    private val seq = AtomicLong(0)

    /** 生成请求内的唯一 id（一个请求一个，全程复用） */
    fun newReqId(): String = "r" + seq.incrementAndGet() + "-" + System.currentTimeMillis()

    /**
     * 登记/更新本次请求当前正在用的模型。
     * 同一个 reqId 重复调用 = 切换模型（更新字段 + attemptNo 递增），不会产生新记录。
     */
    fun register(
        reqId: String,
        providerId: Long,
        providerName: String,
        modelId: String,
        isQtaiSj: Boolean,
        userId: Long,
        attemptNo: Int = 1,
    ): Entry {
        val exist = inflight[reqId]
        val key = GatewayScheduler.routeKey(providerId, modelId)
        if (exist != null) {
            exist.providerId = providerId
            exist.providerName = providerName
            exist.modelId = modelId
            exist.key = key
            exist.attemptNo = attemptNo
            exist.phase = "WAITING"
            exist.lastDataAt = System.currentTimeMillis()
            return exist
        }
        val e = Entry(
            reqId = reqId,
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            key = key,
            isQtaiSj = isQtaiSj,
            userId = userId,
            startedAt = System.currentTimeMillis(),
            attemptNo = attemptNo,
        )
        inflight[reqId] = e
        return e
    }

    /** 标记开始出数据（首字节到达） */
    fun markStreaming(reqId: String) {
        inflight[reqId]?.let {
            it.phase = "STREAMING"
            it.lastDataAt = System.currentTimeMillis()
        }
    }

    /** 刷新最近数据时间（每次成功读到上游字节时调，用于判断静默时长） */
    fun touch(reqId: String) {
        inflight[reqId]?.lastDataAt = System.currentTimeMillis()
    }

    /** 整个请求结束（唯一该调 complete 的地方：请求真结束了） */
    fun complete(reqId: String) {
        inflight.remove(reqId)
    }

    /** 清空全部（进程重启/手动清理用） */
    fun clear() = inflight.clear()

    /**
     * 快照：按开始时间倒序。
     * 顺手剔除超过 maxAgeMs（默认 10 分钟）的僵尸记录。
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
                    "phase" to e.phase,
                    "silentMs" to (now - e.lastDataAt),
                ) as Map<String, Any?>
            }
            .toList()
    }

    /** 正在跑的条数（首页徽标/轻量判断用，不做全量序列化） */
    fun count(userId: Long = 0L): Int =
        if (userId <= 0L) inflight.size
        else inflight.values.count { it.userId == userId || it.userId <= 0L }
}