package com.qitong.gateway.rate

import com.qitong.gateway.db.Database
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * API 限流器 —— 防刷防滥用（复用现有架构，轻量内存实现）
 *
 * ★ v1.318.5 【对齐 APP 版：默认不限制】
 *   APP 版从不拿限流去拦自己的正常对话，Docker 版旧实现给了一堆硬编码默认值
 *   （QPS 60 / 每日 10000 / RPM 600 / TPM 100000），配置为空就套默认 → 长对话几轮就撞 TPM 10 万，
 *   用户看到的就是「聊着聊着突然掉线」。綦桐原话：「把服务商和模型限额搞一个开关，默认不限制，学 APP，APP 不断但线上总是掉」。
 *
 *   现在的语义：
 *   - 【总开关】gateway_config.limits_enforced 默认 false = 完全不拦（谁都拦不住）；
 *     只有管理员显式打开，限流规则才生效。
 *   - 【默认值全归零】QPS/每日/RPM/TPM 缺省一律 0 = 不限，不再偷偷套默认值。
 *   - 管理员 / 本地请求永远不限。
 *
 * 1) QPS 限流：每秒每 Key 最多 N 次（0=不限，可配 user:{id}:rate_qps）
 * 2) 每日配额：每 Key 每日最多 M 次调用（0=不限，可配 user:{id}:rate_daily）
 * 3) RPM / TPM：分钟级请求数与 token 数（0=不限）
 */
object RateLimiter {

    /** ★ v1.318.5 总开关：默认关闭 = 完全不限（对齐 APP 版） */
    fun enforced(database: Database): Boolean =
        runCatching { database.getConfig("limits_enforced", "false").toBoolean() }.getOrDefault(false)

    private class Bucket {
        val window = LongArray(60)  // 每秒计数（环形秒窗）
        var lastSec = 0L
        val daily = AtomicLong(0)
        var lastDay = 0L
        // ★ v1.125 RPM/TPM 支持（借鉴通用限流模型自研）：分钟窗口 + token 累计
        val minWindow = LongArray(60)   // 每分钟请求数（环形分钟窗）
        var lastMin = 0L
        val tpmWindow = LongArray(60)   // 每分钟 token 数
        var lastTpmMin = 0L
    }

    private val buckets = ConcurrentHashMap<String, Bucket>()

    private fun bucket(key: String): Bucket {
        val now = System.currentTimeMillis() / 1000
        return buckets.computeIfAbsent(key) {
            Bucket().apply { lastSec = now; lastDay = now / 86400 }
        }.also { b ->
            // 秒窗滚动
            if (now != b.lastSec) {
                val diff = (now - b.lastSec).coerceIn(0, 59).toInt()
                for (i in 0 until diff) {
                    val idx = ((b.lastSec + 1 + i) % 60).toInt()
                    b.window[idx] = 0
                }
                b.lastSec = now
            }
            // 日滚动
            val day = now / 86400
            if (day != b.lastDay) { b.daily.set(0); b.lastDay = day }
        }
    }

    private fun qpsInWindow(b: Bucket): Long {
        val now = System.currentTimeMillis() / 1000
        var sum = 0L
        // 当前秒 + 之前59秒
        for (i in 0 until 60) {
            val sec = now - i
            sum += b.window[(sec % 60).toInt()]
        }
        return sum
    }

    private fun record(b: Bucket) {
        val now = System.currentTimeMillis() / 1000
        b.window[(now % 60).toInt()]++
        b.daily.incrementAndGet()
    }
    /** ★ v1.125 RPM 记录（每分钟请求数） */
    private fun recordRpm(b: Bucket) {
        val now = System.currentTimeMillis() / 1000
        val min = now / 60
        if (min != b.lastMin) {
            val diff = ((min - b.lastMin) % 60).toInt().coerceIn(0, 59)
            for (i in 0 until diff) {
                val idx = ((b.lastMin + 1 + i) % 60).toInt()
                b.minWindow[idx] = 0
            }
            b.lastMin = min
        }
        b.minWindow[(min % 60).toInt()]++
    }
    /** ★ v1.125 TPM 记录（每分钟 token 数） */
    private fun recordTpm(b: Bucket, tokens: Int) {
        if (tokens <= 0) return
        val now = System.currentTimeMillis() / 1000
        val min = now / 60
        if (min != b.lastTpmMin) {
            val diff = ((min - b.lastTpmMin) % 60).toInt().coerceIn(0, 59)
            for (i in 0 until diff) {
                val idx = ((b.lastTpmMin + 1 + i) % 60).toInt()
                b.tpmWindow[idx] = 0
            }
            b.lastTpmMin = min
        }
        b.tpmWindow[(min % 60).toInt()] += tokens
    }
    /** ★ v1.125 分钟窗内 RPM 计数 */
    private fun rpmInWindow(b: Bucket): Long {
        val now = System.currentTimeMillis() / 1000
        val min = now / 60
        var sum = 0L
        for (i in 59 downTo 0) {
            val m = min - i
            sum += b.minWindow[(m % 60).toInt()]
        }
        return sum
    }
    /** ★ v1.125 分钟窗内 TPM 计数 */
    private fun tpmInWindow(b: Bucket): Long {
        val now = System.currentTimeMillis() / 1000
        val min = now / 60
        var sum = 0L
        for (i in 59 downTo 0) {
            val m = min - i
            sum += b.tpmWindow[(m % 60).toInt()]
        }
        return sum
    }

    /**
     * 检查是否允许请求
     * @return null=放行；非null=拒绝原因（已含提示文案）
     */
    fun check(database: Database, apiKey: String, ownerId: Long, isAdmin: Boolean): String? {
        if (isAdmin) return null
        if (ownerId <= 0) return null
        // ★ v1.318.5 总开关：默认关闭 = 完全不限（对齐 APP 版，「默认不限制」）
        //   只有管理员在后台显式打开，限流规则才生效。
        if (!enforced(database)) return null

        // 读取用户限流配置（未配置用默认值；★ v1.318.5 默认全部 0 = 不限，不再偷偷套 60/10000/600/100000）
        val qpsLimit = database.getUserConfig(ownerId, "rate_qps", "").toIntOrNull() ?: 0
        val dailyLimit = database.getUserConfig(ownerId, "rate_daily", "").toIntOrNull() ?: 0
        if (qpsLimit <= 0 && dailyLimit <= 0) return null  // 配置为0=不限

        val b = bucket(apiKey)
        // QPS 检查（60秒滑窗）
        if (qpsLimit > 0) {
            val qps = qpsInWindow(b)
            if (qps >= qpsLimit) return "请求过于频繁（每秒限 $qpsLimit 次），请稍后再试"
        }
        // 每日检查
        if (dailyLimit > 0 && b.daily.get() >= dailyLimit) {
            return "今日调用已达上限（$dailyLimit 次），请明天再试或联系管理员提升配额"
        }
        // ★ v1.125 RPM 检查（每分钟请求数，★ v1.318.5 默认 0 = 不限）
        val rpmLimit = database.getUserConfig(ownerId, "rate_rpm", "").toIntOrNull() ?: 0
        if (rpmLimit > 0) {
            if (rpmInWindow(b) >= rpmLimit) return "请求过于频繁（每分钟限 $rpmLimit 次），请稍后再试"
        }
        // ★ v1.125 TPM 检查（每分钟 token 数，★ v1.318.5 默认 0 = 不限）
        //   旧默认 100000 是「聊着聊着掉线」的元凶之一：长上下文对话几轮就把 10 万 token 打满。
        val tpmLimit = database.getUserConfig(ownerId, "rate_tpm", "").toIntOrNull() ?: 0
        if (tpmLimit > 0) {
            if (tpmInWindow(b) >= tpmLimit) return "Token 用量已达每分钟上限（$tpmLimit），请稍后再试"
        }
        // 通过 → 记录
        record(b)
        recordRpm(b)
        return null
    }
    /** ★ v1.125 请求完成后记录 token 用量（供 TPM 限流） */
    fun recordTokens(apiKey: String, tokens: Int) {
        if (tokens <= 0) return
        val b = bucket(apiKey)
        recordTpm(b, tokens)
    }

    /** 重置某 Key 限流（删除时用） */
    fun reset(apiKey: String) {
        buckets.remove(apiKey)
    }

    // ============ ★ v1.318.5 服务商级限额（rate_limit_rpm / max_concurrency）实际执行 ============
    //
    // 背景：这两个字段早就在 providers 表和后台表单里，但全工程从未读取执行 —— 纯摆设。
    //      綦桐要求「把服务商和模型限额搞一个开关，默认不限制」，所以这里的语义是：
    //      · limits_enforced=false（默认）→ 直接放行，一次判断都不多做
    //      · limits_enforced=true 且 rate_limit_rpm>0 → 按服务商维度做分钟窗限流
    //      · limits_enforced=true 且 max_concurrency>0 → 按服务商维度做并发闸门

    private val providerMinWindow = ConcurrentHashMap<Long, LongArray>()
    private val providerLastMin = ConcurrentHashMap<Long, Long>()
    private val providerInflight = ConcurrentHashMap<Long, AtomicLong>()

    /** 服务商分钟窗计数（跨进程单实例内存实现，重启归零可接受） */
    private fun providerRpmCount(providerId: Long): Long {
        val nowMin = System.currentTimeMillis() / 60_000
        val arr = providerMinWindow.getOrPut(providerId) { LongArray(60) }
        synchronized(arr) {
            val last = providerLastMin.getOrDefault(providerId, nowMin)
            if (nowMin != last) {
                val diff = ((nowMin - last) % 60).toInt().coerceIn(0, 59)
                for (i in 0 until diff) arr[((last + 1 + i) % 60).toInt()] = 0
                providerLastMin[providerId] = nowMin
            }
            var sum = 0L
            for (i in 0 until 60) sum += arr[((nowMin - i) % 60).toInt()]
            return sum
        }
    }

    private fun providerRpmInc(providerId: Long) {
        val nowMin = System.currentTimeMillis() / 60_000
        val arr = providerMinWindow.getOrPut(providerId) { LongArray(60) }
        synchronized(arr) { arr[(nowMin % 60).toInt()]++ }
    }

    /**
     * 上游调用前闸门：检查服务商 RPM 与并发上限。
     * @return null=放行；非 null=拒绝原因
     * 注意：调用方拿到 null 之后**必须**在 finally 里调 [releaseProvider] 释放并发名额。
     */
    fun acquireProvider(database: Database, providerId: Long, rpmLimit: Int, maxConcurrency: Int): String? {
        // 总开关关闭（默认）→ 完全不拦
        if (!enforced(database)) return null
        if (rpmLimit <= 0 && maxConcurrency <= 0) return null

        if (rpmLimit > 0 && providerRpmCount(providerId) >= rpmLimit) {
            return "服务商每分钟请求数已达上限（$rpmLimit 次），请稍后再试"
        }
        if (maxConcurrency > 0) {
            val cur = providerInflight.getOrPut(providerId) { AtomicLong(0) }
            if (cur.get() >= maxConcurrency) {
                return "服务商并发已达上限（$maxConcurrency 个），请稍后再试"
            }
            cur.incrementAndGet()
        }
        if (rpmLimit > 0) providerRpmInc(providerId)
        return null
    }

    /**
     * ★ v1.318.9 上游调用前的「排队式」闸门（对齐用户需求「自动等待排队，不要直接拒绝」）。
     *
     * 旧行为：RPM / 并发一到上限就直接返回拒绝原因 → 调用方跳过该模型换别家，
     * 用户体感就是「明明这个模型能用，却突然换了个差模型」或「直接报错」。
     *
     * 新行为：到上限时**不拒绝，而是挂起等待**（每 400ms 探一次），
     * 直到有名额（并发下降 / RPM 窗口滑过）或超过 maxWaitMs 才放弃。
     * 并发名额用 CAS 抢占，避免多个协程同时放行导致超限。
     *
     * @return null=已放行（调用方必须在 finally 调 releaseProvider）；
     *         非 null=等待超时后的拒绝原因（调用方可以据此换下一个模型）
     */
    suspend fun acquireProviderAwait(
        database: Database,
        providerId: Long,
        rpmLimit: Int,
        maxConcurrency: Int,
        maxWaitMs: Long = 25_000L,
    ): String? {
        if (!enforced(database)) return null
        if (rpmLimit <= 0 && maxConcurrency <= 0) return null

        val deadline = System.currentTimeMillis() + maxWaitMs.coerceAtLeast(0L)
        var queued = false
        while (true) {
            val rpmFull = rpmLimit > 0 && providerRpmCount(providerId) >= rpmLimit
            if (!rpmFull) {
                if (maxConcurrency <= 0) {
                    if (rpmLimit > 0) providerRpmInc(providerId)
                    if (queued) println("[RateLimiter] P$providerId 排队结束，已放行（RPM 名额空出）")
                    return null
                }
                // 并发名额：CAS 抢占，避免多协程同时放行超限
                val cur = providerInflight.getOrPut(providerId) { AtomicLong(0) }
                while (true) {
                    val now = cur.get()
                    if (now >= maxConcurrency) break
                    if (cur.compareAndSet(now, now + 1)) {
                        if (rpmLimit > 0) providerRpmInc(providerId)
                        if (queued) println("[RateLimiter] P$providerId 排队结束，已拿到并发名额（当前 ${now + 1}/$maxConcurrency）")
                        return null
                    }
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                return if (rpmLimit > 0 && providerRpmCount(providerId) >= rpmLimit)
                    "服务商每分钟请求数已达上限（$rpmLimit 次），排队 ${maxWaitMs / 1000}s 仍未空出"
                else
                    "服务商并发已达上限（$maxConcurrency 个），排队 ${maxWaitMs / 1000}s 仍未空出"
            }
            if (!queued) {
                queued = true
                println("[RateLimiter] P$providerId 达上限（rpm=$rpmLimit 并发=$maxConcurrency）→ 进入排队等待，最多 ${maxWaitMs / 1000}s")
            }
            kotlinx.coroutines.delay(400L)
        }
    }

    /** 释放服务商并发名额（acquireProvider / acquireProviderAwait 放行后必须调用） */
    fun releaseProvider(database: Database, providerId: Long, maxConcurrency: Int) {
        if (maxConcurrency <= 0) return
        if (!enforced(database)) return
        providerInflight[providerId]?.let { if (it.get() > 0) it.decrementAndGet() }
    }

    /** 当前服务商并发占用（供状态展示/排障） */
    fun providerInflightOf(providerId: Long): Long = providerInflight[providerId]?.get() ?: 0L
}