/*
 * 切换暂存 / 回滚（v1.318.0，对齐 APP 版 GatewayScheduler 的 snapshotSwitch / commitSwitch / rollbackSwitch）
 *
 * ── 为什么需要它 ────────────────────────────────────────────────
 * 自动切换/故障转移把请求从 A 模型换到 B 模型之后，如果 B 只成功了一次就永久生效，
 * 一旦 B 其实是"半死"状态（偶发 200、内容错、流中断），用户会长期被锁在烂模型上，
 * 而且没人知道刚才那次切换是不是对的。
 *
 * ── 语义（APP 版原逻辑 + 綦桐 2026-12-08 的两点修正） ────────────
 *   1) 切换发生 → snapshotSwitch(切换前的 key)：把"旧模型"暂存下来，打时间戳
 *   2) 切换后成功 → commitSwitch()：确认这次切换，清空暂存
 *   3) 20 秒内没有等到"下一次请求"发起 → 说明切换没有被验证，回滚到旧模型
 *   4) 回滚检查发生在"下一次请求发起"这一刻（綦桐：等待下次发起才判）
 *
 *   ★ APP 版原窗口是 10 秒（STAGE_TIMEOUT = 10_000L）；
 *     綦桐 2026-12-08 明确「10秒短了，20秒，等待下次发起」→ 本实现取 20 秒。
 *
 * ── 为什么窗口内要"等下一次请求"而不是定时器回滚 ────────────────
 *   定时器回滚会在用户正看着页面的时候偷偷把灯改回去，观感是"灯自己乱跳"。
 *   放在下一次请求入口检查，回滚永远发生在"有真实流量要进来"的时刻，语义清楚：
 *   上一次切换在 20 秒内没有被下一轮流量验证，就撤销它。
 *
 * ── 隔离 ───────────────────────────────────────────────────────
 *   按用户维度隔离（ownerId <= 0 视为全局作用域），符合"页面数据只显示当前
 *   登录用户自己的数据"产品原则，也避免 A 用户的切换回滚打到 B 用户头上。
 *
 * ── 线程安全 ───────────────────────────────────────────────────
 *   ConcurrentHashMap + 每次读写都在 synchronized 块内改 Entry 的可变字段，
 *   避免"检查-回滚"竞态导致同一份暂存被回滚两次。
 */
package com.qitong.gateway.http

import java.util.concurrent.ConcurrentHashMap

object SwitchStaging {

    /** 暂存窗口：綦桐 2026-12-08 定 20 秒（APP 版原为 10 秒，明确嫌短） */
    const val STAGE_TIMEOUT_MS: Long = 20_000L

    /**
     * 一条暂存记录。
     * @param fromKey  切换之前的模型 key（providerId::modelId），回滚就回它
     * @param toKey    切换之后的模型 key，便于日志/前端展示"从谁到谁"
     * @param stagedAt 暂存时间戳
     * @param reason   触发切换的原因（failover / brain / steward ...），排障用
     */
    data class Stage(
        var fromKey: String,
        val toKey: String,
        val stagedAt: Long,
        val reason: String,
    )

    private val stages = ConcurrentHashMap<Long, Stage>()

    /** 作用域键：ownerId<=0 → 全局（0） */
    private fun scopeOf(userId: Long): Long = if (userId > 0L) userId else 0L

    /**
     * 切换发生前暂存旧模型。
     * 已有未决暂存时**保留最早那条**（fromKey 应是用户原本在用的模型，
     * 连续多次切换时第一个 fromKey 才是真实的"回到哪"）。
     */
    @Synchronized
    fun snapshotSwitch(userId: Long, fromKey: String, toKey: String, reason: String = "") {
        if (fromKey.isBlank() || fromKey == toKey) return
        val sc = scopeOf(userId)
        val exist = stages[sc]
        if (exist != null) {
            // 已有暂存：只更新 toKey（最终落点），fromKey 保持最初的来源
            exist.let {
                stages[sc] = Stage(it.fromKey, toKey, it.stagedAt, it.reason)
            }
            return
        }
        stages[sc] = Stage(fromKey, toKey, System.currentTimeMillis(), reason)
        println("[SwitchStage] 暂存切换 $fromKey → $toKey（窗口 ${STAGE_TIMEOUT_MS / 1000}s，$reason）")
    }

    /** 切换被验证成功：确认，清空暂存 */
    @Synchronized
    fun commitSwitch(userId: Long): Stage? {
        val sc = scopeOf(userId)
        val st = stages.remove(sc) ?: return null
        println("[SwitchStage] 确认切换 ${st.fromKey} → ${st.toKey}（${System.currentTimeMillis() - st.stagedAt}ms）")
        return st
    }

    /** 主动回滚：取出暂存并清空，返回要回滚到的 fromKey */
    @Synchronized
    fun rollbackSwitch(userId: Long): String? {
        val sc = scopeOf(userId)
        val st = stages.remove(sc) ?: return null
        println("[SwitchStage] 回滚切换 ${st.toKey} → ${st.fromKey}（超时 ${System.currentTimeMillis() - st.stagedAt}ms）")
        return st.fromKey
    }

    /**
     * 在下一次请求发起时调用：若暂存已超窗（>20s）说明这次切换没被验证，返回要回滚的 fromKey；
     * 未超窗则返回 null（等这一轮请求来验证）。
     *
     * ★ v1.318.2 回滚前必须验健康：之前无条件回滚，导致 21::MiniCPM 和 2::deepseek-flash 两个都在 429 时
     *   来回踢皮球（日志：切换→回滚→再切换→再回滚），用户看到的就是「跑一半停了」。
     *   现在：只有当 fromKey 那个模型当前是健康的、才回滚；它自己也挂着就放弃回滚（回滚过去也是死）。
     *
     * @param healthOf 传入 fromKey，返回该模型现在是否健康；为 null 表示不校验（保持旧行为）
     */
    @Synchronized
    fun pollStale(userId: Long, now: Long = System.currentTimeMillis(), healthOf: ((String) -> Boolean)? = null): String? {
        val sc = scopeOf(userId)
        val st = stages[sc] ?: return null
        if (now - st.stagedAt <= STAGE_TIMEOUT_MS) return null
        stages.remove(sc)
        // 回滚目标自己不健康 → 不回滚（否则只是把请求从一个死模型换到另一个死模型）
        if (healthOf != null) {
            val ok = runCatching { healthOf(st.fromKey) }.getOrDefault(false)
            if (!ok) {
                println("[SwitchStage] 放弃回滚：${st.fromKey} 当前也不健康（避免两个死模型来回踢）")
                return null
            }
        }
        println("[SwitchStage] 暂存超窗回滚 ${st.toKey} → ${st.fromKey}（等了 ${now - st.stagedAt}ms，期间没有下一次请求）")
        return st.fromKey
    }

    /** 当前暂存快照（给 /api/status 与后台展示用） */
    @Synchronized
    fun snapshotOf(userId: Long, now: Long = System.currentTimeMillis()): Map<String, Any?>? {
        val st = stages[scopeOf(userId)] ?: return null
        val age = now - st.stagedAt
        return mapOf(
            "fromKey" to st.fromKey,
            "toKey" to st.toKey,
            "ageMs" to age,
            "windowMs" to STAGE_TIMEOUT_MS,
            "remainMs" to (STAGE_TIMEOUT_MS - age).coerceAtLeast(0L),
            "reason" to st.reason,
            "pending" to (age <= STAGE_TIMEOUT_MS),
        )
    }

    /** 清理某作用域暂存（点灯等手动操作时应直接确认，避免把用户刚点的灯回滚掉） */
    @Synchronized
    fun clear(userId: Long) {
        stages.remove(scopeOf(userId))
    }
}
