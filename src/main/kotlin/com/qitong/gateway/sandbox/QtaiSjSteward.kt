/*
 * qtai-sj 自主线路管家（Steward）
 *
 * 定位：qtai-sj 是本站虚拟模型，不靠用户说话触发。本类给它配一个 7×24 值班运维，
 *       定期体检线路池，把「脏数据清掉、把快的推上来」，让智能调度大脑
 *       每次决策时拿到的都是新鲜、可信的数据。
 *
 * 与 SmartDispatcher（v1.299 智能调度大脑）的分层：
 *   - 本类 = 后台数据维护层（低频，5 分钟一轮，只测池内模型）
 *   - SmartDispatcher = 实时决策层（每次请求，基于本类刷新的数据做选择）
 *
 * ★ 设计红线（改之前先读）：
 *   1. 只测「强制池内」模型，绝不调用 refreshHealthCache（全站 648 个模型会跑几十分钟并打爆上游配额）。
 *   2. 只在「有实际变更」时写 gateway_logs（该表只留 30 条，空跑写日志会把业务日志挤没）。
 *   3. 绝不覆盖用户手动操作：手动静默期内不自动调序；但模型确认挂了仍会移出。
 *   4. 所有异常必须吞掉，巡检失败绝不影响主转发业务。
 *
 * ★ v1.311 改造（P0-3）：按用户分实例
 *   原实现只跑全局池，而 GatewayProxy 转发时优先读 user:{id}:forced_pool_keys，
 *   导致「普通用户配了强制池，管家从来没巡检过它」。
 *   现在改为注册表模式：
 *     · instances: userId -> Job；userId=0 表示全局（管理员）池
 *     · 每个作用域的池/活跃读写全部走 ActiveModelWriter（禁止裸 setConfig）
 *     · 三道保护：协程上限 200 / 写入走版本号乐观锁 / 手动静默期 180 秒
 */
package com.qitong.gateway.sandbox

import com.qitong.gateway.db.Database
import com.qitong.gateway.http.ActiveModelWriter
import com.qitong.gateway.http.CapabilityRouter
import com.qitong.gateway.http.GatewayScheduler
import com.qitong.gateway.http.ModelUsageStats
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
    const val K_MANUAL_AT = "qtai_sj_pool_manual_at"                 // 手动操作时间戳（全局作用域，兼容旧键）
    const val K_LAST_RUN = "qtai_sj_steward_last_run"                // 上轮巡检完成时间戳
    const val K_LAST_SUMMARY = "qtai_sj_steward_last_summary"        // 上轮巡检摘要（只读展示）
    const val K_LAST_SORT = "qtai_sj_steward_last_sort"              // 上次自动调序的时间戳（调序冷却用）
    const val K_MAX_INSTANCES = "qtai_sj_steward_max_instances"      // ★ v1.311 协程上限，默认 200
    const val K_MANUAL_GRACE = "qtai_sj_steward_manual_grace_sec"    // ★ v1.311 手动静默期秒，默认 180
    const val K_TOOL_PROBE_HOURS = "qtai_sj_steward_tool_probe_hours" // ★ v1.313.8 工具通道实测间隔小时，默认 6（0=关）
    const val K_MASK_PROBE_MAX = "qtai_sj_steward_mask_probe_max"     // ★ v1.314 单轮通道补测上限，默认 10（防巡检拖太久）
    const val K_VISION_PROBE_HOURS = "qtai_sj_steward_vision_probe_hours" // ★ v1.314 图片通道复测间隔小时，默认 24
    /** ★ v1.313.9 被管家移出池、等待复检加回的 key 清单（逗号分隔，按作用域存），上限 8 个 */
    const val K_PENDING_READD = "qtai_sj_steward_pending_readd"

    /** ★ v1.313.9 待加回模型的复检间隔：被移出的模型每 30 分钟复测一次，健康就加回池尾 */
    private const val READD_RETRY_MS = 30 * 60 * 1000L
    /** ★ v1.313.9 待复检清单上限（防池抖动时无限膨胀） */
    private const val READD_MAX = 8

    /** 最小巡检间隔（分钟）：8 个模型测速本身就要 30~120 秒，再小会自己踩自己 */
    private const val MIN_INTERVAL_MIN = 3
    /** ★ v1.311 手动静默期默认 180 秒（规格书要求）；可配置 */
    private const val DEFAULT_MANUAL_GRACE_SEC = 180
    /** 调序冷却：两次自动调序之间至少隔这么久，防测速噪声导致顺序反复翻转 */
    private const val SORT_COOLDOWN_MS = 20 * 60 * 1000L
    /** 单模型测速之间的间隔，与 refreshHealthCache 保持一致的防限流节奏 */
    private const val PER_MODEL_GAP_MS = 300L
    /** 池内模型上限：防御性保护，池异常膨胀时不至于跑几十分钟 */
    private const val MAX_POOL_SCAN = 20
    /** ★ v1.311 实例协程上限默认值（用户数上千时不能真开上千个协程） */
    private const val DEFAULT_MAX_INSTANCES = 200

    // ===================== 运行时状态 =====================
    @Volatile private var job: Job? = null
    @Volatile private var dbRef: Database? = null
    /** 连续失败计数：作用域|routeKey -> 连续失败次数（内存态，重启清零） */
    private val failStreak = ConcurrentHashMap<String, Int>()
    /** ★ v1.313.8 工具通道探针最近一次时间：routeKey -> 时间戳（内存态，重启清零=重启后补测一轮，合理） */
    private val toolProbeAt = ConcurrentHashMap<String, Long>()
    /** ★ v1.314 图片通道探针时间：routeKey -> 时间戳 */
    private val visionProbeAt = ConcurrentHashMap<String, Long>()
    /** ★ v1.313.9 待加回模型最近一次复检时间：作用域|routeKey -> 时间戳（内存态，重启清零=重启后立刻补测一轮） */
    private val readdRetryAt = ConcurrentHashMap<String, Long>()
    /** 上一轮是否正在跑（防重入：测速可能比间隔还久）。★ v1.311 按作用域隔离，避免多用户互相跳过 */
    private val patrolInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    /** 最近一次巡检摘要（供接口/UI 展示，不落库也能看） */
    @Volatile var lastSummary: String = ""

    // ===================== ★ v1.311 按用户分实例 =====================
    /** 单用户巡检实例状态（供 /dev 运维总览） */
    data class StewardState(
        val userId: Long,
        val running: Boolean,
        val lastRunAt: Long,
        val lastSummary: String,
        val poolSize: Int,
    )

    /** 已挂载的作用域：userId -> Job（0L = 全局池） */
    private val instances = ConcurrentHashMap<Long, Job>()
    /** 最近活跃时间（LRU 淘汰用） */
    private val lastActiveAt = ConcurrentHashMap<Long, Long>()

    /**
     * 挂载某用户的巡检实例（幂等）。无强制池的用户不挂，省协程。
     * @param userId 0 = 全局池（管理员）
     */
    fun attach(db: Database, userId: Long) {
        if (!isEnabled(db)) return
        if (userId != 0L && ActiveModelWriter.pool(db, userId).isEmpty()) return
        if (instances.containsKey(userId)) return
        val max = maxInstances(db)
        if (instances.size >= max) {
            val victim = lastActiveAt.entries.minByOrNull { it.value }?.key ?: return
            if (victim == userId) return
            detach(victim)
            println("[QtaiSteward] 实例上限 $max，淘汰最久未活跃 user=$victim")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val j = scope.launch {
            println("[QtaiSteward] attach user=$userId，间隔 ${intervalMinutes(db)} 分钟")
            delay(60_000L)   // 避开启动瞬间的全量测速高峰
            while (isActive) {
                lastActiveAt[userId] = System.currentTimeMillis()
                runCatching { patrolOnce(db, trigger = "timer", userId = userId) }
                    .onFailure { println("[QtaiSteward] user=$userId 巡检异常: ${it.message}") }
                delay(intervalMinutes(db) * 60_000L)
            }
        }
        instances.putIfAbsent(userId, j)?.cancel()
        lastActiveAt[userId] = System.currentTimeMillis()
    }

    /** 卸载某用户实例（池被删空 / 配置关闭） */
    fun detach(userId: Long) {
        instances.remove(userId)?.cancel()
        lastActiveAt.remove(userId)
        println("[QtaiSteward] detach user=$userId")
    }

    /** 全部实例快照（供运维总览） */
    fun snapshot(db: Database): List<StewardState> = instances.keys.sorted().map { uid ->
        StewardState(
            userId = uid,
            running = instances[uid]?.isActive == true,
            lastRunAt = runCatching { db.getConfig(scopedKey(K_LAST_RUN, uid), "0").toLong() }.getOrDefault(0L),
            lastSummary = runCatching { db.getConfig(scopedKey(K_LAST_SUMMARY, uid), "") }.getOrDefault(""),
            poolSize = ActiveModelWriter.pool(db, uid).size,
        )
    }

    fun runningInstances(): Int = instances.size

    /** 作用域化配置键：全局原样，用户级加 user:{id}: 前缀 */
    private fun scopedKey(base: String, userId: Long): String =
        if (userId <= 0L) base else "user:$userId:$base"

    /**
     * ★ v1.313.9 待复检清单读取/写入。
     * 为什么需要：巡检只测「池内模型」，而模型一旦被移出池就不再是池内模型 → 永远不会被重测，
     * 于是 auto_readd（恢复自动加回）变成死代码，綦桐要的「加回恢复的」根本不会发生。
     */
    private fun pendingReaddKeys(db: Database, userId: Long): List<String> =
        runCatching { db.getConfig(scopedKey(K_PENDING_READD, userId), "") }.getOrDefault("")
            .split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct().take(READD_MAX)

    private fun savePendingReaddKeys(db: Database, userId: Long, keys: List<String>) {
        runCatching {
            db.setConfig(scopedKey(K_PENDING_READD, userId), keys.distinct().take(READD_MAX).joinToString(","))
        }
    }

    private fun maxInstances(db: Database): Int =
        (runCatching { db.getConfig(K_MAX_INSTANCES, "$DEFAULT_MAX_INSTANCES").toIntOrNull() }
            .getOrNull() ?: DEFAULT_MAX_INSTANCES).coerceIn(1, 2000)

    private fun manualGraceMs(db: Database): Long =
        (runCatching { db.getConfig(K_MANUAL_GRACE, "$DEFAULT_MANUAL_GRACE_SEC").toIntOrNull() }
            .getOrNull() ?: DEFAULT_MANUAL_GRACE_SEC).coerceIn(30, 1800) * 1000L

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

    /** ★ v1.313.8 工具通道实测间隔（小时，0=关闭）。默认 6 小时一次，单次只测池内缺位的模型 */
    fun toolProbeHours(db: Database): Int =
        (runCatching { db.getConfig(K_TOOL_PROBE_HOURS, "6").toIntOrNull() }.getOrNull() ?: 6)
            .coerceIn(0, 168)

    /** ★ v1.314 单轮通道补测上限（工具+图片合计），默认 10 个模型 */
    fun maskProbeMax(db: Database): Int =
        (runCatching { db.getConfig(K_MASK_PROBE_MAX, "10").toIntOrNull() }.getOrNull() ?: 10)
            .coerceIn(1, 30)

    /** ★ v1.314 图片通道复测间隔（小时，0=关），默认 24 */
    fun visionProbeHours(db: Database): Int =
        (runCatching { db.getConfig(K_VISION_PROBE_HOURS, "24").toIntOrNull() }.getOrNull() ?: 24)
            .coerceIn(0, 336)

    // ===================== 生命周期 =====================
    /**
     * 网关启动时调用。v1.311 起：挂载全局实例，并扫库把所有「配了强制池」的用户批量挂上。
     */
    fun start(db: Database) {
        dbRef = db
        if (!isEnabled(db)) {
            println("[QtaiSteward] 未启用（${K_ENABLED}=false）")
            return
        }
        launchLoop(db)
        // ★ v1.311 批量挂载已有用户级池（限上限，防协程爆炸）
        runCatching {
            val max = maxInstances(db)
            db.v2Query("SELECT key FROM gateway_config WHERE key LIKE 'user:%:forced_pool_keys'")
                .mapNotNull { row ->
                    (row["key"] as? String)
                        ?.removePrefix("user:")?.substringBefore(":")?.toLongOrNull()
                }
                .filter { it > 0 }
                .take(max)
                .forEach { attach(db, it) }
        }.onFailure { println("[QtaiSteward] 批量挂载失败: ${it.message}") }
    }

    /** 停止巡检（配置关闭 / 网关停止时调用） */
    fun stop() {
        job?.cancel()
        job = null
        instances.keys.toList().forEach { detach(it) }
        println("[QtaiSteward] 已停止")
    }

    /** 配置变更后重新加载：间隔/开关改了立刻生效，不需要重启网关 */
    fun reload(db: Database) {
        stop()
        dbRef = db
        if (isEnabled(db)) start(db) else println("[QtaiSteward] 配置已关闭巡检")
    }

    fun isRunning(): Boolean = job?.isActive == true

    /** 全局实例（userId=0）的定时循环 */
    private fun launchLoop(db: Database) {
        job?.cancel()
        val interval = intervalMinutes(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        job = scope.launch {
            println("[QtaiSteward] 全局巡检已启动，间隔 ${interval} 分钟")
            delay(60_000L)
            while (isActive) {
                runCatching { patrolOnce(db, trigger = "timer", userId = 0L) }
                    .onFailure { println("[QtaiSteward] 全局巡检异常: ${it.message}") }
                val next = intervalMinutes(db)
                delay(next * 60_000L)
            }
        }
    }

    /** 供接口「立即巡检」调用（默认全局作用域） */
    suspend fun runOnceNow(db: Database, userId: Long = 0L): Map<String, Any?> =
        runCatching { patrolOnce(db, trigger = "manual", userId = userId) }
            .getOrElse { mapOf("ok" to false, "error" to (it.message ?: "未知异常")) }

    /**
     * ★ v1.311 定向探活修复：用户请求撞到死模型时立即触发（不等下一轮巡检）。
     * 只处理该用户作用域，失败模型移出、切到可用模型。
     * 非阻塞调用方，异常全部吞掉。
     */
    suspend fun probeAndRepair(db: Database, userId: Long, failedKeys: List<String>): Map<String, Any?> =
        runCatching {
            val pool = ActiveModelWriter.pool(db, userId)
            if (pool.isEmpty()) return mapOf("ok" to false, "error" to "池为空")
            val modelMap = db.getModels().associateBy { routeKey(it.providerId, it.modelId) }
            val alive = mutableListOf<String>()
            val gone = mutableListOf<String>()
            for (k in failedKeys.distinct().take(5)) {
                val m = modelMap[k]
                if (m == null) {
                    ActiveModelWriter.removeFromPool(db, userId, k, "定向探活：模型已不存在")
                    gone.add(k); continue
                }
                val p = runCatching { db.getProviderById(m.providerId) }.getOrNull()
                if (p == null || !p.isEnabled) {
                    ActiveModelWriter.removeFromPool(db, userId, k, "定向探活：服务商未启用")
                    gone.add(k); continue
                }
                val h = runCatching { GatewayScheduler.measureModel(m, p) }.getOrNull()
                if (h != null && h.isHealthy && h.failReason.isBlank()) {
                    alive.add(k)
                } else {
                    gone.add(k)
                    ActiveModelWriter.removeFromPool(db, userId, k, "定向探活失败：${h?.failReason ?: "无响应"}")
                }
            }
            // 有活口就立刻切过去（只动该用户作用域）
            if (alive.isNotEmpty()) {
                ActiveModelWriter.setActive(db, userId, alive.first(), "定向探活切到可用模型")
            }
            mapOf(
                "ok" to true,
                "userId" to userId,
                "recovered" to alive,
                "removed" to gone,
                "active" to (if (userId <= 0L) ActiveModelWriter.globalActive(db)
                             else ActiveModelWriter.userActive(db, userId)),
            )
        }.getOrElse { mapOf("ok" to false, "error" to (it.message ?: "未知异常")) }

    // ===================== 一轮巡检 =====================
    /**
     * @param trigger "timer"（定时）/"manual"（后台按钮）
     * @param userId  作用域：0 = 全局池，>0 = 该用户自己的池
     * @return 摘要 map（接口直接返回给前端）
     */
    suspend fun patrolOnce(db: Database, trigger: String, userId: Long = 0L): Map<String, Any?> {
        if (!patrolInFlight.add(userId)) return mapOf("ok" to false, "skipped" to "该作用域上一轮巡检仍在执行")
        val startedAt = System.currentTimeMillis()
        val report = mutableMapOf<String, Any?>()
        try {
            // ========== 0. 取池内模型（按作用域） ==========
            val poolKeys = ActiveModelWriter.pool(db, userId).take(MAX_POOL_SCAN)
            if (poolKeys.isEmpty()) {
                val msg = "强制池为空，跳过巡检"
                report["ok"] = true; report["summary"] = msg; report["poolSize"] = 0
                lastSummary = msg
                runCatching { db.setConfig(scopedKey(K_LAST_RUN, userId), startedAt.toString()) }
                return report
            }

            // 解析 routeKey(providerId::modelId) -> AiModel
            val modelMap = runCatching { db.getModels().associateBy { routeKey(it.providerId, it.modelId) } }
                .getOrDefault(emptyMap())
            val targetModels = mutableListOf<AiModel>()
            val unresolved = mutableListOf<String>()
            for (k in poolKeys) {
                val m = modelMap[k]
                if (m != null) targetModels.add(m) else unresolved.add(k)
            }

            // ★ v1.303b 池内失效 key 自愈（v1.311 改走统一写层，池与活跃同作用域收敛）
            val purgedStale = mutableListOf<String>()
            if (unresolved.isNotEmpty()) {
                runCatching {
                    for (k in unresolved) {
                        if (ActiveModelWriter.removeFromPool(db, userId, k, "模型已删除")) purgedStale.add(k)
                    }
                }
            }

            // ========== 动作 A：只测池内模型，刷新 healthCache ==========
            val measured = mutableListOf<GatewayScheduler.ModelHealth>()
            for (m in targetModels) {
                val provider = runCatching { db.getProviderById(m.providerId) }.getOrNull()
                if (provider == null || !provider.isEnabled) {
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

            // ========== 动作 A2：★ v1.313.8 工具通道实测（能力感知路由的数据底座） ==========
            // 为什么要有这一步：能力感知路由靠 channelMask 的 TOOL 位判断"这模型会不会用工具"，
            // 而巡检只测文本通道，全通道测速又可能几天才跑一次 —— 中间这段空窗就只能靠"声明"，
            // 声明是会骗人的（上游改了能力/模型换了实现都不会同步）。这里按周期补一次工具探针，
            // 让池内每个模型都有**实测过**的工具能力。探针很小（max_tokens=32），成本可忽略。
            val toolProbed = mutableListOf<String>()
            val visionProbed = mutableListOf<String>()
            runCatching {
                val hours = toolProbeHours(db)
                val vHours = visionProbeHours(db)
                val budget = maskProbeMax(db)
                var used = 0
                if ((hours > 0 || vHours > 0) && targetModels.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    for (m in targetModels) {
                        if (used >= budget) break
                        val key = routeKey(m.providerId, m.modelId)
                        val h = GatewayScheduler.healthOf(m.providerId, m.modelId)
                        val provider = runCatching { db.getProviderById(m.providerId) }.getOrNull() ?: continue
                        if (!provider.isEnabled) continue

                        // ① 工具通道：不看声明，缺位就补测。声明可能骗人，探针不会 ——
                        //    「把通道标记做到极致」的前提就是每个池内模型都被真正试过一次。
                        val needTool = h == null || !h.hasChannel(GatewayScheduler.ChBit.TOOL)
                        if (hours > 0 && needTool && now - (toolProbeAt[key] ?: 0L) >= hours * 3600_000L) {
                            toolProbeAt[key] = now
                            used++
                            val ok = runCatching { GatewayScheduler.probeModality(m, provider, "tool") }.getOrDefault(false)
                            if (ok) {
                                GatewayScheduler.mergeChannelBit(m.providerId, m.modelId, GatewayScheduler.ChBit.TOOL)
                                toolProbed.add(m.modelId)
                                if (!m.supportsTool) runCatching { db.updateModel(m.copy(supportsTool = true)) }
                            }
                            delay(PER_MODEL_GAP_MS)
                        }
                        if (used >= budget) break

                        // ② 图片通道：声明支持但没实测位 → 补一次真图片探针（一张 1x1 PNG，成本极低）
                        val needVision = m.supportsVision && (h == null || !h.hasChannel(GatewayScheduler.ChBit.VISION))
                        if (vHours > 0 && needVision && now - (visionProbeAt[key] ?: 0L) >= vHours * 3600_000L) {
                            visionProbeAt[key] = now
                            used++
                            val ok = runCatching { GatewayScheduler.probeModality(m, provider, "vision") }.getOrDefault(false)
                            if (ok) {
                                GatewayScheduler.mergeChannelBit(m.providerId, m.modelId, GatewayScheduler.ChBit.VISION)
                                visionProbed.add(m.modelId)
                            }
                            delay(PER_MODEL_GAP_MS)
                        }
                    }
                }
            }.onFailure { println("[QtaiSteward] 通道探针异常: ${it.message}") }

            // ========== 动作 A3：★ v1.313.9 待复检（被移出池的模型，每 30 分钟补测一次） ==========
            // 为什么必须单独有这一步：v1.303 的 auto_readd 逻辑写的是「不在池内、但这次测速健康 → 加回」，
            // 可巡检只测池内模型 —— 被移出的模型永远不在 measured 里，条件恒不成立，
            // 「加回恢复的」等于没实现。这里维护一份待复检清单，定期把它们补测一遍。
            var pendingCount = 0
            runCatching {
                if (autoReadd(db)) {
                    val pendingKeys = pendingReaddKeys(db, userId)
                    val now = System.currentTimeMillis()
                    val stillPending = mutableListOf<String>()
                    for (k in pendingKeys) {
                        val m = modelMap[k]
                        // 模型被删/停用 → 从待复检里剔除，避免清单被死 key 卡住
                        val provider = m?.let { runCatching { db.getProviderById(it.providerId) }.getOrNull() }
                        if (m == null || provider == null || !provider.isEnabled) continue
                        if (k in poolKeys) continue   // 已经在池里了（可能用户手动加回）→ 无需待复检
                        stillPending.add(k)
                        if (now - (readdRetryAt["$userId|$k"] ?: 0L) < READD_RETRY_MS) continue
                        readdRetryAt["$userId|$k"] = now
                        val h = runCatching { GatewayScheduler.measureModel(m, provider) }
                            .getOrElse {
                                GatewayScheduler.ModelHealth(
                                    m.modelId, m.providerId, Long.MAX_VALUE,
                                    lastCheckTime = System.currentTimeMillis(),
                                    isHealthy = false, failReason = "复检异常:${it.message?.take(20) ?: ""}",
                                )
                            }
                        measured.add(h)
                        GatewayScheduler.applyStewardHealth(h)
                        delay(PER_MODEL_GAP_MS)
                    }
                    pendingCount = stillPending.size
                    savePendingReaddKeys(db, userId, stillPending)
                }
            }.onFailure { println("[QtaiSteward] 待复检异常: ${it.message}") }

            // ========== 动作 B：健康处置（移出 / 加回 / 加最快的） ==========
            val threshold = failThreshold(db)
            val removed = mutableListOf<String>()
            val readded = mutableListOf<String>()

            for (h in measured) {
                val key = routeKey(h.providerId, h.modelId)
                val streakKey = scopeStreak(userId, key)
                if (h.isHealthy && h.failReason.isBlank()) {
                    failStreak.remove(streakKey)
                } else {
                    val n = (failStreak[streakKey] ?: 0) + 1
                    failStreak[streakKey] = n
                    if (n >= threshold && key in poolKeys) {
                        // ★ 模型确认挂了：即使刚被用户手动动过，也照样移出（安全优先）
                        if (ActiveModelWriter.removeFromPool(db, userId, key, "连续${n}次失败")) {
                            removed.add("${h.modelId}（连续${n}次失败: ${h.failReason.ifBlank { "不可用" }}）")
                            failStreak.remove(streakKey)
                            // ★ v1.313.9 记入待复检清单，否则被移出后再也不会被重测/加回
                            runCatching {
                                val pend = pendingReaddKeys(db, userId)
                                if (key !in pend) savePendingReaddKeys(db, userId, pend + key)
                            }
                            readdRetryAt["$userId|$key"] = System.currentTimeMillis()
                        }
                    }
                }
            }

            // 恢复的模型：不在池内、但这次测速健康 → 加回池尾
            // ★ v1.313.9 注意：measured 里现在既有「池内模型」也有「动作 A3 补测的待复检模型」，
            //   后者正是被移出过的模型 —— 这一支才真正能触发（旧实现里它恒为空集）。
            if (autoReadd(db)) {
                val currentPool = ActiveModelWriter.pool(db, userId)
                val candidates = measured.filter {
                    val key = routeKey(it.providerId, it.modelId)
                    it.isHealthy && it.failReason.isBlank() && key !in currentPool
                }
                for (h in candidates) {
                    val key = routeKey(h.providerId, h.modelId)
                    if (ActiveModelWriter.appendToPool(db, userId, key)) {
                        readded.add(h.modelId)
                        failStreak.remove(scopeStreak(userId, key))
                        // 加回成功 → 从待复检清单移除
                        runCatching {
                            val pend = pendingReaddKeys(db, userId)
                            if (key in pend) savePendingReaddKeys(db, userId, pend - key)
                        }
                        readdRetryAt.remove("$userId|$key")
                    }
                }
            }

            // 可选：测速排行第一且不在池内 → 加池尾（仅全局作用域，避免给每个用户塞同款模型）
            if (autoAddFastest(db) && userId == 0L) {
                runCatching {
                    val topKey = GatewayScheduler.pipelineSortedModelKeys.firstOrNull()
                    val current = ActiveModelWriter.pool(db, userId)
                    if (topKey != null && topKey !in current) {
                        if (ActiveModelWriter.appendToPool(db, userId, topKey)) {
                            readded.add(topKey.substringAfter("::") + "（排行第一）")
                        }
                    }
                }
            }

            // ========== 动作 C：自动调序（受手动静默期 + 调序冷却双重约束） ==========
            val sorted = mutableListOf<String>()
            var sortSkipped = ""
            if (!autoSort(db)) {
                sortSkipped = "自动调序已关闭"
            } else if (isManualProtected(db, userId)) {
                sortSkipped = "用户刚刚手动调整过（静默期内不自动调序）"
            } else if (isSortCoolingDown(db, userId)) {
                // ★ v1.303c 调序冷却：测速本身波动大，若每次巡检都重排会导致顺序反复翻转
                sortSkipped = "调序冷却中（20 分钟内已调过）"
            } else {
                val curPool = ActiveModelWriter.pool(db, userId)
                val healthMap = measured.associateBy { routeKey(it.providerId, it.modelId) }
                fun tpsOf(k: String): Double = healthMap[k]?.tps ?: -1.0
                // ★ v1.313.8 调序依据从「纯 TPS」升级成「综合分」：
                //   真实调用成功率 40% + 速度 30% + 能力可信度 20% + 权重 10%。
                //   原因：只按 TPS 排，会把「速度飞快但真实调用频繁失败/不会用工具」的模型顶到池首，
                //   正是綦桐说的「换了个快的、啥也干不了」。
                fun scoreOf(k: String): Double {
                    val m = modelMap[k] ?: return -1.0
                    return CapabilityRouter.score(
                        m,
                        healthMap[k] ?: GatewayScheduler.healthOf(m.providerId, m.modelId),
                        ModelUsageStats.statOf(k),
                    )
                }
                val ideal = curPool.sortedWith(
                    Comparator<String> { a, b ->
                        val sa = scoreOf(a); val sb = scoreOf(b)
                        if (sa < 0 && sb < 0) return@Comparator 0
                        if (sa < 0) return@Comparator 1
                        if (sb < 0) return@Comparator -1
                        sb.compareTo(sa)
                    }
                )
                val reordered = applyHysteresisScore(curPool, ideal, ::scoreOf)
                if (reordered != curPool) {
                    if (ActiveModelWriter.reorderPool(db, userId, reordered)) {
                        sorted.addAll(reordered)
                        // 记录调序时间，启动冷却
                        runCatching {
                            db.setConfig(scopedKey(K_LAST_SORT, userId), System.currentTimeMillis().toString())
                        }
                    }
                }
            }

            // ========== 动作 D：只在有变更时写日志 ==========
            val changed = removed.isNotEmpty() || readded.isNotEmpty() || sorted.isNotEmpty()
            // ★ v1.313.9 measured 里含了"A3 补测的池外待复检模型"，统计口径要分开，否则摘要会虚报巡检数量
            val poolMeasuredCount = measured.count { routeKey(it.providerId, it.modelId) in poolKeys }
            val healthyCount = measured.count { it.isHealthy && routeKey(it.providerId, it.modelId) in poolKeys }
            val elapsed = ((System.currentTimeMillis() - startedAt) / 1000).toString()
            val parts = mutableListOf<String>()
            parts.add("巡检 $poolMeasuredCount 个（健康 $healthyCount）")
            if (pendingCount > 0) parts.add("待复检 $pendingCount 个")
            if (removed.isNotEmpty()) parts.add("移出: ${removed.joinToString("、")}")
            if (readded.isNotEmpty()) parts.add("加回: ${readded.joinToString("、")}")
            if (sorted.isNotEmpty()) parts.add("已按测速调序")
            if (purgedStale.isNotEmpty()) parts.add("清理失效 key ${purgedStale.size} 个")
            if (toolProbed.isNotEmpty()) parts.add("工具通道实测通过: ${toolProbed.joinToString("、")}")
            if (visionProbed.isNotEmpty()) parts.add("图片通道实测通过: ${visionProbed.joinToString("、")}")
            if (sortSkipped.isNotBlank()) parts.add("调序跳过: $sortSkipped")
            val summary = parts.joinToString("；") + "（${elapsed}s）"
            lastSummary = summary

            if (changed) {
                runCatching {
                    db.addGatewayLog("qtai_sj_steward", if (userId <= 0L) summary else "[user=$userId] $summary")
                }
            }

            // 写配置（供 UI 显示上次巡检时间/摘要）
            runCatching {
                db.setConfig(scopedKey(K_LAST_RUN, userId), startedAt.toString())
                db.setConfig(scopedKey(K_LAST_SUMMARY, userId), summary)
            }

            report["ok"] = true
            report["trigger"] = trigger
            report["userId"] = userId
            report["poolSize"] = poolKeys.size
            report["measured"] = poolMeasuredCount
            report["healthy"] = healthyCount
            report["pendingReadd"] = pendingCount
            report["removed"] = removed
            report["readded"] = readded
            report["sorted"] = sorted
            report["sortSkipped"] = sortSkipped
            report["toolProbed"] = toolProbed
            report["visionProbed"] = visionProbed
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
            patrolInFlight.remove(userId)
        }
    }

    // ===================== 内部工具 =====================

    /** 失败计数键：按作用域隔离，避免多用户串台 */
    private fun scopeStreak(userId: Long, key: String): String = "$userId|$key"

    /** 读某作用域的强制池（保留旧签名兼容：默认全局） */
    fun readPoolKeys(db: Database, userId: Long = 0L): List<String> =
        ActiveModelWriter.pool(db, userId)

    /** 手动静默期：该作用域最近被手动动过 → 本轮不自动调序 */
    private fun isManualProtected(db: Database, userId: Long): Boolean {
        val at = ActiveModelWriter.manualAt(db, userId)
        if (at <= 0) return false
        return System.currentTimeMillis() - at < manualGraceMs(db)
    }

    /** 调序冷却：距上次自动调序不足 20 分钟 → 本轮不自动调序 */
    private fun isSortCoolingDown(db: Database, userId: Long): Boolean {
        val at = runCatching { db.getConfig(scopedKey(K_LAST_SORT, userId), "0").toLongOrNull() }
            .getOrNull() ?: 0L
        if (at <= 0) return false
        return System.currentTimeMillis() - at < SORT_COOLDOWN_MS
    }

    fun routeKey(providerId: Long, modelId: String): String = "$providerId::$modelId"

    /**
     * ★ v1.303b 滞后保护：避免测速抖动导致池顺序每轮翻转。
     *
     * 从 ideal 顺序出发，但把某个模型往前挪所需跨越的性能优势不够大就保留原位。
     * 判定「够大」：TPS 相对高 20% 以上，或绝对高 30 tok/s 以上。
     */
    private fun applyHysteresis(
        current: List<String>,
        ideal: List<String>,
        tpsOf: (String) -> Double,
    ): List<String> {
        if (current == ideal || current.size <= 1) return ideal
        val result = current.toMutableList()
        for (targetIdx in ideal.indices) {
            val key = ideal[targetIdx]
            var curIdx = result.indexOf(key)
            if (curIdx <= targetIdx) continue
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
     * ★ v1.313.8 综合分滞后保护（替换纯 TPS 版）。
     * 从 ideal 顺序出发，但某个模型要往前挪，必须领先左边模型足够多才动：
     * 绝对分差 ≥ 6 分，或相对高 25% 以上。分差不够就保留原位，避免每轮翻转。
     */
    private fun applyHysteresisScore(
        current: List<String>,
        ideal: List<String>,
        scoreOf: (String) -> Double,
    ): List<String> {
        if (current == ideal || current.size <= 1) return ideal
        val result = current.toMutableList()
        for (targetIdx in ideal.indices) {
            val key = ideal[targetIdx]
            var curIdx = result.indexOf(key)
            if (curIdx <= targetIdx) continue
            while (curIdx > targetIdx) {
                val left = result[curIdx - 1]
                val myScore = scoreOf(key)
                val leftScore = scoreOf(left)
                val enough = when {
                    myScore < 0 -> false
                    leftScore < 0 -> true
                    else -> (myScore - leftScore >= 6.0) || (myScore >= leftScore * 1.25)
                }
                if (!enough) break
                result[curIdx - 1] = key
                result[curIdx] = left
                curIdx--
            }
        }
        return result
    }
}