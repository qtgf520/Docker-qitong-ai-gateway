/*
 * Agent V2 · 主动发消息会话账本 + 令牌桶
 *
 * 两个作用：
 *  1. 只给「机器人见过的会话」主动发（不乱打扰陌生人）
 *  2. 令牌桶限频（微信 ilink 尤其严，发太猛会封号）
 *
 * 增强（对比骨架）：会话状态落库，重启不丢。
 */
package com.qitong.gateway.agent.v2.scheduler

import com.qitong.gateway.agent.v2.db.AgentV2Store
import java.util.concurrent.ConcurrentHashMap

class OutboundSessionLedger(
    private val store: AgentV2Store? = null,
    private val defaultRatePerMinute: Int = 2,
) {

    /** sessionKey -> TokenBucket */
    private val buckets = ConcurrentHashMap<String, TokenBucket>()
    /** 内存里的最近活跃时间（比查库快） */
    private val seenCache = ConcurrentHashMap<String, Long>()

    /** 用户发来消息时登记（Pipeline 入口调） */
    fun markSeen(sessionKey: String, platform: String = "") {
        seenCache[sessionKey] = System.currentTimeMillis()
        runCatching {
            store?.markOutboundSeen(sessionKey, platform.ifBlank { sessionKey.substringBefore(":") })
        }
    }

    fun hasSeen(sessionKey: String): Boolean =
        seenCache.containsKey(sessionKey) || (store?.hasOutboundSession(sessionKey) == true)

    /** 主动发送前过令牌桶；false = 超频，稍后再发 */
    fun tryAcquire(sessionKey: String, rate: Int = defaultRatePerMinute): Boolean {
        if (!hasSeen(sessionKey)) return false
        val effective = rate.coerceAtLeast(1)
        val bucket = buckets.computeIfAbsent(sessionKey) { TokenBucket(effective) }
        return bucket.acquire(effective)
    }

    fun remaining(sessionKey: String): Int =
        buckets[sessionKey]?.peek() ?: defaultRatePerMinute

    fun clear(sessionKey: String) {
        buckets.remove(sessionKey)
    }

    private class TokenBucket(capacity: Int) {
        private var count = capacity
        private var lastRefill = System.currentTimeMillis()

        @Synchronized
        fun acquire(rate: Int): Boolean {
            refill(rate)
            return if (count > 0) {
                count--
                true
            } else false
        }

        @Synchronized
        fun peek(): Int {
            refill(Int.MAX_VALUE / 2)
            return count
        }

        private fun refill(rate: Int) {
            val now = System.currentTimeMillis()
            if (now - lastRefill >= 60_000) {
                count = rate
                lastRefill = now
            }
        }
    }
}