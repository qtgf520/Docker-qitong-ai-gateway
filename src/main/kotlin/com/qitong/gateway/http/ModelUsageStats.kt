package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap

/**
 * ★ v1.313.8 真实调用统计（Real-Invocation Telemetry）
 *
 * 为什么需要它：
 *   原来的「健康」全是**合成探针**测出来的 —— 探针能证明"这个模型能回一句话"，
 *   证明不了"这个模型能干活"。綦桐抱怨的「得快但啥也干不了」就是探针数据漂亮、
 *   真实调用全崩的典型。这里把**每一次真实转发的结果**记下来，
 *   让调度大脑和线路管家都按「真被调用时的成功率」决策，而不是按测速分数。
 *
 * 记录内容：调用次数 / 成功 / 失败 / 连续失败 / 延迟 EMA / 最近成功·失败时间
 * 存储方式：内存热数据 + 每 60 秒落一次 gateway_config（单键 JSON，避免动表结构）
 * 容量上限：只保留调用次数最多的 400 个（防 config 膨胀）
 */
object ModelUsageStats {

    const val K_STORE = "cap_usage_stats_v1"
    private const val FLUSH_INTERVAL_MS = 60_000L
    private const val MAX_ENTRIES = 400

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * 单模型调用统计。字段全部 @Volatile：写入在请求线程，读在调度/后台线程。
     * emaLatencyMs 用 EMA（α=0.3），比平均值更能反映"现在的速度"。
     */
    class Stat {
        @Volatile var calls: Int = 0
        @Volatile var ok: Int = 0
        @Volatile var fail: Int = 0
        @Volatile var failStreak: Int = 0
        @Volatile var emaLatencyMs: Double = 0.0
        @Volatile var lastOkAt: Long = 0
        @Volatile var lastFailAt: Long = 0
        @Volatile var lastCode: Int = 0

        // ★ v1.314 按需求分档的真实调用：工具/图片/语音/视频各自单独计数。
        //   为什么必须分档：一个模型“纯文本很稳”不代表“带 tools 也稳”，
        //   綦桐遇到的“快但干不了活”就是总成功率把工具失败摊平了，看不出来。
        @Volatile var toolCalls: Int = 0
        @Volatile var toolOk: Int = 0
        @Volatile var visionCalls: Int = 0
        @Volatile var visionOk: Int = 0
        @Volatile var audioCalls: Int = 0
        @Volatile var audioOk: Int = 0
        @Volatile var emptyReply: Int = 0      // 200 但内容为空（上游假成功）
        @Volatile var truncated: Int = 0       // finish_reason=length 被截断
        @Volatile var toolMiss: Int = 0        // 带工具却一次都没发起 tool_calls

        fun successRate(): Double = if (calls <= 0) -1.0 else ok.toDouble() / calls

        /** 某档位的真实成功率；样本不足返回 -1（由调用方按总成功率兜底） */
        fun rateOf(tag: String, minSamples: Int = 3): Double {
            val (c, o) = when (tag) {
                "tool" -> toolCalls to toolOk
                "vision" -> visionCalls to visionOk
                "audio" -> audioCalls to audioOk
                else -> 0 to 0
            }
            return if (c >= minSamples) (o + 1.0) / (c + 2.0) else -1.0
        }
        fun copyOf(): Stat = Stat().also {
            it.calls = calls; it.ok = ok; it.fail = fail; it.failStreak = failStreak
            it.emaLatencyMs = emaLatencyMs; it.lastOkAt = lastOkAt; it.lastFailAt = lastFailAt
            it.lastCode = lastCode
            it.toolCalls = toolCalls; it.toolOk = toolOk
            it.visionCalls = visionCalls; it.visionOk = visionOk
            it.audioCalls = audioCalls; it.audioOk = audioOk
            it.emptyReply = emptyReply; it.truncated = truncated; it.toolMiss = toolMiss
        }
    }

    private val map = ConcurrentHashMap<String, Stat>()

    @Volatile private var dbRef: Database? = null
    @Volatile private var loaded = false
    @Volatile private var dirty = false
    @Volatile private var lastFlush = 0L
    @Volatile private var flusherStarted = false

    /** 网关启动时调用：加载历史统计 + 起落盘线程 */
    fun attach(database: Database) {
        dbRef = database
        load(database)
        startFlusher()
    }

    private fun startFlusher() {
        if (flusherStarted) return
        flusherStarted = true
        val t = Thread({
            while (true) {
                try {
                    Thread.sleep(FLUSH_INTERVAL_MS)
                    flushIfDue()
                } catch (_: InterruptedException) {
                    return@Thread
                } catch (e: Exception) {
                    println("[UsageStats] 落盘异常: ${e.message}")
                }
            }
        }, "cap-usage-stats-flusher")
        t.isDaemon = true
        t.start()
    }

    private fun load(database: Database) {
        if (loaded) return
        loaded = true
        runCatching {
            val raw = database.getConfig(K_STORE, "")
            if (raw.isBlank()) return@runCatching
            val obj = json.parseToJsonElement(raw).jsonObject
            obj.forEach { (key, v) ->
                val arr = runCatching { v.jsonArray }.getOrNull() ?: return@forEach
                if (arr.size < 7) return@forEach
                val st = Stat()
                st.calls = arr[0].jsonPrimitive.content.toIntOrNull() ?: 0
                st.ok = arr[1].jsonPrimitive.content.toIntOrNull() ?: 0
                st.fail = arr[2].jsonPrimitive.content.toIntOrNull() ?: 0
                st.failStreak = arr[3].jsonPrimitive.content.toIntOrNull() ?: 0
                st.emaLatencyMs = arr[4].jsonPrimitive.content.toDoubleOrNull() ?: 0.0
                st.lastOkAt = arr[5].jsonPrimitive.content.toLongOrNull() ?: 0L
                st.lastFailAt = arr[6].jsonPrimitive.content.toLongOrNull() ?: 0L
                st.lastCode = if (arr.size > 7) arr[7].jsonPrimitive.content.toIntOrNull() ?: 0 else 0
                if (arr.size > 13) {
                    st.toolCalls = arr[8].jsonPrimitive.content.toIntOrNull() ?: 0
                    st.toolOk = arr[9].jsonPrimitive.content.toIntOrNull() ?: 0
                    st.visionCalls = arr[10].jsonPrimitive.content.toIntOrNull() ?: 0
                    st.visionOk = arr[11].jsonPrimitive.content.toIntOrNull() ?: 0
                    st.emptyReply = arr[12].jsonPrimitive.content.toIntOrNull() ?: 0
                    st.truncated = arr[13].jsonPrimitive.content.toIntOrNull() ?: 0
                    st.audioCalls = 0; st.audioOk = 0; st.toolMiss = 0
                }
                if (st.calls > 0) map[key] = st
            }
            println("[UsageStats] 已加载 ${map.size} 个模型的真实调用统计")
        }.onFailure { println("[UsageStats] 加载失败: ${it.message}") }
    }

    /**
     * ★ v1.318.7 【防护层3 · 一次性自愈】清理 v1.318.7 之前「非推理端点污染」造成的假失败记录。
     *
     * 事故背景：v1.318.6 及更早，客户端轮询 /v1/usage 之类的非推理接口会被透传给全部上游，
     * 每个上游 404 都被记成「模型失败」→ healthCache.isHealthy=false、failStreak 累加到 20+。
     * 升级到 v1.318.7 后入口已拦住这类请求，但**历史脏数据还在库里**，
     * 不清理的话用户升级完仍然看到「全站模型不可用 / 点灯被切走」。
     *
     * 做法：本进程只做一次（`healDone` 门闩），把 failStreak 超阈值且健康状态可疑的记录复位。
     * 只动「失败计数」，不清成功统计与速度数据；不删任何用户数据。
     */
    @Volatile private var healDone = false

    /**
     * ★ v1.318.7 公开入口：启动时主动执行一次历史污染自愈（由 Main.kt 在服务启动后调用）。
     *
     * 为什么不在 record() 里顺手做：record() 只在有真实流量时才触发，
     * 而「升级完第一次启动」这段时间用户可能正盯着首页看全站模型不可用 —— 必须启动即修复。
     * 这里做成幂等公开方法，record() 内部也复用同一套逻辑（双保险）。
     */
    fun healOnStartup(database: Database) {
        healIfPolluted(database, 0L, "")
    }

    private fun healIfPolluted(database: Database?, providerId: Long, modelId: String) {
        if (database == null || healDone) return
        synchronized(this) {
            if (healDone) return
            if (!loaded) load(database)
            val threshold = runCatching {
                (database.getConfig("model_failover_threshold", "20").trim().toIntOrNull() ?: 20).coerceIn(1, 200)
            }.getOrDefault(20)
            // ① 复位内存里超过阈值的失败连续计数
            var healedMem = 0
            runCatching {
                map.forEach { (_, st) ->
                    if (st.failStreak >= threshold) {
                        synchronized(st) { st.failStreak = 0 }
                        healedMem++
                    }
                }
            }
            // ② 复位落库的 model_fail_streak_* 键（AdminApi 测速自动停用用的那批）
            var healedDb = 0
            runCatching {
                val keys = database.listConfigKeysLike("model_fail_streak_%")
                keys.forEach { k ->
                    val v = database.getConfig(k, "0").trim().toIntOrNull() ?: 0
                    if (v > 0) { database.setConfig(k, "0"); healedDb++ }
                }
            }
            if (healedMem > 0) dirty = true
            healDone = true
            println("[UsageStats] 自愈完成：内存失败连击复位 $healedMem 个、落库失败计数复位 $healedDb 个（阈值 $threshold，清除历史非推理端点污染）")
        }
    }

    /**
     * 记录一次真实转发结果。**必须非阻塞、绝不抛异常**（在请求主链路上调用）。
     * @param latencyMs 本次真实调用耗时（TTFT 若已知可传首字耗时，这里传总耗时）
     */
    fun record(database: Database?, providerId: Long, modelId: String, success: Boolean, latencyMs: Long, code: Int = 0) {
        runCatching {
            if (database != null && !loaded) load(database)
            healIfPolluted(database, providerId, modelId)
            val key = GatewayScheduler.routeKey(providerId, modelId)
            val st = map.computeIfAbsent(key) { Stat() }
            synchronized(st) {
                st.calls += 1
                if (success) {
                    st.ok += 1
                    st.failStreak = 0
                    st.lastOkAt = System.currentTimeMillis()
                } else {
                    st.fail += 1
                    st.failStreak += 1
                    st.lastFailAt = System.currentTimeMillis()
                }
                st.lastCode = code
                if (latencyMs > 0) {
                    st.emaLatencyMs = if (st.emaLatencyMs <= 0.0) latencyMs.toDouble()
                    else st.emaLatencyMs * 0.7 + latencyMs * 0.3
                }
            }
            dirty = true
        }
    }

    /**
     * ★ v1.314 记录「这一类需求」下的真实结果（工具/图片/语音/视频）。
     * 与 record 分开调用：record 记总账，这里记分档账，两者都失败也不影响主链路。
     */
    fun recordNeed(providerId: Long, modelId: String, tag: String, success: Boolean) {
        runCatching {
            if (tag.isBlank() || tag == "text") return@runCatching
            val st = map.computeIfAbsent(GatewayScheduler.routeKey(providerId, modelId)) { Stat() }
            synchronized(st) {
                when (tag) {
                    "tool" -> { st.toolCalls += 1; if (success) st.toolOk += 1 }
                    "vision" -> { st.visionCalls += 1; if (success) st.visionOk += 1 }
                    "audio" -> { st.audioCalls += 1; if (success) st.audioOk += 1 }
                }
            }
            dirty = true
        }
    }

    /** ★ v1.314 记录响应质量信号：空回复 / 被截断 / 带工具却没发起调用 */
    fun recordQuality(providerId: Long, modelId: String, empty: Boolean, truncated: Boolean, toolMiss: Boolean) {
        if (!empty && !truncated && !toolMiss) return
        runCatching {
            val st = map.computeIfAbsent(GatewayScheduler.routeKey(providerId, modelId)) { Stat() }
            synchronized(st) {
                if (empty) st.emptyReply += 1
                if (truncated) st.truncated += 1
                if (toolMiss) st.toolMiss += 1
            }
            dirty = true
        }
    }

    fun statOf(key: String): Stat? = map[key]

    fun statOf(providerId: Long, modelId: String): Stat? =
        map[GatewayScheduler.routeKey(providerId, modelId)]

    /** 供后台/健康接口展示（key -> 精简字段） */
    fun snapshot(): Map<String, Map<String, Any?>> = map.entries.associate { (k, s) ->
        k to mapOf(
            "calls" to s.calls,
            "ok" to s.ok,
            "fail" to s.fail,
            "failStreak" to s.failStreak,
            "successRate" to if (s.calls > 0) Math.round(s.successRate() * 1000) / 1000.0 else -1.0,
            "emaLatencyMs" to Math.round(s.emaLatencyMs * 10) / 10.0,
            "lastOkAt" to s.lastOkAt,
            "lastFailAt" to s.lastFailAt,
            "lastCode" to s.lastCode,
            "toolCalls" to s.toolCalls,
            "toolRate" to if (s.toolCalls > 0) Math.round(s.toolOk.toDouble() / s.toolCalls * 1000) / 1000.0 else -1.0,
            "visionCalls" to s.visionCalls,
            "visionRate" to if (s.visionCalls > 0) Math.round(s.visionOk.toDouble() / s.visionCalls * 1000) / 1000.0 else -1.0,
            "emptyReply" to s.emptyReply,
            "truncated" to s.truncated,
            "toolMiss" to s.toolMiss,
        )
    }

    private fun flushIfDue() {
        if (!dirty) return
        val db = dbRef ?: return
        val now = System.currentTimeMillis()
        if (now - lastFlush < FLUSH_INTERVAL_MS) return
        lastFlush = now
        dirty = false
        runCatching {
            // 只保留调用量最大的 N 个，控制配置体积
            val picked = map.entries.sortedByDescending { it.value.calls }.take(MAX_ENTRIES)
            val sb = StringBuilder("{")
            picked.forEachIndexed { i, (k, s) ->
                if (i > 0) sb.append(',')
                val esc = k.replace("\\", "\\\\").replace("\"", "\\\"")
                sb.append('"').append(esc).append("\":[")
                    .append(s.calls).append(',').append(s.ok).append(',').append(s.fail).append(',')
                    .append(s.failStreak).append(',').append(Math.round(s.emaLatencyMs * 10) / 10.0).append(',')
                    .append(s.lastOkAt).append(',').append(s.lastFailAt).append(',').append(s.lastCode)
                    .append(',').append(s.toolCalls).append(',').append(s.toolOk)
                    .append(',').append(s.visionCalls).append(',').append(s.visionOk)
                    .append(',').append(s.emptyReply).append(',').append(s.truncated)
                    .append(']')
            }
            sb.append('}')
            db.setConfig(K_STORE, sb.toString())
        }.onFailure {
            dirty = true
            println("[UsageStats] 写入失败: ${it.message}")
        }
    }

    /** 手动清空（后台按钮用） */
    fun reset() {
        map.clear()
        dirty = true
        runCatching { dbRef?.setConfig(K_STORE, "{}") }
    }
}
