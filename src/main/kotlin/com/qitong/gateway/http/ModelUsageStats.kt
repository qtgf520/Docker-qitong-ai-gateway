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

        fun successRate(): Double = if (calls <= 0) -1.0 else ok.toDouble() / calls
        fun copyOf(): Stat = Stat().also {
            it.calls = calls; it.ok = ok; it.fail = fail; it.failStreak = failStreak
            it.emaLatencyMs = emaLatencyMs; it.lastOkAt = lastOkAt; it.lastFailAt = lastFailAt
            it.lastCode = lastCode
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
                if (st.calls > 0) map[key] = st
            }
            println("[UsageStats] 已加载 ${map.size} 个模型的真实调用统计")
        }.onFailure { println("[UsageStats] 加载失败: ${it.message}") }
    }

    /**
     * 记录一次真实转发结果。**必须非阻塞、绝不抛异常**（在请求主链路上调用）。
     * @param latencyMs 本次真实调用耗时（TTFT 若已知可传首字耗时，这里传总耗时）
     */
    fun record(database: Database?, providerId: Long, modelId: String, success: Boolean, latencyMs: Long, code: Int = 0) {
        runCatching {
            if (database != null && !loaded) load(database)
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
