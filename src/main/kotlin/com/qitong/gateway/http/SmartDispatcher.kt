package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaTypeOrNull

/**
 * ★ v1.299 智能调度大脑（qtai-sj 专属「会说话」的调度员）
 *
 * 作用：可由用户/管理员「绑定一个大模型」作为调度大脑。开启后由该大模型根据
 *   实时测速数据（TTFT/TPS/健康/冷却/失败次数）分析，自主决定
 *   强制池里应该实时切到哪个模型——也就是 qtai-sj 的一个独立决策大脑。
 *
 * 设计原则：
 *  - 默认关闭（enabled=false），不影响既有行为
 *  - 决策失败 / 超时 / 解析不中 → 自动回退到原有健康缓存排序，绝不卡死请求
 *  - 决策结果缓存 20s，避免每条消息都打一次大模型（省 token、降延迟）
 *  - 只做「选哪个模型」，不改变故障转移安全网（失败仍走池内循环）
 */
object SmartDispatcher {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // 决策缓存：userId(0=全局) -> (决策模型 key, 生成时间)
    private val decisionCache = mutableMapOf<Long, Pair<String, Long>>()
    private const val DECISION_TTL = 20_000L

    /**
     * ★ v1.310 点灯时清决策缓存。
     *
     * 背景：点灯后 20 秒内，decisionCache 里旧的决策会把刚点的灯直接盖回去，
     * 表现为「点了灯，前 20 秒还是老模型在答」。
     *
     * @param userId  用户级缓存键（点灯用户）；0 表示全局
     * @param globalUserId 传 0 表示同时清全局（管理员点灯=全站语义时用）
     */
    fun invalidate(userId: Long, globalUserId: Long = -1L) {
        synchronized(decisionCache) {
            if (userId >= 0) decisionCache.remove(userId)
            if (globalUserId >= 0) decisionCache.remove(globalUserId)
        }
    }

    /** 全清（清空池 / 恢复自动选择时用） */
    fun invalidateAll() {
        synchronized(decisionCache) { decisionCache.clear() }
    }

    /** 配置是否开启（按用户；用户未配则看全局） */
    fun isEnabled(database: Database, userId: Long): Boolean {
        val userCfg = if (userId > 0) database.getUserConfig(userId, "smart_dispatch_enabled", "") else ""
        if (userCfg.isNotBlank()) return userCfg == "true"
        return database.getConfig("smart_dispatch_enabled", "false") == "true"
    }

    /** 绑定的调度大脑模型 key（providerId::modelId），按用户优先，回退全局 */
    fun brainModelKey(database: Database, userId: Long): String {
        if (userId > 0) {
            val u = database.getUserConfig(userId, "smart_dispatch_brain", "")
            if (u.isNotBlank()) return u
        }
        return database.getConfig("smart_dispatch_brain", "")
    }

    /**
     * 智能决策：返回应实时切到的模型 key（providerId::modelId）。失败返回 null（调用方走原有兜底）。
     * @param candidates 可用候选模型（已按池顺序/健康排序），用于提供给大脑分析
     */
    suspend fun decide(database: Database, userId: Long, candidates: List<String>): String? {
        if (candidates.isEmpty()) return null
        if (!isEnabled(database, userId)) return null
        val brainKey = brainModelKey(database, userId)
        if (brainKey.isBlank()) return null
        val cacheKey = if (userId > 0) userId else 0L

        // 缓存命中
        decisionCache[cacheKey]?.let { (dec, ts) ->
            if (System.currentTimeMillis() - ts < DECISION_TTL && candidates.contains(dec)) return dec
        }

        // 只有一个候选，无需大脑决策
        if (candidates.size == 1) return candidates.first()

        val brainModel = resolveModel(database, brainKey) ?: return null
        val provider = database.getProviderById(brainModel.providerId) ?: return null

        // 组装实时数据供大脑分析
        val metrics = buildJsonArray {
            candidates.take(20).forEach { key ->
                val parts = key.split("::")
                val pid = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                val mid = parts.getOrNull(1) ?: key
                val h = GatewayScheduler.healthOf(pid, mid)
                add(buildJsonObject {
                    put("key", key)
                    put("model", mid)
                    put("healthy", h?.isHealthy ?: true)
                    put("ttftMs", h?.ttftMs ?: -1)
                    put("tps", h?.tps ?: 0.0)
                    put("totalMs", h?.totalMs ?: -1)
                    put("channels", h?.channelCount ?: 0)
                    put("failReason", h?.failReason ?: "")
                    put("cooling", GatewayScheduler.isCoolingDown(mid, pid))
                })
            }
        }
        val sysPrompt = "你是AI网关的模型调度大脑。请根据候选模型的实时性能数据，选出【当前最适合立即使用】的一个模型。" +
            "优先：健康且未冷却 > 延迟低/TPS高 > 通道多。只能从给定候选中选择。" +
            "严格只输出 JSON：{\"key\":\"providerId::modelId\"}，不要输出任何解释。"
        val userPrompt = "候选实时数据：\n$metrics"

        val payload = buildJsonObject {
            put("model", brainModel.modelId)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", JsonPrimitive("system")); put("content", JsonPrimitive(sysPrompt)) })
                add(buildJsonObject { put("role", JsonPrimitive("user")); put("content", JsonPrimitive(userPrompt)) })
            })
            put("temperature", JsonPrimitive(0.1))
            put("max_tokens", JsonPrimitive(120))
            put("stream", JsonPrimitive(false))
        }.toString()

        val base = provider.resolvedBaseUrl.trimEnd('/')
        val path = provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"
        val url = "$base$path"
        val apiKeyPool = provider.keyPool.split(",", "\n").map { it.trim() }.filter { it.isNotBlank() }
        val apiKey = if (provider.keyPoolEnabled && apiKeyPool.isNotEmpty())
            apiKeyPool[(Math.random() * apiKeyPool.size).toInt().coerceIn(0, apiKeyPool.size - 1)]
        else provider.apiKey

        return withContext(Dispatchers.IO) {
            try {
                val client = com.qitong.gateway.network.UpstreamClient.getClient(useProxy = brainModel.useProxy)
                    .newBuilder()
                    .connectTimeout(6, TimeUnit.SECONDS)
                    .readTimeout(12, TimeUnit.SECONDS)
                    .callTimeout(15, TimeUnit.SECONDS)
                    .build()
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull()!!, payload))
                    .apply { if (!apiKey.isNullOrBlank()) header("Authorization", "Bearer $apiKey") }
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val body = resp.body?.string() ?: return@withContext null
                    val content = runCatching {
                        json.parseToJsonElement(body).jsonObject["choices"]!!.jsonArray[0]
                            .jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
                    }.getOrNull() ?: return@withContext null
                    val chosen = extractKey(content) ?: return@withContext null
                    // 必须在候选中
                    if (!candidates.contains(chosen)) return@withContext null
                    decisionCache[cacheKey] = chosen to System.currentTimeMillis()
                    chosen
                }
            } catch (_: Exception) { null }
        }
    }

    /** 从模型回复里提取 providerId::modelId */
    private fun extractKey(text: String): String? {
        // 先尝试 JSON
        runCatching {
            val s = text.substringAfter("{", "").substringBeforeLast("}", "")
            val obj = json.parseToJsonElement("{$s}").jsonObject
            val k = obj["key"]?.jsonPrimitive?.content
            if (!k.isNullOrBlank()) return k.trim()
        }
        // 退化：正则匹配 x::y 或裸 modelId
        val m = Regex("([0-9]+::)?[A-Za-z0-9._/\\-]+").find(text.trim())
        return m?.value?.trim()
    }

    private fun resolveModel(database: Database, key: String): com.qitong.gateway.model.AiModel? {
        val models = database.getModels()
        val parts = key.split("::")
        return if (parts.size == 2) {
            val pid = parts[0].toLongOrNull() ?: -1
            models.firstOrNull { it.providerId == pid && it.modelId == parts[1] }
        } else models.firstOrNull { it.modelId == key }
    }

    /** 清空决策缓存（配置变更时调用） */
    fun invalidate(userId: Long = -1) {
        if (userId < 0) decisionCache.clear() else decisionCache.remove(userId)
    }
}
