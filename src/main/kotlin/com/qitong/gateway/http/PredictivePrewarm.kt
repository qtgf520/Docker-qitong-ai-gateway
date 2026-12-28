package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import com.qitong.gateway.model.AiModel
import com.qitong.gateway.model.Provider
import com.qitong.gateway.network.UpstreamClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * ★ v1.172 预测式预热管理器（对齐原APP v3.18.24 PredictivePrewarmManager 的纯JVM版）
 *
 * 核心思路：qtai-sj 思考阶段（大脑请求发出时）提前记录当前模型特征，
 * 按三级策略预测下一个可能要切换的模型，并对预测目标发轻量 HEAD 请求，
 * 提前完成 TCP + TLS + HTTP/2 握手，连接放入 OkHttp 共享连接池。
 * 真正发生故障转移时，切换目标的连接已就绪 → 毫秒级完成（切换零感知）。
 *
 * 三级预测策略（对齐原APP）：
 *   ① 强制故障池中当前命中模型的下一个（池序=切换优先）
 *   ② 测速排行榜中当前模型的下一个健康模型（按延迟升序）
 *   ③ 兜底：全局最优模型（getBestModel），再兜底排序首个
 *
 * 设计约束（不破坏现有功能）：
 *   - 预热完全后台异步，不阻塞主请求（GlobalScope + Dispatchers.IO）
 *   - 轻量 HEAD 请求，5s 超时，失败静默（不抛异常、不影响主链路）
 *   - 复用 UpstreamClient 共享连接池（newBuilder 保留 connectionPool）
 *   - 已预热且有 TTL 期限（2 分钟）内不重复预热，避免浪费
 */
object PredictivePrewarm {

    /** 最近一次思考请求的上下文（用于预测下一次切换目标） */
    data class RequestContext(
        val modelId: String = "",
        val providerId: Long = 0L,
        val requestType: String = "text",   // text/vision/audio/video（当前仅记录，预测按模型走）
        val userId: Long = 0L,              // 用户池隔离：>0 用户池，<=0 全局池
        val candidates: List<String> = emptyList(),  // ★ v1.318.4 本次请求实际候选（显式模型用它预测下一个）
        val at: Long = System.currentTimeMillis(),
    )

    @Volatile
    private var lastContext: RequestContext? = null

    /** 已预热目标 key（providerId::modelId），避免重复预热 */
    @Volatile
    private var prewarmedKey: String? = null
    @Volatile
    private var prewarmedAt: Long = 0L

    /** 预热连接有效期（2 分钟，超过视为失效需重新预热） */
    private const val PREWARM_TTL = 120_000L

    /** 预热统计（供状态查询/排障，不写库） */
    @Volatile
    var prewarmCount: Int = 0          // 累计触发预热次数（成功建立连接）
    @Volatile
    var prewarmHitCount: Int = 0       // 累计命中次数（故障转移切换到已预热目标）

    // ============ 门户方法 ============

    /** 思考阶段触发：记录当前请求特征 + 后台三级预测预热（非阻塞） */
    fun notifyThinkingStarted(
        database: Database,
        modelId: String,
        providerId: Long = 0L,
        requestType: String = "text",
        userId: Long = 0L,
        candidates: List<String> = emptyList(),
    ) {
        lastContext = RequestContext(modelId, providerId, requestType, userId, candidates)
        // 后台异步预热，绝不阻塞主请求
        GlobalScope.launch(Dispatchers.IO) {
            runCatching { prewarm(database) }
        }
    }

    /** 切换完成登记：实际命中模型已切换，清空预热状态并计数 */
    fun notifySwitchCompleted(key: String) {
        if (key.isNotBlank() && prewarmedKey == key) {
            prewarmHitCount++
        }
        prewarmedKey = null
        prewarmedAt = 0L
        lastContext = null
    }

    /** 查询某目标是否已预热且未过期（供排障/展示；故障转移本身无需处理——连接已入池） */
    fun isPrewarmed(providerId: Long, modelId: String): Boolean {
        val k = "$providerId::$modelId"
        return prewarmedKey == k && System.currentTimeMillis() - prewarmedAt < PREWARM_TTL
    }

    /** 当前预热状态（对外展示用） */
    fun snapshot(): Map<String, Any?> = mapOf(
        "prewarmedKey" to (prewarmedKey ?: ""),
        "prewarmedAt" to prewarmedAt,
        "prewarmCount" to prewarmCount,
        "prewarmHitCount" to prewarmHitCount,
        // ★ v1.318.4 观测：本次请求的候选规模 + 当前模型，确认预判走的是真实候选序而非池首
        "candidatesCount" to (lastContext?.candidates?.size ?: 0),
        "contextModel" to (lastContext?.modelId ?: ""),
        "active" to (prewarmedKey != null)
    )

    // ============ 预热内部实现 ============

    /** 三级预测 + 预热（失败静默） */
    private suspend fun prewarm(database: Database) {
        val ctx = lastContext ?: return
        if (ctx.modelId.isBlank()) return
        val target = predict(database, ctx) ?: return
        val key = "${target.providerId}::${target.modelId}"
        // 已预热且未过期 → 跳过（避免每次思考都重复打 HEAD）
        if (prewarmedKey == key && System.currentTimeMillis() - prewarmedAt < PREWARM_TTL) return
        val provider = database.getProviderById(target.providerId) ?: return
        if (!provider.isEnabled) return
        // ★ v1.318.4 预热可观测：把「当前模型 → 预热目标」和候选规模打出来，
        //   排障时能一眼确认它是按本次请求真实候选序在预测，而不是在猜强制池首。
        println("[Prewarm] ${ctx.providerId}::${ctx.modelId} → 预热下一个 ${key}（候选 ${ctx.candidates.size} 个）")
        prewarmConnection(provider, target)
        prewarmedKey = key
        prewarmedAt = System.currentTimeMillis()
        prewarmCount++
    }

    /**
     * 预测策略（★ v1.318.4 学习 APP 版：请求前就预热「本次请求真正的下一个候选」）
     *
     * 优先级：
     *   ⓪ 【新增·最优先】本次请求自己的故障转移候选序（attemptModels）里，当前模型的下一个
     *      —— 这是唯一能保证「真的发生切换时，目标连接已就绪」的来源。
     *      显式选模型（不走 qtai-sj）时旧版只会看强制池/测速榜，池首还是 qtai-sj 的，
     *      于是预热的根本不是这个请求会切过去的目标，等于白预热（綦桐要求对齐 APP）。
     *   ① 强制故障池中当前命中模型的下一个（池序=切换优先）
     *   ② 测速排行榜中当前模型的下一个健康模型（按延迟升序）
     *   ③ 兜底：全局最优模型（getBestModel），再兜底排序首个
     *
     * 均要求目标模型 启用 + 健康（避免预热一个挂了/禁用的模型白费）
     */
    private fun predict(database: Database, ctx: RequestContext): AiModel? {
        val models = database.getEnabledModels().filter { it.isEnabled }
        if (models.isEmpty()) return null
        val sorted = GatewayScheduler.getSortedModels(models)
            .filter { GatewayScheduler.healthCache[GatewayScheduler.routeKey(it.providerId, it.modelId)]?.isHealthy != false }

        val curKey = "${ctx.providerId}::${ctx.modelId}"
        fun findByKey(k: String): AiModel? {
            val parts = k.split("::")
            return if (parts.size == 2) {
                sorted.firstOrNull { it.providerId.toString() == parts[0] && it.modelId == parts[1] }
            } else sorted.firstOrNull { it.modelId == k }
        }

        // ⓪ 【v1.318.4 核心】本次请求真实候选序里的下一个（跳过当前正在用的）
        val candidateNext = runCatching {
            val cands = ctx.candidates.filter { it.isNotBlank() }
            if (cands.isEmpty()) return@runCatching null
            // 当前模型在候选里的位置：优先精确 key，其次按 modelId 后缀匹配
            var curIdx = cands.indexOfFirst { it == curKey || it.endsWith("::${ctx.modelId}") }
            if (curIdx < 0) curIdx = -1
            // 从当前位置往后找第一个 != 当前模型的健康候选
            for (i in (curIdx + 1) until cands.size) {
                val k = cands[i]
                if (k == curKey || k.endsWith("::${ctx.modelId}")) continue
                findByKey(k)?.let { return@runCatching it }
            }
            // 当前模型不在候选里（例如大脑决策换过模型）：取候选首个
            cands.firstOrNull { k -> k != curKey && !k.endsWith("::${ctx.modelId}") }?.let { findByKey(it) }
        }.getOrNull()

        // ① 强制故障池下一个（用户池优先，其次全局池；池序=切换优先）
        val poolNext = runCatching {
            val poolRaw = if (ctx.userId > 0) database.getUserConfig(ctx.userId, "forced_pool_keys", "")
                else database.getConfig("forced_pool_keys", "")
            val pool = poolRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }
            if (pool.isNotEmpty()) {
                val curIdx = pool.indexOfFirst { it == curKey || it.endsWith("::${ctx.modelId}") }
                val nextKey = if (curIdx in 0 until pool.size - 1) pool[curIdx + 1] else null
                if (nextKey != null) findByKey(nextKey) else null
            } else null
        }.getOrNull()

        // ② 测速排行榜下一个（当前模型在榜上的下一个健康模型；不在榜取榜首）
        val rankNext = runCatching {
            val keys = GatewayScheduler.pipelineSortedModelKeys
            if (keys.isNotEmpty()) {
                val curIdx = keys.indexOfFirst { it == curKey || it.endsWith("::${ctx.modelId}") }
                val nextKey = if (curIdx in 0 until keys.size - 1) keys[curIdx + 1] else keys.first()
                findByKey(nextKey)
            } else null
        }.getOrNull()

        // ③ 兜底：全局最优模型 → 排序首个
        val best = GatewayScheduler.getBestModel()?.let { findByKey(it) }

        return candidateNext ?: poolNext ?: rankNext ?: best ?: sorted.firstOrNull()
    }

    /** 对预测目标发轻量 HEAD 请求：完成 TCP+TLS 握手，连接进共享池（5s 超时，失败静默） */
    private fun prewarmConnection(provider: Provider, model: AiModel) {
        runCatching {
            val base = provider.resolvedBaseUrl.trimEnd('/')
            val path = provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"
            val url = "$base$path"
            // newBuilder 保留共享 connectionPool/dispatcher，仅收紧超时（5s 快速失败不阻塞）
            val client = UpstreamClient.getClientForProvider(provider.id, model.useProxy)
                .newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            val req = okhttp3.Request.Builder()
                .url(url)
                .method("HEAD", null)
                .apply { if (!provider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${provider.apiKey}") }
                .build()
            // 只要 execute 完成（无论 2xx/4xx/5xx），TCP+TLS 握手已完成，连接归还共享池
            client.newCall(req).execute().use { }
        }
    }
}