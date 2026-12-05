/*
 * qtai-sj 自主线路管家（Steward）
 *
 * 定位：qtai-sj 是本站虚拟模型，不靠用户说话触发。本类给它配一个 7×24 值班运维，
 *       定期体检自己的线路池，把「脏数据清掉、把快的推上来」，让智能调度大脑
 *       每次决策时拿到的都是新鲜、可信的数据。
 *
 * 与 SmartDispatcher（v1.299 智能调度大脑）的分层：
 *   - 本类 = 后台数据维护层（低频，5 分钟一轮，只测池内模型）
 *   - SmartDispatcher = 实时决策层（每次请求，基于本类刷新的数据做选择）
 *
 * ★ 设计红线（改之前先读）：
 *   1. 只测「强制池内」模型，绝不调用 refreshHealthCache（全站 648 个模型会跑几十分钟并打爆上游配额）。
 *   2. 只在「有实际变更」时写 gateway_logs（该表只留 30 条，空跑写日志会把业务日志挤没）。
 *   3. 绝不覆盖用户手动操作：手动调序/点灯后 30 分钟内不自动调序；但模型确认挂了仍会移出。
 *   4. 所有异常必须吞掉，巡检失败绝不影响主转发业务。
 */
package com.qitong.gateway.sandbox

import com.qitong.gateway.db.Database
import com.qitong.gateway.http.GatewayScheduler
import com.qitong.gateway.model.AiModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

object QtaiSjSteward {

    // ===================== 配置键 =====================
    const val K_ENABLED = "qtai_sj_steward_enabled"                  // 开关，默认 true
    const val K_INTERVAL = "qtai_sj_steward_interval_min"            // 间隔分钟，默认 5
    const val K_FAIL_THRESHOLD = "qtai_sj_steward_fail_threshold"    // 连续失败阈值，默认 2
    const val K_AUTO_READD = "qtai_sj_steward_auto_readd"            // 恢复自动加回，默认 true
    const val K_AUTO_SORT = "qtai_sj_steward_auto_sort"              // 自动调序，默认 true
    const val K_AUTO_ADD_FASTEST = "qtai_sj_steward_auto_add_fastest" // 排行第一自动加池，默认 false
    const val K_MANUAL_AT = "qtai_sj_pool_manual_at"                 // 用户手动操作时间戳（由 API 写入）
    const val K_LAST_RUN = "qtai_sj_steward_last_run"                // 上轮巡检完成时间戳
    const val K_LAST_SUMMARY = "qtai_sj_steward_last_summary"        // 上轮巡检摘要（只读展示）
    const val K_LAST_SORT = "qtai_sj_steward_last_sort"              // 上次自动调序的时间戳（调序冷却用）

    /** 最小巡检间隔（分钟）：8 个模型测速本身就要 30~120 秒，再小会自己踩自己 */
    private const val MIN_INTERVAL_MIN = 3
    /** 手动保护窗口：用户手动调序/点灯后，这段时间内不做自动调序 */
    private const val MANUAL_GUARD_MS = 30 * 60 * 1000L
    /** 调序冷却：两次自动调序之间至少隔这么久，防测速噪声导致顺序反复翻转 */
    private const val SORT_COOLDOWN_MS = 20 * 60 * 1000L
    /** 单模型测速之间的间隔，与 refreshHealthCache 保持一致的防限流节奏 */
    private const val PER_MODEL_GAP_MS = 300L
    /** 池内模型上限：防御性保护，池异常膨胀时不至于跑几十分钟 */
    private const val MAX_POOL_SCAN = 20

    // ===================== 运行时状态 =====================
    @Volatile private var job: Job? = null
    @Volatile private var dbRef: Database? = null
    /** 连续失败计数：routeKey -> 连续失败次数（内存态，重启清零，避免误伤历史） */
    private val failStreak = ConcurrentHashMap<String, Int>()
    /** 上一轮是否正在跑（防重入：测速可能比间隔还久） */
    @Volatile private var patrolInFlight: Boolean = false
    /** 最近一次巡检摘要（供接口/UI 展示，不落库也能看） */
    @Volatile var lastSummary: String = ""

    // ===================== 配置读取 =====================
    /**
     * ★ v1.303d 布尔配置统一读取。
     *
     * 踩坑：写配置用 "1"/"0"（与其他 config 保持一致），但读的时候如果用 Kotlin 的
     * `String.toBoolean()`，它**只认 "true"**，"1" 会被判成 false —— 表现为「保存一次
     * 开关后巡检就永久停了」。所以这里统一容错：1/true/yes/on 都算开。
     */
    private fun cfgBool(db: Database, key: String, default: Boolean): Boolean {
        val raw = runCatching { db.getConfig(key, if (default) "1" else "0") }.getOrDefault("")
        if (raw.isBlank()) return default
        return when (raw.trim().lowercase()) {
            "1", "true", "yes", "on", "y" -> true
            "0", "false", "no", "off", "n" -> false
            else -> default
        }
    }

    fun isEnabled(db: Database): Boolean = cfgBool(db, K_ENABLED, true)

    fun intervalMinutes(db: Database): Int {
        val raw = runCatching { db.getConfig(K_INTERVAL, "5").toIntOrNull() }.getOrNull() ?: 5
        return raw.coerceAtLeast(MIN_INTERVAL_MIN)
    }

    fun failThreshold(db: Database): Int =
        (runCatching { db.getConfig(K_FAIL_THRESHOLD, "2").toIntOrNull() }.getOrNull() ?: 2)
            .coerceIn(1, 10)

    fun autoReadd(db: Database): Boolean = cfgBool(db, K_AUTO_READD, true)

    fun autoSort(db: Database): Boolean = cfgBool(db, K_AUTO_SORT, true)

    fun autoAddFastest(db: Database): Boolean = cfgBool(db, K_AUTO_ADD_FASTEST, false)

    // ===================== 生命周期 =====================
    /** 网关启动时调用；配置关闭则什么都不做 */
    fun start(db: Database) {
        dbRef = db
        if (!isEnabled(db)) {
            println("[QtaiSteward] 未启用（${K_ENABLED}=false）")
            return
        }
        launchLoop(db)
    }

    /** 停止巡检（配置关闭 / 网关停止时调用） */
    fun stop() {
        job?.cancel()
        job = null
        println("[QtaiSteward] 已停止")
    }

    /** 配置变更后重新加载：间隔/开关改了立刻生效，不需要重启网关 */
    fun reload(db: Database) {
        stop()
        dbRef = db
        if (isEnabled(db)) launchLoop(db) else println("[QtaiSteward] 配置已关闭巡检")
    }

    fun isRunning(): Boolean = job?.isActive == true

    private fun launchLoop(db: Database) {
        // 防重入：已在跑就先停掉旧的
        job?.cancel()
        val interval = intervalMinutes(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        job = scope.launch {
            println("[QtaiSteward] 巡检已启动，间隔 ${interval} 分钟")
            // ★ 启动后先等 60 秒：避开网关启动瞬间的全量测速/预热高峰
            delay(60_000L)
            while (isActive) {
                runCatching { patrolOnce(db, trigger = "timer") }
                    .onFailure { println("[QtaiSteward] 巡检异常: ${it.message}") }
                // 每轮结束重新读间隔，做到「改了配置下一轮就生效」
                val next = intervalMinutes(db)
                delay(next * 60_000L)
            }
        }
    }

    /** 供接口「立即巡检」调用 */
    suspend fun runOnceNow(db: Database): Map<String, Any?> =
        runCatching { patrolOnce(db, trigger = "manual") }
            .getOrElse { mapOf("ok" to false, "error" to (it.message ?: "未知异常")) }

    // ===================== 一轮巡检 =====================
    /**
     * @param trigger "timer"（定时）/"manual"（后台按钮）
     * @return 摘要 map（接口直接返回给前端）
     */
    suspend fun patrolOnce(db: Database, trigger: String): Map<String, Any?> {
        if (patrolInFlight) return mapOf("ok" to false, "skipped" to "上一轮巡检仍在执行")
        patrolInFlight = true
        val startedAt = System.currentTimeMillis()
        val report = mutableMapOf<String, Any?>()
        try {
            // ========== 0. 取池内模型 ==========
            val poolKeys = readPoolKeys(db).take(MAX_POOL_SCAN)
            if (poolKeys.isEmpty()) {
                val msg = "强制池为空，跳过巡检"
                report["ok"] = true; report["summary"] = msg; report["poolSize"] = 0
                lastSummary = msg
                dbRef?.let { runCatching { it.setConfig(K_LAST_RUN, startedAt.toString()) } }
                return report
            }

            // 解析 routeKey(providerId::modelId) -> (AiModel, Provider)
            val modelMap = runCatching { db.getModels().associateBy { routeKey(it.providerId, it.modelId) } }
                .getOrDefault(emptyMap())
            val targetModels = mutableListOf<AiModel>()
            val unresolved = mutableListOf<String>()
            for (k in poolKeys) {
                val m = modelMap[k]
                if (m != null) targetModels.add(m) else unresolved.add(k)
            }

            // ★ v1.303b 池内失效 key 自愈：模型已被删除 → 直接清出池，避免每轮都报「失效 key」
            //   注意：只清理「模型不存在」的，服务商被禁用但模型仍在的不清（可能只是临时关掉）
            val purgedStale = mutableListOf<String>()
            if (unresolved.isNotEmpty()) {
                runCatching {
                    val keep = readPoolKeys(db).filter { it !in unresolved }
                    if (keep.size < readPoolKeys(db).size) {
                        db.setConfig("forced_pool_keys", keep.joinToString(","))
                        // 若活跃模型是失效 key，收敛到池首
                        val active = db.getConfig("active_model_key", "")
                        if (active in unresolved) db.setConfig("active_model_key", keep.firstOrNull() ?: "")
                        purgedStale.addAll(unresolved)
                    }
                }
            }

            // ========== 动作 A：只测池内模型，刷新 healthCache ==========
            val measured = mutableListOf<GatewayScheduler.ModelHealth>()
            for (m in targetModels) {
                val provider = runCatching { db.getProviderById(m.providerId) }.getOrNull()
                if (provider == null || !provider.isEnabled) {
                    // 服务商被禁用 → 直接算不健康（不发起网络请求）
                    measured.add(
                        GatewayScheduler.ModelHealth(
                            m.modelId, m.providerId, Long.MAX_VALUE,
                            lastCheckTime = System.currentTimeMillis(),
                            isHealthy = false, failReason = "服务商未启用",
                        )
                    )
                    continue
                }
                val h = runCatching { GatewayScheduler.measureModel(m, provider) }
                    .getOrElse {
                        GatewayScheduler.ModelHealth(
                            m.modelId, m.providerId, Long.MAX_VALUE,
                            lastCheckTime = System.currentTimeMillis(),
                            isHealthy = false, failReason = "测速异常:${it.message?.take(20) ?: ""}",
                        )
                    }
                measured.add(h)
                // 复用 refreshHealthCache 的防误伤语义：上次健康则单次抖动不判死
                GatewayScheduler.applyStewardHealth(h)
                delay(PER_MODEL_GAP_MS)
            }

            // ========== 动作 B：健康处置（移出 / 加回 / 加最快的） ==========
            val threshold = failThreshold(db)
            val removed = mutableListOf<String>()
            val readded = mutableListOf<String>()

            for (h in measured) {
                val key = routeKey(h.providerId, h.modelId)
                if (h.isHealthy && h.failReason.isBlank()) {
                    failStreak.remove(key)
                } else {
                    val n = (failStreak[key] ?: 0) + 1
                    failStreak[key] = n
                    if (n >= threshold && key in poolKeys) {
                        // ★ 模型确认挂了：即使刚被用户手动动过，也照样移出（安全优先）
                        if (PoolOps.remove(db, key)) {
                            removed.add("${h.modelId}（连续${n}次失败: ${h.failReason.ifBlank { "不可用" }}）")
                            failStreak.remove(key)
                        }
                    }
                }
            }

            // 恢复的模型：不在池内、但这次测速健康 → 加回池尾
            // （这里覆盖「之前被移出后恢复」的场景；池内健康模型不走这条路）
            if (autoReadd(db)) {
                val currentPool = readPoolKeys(db)
                val candidates = measured.filter {
                    val key = routeKey(it.providerId, it.modelId)
                    it.isHealthy && it.failReason.isBlank() && key !in currentPool
                }
                for (h in candidates) {
                    val key = routeKey(h.providerId, h.modelId)
                    if (PoolOps.append(db, key)) {
                        readded.add(h.modelId)
                        failStreak.remove(key)
                    }
                }
            }

            // 可选：测速排行第一且不在池内 → 加池尾
            if (autoAddFastest(db)) {
                runCatching {
                    val topKey = GatewayScheduler.pipelineSortedModelKeys.firstOrNull()
                    val current = readPoolKeys(db)
                    if (topKey != null && topKey !in current) {
                        if (PoolOps.append(db, topKey)) readded.add(topKey.substringAfter("::") + "（排行第一）")
                    }
                }
            }

            // ========== 动作 C：自动调序（受手动保护 + 调序冷却双重约束） ==========
            val sorted = mutableListOf<String>()
            var sortSkipped = ""
            if (!autoSort(db)) {
                sortSkipped = "自动调序已关闭"
            } else if (isManualProtected(db)) {
                sortSkipped = "用户刚刚手动调整过（30 分钟内不自动调序）"
            } else if (isSortCoolingDown(db)) {
                // ★ v1.303c 调序冷却：测速本身波动大，若每次巡检都重排会导致顺序反复翻转。
                //   20 分钟内最多调整一次，让顺序稳定下来。
                sortSkipped = "调序冷却中（20 分钟内已调过）"
            } else {
                val curPool = readPoolKeys(db)
                // 主键：TPS 降序；次键：总耗时升序；没测速数据的排最后（保持原有相对顺序）
                val healthMap = measured.associateBy { routeKey(it.providerId, it.modelId) }
                fun tpsOf(k: String): Double = healthMap[k]?.tps ?: -1.0
                fun totalOf(k: String): Long {
                    val t = healthMap[k]?.totalMs ?: -1L
                    return if (t <= 0) Long.MAX_VALUE else t
                }
                val ideal = curPool.sortedWith(
                    Comparator<String> { a, b ->
                        // 无数据的（tps = -1）沉底
                        val at = tpsOf(a); val bt = tpsOf(b)
                        val aNo = at < 0; val bNo = bt < 0
                        if (aNo != bNo) return@Comparator if (aNo) 1 else -1
                        if (aNo && bNo) return@Comparator 0
                        val c = bt.compareTo(at)          // TPS 降序
                        if (c != 0) c else totalOf(a).compareTo(totalOf(b))
                    }
                )
                // ★ v1.303b 滞后保护（防抖动）：测速本身有波动，若每轮都严格按 TPS 重排，
                //   池顺序会每 5 分钟抖一次，反而让故障转移行为不稳定。
                //   规则：只有「相邻两名」差距足够大（TPS 高 20% 以上，或绝对差 30 tok/s 以上）才交换，
                //   幅度不够就保持原位。这样只有真正的性能差距才会推动顺序变化。
                val reordered = applyHysteresis(curPool, ideal, ::tpsOf)
                if (reordered != curPool) {
                    if (PoolOps.reorder(db, reordered)) {
                        sorted.addAll(reordered)
                        // 记录调序时间，启动 20 分钟冷却
                        runCatching { db.setConfig(K_LAST_SORT, System.currentTimeMillis().toString()) }
                    }
                }
            }

            // ========== 动作 D：只在有变更时写日志 ==========
            val changed = removed.isNotEmpty() || readded.isNotEmpty() || sorted.isNotEmpty()
            val healthyCount = measured.count { it.isHealthy }
            val elapsed = ((System.currentTimeMillis() - startedAt) / 1000).toString()
            val parts = mutableListOf<String>()
            parts.add("巡检 ${measured.size} 个（健康 $healthyCount）")
            if (removed.isNotEmpty()) parts.add("移出: ${removed.joinToString("、")}")
            if (readded.isNotEmpty()) parts.add("加回: ${readded.joinToString("、")}")
            if (sorted.isNotEmpty()) parts.add("已按测速调序")
            if (purgedStale.isNotEmpty()) parts.add("清理失效 key ${purgedStale.size} 个")
            if (sortSkipped.isNotBlank()) parts.add("调序跳过: $sortSkipped")
            val summary = parts.joinToString("；") + "（${elapsed}s）"
            lastSummary = summary

            if (changed) {
                runCatching { db.addGatewayLog("qtai_sj_steward", summary) }
            }

            // 写配置（供 UI 显示上次巡检时间/摘要）
            runCatching {
                db.setConfig(K_LAST_RUN, startedAt.toString())
                db.setConfig(K_LAST_SUMMARY, summary)
            }

            report["ok"] = true
            report["trigger"] = trigger
            report["poolSize"] = poolKeys.size
            report["measured"] = measured.size
            report["healthy"] = healthyCount
            report["removed"] = removed
            report["readded"] = readded
            report["sorted"] = sorted
            report["sortSkipped"] = sortSkipped
            report["unresolved"] = unresolved
            report["changed"] = changed
            report["elapsedSec"] = elapsed.toIntOrNull() ?: 0
            report["summary"] = summary
            return report
        } catch (e: Exception) {
            val msg = "巡检失败：${e.message}"
            lastSummary = msg
            println("[QtaiSteward] $msg")
            return mapOf("ok" to false, "error" to msg)
        } finally {
            patrolInFlight = false
        }
    }

    // ===================== 内部工具 =====================

    /** 读全局强制池（qtai-sj 用的是全局池，userId<=0） */
    fun readPoolKeys(db: Database): List<String> =
        runCatching {
            db.getConfig("forced_pool_keys", "")
                .split(",").map { it.trim() }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())

    /** 手动保护：用户最近 30 分钟内动过池子 → 本轮不自动调序 */
    private fun isManualProtected(db: Database): Boolean {
        val at = runCatching { db.getConfig(K_MANUAL_AT, "0").toLongOrNull() }.getOrNull() ?: 0L
        if (at <= 0) return false
        return System.currentTimeMillis() - at < MANUAL_GUARD_MS
    }

    /** 调序冷却：距上次自动调序不足 20 分钟 → 本轮不自动调序 */
    private fun isSortCoolingDown(db: Database): Boolean {
        val at = runCatching { db.getConfig(K_LAST_SORT, "0").toLongOrNull() }.getOrNull() ?: 0L
        if (at <= 0) return false
        return System.currentTimeMillis() - at < SORT_COOLDOWN_MS
    }

    fun routeKey(providerId: Long, modelId: String): String = "$providerId::$modelId"

    /**
     * ★ v1.303b 滞后保护：避免测速抖动导致池顺序每轮翻转。
     *
     * 思路（类似缓存淘汰里的「二次机会」）：从 ideal 顺序出发，但如果把某个模型
     * 往前挪所需跨越的性能优势不够大，就保留它在原位置。
     * 实现上用「相邻交换」而非直接采用 ideal，保证每次只做有意义的交换。
     *
     * 判定「够大」：TPS 相对高 20% 以上，或绝对高 30 tok/s 以上。
     */
    private fun applyHysteresis(
        current: List<String>,
        ideal: List<String>,
        tpsOf: (String) -> Double,
    ): List<String> {
        if (current == ideal || current.size <= 1) return ideal
        val result = current.toMutableList()
        // 理想顺序里排在前面的，逐个尝试往前挪；挪到相邻位时检查差距是否够大
        for (targetIdx in ideal.indices) {
            val key = ideal[targetIdx]
            var curIdx = result.indexOf(key)
            if (curIdx <= targetIdx) continue
            // 一路向前冒泡，每次与左边邻居比较
            while (curIdx > targetIdx) {
                val left = result[curIdx - 1]
                val myTps = tpsOf(key)
                val leftTps = tpsOf(left)
                val enough = when {
                    myTps < 0 -> false                       // 我没有数据，不往前挤
                    leftTps < 0 -> true                      // 左边没数据，我该上去
                    else -> (myTps >= leftTps * 1.20) || (myTps - leftTps >= 30.0)
                }
                if (!enough) break
                result[curIdx - 1] = key
                result[curIdx] = left
                curIdx--
            }
        }
        return result
    }

    /**
     * 池子写操作。集中在一处，方便审计与加锁。
     * 全部操作全局池（userId<=0 语义），与首页强制故障池卡片一致。
     */
    private object PoolOps {
        fun remove(db: Database, key: String): Boolean = runCatching {
            val cur = QtaiSjSteward.readPoolKeys(db)
            if (key !in cur) return false
            val next = cur.filter { it != key }
            db.setConfig("forced_pool_keys", next.joinToString(","))
            // 若移出的是活跃模型，收敛到新的池首
            val active = db.getConfig("active_model_key", "")
            if (active == key) db.setConfig("active_model_key", next.firstOrNull() ?: "")
            true
        }.getOrDefault(false)

        fun append(db: Database, key: String): Boolean = runCatching {
            val cur = QtaiSjSteward.readPoolKeys(db)
            if (key in cur) return false
            db.setConfig("forced_pool_keys", (cur + key).joinToString(","))
            true
        }.getOrDefault(false)

        fun reorder(db: Database, ordered: List<String>): Boolean = runCatching {
            if (ordered.isEmpty()) return false
            db.setConfig("forced_pool_keys", ordered.joinToString(","))
            true
        }.getOrDefault(false)
    }
}
