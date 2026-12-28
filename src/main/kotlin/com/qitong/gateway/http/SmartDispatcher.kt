package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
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
 * ★ v1.313.8 能力感知改造（这一版解决的核心问题）：
 *   旧版大脑拿到的候选数据里**只有速度，没有能力**，Prompt 也只让它「优先延迟低/TPS高」。
 *   结果就是一个需要函数调用的 Agent 任务，被它切到「快但不会用工具」的模型，
 *   任务直接崩，故障转移再跳到另一个同类模型 —— 即綦桐说的「有脑子跟没脑子一样」。
 *   现在大脑必须：
 *     1. 先满足本次请求的能力需求（工具调用 / 图片 / 语音 / 视频 / 上下文），这是**硬约束**
 *     2. 再看真实调用成功率（不是合成探针，是真正转发成功过几次）
 *     3. 最后才看速度，速度不再单独决定胜负
 *   并且对大脑的输出做**程序级校验**：选中的模型若不满足能力需求，直接作废，回退确定性排序。
 *
 * 设计原则：
 *  - 默认关闭（enabled=false），不影响既有行为
 *  - 决策失败 / 超时 / 解析不中 / 校验不过 → 自动回退到原有健康缓存排序，绝不卡死请求
 *  - 决策结果缓存 20s（按「用户 + 能力需求」分别缓存，避免工具请求复用纯文本决策）
 */
object SmartDispatcher {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // 决策缓存：userId|需求签名 -> (决策模型 key, 生成时间)
    private val decisionCache = mutableMapOf<String, Pair<String, Long>>()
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
            if (userId >= 0) dropUser(userId)
            if (globalUserId >= 0) dropUser(globalUserId)
        }
    }

    private fun dropUser(userId: Long) {
        val prefix = "$userId|"
        decisionCache.keys.removeIf { it.startsWith(prefix) }
    }

    /** 全清（清空池 / 恢复自动选择时用） */
    fun invalidateAll() {
        synchronized(decisionCache) { decisionCache.clear() }
    }

    /** 清空决策缓存（配置变更时调用） */
    fun invalidate(userId: Long = -1) {
        synchronized(decisionCache) {
            if (userId < 0) decisionCache.clear() else dropUser(userId)
        }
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
     * @param candidates 可用候选模型（已按池顺序/能力/健康排序），用于提供给大脑分析
     * @param need 本次请求的能力需求（工具/图片/语音/视频/上下文）——★ v1.313.8
     */
    suspend fun decide(
        database: Database,
        userId: Long,
        candidates: List<String>,
        need: CapabilityRouter.Need = CapabilityRouter.Need(),
        currentKey: String = "",   // ★ v1.314 当前正在服务的模型（让大脑知道"现在是谁在干活"）
        poolKeys: List<String> = emptyList(),   // ★ v1.317 池序（让大脑知道用户排的优先级，不要无故违背）
        userIntent: String = "",                // ★ v1.317 用户本轮说的话（让大脑真正"读懂需求"）
    ): String? {
        if (candidates.isEmpty()) return null
        if (!isEnabled(database, userId)) return null
        val brainKey = brainModelKey(database, userId)
        if (brainKey.isBlank()) return null
        val cacheKey = "$userId|${need.tool}${need.vision}${need.audio}${need.video}|${need.estTokens / 4096}"

        // 缓存命中（必须仍是候选之一）
        synchronized(decisionCache) { decisionCache[cacheKey] }?.let { (dec, ts) ->
            if (System.currentTimeMillis() - ts < DECISION_TTL && candidates.contains(dec)) return dec
        }

        // 只有一个候选，无需大脑决策
        if (candidates.size == 1) return candidates.first()

        val brainModel = resolveModel(database, brainKey) ?: return null
        val provider = database.getProviderById(brainModel.providerId) ?: return null

        // 组装实时数据供大脑分析（★ 现在是「能力 + 真实调用 + 速度」三合一）
        val metrics = buildJsonArray {
            candidates.take(20).forEach { key ->
                val parts = key.split("::")
                val pid = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                val mid = parts.getOrNull(1) ?: key
                val h = GatewayScheduler.healthOf(pid, mid)
                val m = resolveModel(database, key)
                val stat = ModelUsageStats.statOf(pid, mid)
                val cap = if (m != null) CapabilityRouter.capOf(m, h) else null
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
                    // ★ 能力（2=实测通过 1=声明支持 0=未知）
                    put("tool", cap?.toolSrc ?: 0)
                    put("vision", cap?.visionSrc ?: 0)
                    put("audio", cap?.audioSrc ?: 0)
                    put("video", cap?.videoSrc ?: 0)
                    put("ctx", m?.contextWindow ?: 0)
                    // ★ 真实调用（0=还没被真正调用过，realRate=-1）
                    put("realCalls", stat?.calls ?: 0)
                    put("realOk", stat?.ok ?: 0)
                    put("realRate", if ((stat?.calls ?: 0) > 0) Math.round(stat!!.ok.toDouble() / stat.calls * 100) / 100.0 else -1.0)
                    put("failStreak", stat?.failStreak ?: 0)
                    put("emaLatency", Math.round((stat?.emaLatencyMs ?: 0.0) * 10) / 10.0)
                    // ★ v1.314 分档真实战绩：工具/图片各自的成功率，以及"假成功"信号
                    put("toolCalls", stat?.toolCalls ?: 0)
                    put("toolRate", if ((stat?.toolCalls ?: 0) > 0) Math.round(stat!!.toolOk.toDouble() / stat.toolCalls * 100) / 100.0 else -1.0)
                    put("visionCalls", stat?.visionCalls ?: 0)
                    put("visionRate", if ((stat?.visionCalls ?: 0) > 0) Math.round(stat!!.visionOk.toDouble() / stat.visionCalls * 100) / 100.0 else -1.0)
                    put("emptyReply", stat?.emptyReply ?: 0)
                    put("truncated", stat?.truncated ?: 0)
                    put("toolMiss", stat?.toolMiss ?: 0)
                    put("current", key == currentKey)
                    // ★ v1.317 池序位置（0=池首 = 用户最优先），-1=不在池内
                    put("poolRank", poolKeys.indexOf(key))
                    put("inPool", poolKeys.contains(key))
                })
            }
        }
        val needStr = need.describe()
        val sysPrompt = "你是AI网关的模型调度大脑。你必须在满足本次请求所需能力的前提下，选出【当前最适合立即使用】的一个模型。\n" +
            "硬规则：\n" +
            "1) 若请求需要“工具调用/function calling”，只能选 tool=2 或 tool=1 的候选；tool=0 的一律不能选。\n" +
            "2) 若请求需要“图片/语音/视频”，对应 vision/audio/video 必须 ≥1，否则不能选。\n" +
            "3) 若请求估算上下文超过候选的 ctx，不能选。\n" +
            "4) 稳定性优先，禁止为速度换人：若候选里标了 current=true 的模型健康、满足能力、failStreak=0，且它的 realRate≥0.7（有 toolRate 时还要求 toolRate≥0.7），就继续用它；只有它不满足能力、连续失败、或另一个模型 realRate 比它高 20 个百分点以上，才允许换。ttft 快几百毫秒绝不是换人的理由。\n" +
            "5) 分档战绩压过声明：toolCalls≥3 且 toolRate<0.5 的模型，工具请求一律不选（这是真被调用时掉链子的证据）；toolMiss 多的模型同理。\n" +
            "6) 参考历史不要重复踩坑：emptyReply/truncated 明显多的模型，只作为最后备选。\n" +
            "排序偏好：先满足硬规则，再看 realRate/toolRate 的真实战绩，再看 failStreak，最后才看 ttft/TPS。realRate=-1 表示还没被真实调用过，按中性看待，不要因为“没数据”就优先它。\n" +
            "7) 看懂用户本轮的话：明确要求某类能力（写代码/长文/看图/工具/闲聊）就优先选能干这事的模型；轻松寲聊不要拿重型推理模型烧。\n" +
            "8) 尊重用户排的池序：poolRank 更小且也能干时就别跳过它去选靠后的（排序是用户意图，不是建议）。\n" +
            "9) 不要瞎折腾：current=true 且无问题就继续用它；每次都换一个只会让用户觉得不稳。\n" +
            "只能从给定候选中选择。key 必须**原样照抄**候选数组里的 \"key\" 字段（形如 \"7::gpt-4o\"），不要只写模型名、不要加引号外的内容。\n" +
            "严格只输出 JSON：{\"key\":\"providerId::modelId\",\"why\":\"不超过12字的中文理由\"}，不要输出任何解释。"
        // ★ v1.317 把「用户原话 + 池序 + 当前在干活的人」一起交给大脑，它才能真"理解"而不是按分数机械排序
        val intentBrief = userIntent.trim().take(400).ifBlank { "（本轮无文本预言）" }
        val poolBrief = if (poolKeys.isEmpty()) "（未配池）"
            else poolKeys.take(15).mapIndexed { i, k -> "#${i + 1} $k${if (k == currentKey) " <-当前在用" else ""}" }.joinToString("；")
        val currentBrief = currentKey.ifBlank { "（还没有人在干活）" }
        val userPrompt = "【用户本轮说的话】\n" + intentBrief +
            "\n\n【用户排的池序（越前越优先，无故不要违背）】\n" + poolBrief +
            "\n\n【当前在干活的模型】\n" + currentBrief +
            "\n\n【本次请求需求】\n$needStr" +
            "\n\n【候选实时数据（JSON 数组）】\n$metrics"

        val payload = buildJsonObject {
            put("model", brainModel.modelId)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", JsonPrimitive("system")); put("content", JsonPrimitive(sysPrompt)) })
                add(buildJsonObject { put("role", JsonPrimitive("user")); put("content", JsonPrimitive(userPrompt)) })
            })
            put("temperature", JsonPrimitive(0.1))
            put("max_tokens", JsonPrimitive(160))
            put("stream", JsonPrimitive(false))
        }.toString()

        val base = provider.resolvedBaseUrl.trimEnd('/')
        val path = provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"
        val url = "$base$path"
        // ★ v1.318.9 统一走 KeyPoolManager：轮转 + 冷却感知（旧版随机挑 key，可能连撞同一把限流中的 key，
        //   表现为「调度大脑时不时不工作 → qtai-sj 决策失败回退」）。池空/未启用自动退化为主 key。
        val apiKey = runCatching {
            KeyPoolManager.candidates(provider.id, provider.apiKey, provider.keyPoolEnabled, provider.keyPool).firstOrNull()
        }.getOrNull() ?: provider.apiKey

        return withContext(Dispatchers.IO) {
            try {
                val client = com.qitong.gateway.network.UpstreamClient.getClientForProvider(provider.id, brainModel.useProxy)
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
                    val chosen = extractKey(content)?.let { normalizeChosen(it, candidates) } ?: return@withContext null
                    // 1) 必须在候选中
                    if (!candidates.contains(chosen)) {
                        println("[SmartDispatch] 大脑选了候选外的 $chosen，作废")
                        return@withContext null
                    }
                    // 2) ★ v1.313.8 能力校验：选中的模型必须真的满足本次需求，否则作废
                    if (need.needsCapability) {
                        val chosenModel = resolveModel(database, chosen)
                        if (chosenModel == null || !CapabilityRouter.satisfies(chosenModel, need)) {
                            println("[SmartDispatch] 大脑选了不满足需求($needStr)的 $chosen，作废回退确定性排序")
                            return@withContext null
                        }
                    }
                    synchronized(decisionCache) { decisionCache[cacheKey] = chosen to System.currentTimeMillis() }
                    chosen
                }
            } catch (_: Exception) { null }
        }
    }

    /** 从模型回复里提取 providerId::modelId */
    /**
     * ★ v1.313.10 大脑输出归一化。
     * 为什么需要：小模型当大脑时经常只回模型名（"deepseek-flash"）而不是完整 key（"2::deepseek-flash"），
     * 原实现直接判"候选外"作废 → 白烧一轮 LLM 还退化成确定性排序。这里把裸模型名按候选项后缀反查，
     * 唯一命中就补全成完整 key；若同名多服务商（有歧义）则不猜，照原样返回让校验作废。
     */
    private fun normalizeChosen(raw: String, candidates: List<String>): String {
        val k = raw.trim().trim('"', '\'', '`', ' ')
        if (k.isBlank()) return k
        if (k in candidates) return k
        // 已带 providerId 前缀但格式不对（空格/大小写等）→ 按 routeKey 直接比对不猜
        val suffix = k.substringAfter("::", k)
        val byName = candidates.filter { it.substringAfter("::", it) == suffix }
        if (byName.size == 1) {
            if (byName[0] != k) println("[SmartDispatch] 大脑输出归一化：$k → ${byName[0]}")
            return byName[0]
        }
        return k
    }

    private fun extractKey(text: String): String? {
        // 0) 全角引号先归一（小模型常把 “key” 写成中文引号，导致 JSON 解析失败）
        val cleaned = text.replace('“', '"').replace('”', '"').replace('‘', '"').replace('’', '"')
        // 1) 严格 JSON
        runCatching {
            val s = cleaned.substringAfter("{", "").substringBeforeLast("}", "")
            val obj = json.parseToJsonElement("{$s}").jsonObject
            val k = obj["key"]?.jsonPrimitive?.content
            if (!k.isNullOrBlank()) return k.trim()
        }
        // 2) 正则只取 "key" 的**值**（★ v1.313.11：旧实现直接扫裸标识符，会把字段名 "key" 当成模型名，
        //    表现为日志「大脑选了候选外的 key，作废」—— 白白烧掉一轮 LLM）
        Regex("\"key\"\\s*:\\s*\"([^\"]+)\"").find(cleaned)?.groupValues?.getOrNull(1)
            ?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        // 3) 形如 7::gpt-4o 的完整 key
        Regex("[0-9]+::[A-Za-z0-9._/\\-]+").find(cleaned)?.value?.let { return it.trim() }
        // 4) 裸模型名兜底：跳过 JSON 字段名/说明词，避免再把 "key"/"why" 当模型
        val reserved = setOf("key", "why", "model", "reason", "json", "null", "true", "false")
        return Regex("[A-Za-z0-9._/\\-]{2,}").findAll(cleaned).map { it.value }
            .firstOrNull { it.lowercase() !in reserved }?.trim()
    }

    private fun resolveModel(database: Database, key: String): com.qitong.gateway.model.AiModel? {
        val models = database.getModels()
        val parts = key.split("::")
        return if (parts.size == 2) {
            val pid = parts[0].toLongOrNull() ?: -1
            models.firstOrNull { it.providerId == pid && it.modelId == parts[1] }
        } else models.firstOrNull { it.modelId == key }
    }
}
