/*
 * 上游密钥池管理器（v1.318.9）
 *
 * ── 为什么需要它 ────────────────────────────────────────────────
 * 旧实现（v1.299）只有一个「随机挑一个 key」：
 *   poolKeys[(Math.random() * poolKeys.size).toInt()]
 * 问题：
 *   ① 随机 = 可能连续两次撞同一个快用完的 key，配额分散效果差；
 *   ② 某个 key 撞 429/401 后，下一次仍可能被随机选中，白白浪费一次请求；
 *   ③ 没有「换 key 重试」——第一次失败就直接判模型失败、换下一个模型，
 *      用户看到的就是「有时候通有时候不通」「突然空白」。
 *
 * 现在：
 *   · **轮转**（round-robin）分配，保证每个 key 均匀用到；
 *   · **失败标记冷却**：429 → 冷却 60s（等配额窗口），401/403 → 冷却 10 分钟（需人工换 key），
 *     5xx/网络 → 冷却 30s；冷却期内不再选它；
 *   · **同模型换 key 重试**：一次请求内可依次尝试池内多个 key，全都失败才判模型失败；
 *   · 纯内存状态（进程重启即重置），不写库，避免污染配置。
 */
package com.qitong.gateway.http

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object KeyPoolManager {

    /** 单个 key 的运行态：冷却截止时间 + 连续失败次数 */
    private class KeyState {
        @Volatile var cooldownUntil: Long = 0L
        @Volatile var failStreak: Int = 0
        @Volatile var lastUsedAt: Long = 0L
    }

    /** providerId → (key → state) */
    private val states = ConcurrentHashMap<Long, ConcurrentHashMap<String, KeyState>>()

    /** providerId → 轮转游标 */
    private val cursors = ConcurrentHashMap<Long, AtomicInteger>()

    /** 池内 key 解析（支持逗号、换行、分号分隔，去重保序） */
    fun parseKeys(raw: String): List<String> =
        raw.split(",", "\n", ";")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

    private fun stateOf(providerId: Long, key: String): KeyState =
        states.computeIfAbsent(providerId) { ConcurrentHashMap() }
            .computeIfAbsent(key) { KeyState() }

    private fun isAvailable(providerId: Long, key: String): Boolean {
        val st = stateOf(providerId, key)
        return System.currentTimeMillis() >= st.cooldownUntil
    }

    /**
     * 取本次要用的 key 列表（按优先级排序，第一个是首选，其余是重试备选）。
     *
     * @param providerId 服务商 id
     * @param apiKey     服务商主 key（池为空/未启用时用它）
     * @param poolEnabled 是否启用密钥池
     * @param rawPool    池原始字符串
     * @return 候选 key 列表（至少含 1 个：主 key 兜底）。已排除冷却中的 key；
     *         若全在冷却 → 返回最早解冻的那个，保证「不至于一个都没有」。
     */
    fun candidates(providerId: Long, apiKey: String?, poolEnabled: Boolean, rawPool: String): List<String> {
        val pool = if (poolEnabled) parseKeys(rawPool) else emptyList()
        // 池为空 → 只有主 key
        if (pool.isEmpty()) {
            val main = apiKey?.trim().orEmpty()
            return if (main.isNotBlank()) listOf(main) else emptyList()
        }
        // 池非空 → 池内 key 优先，主 key 不作为候选（避免同 key 重复计费）
        val usable = pool.filter { isAvailable(providerId, it) }
        if (usable.isEmpty()) {
            // 全在冷却：返回最早解冻的那个（宁可再撞一次，也别一个都不给）
            val earliest = pool.minByOrNull { stateOf(providerId, it).cooldownUntil } ?: return emptyList()
            println("[KeyPool] P$providerId 全部 key 冷却中，强行复用最早解冻的 key")
            return listOf(earliest)
        }
        // 轮转起点：保证均匀分配
        val cur = cursors.computeIfAbsent(providerId) { AtomicInteger(0) }.getAndIncrement()
        val n = usable.size
        val start = if (n > 0) ((cur % n) + n) % n else 0
        val rotated = (usable.drop(start) + usable.take(start))
        return rotated
    }

    /** 记录该 key 成功 → 清掉失败计数与冷却 */
    fun markSuccess(providerId: Long, key: String) {
        runCatching {
            val st = stateOf(providerId, key)
            st.failStreak = 0
            st.cooldownUntil = 0L
            st.lastUsedAt = System.currentTimeMillis()
        }
    }

    /**
     * 记录该 key 失败 → 按状态码设冷却。
     * @return 冷却秒数（0 = 不冷却）
     */
    fun markFailure(providerId: Long, key: String, httpCode: Int): Long {
        return runCatching {
            val st = stateOf(providerId, key)
            st.failStreak += 1
            st.lastUsedAt = System.currentTimeMillis()
            val cdMs = when {
                httpCode == 429 -> 60_000L                     // 配额限流：等一个 TPM 窗口
                httpCode == 401 || httpCode == 403 -> 600_000L // 鉴权失败：需人工换 key
                httpCode == 402 -> 300_000L                    // 余额/额度耗尽
                httpCode in 500..599 -> 30_000L                // 上游 5xx
                httpCode == 0 || httpCode < 0 -> 15_000L       // 网络/超时
                else -> 0L
            }
            if (cdMs > 0) st.cooldownUntil = System.currentTimeMillis() + cdMs
            cdMs / 1000
        }.getOrDefault(0L)
    }

    /** 池健康快照（给后台/首页展示：多少 key、几个在冷却） */
    fun snapshot(providerId: Long, rawPool: String): Map<String, Any> {
        val pool = parseKeys(rawPool)
        val now = System.currentTimeMillis()
        val cooling = pool.count { stateOf(providerId, it).cooldownUntil > now }
        return mapOf(
            "total" to pool.size,
            "cooling" to cooling,
            "available" to (pool.size - cooling)
        )
    }

    /** 清空某服务商的运行时状态（后台改了池内容时调用） */
    fun reset(providerId: Long) {
        states.remove(providerId)
        cursors.remove(providerId)
    }
}
