package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import com.qitong.gateway.model.AiModel
import com.qitong.gateway.model.Provider
import com.qitong.gateway.model.TokenUsage
import com.qitong.gateway.model.User
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.request.receive
import io.ktor.util.AttributeKey
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 网关核心代理转发 —— 对齐原APP GatewayService.kt
 * 完整支持：OpenAI / Claude / Gemini 格式 + 通用代理 + 流式SSE + 故障转移 + qtai-sj + 参数修正 + 用量统计
 */
class GatewayProxy(private val database: Database) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val DEFAULT_CT = "application/json".toMediaType()
    // ★ v1.265 最近一次上游尝试的真实 HTTP 状态码（forwardToUpstream 写、故障转移读，用于失败分类冷却）
    // ★ v1.318.12 【单选返回空白 · 缺陷B】这也是并发污染源：它是类级 @Volatile 字段，
    //   同一个 GatewayProxy 实例服务所有请求 —— 请求 A 撞 429 写进字段，请求 B（别的模型）
    //   在重试判定时读到 429，误以为自己也被限流 → 白等 1.5s+3s 重试 + 计一次错误冷却。
    //   现在改为「按请求传递」：每次尝试建一个 AttemptOutcome，全程只读写自己的那份。
    private class AttemptOutcome {
        @Volatile var code: Int = 0
    }

    // ★ v92 响应缓存（非流式 chat 精确缓存：同 model + 同 messages 短时间命中直接返回；受 gateway_config.response_cache 开关控制）
    private fun cacheEnabled(): Boolean = database.getConfig("response_cache", "true").toBoolean()

    // ============ 密钥校验 ============

    /** 校验请求API密钥（requireKey关闭时全放行；本地请求无 key 时免密钥，但带 key 仍按 key 解析属主） */
    fun validateApiKey(call: ApplicationCall, remoteIp: String): Boolean {
        val authHeader = call.request.headers["Authorization"]
        val apiKey = authHeader?.removePrefix("Bearer ")?.trim().orEmpty()
        // v1.279 修复：本地/内网请求带合法 key 时也要解析属主，否则余额类接口始终拿到空壳（ownerId=0）
        if (apiKey.isNotBlank()) {
            val entry = database.validateApiKey(apiKey)
            if (entry != null) {
                call.attributes.put(ApiKeyEntryKey, entry.key)
                call.attributes.put(ApiKeyLabelKey, entry.label)
                call.attributes.put(ApiKeyOwnerKey, entry.ownerId)
                // ★ v1.318.23 标记「有 key 但 key 无属主」= 系统共享密钥（如 群友接入-user权限）
                call.attributes.put(ApiKeyNoOwnerKey, entry.ownerId <= 0L)
                return true
            }
        }
        val requireKey = database.getConfig("require_api_key", "true").toBoolean()
        if (!requireKey) return true
        if (isLocalRequest(remoteIp)) return true
        return false
    }

    private fun isLocalRequest(ip: String): Boolean {
        return ip == "localhost" || ip == "127.0.0.1" || ip == "::1" || ip == "0.0.0.0" ||
            ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.16.") ||
            ip.startsWith("172.17.") || ip.startsWith("172.18.") || ip.startsWith("172.19.") ||
            ip.startsWith("172.2") || ip.startsWith("172.3")
    }

    // ============ 模型选择 ============

    /** ★ v97 智能路由分档：根据消息内容判复杂程度 → 简单走便宜快模型，复杂走强模型 */
    private fun messageComplexity(msg: String): Int {
        if (msg.isBlank()) return 0
        // 复杂任务关键词（含命令/多步/分析/代码/生成等）
        val complexKeywords = listOf(
            "帮我", "执行", "运行", "创建", "生成", "分析", "对比", "写一", "写个", "代码", "脚本",
            "部署", "配置", "安装", "修复", "调试", "总结", "规划", "设计", "翻译", "解释一下", "怎么",
            "体检", "终端", "工作流", "技能", "任务", "监控", "报告", "计算", "推理"
        )
        val hit = complexKeywords.count { msg.contains(it, true) }
        // 消息长度分档
        val lenScore = when {
            msg.length >= 300 -> 3
            msg.length >= 100 -> 2
            msg.length >= 40 -> 1
            else -> 0
        }
        return hit + lenScore
    }

    /** 判断模型是否"轻快模型"（便宜/快速） */
    private fun isLightModel(modelId: String): Boolean {
        val id = modelId.lowercase()
        return id.contains("mini") || id.contains("flash") || id.contains("lite") || id.contains("turbo") ||
            id.contains("fast") || id.contains("small") || id.contains("nano") || id.contains("1.5") ||
            id.contains("8b") || id.contains("7b") || id.contains("3b") || id.contains("1b")
    }

    /** 判断模型是否"强模型"（高性能/大参数） */
    private fun isStrongModel(modelId: String): Boolean {
        val id = modelId.lowercase()
        return id.contains("pro") || id.contains("max") || id.contains("plus") || id.contains("sonnet") ||
            id.contains("opus") || id.contains("reasoning") || id.contains("thinking") || id.contains("think") ||
            id.contains("vision") || id.contains("2.5") || id.contains("4o") || id.contains("v4") || id.contains("gpt-4") ||
            id.contains("deepseek-r1") || id.contains("deepseek-v3") || id.contains("claude-3") || id.contains("claude-4") ||
            id.contains("gemini-2") || id.contains("gemini-3") || id.contains("qwen-max") || id.contains("qwen2.5")
    }

    /** 解析请求模型：qtai-sj → 大脑绑定(专用配置) / 用户活跃模型 / 用户强制池首位 / 全局活跃 / 全局池首位 / 健康缓存最优 / ★v97 智能路由
     *  ★ v1.318.8 对齐 APP 版语义：qtai-sj 只认「点灯值（active）」，brain 不参与模型解析（仅作决策大脑）。
     *  优先级：用户级 active → 用户池首 → 全局 active → 全局池首 → 用户 brain 绑定 → 智能路由兜底
     *  证据：APP GatewayService.kt 7 处 `if (modelId=="qtai-sj") modelId = activeNodeName`，无 brain 参与。
     */
    fun resolveModelId(requested: String, models: List<AiModel>, userId: Long = 0L, userMessage: String = ""): String {
        if (requested != "qtai-sj") return requested
        // ★ v1.318.8 【修复：点灯不生效 · 对齐 APP 版】旧实现把 qtai_brain 排在最高优先级（①），
        //   导致「只要配了大脑绑定，用户点灯就永远被覆盖」——用户点 A，实际永远跑 B，
        //   体感就是「点灯没用 / 灯不跟随」。
        //
        //   APP 版权威语义（GatewayService.kt 第 763/784/807/865/887/928/950 行，7 处完全一致）：
        //       if (modelId=="qtai-sj") { val active = activeNodeName; if(active.isNotBlank()) modelId = active }
        //   —— qtai-sj 只认「点灯值 activeNodeName」，brain 完全不参与模型解析。
        //   APP 的 getQtaiSjBrain() 仅用于「机器人硬指令/群聊」那条独立分支（1795 行起），
        //   与 AI 对话转发不是同一条链路。所以这里必须与 APP 保持一致：
        //     qtai-sj → 用户级 active（点灯）→ 用户池首 → 全局 active → 全局池首 → 智能路由
        //   大脑绑定只作为「智能调度大脑决策者」使用（SmartDispatcher 内部读），不再抢模型解析权。
        //
        // ② 用户级活跃模型（点灯/强制选择后写入，key属主独立）——用户明确指定，最高优先
        if (userId > 0) {
            val userActive = database.getUserConfig(userId, "active_model_key", "")
            if (userActive.isNotBlank()) return userActive.substringAfter("::", userActive)
            // ③ 用户池首位
            val userPool = database.getUserConfig(userId, "forced_pool_keys", "")
            if (userPool.isNotBlank()) return userPool.split(",").first().trim().substringAfter("::", userPool.split(",").first().trim())
        }
        // ④ 全局活跃模型
        val active = database.getConfig("active_model_key", "")
        if (active.isNotBlank()) return active.substringAfter("::", active)
        // ⑤ 全局强制池首位
        val globalPool = database.getConfig("forced_pool_keys", "")
        if (globalPool.isNotBlank()) return globalPool.split(",").first().trim().substringAfter("::", globalPool.split(",").first().trim())
        // ⑥ 都没有 → 智能路由（有人绑定了大脑但不该干预点灯；只有真没点灯时才轮到它）
        if (userId > 0) {
            val brain = database.getUserConfig(userId, "qtai_brain", "")
            if (brain.isNotBlank()) {
                println("[Gateway] 未点灯，回退到用户大脑绑定 $brain 解析 qtai-sj")
                return brain.substringAfter("::", brain)
            }
        }

        // ★ v97 智能路由（RouteLLM 思路落地）：无用户指定时按消息复杂度自动选模型
        val complexity = messageComplexity(userMessage)
        val enabledHealthy = models.filter { it.isEnabled }
            .mapNotNull { m -> GatewayScheduler.healthCache[GatewayScheduler.routeKey(m.providerId, m.modelId)]?.let { h -> m to h } }
            .filter { it.second.isHealthy }
            .map { it.first }

        if (enabledHealthy.isNotEmpty()) {
            // 简单/中等问题（0-1）：优先轻快模型（便宜快速）——按延迟排序挑轻模型
            if (complexity <= 1) {
                val light = enabledHealthy.filter { isLightModel(it.modelId) }
                    .sortedBy { GatewayScheduler.healthCache[GatewayScheduler.routeKey(it.providerId, it.modelId)]?.latencyMs ?: Long.MAX_VALUE }
                if (light.isNotEmpty()) return light.first().modelId
                // 无轻模型 → 用健康最低延迟
                val fastest = enabledHealthy.sortedBy { GatewayScheduler.healthCache[GatewayScheduler.routeKey(it.providerId, it.modelId)]?.latencyMs ?: Long.MAX_VALUE }
                return fastest.first().modelId
            }
            // 复杂任务（2+）：优先强模型（高性能）——按上下文/延迟综合挑强模型
            if (complexity >= 2) {
                val strong = enabledHealthy.filter { isStrongModel(it.modelId) }
                    .sortedByDescending { it.contextWindow }
                    .sortedBy { GatewayScheduler.healthCache[GatewayScheduler.routeKey(it.providerId, it.modelId)]?.latencyMs ?: Long.MAX_VALUE }
                if (strong.isNotEmpty()) return strong.first().modelId
                // 无强模型 → 用上下文最大的健康模型
                val biggest = enabledHealthy.sortedByDescending { it.contextWindow }
                return biggest.first().modelId
            }
        }

        // 兜底：健康缓存最优 / 排序第一
        val best = GatewayScheduler.getBestModel()
        if (best != null) return best.substringAfter("::", best)
        val sorted = GatewayScheduler.getSortedModels(models)
        return sorted.firstOrNull()?.modelId ?: "qtai-sj"
    }

    /** ★ v1.166 检测请求模态：按 path + body 内容识别
     *  ★ 修复：图片生成(images接口)、视频生成(videos接口)、语音合成(audio/speech)、
     *    嵌入(embeddings) 请求体没有 messages，旧版只扫 messages → 模态恒空 → 静态路由永不触发。
     *    现按 path 识别这些接口；chat/completions 无多模态内容默认 text */
    private fun detectModality(body: kotlinx.serialization.json.JsonObject, path: String = ""): String {
        val p = path.lowercase()
        if (p.contains("images")) return "vision"
        if (p.contains("videos") || p.contains("video")) return "video"
        if (p.contains("audio/speech") || p.contains("speech")) return "output"
        if (p.contains("embeddings") || p.contains("rerank") || p.contains("moderations")) return "input"
        try {
            val msgs = body["messages"]?.jsonArray ?: return "text"
            for (msg in msgs) {
                val content = msg.jsonObject["content"] ?: continue
                val s = content.jsonPrimitive?.content ?: ""
                if (s.contains("data:image/", true) || s.contains("image_url", true)) return "vision"
                if (s.contains("data:audio/", true) || s.contains("input_audio", true)) return "audio"
                if (s.contains("data:video/", true) || s.contains("video_url", true)) return "video"
                val arr = content.jsonArray ?: continue
                for (item in arr) {
                    val obj = item.jsonObject
                    val type = obj["type"]?.jsonPrimitive?.content ?: ""
                    if (type == "image_url") return "vision"
                    if (type == "input_audio") return "audio"
                    if (type == "video_url") return "video"
                    val text = obj["text"]?.jsonPrimitive?.content ?: ""
                    if (text.contains("data:image/", true)) return "vision"
                    if (text.contains("data:audio/", true)) return "audio"
                    if (text.contains("data:video/", true)) return "video"
                }
            }
        } catch (_: Exception) {}
        return "text"
    }

    /** ★ v1.166 模态路由配置：管理员在网关设置里给 文本/图片/语音/视频/输入/输出 指定模型，命中直接转发（不故障转移）
     *  返回 "providerId::modelId" 或 modelId；空 = 未配置/自动 */
    fun modalityRouteModel(modality: String, modelId: String): String? {
        if (modality.isBlank()) return null
        val key = "modality_route_" + when (modality) {
            "vision" -> "vision"
            "audio" -> "audio"
            "video" -> "video"
            "text" -> "text"
            "input" -> "input"
            "output" -> "output"
            else -> return null
        }
        val conf = database.getConfig(key, "").trim()
        if (conf.isBlank() || conf == "auto" || conf == "qtai-sj") return null
        return conf
    }

    /** 构建故障转移尝试列表（对齐原APP：qtai-sj 走强制池顺序；具体模型=请求模型置首+池其余按序作候选）
     *  ★ v1.160 修复 v1.160 把强制池错误接管到所有请求：只有原始请求是 qtai-sj 才整体走强制池；
     *    具体模型请求 → 请求模型置首 + 池其余按序作候选（APP 版 1817 行语义），无池时测速排行兜底 */
    /**
     * ★ v1.313.8 取该作用域的强制池 key（与 buildAttemptModels 同源规则：用户池优先，qtai-sj 回退全局池）。
     * 只用于把「智能调度大脑」的候选收窄到用户自己配的池子，不参与实际转发排序。
     */
    private fun forcedPoolKeysOf(userId: Long, isQtaiSj: Boolean): List<String> {
        fun split(s: String) = s.split(",").map { it.trim() }.filter { it.isNotBlank() }
        if (userId <= 0) return split(database.getConfig("forced_pool_keys", ""))
        val userPool = split(database.getUserConfig(userId, "forced_pool_keys", ""))
        if (userPool.isNotEmpty()) return userPool
        return if (isQtaiSj) split(database.getConfig("forced_pool_keys", "")) else emptyList()
    }

    fun buildAttemptModels(
        models: List<AiModel>,
        modelId: String,
        providerId: Long? = null,
        userId: Long = 0L,
        modality: String = "",   // ★ v1.123 多模态：vision/audio/video，空=纯文本
        isQtaiSj: Boolean = false, // ★ v1.160 原始请求是否为 qtai-sj（决定是否整体走强制池）
        need: CapabilityRouter.Need = CapabilityRouter.Need() // ★ v1.313.8 能力需求（工具/图片/语音/视频/上下文）
    ): List<AiModel> {
        // ★ v1.166 模态路由：管理员指定了该模态的模型 → 直接只用它（不走故障转移，保证转发的模型就是用户配的）
        val routed = modalityRouteModel(modality, modelId)
        if (routed != null && routed.isNotBlank()) {
            val rparts = routed.split("::")
            val matched = if (rparts.size == 2) {
                models.filter { it.isEnabled && it.providerId.toString() == rparts[0] && it.modelId == rparts[1] }
            } else {
                models.filter { it.isEnabled && it.modelId == routed }
            }
            if (matched.isNotEmpty()) return matched
        }
        // 强制故障池：大脑绑定/用户池/全局池三级回退
        val brainKey = if (userId > 0) database.getUserConfig(userId, "qtai_brain", "") else ""
        val forcedPoolRaw = if (userId > 0) {
            database.getUserConfig(userId, "forced_pool_keys", "")
        } else {
            database.getConfig("forced_pool_keys", "")
        }
        val forcedPool = forcedPoolRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
        // 用户有大脑绑定但池空 → 把大脑绑定作为池首项（qtai-sj 专用配置=最高优先）
        if (userId > 0 && brainKey.isNotBlank() && forcedPool.isEmpty()) {
            forcedPool.add(brainKey)
        }
        // 用户无池且全局有池 → 回退全局池（仅 qtai-sj 走；具体模型请求不接管）
        if (isQtaiSj && userId > 0 && forcedPool.isEmpty()) {
            val globalPool = database.getConfig("forced_pool_keys", "").split(",").map { it.trim() }.filter { it.isNotBlank() }
            if (globalPool.isNotEmpty()) forcedPool.addAll(globalPool)
        }
        val forcedList = forcedPool

        var available = models.filter { it.isEnabled }
        // ★ v1.296 无可用额度的用户：只保留免费模型，付费模型全过滤（避免免费模型故障转移跳到付费模型）
        //   可用额度 = 免费额度剩余 + 该模型订阅额度 + 套餐额度 + （开启扣余额且有余额）
        // ★ v1.192 免费判定对齐价格表：自定义表有记录 inputPrice<=0 → 免费；未收录才看模型单价+内置价是否<=0
        var quotaBlocked = false
        if (userId > 0) {
            val owner = database.getUserById(userId)
            if (owner != null && !runCatching { database.canUsePaidModel(owner, modelId) }.getOrDefault(true)) {
                quotaBlocked = true
                val priceMap = runCatching {
                    database.getAllModelPrices().associate { (it["modelId"] as? String) to ((it["inputPrice"] as? Number)?.toDouble() ?: 0.0) }
                }.getOrElse { emptyMap() }
                available = available.filter { m ->
                    val dbIn = priceMap[m.modelId]
                    if (dbIn != null) dbIn <= 0
                    else m.price <= 0 && com.qitong.gateway.http.PricingTable.priceOf(m.modelId) <= 0
                }
            }
        }

        // 池内模型解析（按序映射到 AiModel）
        val forcedModels = forcedList.mapNotNull { rk ->
            val parts = rk.split("::")
            if (parts.size == 2) {
                available.find { it.providerId.toString() == parts[0] && it.modelId == parts[1] }
            } else {
                available.find { it.modelId == rk }
            }
        }.distinctBy { it.providerId to it.modelId }

        // ★ v1.160 对齐原APP（GatewayService.kt 1798-1818）+ 綦桐明确语义：
        //   qtai-sj → 强制池整体按序（池空→当前模型+测速排行兜底）
        //   具体模型 → 请求模型置首 + 测速排行按序候选（故障切换自动切测速排行，不走强制池）
        if (isQtaiSj) {
            // ★ v1.262 池内模型必须全是已启用的（forcedModels 已按 available=isEnabled 过滤）；
            //   若池内全都停用导致空 → 自动回退"全部已启用模型按测速排行"，绝不返回空池导致全失败
            // ★ v1.287 强制池重试上限 10 次：超出后跳出强制池，追加测速排行兜底
            //   避免强制池内模型全部挂掉时无限循环卡死用户；对齐綦桐语义「强制列表重试超过10次
            //   从第一个到最后一个，超过10次可以跳出强制去找测速排行里面的」
            if (forcedModels.isNotEmpty()) {
                // ★ v1.310 点灯修复（核心）：池首不再是无条件第一。
                //   旧逻辑直接 return 池顺序，完全不看 modelId → 点灯写入的 active_model_key
                //   对 qtai-sj 完全无效，表现为「点了灯还是池首在答」。
                // ★ v1.318.8 【修复：点灯模型匹配不到就静默退化为池序】
                //   旧实现只在 forcedList（=用户配置的池字符串）里按 modelId 反查，
                //   一旦点灯模型因为「池里同名模型属于别的服务商」「点灯后池被清过」「大小写/别名差异」
                //   而匹配不上，litModel 就是 null → 直接退化成「按池序第一」→ 用户看到的就是「点了没用」。
                //   现在改为：① 直接读权威的 active_model_key 拿完整 key（providerId::modelId）；
                //             ② 在 available（全部已启用模型）里精确取，不受池内容影响；
                //             ③ 取不到才回落到旧的池内反查。
                val activeKeyRaw = runCatching {
                    if (userId > 0) {
                        val ua = com.qitong.gateway.http.ActiveModelWriter.userActive(database, userId)
                        if (ua.isNotBlank()) ua else com.qitong.gateway.http.ActiveModelWriter.globalActive(database)
                    } else com.qitong.gateway.http.ActiveModelWriter.globalActive(database)
                }.getOrDefault("")
                val litModel = runCatching {
                    // ① 权威 key 精确命中（providerId::modelId）
                    if (activeKeyRaw.contains("::")) {
                        val ap = activeKeyRaw.substringBefore("::").toLongOrNull()
                        val am = activeKeyRaw.substringAfter("::")
                        if (ap != null && am.isNotBlank()) {
                            available.find { it.providerId == ap && it.modelId == am }
                        } else null
                    } else null
                }.getOrNull()
                // ③ 回落：旧的池内反查（兼容历史数据：点灯值可能是别名/无 providerId 前缀）
                    ?: run {
                        val litKey = forcedList.firstOrNull { rk -> rk.substringAfter("::", rk) == modelId }
                            ?: forcedList.firstOrNull { rk -> rk == GatewayScheduler.routeKey(providerId ?: 0L, modelId) }
                        litKey?.let { rk ->
                            val parts = rk.split("::")
                            if (parts.size == 2) available.find { it.providerId.toString() == parts[0] && it.modelId == parts[1] }
                            else available.find { it.modelId == rk }
                        }
                    }
                if (litModel == null && activeKeyRaw.isNotBlank()) {
                    println("[Gateway] ⚠ 点灯模型 '$activeKeyRaw' 未在已启用模型中找到（可能已停用/删除）→ 退回池序")
                } else if (litModel != null) {
                    println("[Gateway] 点灯模型精确命中：${litModel.providerId}::${litModel.modelId}（置首，不受能力分层重排）")
                }
                val pool = forcedModels.take(10) // ★ v1.287 最多循环 10 次
                // 点灯模型置首；其余保持池内原序
                val poolOrdered = if (litModel != null) {
                    (listOf(litModel) + pool.filterNot {
                        it.providerId == litModel.providerId && it.modelId == litModel.modelId
                    }).distinctBy { it.providerId to it.modelId }
                } else pool
                // ★ v1.313.8 能力分层：池序仍尊重用户排布，但「这次请求要工具/图片，而池首不会」时
                //   必须先把能干的排前面，再轮到"能力未知"的 —— 否则就是綦桐说的「换了个快啥也干不了的」。
                // ★ v1.318.8 【修复：点灯被能力分层挤走】旧实现无条件 `poolCapOk + poolCapUnknown`，
                //   会把点灯模型按能力重排到后面 —— 用户点灯 A（能力未知），池里 B 声明支持工具，
                //   于是请求要工具时 B 排到了 A 前面，用户看到「点了灯还是 B 在答」。
                //   现在：点灯模型永远置首（用户明确指定 > 能力猜测），能力分层只作用于「点灯之后」的候选。
                val (poolCapOk, poolCapUnknown) = CapabilityRouter.splitByCapability(
                    if (litModel != null) poolOrdered.filterNot { it.providerId == litModel.providerId && it.modelId == litModel.modelId }
                    else poolOrdered,
                    need
                )
                val capOrdered = if (need.needsCapability) poolCapOk + poolCapUnknown else
                    (if (litModel != null) poolOrdered.filterNot { it.providerId == litModel.providerId && it.modelId == litModel.modelId } else poolOrdered)
                val poolFinal = if (litModel != null) (listOf(litModel) + capOrdered).distinctBy { it.providerId to it.modelId } else capOrdered
                val poolKeys = poolFinal.map { it.providerId to it.modelId }.toSet()
                val fallback = available
                    .filter { m -> (m.providerId to m.modelId) !in poolKeys }
                    .let { CapabilityRouter.order(it, need, database) }
                val combined = (poolFinal + fallback).distinctBy { it.providerId to it.modelId }
                val litDesc = litModel?.let { "${it.modelId}(点灯置首)" } ?: "无点灯，按池序"
                if (need.needsCapability) {
                    println("[Gateway] qtai-sj 池能力分层：能干=${poolCapOk.size} 未知=${poolCapUnknown.size} 需求=${need.describe()}")
                }
                // ★ v1.318.2 【对齐 APP 版「点灯直接切过去」】
                //   APP 的 forceModel 是直接把该模型置顶并生效，不会因为一次失败就跑到别人那里。
                //   綦桐明确：「点灯没有用，不是直接强制切换过去…APP 的切换直接切过去了」。
                //   所以：用户手动点灯的 5 分钟内，qtai-sj 只试点灯模型（严格单模），
                //   失败就如实报错让他知道这个模型挂了，而不是偷偷换一个让他以为点灯没生效。
                val manualAt = runCatching { com.qitong.gateway.http.ActiveModelWriter.manualAt(database, userId) }.getOrDefault(0L)
                val litLockMs = runCatching { database.getConfig("lit_lock_seconds", "300").trim().toLong() }.getOrDefault(300L) * 1000L
                val litLocked = manualAt > 0 && (System.currentTimeMillis() - manualAt) < litLockMs
                if (litLocked && litModel != null) {
                    println("[Gateway] 点灯保护期（${(System.currentTimeMillis() - manualAt) / 1000}s / ${litLockMs / 1000}s）：只试 ${litModel.modelId}，不自动切换")
                    return listOf(litModel)
                }
                println("[Gateway] qtai-sj 走强制池 ${poolFinal.size} 个（上限10）+ 测速排行兜底 ${fallback.size} 个 · $litDesc")
                return combined
            }
            // 池空/池内全停用：当前解析模型置首 + 测速排行兜底
            val primary = available.firstOrNull { m -> m.modelId == modelId && (providerId == null || m.providerId == providerId) }
            val others = available.filter { it.modelId != (primary?.modelId) || it.providerId != (primary?.providerId) }
            val primaryOk = primary != null && CapabilityRouter.satisfies(primary, need)
            val ranked = CapabilityRouter.order(others, need, database)
            val fallback = (if (primary == null) ranked else if (primaryOk) listOf(primary) + ranked else ranked + primary)
                .distinctBy { it.providerId to it.modelId }
            println("[Gateway] qtai-sj 池空/全停用 → 回退兜底 ${fallback.size} 个")
            return fallback
        }

        // ★ v1.315.0 【核心语义修正 · 綦桐明确要求】显式选定的模型 = 只用它：不掺强制池、不一次错就切。
        //   原话：「我直接选某模型、不选 qtai-sj，就不该走强制切换；强制切换只给每个隔离用户的 qtai-sj 用。
        //   测速列表里选的模型直接转发，错误 20 次以上再切到排行里判断好的模型。」
        //   旧实现有两个违反点：
        //     ① 下面无条件的 `if (forcedModels.isNotEmpty())` 会把强制池插到候选最前面 →「选了 DeepSeek-F 却走强制池」；
        //     ② 请求循环里 `poolExtended` 兜底无条件追加 12 个测速排行模型 →「一次错就切到别的模型」。
        //   现在：连续失败（failStreak，跨请求累计）未达阈值时，候选只有它自己。
        val primary = available.firstOrNull { m ->
            m.modelId == modelId && (providerId == null || m.providerId == providerId)
        }
        val failoverThreshold = runCatching {
            database.getConfig("model_failover_threshold", "20").trim().toInt()
        }.getOrDefault(20).coerceIn(1, 200)

        if (primary != null) {
            val streak = runCatching {
                ModelUsageStats.statOf(primary.providerId, primary.modelId)?.failStreak ?: 0
            }.getOrDefault(0)
            if (streak < failoverThreshold) {
                if (forcedModels.isNotEmpty()) {
                    println("[Gateway] 显式模型 ${primary.modelId}：忽略强制池 ${forcedModels.size} 个（池只服务 qtai-sj）")
                }
                println("[Gateway] 显式模型 ${primary.modelId} 直接转发（连续失败 $streak/$failoverThreshold，未达阈值不切换）")
                return listOf(primary)
            }
            println("[Gateway] 显式模型 ${primary.modelId} 连续失败 $streak 次 ≥ 阈值 $failoverThreshold → 允许启用测速排行兜底")
        }

        val others = available.filter { m -> m.modelId != (primary?.modelId) || m.providerId != (primary?.providerId) }
        // ★ v1.313.8 排序换成「能力感知」：能力满足度 → 健康 → 真实成功率/速度/权重综合分，
        //   并用上下文护栏剔掉明显装不下这次请求的模型。
        val healthySorted = CapabilityRouter.order(others, need, database)
            .filter { m -> GatewayScheduler.healthCache[GatewayScheduler.routeKey(m.providerId, m.modelId)]?.isHealthy == true }
        val unhealthySorted = CapabilityRouter.order(others, need, database)
            .filter { m -> GatewayScheduler.healthCache[GatewayScheduler.routeKey(m.providerId, m.modelId)]?.isHealthy != true }
        var sortedRest = (listOfNotNull(primary) + healthySorted + unhealthySorted)
            .distinctBy { it.providerId to it.modelId }
        // ★ v1.315.0 显式模型请求不再注入强制池（池只服务 qtai-sj，见上方语义说明）
        // ★ v1.123 多模态自动切换：图片/语音/视频请求，支持对应模态的模型优先
        if (modality.isNotBlank()) {
            val (mm, rr) = sortedRest.partition { m ->
                when (modality) {
                    "vision" -> m.supportsVision
                    "audio" -> m.supportsAudio
                    "video" -> m.supportsVideo
                    else -> false
                }
            }
            sortedRest = mm + rr
        }
        return sortedRest.distinctBy { it.providerId to it.modelId }
    }

    /** 保存用户活跃模型（点灯/强制切换；按key属主隔离） */
    fun setUserActiveModel(userId: Long, modelKey: String) {
        if (userId <= 0) return
        // ★ v1.310 统一写入：版本号 +1，供后台自动任务乐观锁判断
        com.qitong.gateway.http.ActiveModelWriter.setActive(database, userId, modelKey, isAdmin = false)
    }
    /** 用户强制池加入（★ v1.299 语义修正：点灯=立即切到该模型实时服务，但池内顺序保持不变）
     *  - 已在池中：只切活跃模型，不动顺序
     *  - 不在池中：追加到池尾（跟随其后，不再抢到顶部）
     *  这样故障转移顺序稳定，点灯仅是「瞬时切到该模型」 */
    fun userForceModel(userId: Long, modelKey: String): Boolean {
        if (userId <= 0) return false
        val cur = database.getUserConfig(userId, "forced_pool_keys", "")
        val list = cur.split(",").map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
        if (!list.contains(modelKey)) list.add(modelKey) // ★ 追加到尾部，不置顶
        database.setUserConfig(userId, "forced_pool_keys", list.joinToString(","))
        // ★ v1.318.6 点灯前先存一份「回滚快照」，供用户反悔一键退回（对齐 APP 的力保可退回）
        runCatching { com.qitong.gateway.http.LightRollback.save(database, userId) }
        // ★ v1.310 统一写入（含校验与版本号），失败时清掉刚加的池项避免脏数据
        val r = com.qitong.gateway.http.ActiveModelWriter.setActive(database, userId, modelKey, isAdmin = false)
        if (!r.ok) {
            // ★ v1.318.8 【修复：点灯失败静默」】旧实现只 println 就返回，调用方一律回「已强制切换到 xxx」，
            //   用户看到 toast 成功、灯却不跟随 —— 体感就是「点了没用」。现在：
            //   ① 回滚刚加进池的项，避免留下脏数据；② 返回 false 让接口如实报错。
            runCatching {
                database.setUserConfig(userId, "forced_pool_keys", cur)
                println("[userForceModel] 点灯失败已回滚池项：${r.reason}")
            }
            return false
        }
        // 点灯后清自己的大脑决策缓存
        com.qitong.gateway.http.SmartDispatcher.invalidate(userId)
        // ★ v1.318.0 用户手动点灯是明确意图：清掉待决的切换暂存，
        //   否则 20 秒窗口一到会把用户刚点的灯回滚掉（等于用户点了也没用）。
        runCatching { com.qitong.gateway.http.SwitchStaging.clear(userId) }
        // ★ v1.318.6 【点灯=强制使用，不允许旧缓存干扰】
        //   綦桐原话：「点击了灯就是强制使用这个模型，不允许原来缓存，点击强制切换并使用清理缓存，并缓存好回滚用」
        //   ① 清响应缓存：否则同样的 messages 会直接命中上一次别的模型的答案，用户看到的根本不是新模型在答
        //   ② 清「当前命中灯」：灯必须跟点灯语义一致，不能还挂着上一个模型
        //   ③ 清延迟队列：换了模型，旧模型的上下文排队没有意义
        // ★ v1.318.8 清完命中灯后立刻把该模型的「待命」写入 served 提示位，
        //   否则前端 runtimeServedKey 变空、灯会短暂灭掉（用户以为没点上）。
        runCatching { database.clearResponseCache() }
        runCatching { com.qitong.gateway.http.GatewayProxy.clearServed(userId) }
        runCatching { com.qitong.gateway.http.ContextTrimmer.clearAllQueues() }
        // ④ 点灯保护期时间戳（qtai-sj 只试它，不自动切走）
        runCatching { com.qitong.gateway.http.ActiveModelWriter.markManual(database, userId) }
        println("[userForceModel] 点灯强制生效 ${modelKey}：已清响应缓存 + 清命中灯 + 清延迟队列（可回滚）")
        return true
    }
    /** 用户强制池移除 */
    fun userUnforceModel(userId: Long, modelKey: String) {
        if (userId <= 0) return
        val cur = database.getUserConfig(userId, "forced_pool_keys", "")
        val list = cur.split(",").map { it.trim() }.filter { it.isNotBlank() && it != modelKey }
database.setUserConfig(userId, "forced_pool_keys", list.joinToString(","))
        // 若移除的是活跃模型，切到池下一个
        val active = com.qitong.gateway.http.ActiveModelWriter.userActive(database, userId)
        if (active.isNotBlank() && (active == modelKey || active.substringAfter("::", active) == modelKey.substringAfter("::", modelKey))) {
            val next = list.firstOrNull() ?: ""
            if (next.isBlank()) {
                com.qitong.gateway.http.ActiveModelWriter.clearUserActive(database, userId)
            } else {
                com.qitong.gateway.http.ActiveModelWriter.setActive(database, userId, next, isAdmin = false)
            }
            com.qitong.gateway.http.SmartDispatcher.invalidate(userId)
        }
    }

    /** ★ v1.160 强制故障池内移动（对齐原APP reorderForcedPool：序号=切换优先，越靠前越优先）
     *  userId>0 操作用户自己的池；userId<=0 操作全局池。dir=up(往前移一位)/down(往后移一位) */
    fun moveForcedModel(userId: Long, modelKey: String, dir: String): List<String> {
        val key = "forced_pool_keys"
        val raw = if (userId > 0) database.getUserConfig(userId, key, "") else database.getConfig(key, "")
        val list = raw.split(",").map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
        val idx = list.indexOf(modelKey)
        if (idx < 0) return list
        val target = if (dir == "up") idx - 1 else idx + 1
        if (target < 0 || target >= list.size) return list
        val item = list.removeAt(idx)
        list.add(target, item)
        val joined = list.joinToString(",")
        if (userId > 0) database.setUserConfig(userId, key, joined) else database.setConfig(key, joined)
        return list
    }

    // ★ v1.160 表达式计费：命中规则（模型匹配/角色匹配/时段匹配）→ 覆盖价或倍率
    fun applyPricingRule(basePrice: Double, modelId: String, role: String): Double {
        try {
            val rules = database.getPricingRules().filter { it["enabled"] == true }
            for (r in rules) {
                val mp = (r["modelPattern"] as? String ?: "").trim()
                val rl = (r["role"] as? String ?: "").trim()
                val tr = (r["timeRange"] as? String ?: "").trim()
                // 条件匹配（空=不限制）
                if (mp.isNotEmpty() && !(modelId.contains(mp, true))) continue
                if (rl.isNotEmpty() && rl != role) continue
                if (tr.isNotEmpty()) {
                    val parts = tr.split("-")
                    if (parts.size != 2) continue
                    val now = java.time.LocalTime.now()
                    val start = runCatching { java.time.LocalTime.parse(parts[0].trim()) }.getOrNull() ?: continue
                    val end = runCatching { java.time.LocalTime.parse(parts[1].trim()) }.getOrNull() ?: continue
                    val inRange = if (start <= end) !now.isBefore(start) && !now.isAfter(end) else !now.isBefore(start) || !now.isAfter(end)
                    if (!inRange) continue
                }
                // 命中：覆盖价优先，否则倍率
                val p = (r["price"] as? Number)?.toDouble() ?: -1.0
                val mul = (r["multiplier"] as? Number)?.toDouble() ?: 1.0
                return if (p > 0) p else basePrice * mul
            }
        } catch (_: Exception) {}
        return basePrice
    }

    // ============ 参数修正 ============

    /** 修正请求体 temperature/top_p/penalty/max_tokens 越界值 */
    fun sanitizeRequestBody(bodyStr: String): String {
        return try {
            var sb = bodyStr
            // ★ v1.126 兼容性：请求体剥离 safety 相关字段（传给不认识的模型会报错）
            sb = sb.replace(Regex("\\\"safety[^,}]*[,}]+"), "")
            sb = sb.replace(Regex("\\\"safetySettings\\\"\\s*:\\s*\\[[^]]*\\]\\s*,?"), "")
            sb = sb.replace(Regex("\\\"generationConfig\\\"\\s*:\\s*\\{[^}]*\\}\\s*,?"), "")
            sb = sb.replace(Regex("\\\"temperature\\\"\\s*:\\s*([\\d.]+)")) { m ->
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null && v != v.coerceIn(0.0, 1.1049)) "\\\"temperature\\\":${v.coerceIn(0.0, 1.1049)}" else m.value
            }
            sb = sb.replace(Regex("\\\"top_p\\\"\\s*:\\s*([\\d.]+)")) { m ->
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null && v != v.coerceIn(0.0, 1.0)) "\\\"top_p\\\":${v.coerceIn(0.0, 1.0)}" else m.value
            }
            sb = sb.replace(Regex("\\\"(presence_penalty|frequency_penalty)\\\"\\s*:\\s*([-\\d.]+)")) { m ->
                val v = m.groupValues[2].toDoubleOrNull()
                if (v != null && v != v.coerceIn(-2.0, 2.0)) "\\\"${m.groupValues[1]}\\\":${v.coerceIn(-2.0, 2.0)}" else m.value
            }
            // ★ v1.262 修 400「max_tokens exceeds the limit of 65536」：不同上游上限不同（agnes 65536 / 通用 128000）
            //   统一保守裁剪到 32768，兼顾长输出且不会撞任何主流上游的上限
            sb = sb.replace(Regex("\"max_tokens\"\\s*:\\s*(\\d+)")) { m ->
                val v = m.groupValues[1].toIntOrNull()
                if (v != null && v > 32768) "\"max_tokens\":32768" else m.value
            }
            sb = sb.replace(Regex("\"max_completion_tokens\"\\s*:\\s*(\\d+)")) { m ->
                val v = m.groupValues[1].toIntOrNull()
                if (v != null && v > 32768) "\"max_completion_tokens\":32768" else m.value
            }
            sb
        } catch (_: Exception) { bodyStr }
    }

    /** ★ v1.166 替换/注入请求体中的 model 字段
     *  图片生成/视频生成等接口请求体可能没有 model 字段（只有 prompt），此时注入路由模型 */
    fun replaceModelInBody(bodyStr: String, newModelId: String): String {
        return try {
            val replaced = Regex("\"model\"\\s*:\\s*\"[^\"]*\"").replace(bodyStr) { "\"model\":\"$newModelId\"" }
            if (replaced == bodyStr) {
                bodyStr.replaceFirst("{", "{\"model\":\"$newModelId\",")
            } else replaced
        } catch (_: Exception) { bodyStr }
    }

    // ============ 通用转发 ============

    /**
     * 通用代理转发：读取请求体 → 解析模型 → 故障转移尝试 → 转发上游 → 管道式流回
     * 支持流式（SSE）与非流式，支持任意 Content-Type（图片/视频/音频）
     */
    suspend fun proxyRequest(
        call: ApplicationCall,
        path: String,
        remoteIp: String
    ) {
        // 当前调用者用户ID（来自API密钥属主；本地/免密钥=0）
        val ownerId = try { call.attributes[ApiKeyOwnerKey] } catch (_: Exception) { 0L }
        // ★ v1.318.23 是否携带「无属主的系统共享密钥」（api_keys.owner_id=0，如群友接入 key）：
        //   这类 key 不能等同本地免 key 请求，模型可见范围必须收紧到「公用 + 系统模型」
        val sharedKey = runCatching { call.attributes[ApiKeyNoOwnerKey] as Boolean }.getOrDefault(false)
        // ★ v1.108 修复：API Key 标签从未赋值 → 按密钥用量统计不到。从 call attributes 读出 label
        // ★ v1.115 并发安全：改用局部变量+参数传递（原全局 volatile 在万人并发流式响应期间会被其他请求覆盖→按密钥统计串号/不同步）
        val apiKeyLabel = try { call.attributes[ApiKeyLabelKey] } catch (_: Exception) { "" }
        currentApiKeyLabel = apiKeyLabel  // 保留全局供其他读取点兼容
        // ★ v1.318.0 切换暂存窗口（20 秒）检查点：放在「下一次请求发起」这一刻。
        //   为什么放这里而不是定时器：定时器会在用户盯着页面时偷偷把灯改回去，观感是灯自己乱跳；
        //   放在请求入口，回滚永远发生在有真实流量要进来的时刻，语义就是
        //   「上一次切换在 20 秒内没有被下一轮流量验证，就撤销它」。
        val probedRollbackKey = runCatching {
            SwitchStaging.pollStale(ownerId) { fromKey ->
                // ★ v1.318.2 回滚前校验原模型健康度：两个都挂着时不要来回踢
                val parts = fromKey.split("::")
                val pid = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                val mid = parts.getOrNull(1) ?: ""
                val h = GatewayScheduler.healthOf(pid, mid)
                val cooling = GatewayScheduler.isCoolingDown(mid, pid)
                h == null || (h.isHealthy && !cooling)
            }
        }.getOrNull()
        if (!probedRollbackKey.isNullOrBlank()) {
            rememberServed(ownerId, probedRollbackKey)
            runCatching {
                database.addGatewayLog("switch", "切换未被验证 → 回滚 ${probedRollbackKey.substringAfter("::", probedRollbackKey)}（${SwitchStaging.STAGE_TIMEOUT_MS / 1000}s 内无下一次请求）")
            }
        }
        // 本轮请求开始前「正在生效」的模型 key：用于判断这一次是否会构成一次新的切换
        val keyAtRequestStart = runCatching { servedKeyOf(ownerId) }.getOrDefault("")
        val ownerUserRaw = if (ownerId > 0) database.getUserById(ownerId) else null
        // ★ v1.136 套餐到期自动降级：过期套餐视为 free
        val ownerUser: User? = if (ownerUserRaw != null && ownerUserRaw.role != "admin" && ownerUserRaw.plan != "free" && ownerUserRaw.planExpireAt > 0 && ownerUserRaw.planExpireAt < System.currentTimeMillis()) {
            try {
                database.updateUser(ownerUserRaw.copy(plan = "free", planExpireAt = 0))
                database.getUserById(ownerUserRaw.id) ?: ownerUserRaw
            } catch (_: Exception) { ownerUserRaw }
        } else ownerUserRaw
        // 用户级 API 开关检查（非管理员用户暂停则拒绝）
        if (ownerId > 0 && ownerUser?.role != "admin") {
            val apiEnabled = database.getUserConfig(ownerId, "api_enabled", "true").toBoolean()
            if (!apiEnabled) {
                respondJson(call, openAIError(403, "API has been paused by user", "api_paused"), 403)
                return
            }
        }

        // ★ P1 限流防刷：QPS + 每日配额（按 Key + 用户隔离，管理员/本地不限）
        if (ownerId > 0) {
            val apiKey = try { call.attributes[ApiKeyEntryKey] } catch (_: Exception) { "" }
            val isAdmin = ownerUser?.role == "admin"
            val rateMsg = com.qitong.gateway.rate.RateLimiter.check(database, apiKey, ownerId, isAdmin)
            if (rateMsg != null) {
                respondJson(call, openAIError(429, rateMsg, "rate_limited"), 429)
                return
            }
        }
        // 路由规则匹配（route/block）
        val rule = RoutingRuleManager.matchRule(database, path, call.request.headers["Authorization"] ?: "", call.request.queryParameters["model"] ?: "")
        if (rule != null && rule.action == "block") {
            respondJson(call, openAIError(403, rule.blockMessage.ifBlank { "Blocked by routing rule" }, "routing_blocked"), 403)
            return
        }

        // ★ v1.318.7 【核心修复 · 对齐 APP 版】非对话类辅助端点绝不透传给上游模型。
        //   线上实证（2026-12-08，60 分钟日志）：客户端（APP/第三方）轮询 /v1/usage、/v1/credits 等
        //   余额/用量查询接口时，命中了 Main.kt 的 `post("/v1/{path...}")` 兜底路由 → 本函数收到
        //   path="/v1/usage" → forwardToUpstream 的 targetPath 分支「其余透传」→ 拿 /v1/usage 去请求
        //   Agnes/sensenova/AMD/openrouter 等等 56 个上游 → 全部 404。
        //   灾难性后果（这才是「线上总是掉」的隐藏元凶）：
        //     ① 每个上游 404 都会走失败分支 → markModelFailed() 把该模型 healthCache 写成
        //        isHealthy=false 并同步进 modelHistory → 全站 56 个模型在一次次轮询中被集体拉黑，
        //        首页/测速/排行全变「不可用」，真实对话请求排在它们后面，观感就是「掉」；
        //     ② ModelUsageStats.record(false) 让 failStreak 暴涨（实测 nvidia/* 系列达 21、openrouter/* 达 23），
        //        超过 model_failover_threshold(20) 后触发「显式模型允许启用测速排行兜底」，
        //        用户点选的模型被偷偷换掉 → 「点灯没用」「模型乱切」；
        //     ③ 一次轮询打 56 个上游 = 56 次无效出站流量 + 全站级 429 风险。
        //   APP 版从不把非对话端点转给模型：它自己实现 /v1/usage 返回本地统计。
        //   所以这里必须在本进程内直接答，绝不进上游循环。
        if (handleLocalOnlyEndpoint(call, path)) {
            return
        }


        val rawBytes = call.receive<ByteArray>()
        recordTraffic(upload = rawBytes.size.toLong())

        val bodyStr = String(rawBytes, Charsets.UTF_8)
        val body = try { json.parseToJsonElement(bodyStr).jsonObject } catch (_: Exception) { buildJsonObject { } }
        // ★ v1.166 多模态检测：按 path + body 识别（图片/视频/语音/嵌入接口无 messages 也正确识别；纯文本默认 text）
        val modality = detectModality(body, path)
        // ★ v1.313.8 能力需求识别：这次请求到底需要工具调用 / 图片 / 语音 / 视频 / 多大上下文
        val need = CapabilityRouter.needOf(
            body, modality, bodyStr,
            body["stream"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        )
        if (need.needsCapability) println("[CapRouter] 请求需求=${need.describe()}")

        // 解析模型ID
        var modelId = body["model"]?.jsonPrimitive?.content ?: body["prompt"]?.let { "text-completion" } ?: ""
        val stream = body["stream"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false

        // ★ v1.172 模型配置的 customAlias 直接当对外别名：请求名命中某个模型的 customAlias → 映射回真实模型
        //   实时查库：配置里改别名立即生效（与 model_mappings 别名同逻辑，归属校验：私有模型仅属主可用）
        if (modelId.isNotBlank() && !modelId.contains("::")) {
            runCatching {
                val aliasModel = database.findModelByAlias(modelId)
                if (aliasModel != null && aliasModel.isEnabled) {
                    val visible = com.qitong.gateway.http.ModelVisibility.canSee(
                        database, aliasModel, ownerId, database.getUserById(ownerId)?.role == "admin", sharedKey
                    )
                    if (visible) modelId = aliasModel.modelId
                }
            }
        }

        // ★ v1.318.9【通道前缀反查】/v1/models 现在对外 id 是 "{通道标识}-{模型名}"（如 p1-deepseek-flash）。
        //   客户端拿这个 id 直接请求时，这里剥掉前缀 → 定位真实服务商与模型，后续走精确通道转发
        //   （而不是靠模型名模糊匹配到别家服务商）。裸 model_id 请求完全不受影响。
        //   解析放在 ChannelResolver：只有「剥掉前缀后确实是该服务商下的已启用模型」才认，
        //   避免把 gpt-4o-mini / deepseek-v3-0324 这类天生带连字符的模型名误截断。
        var channelProviderId: Long? = null
        if (modelId.isNotBlank() && !modelId.contains("::")) {
            runCatching {
                val labelMap = ChannelResolver.buildLabelMap(database.getProviders())
                val hit = ChannelResolver.resolve(modelId, labelMap) { pid, mid ->
                    database.getModelByKey(pid, mid)?.isEnabled == true
                }
                if (hit != null) {
                    val visible = runCatching {
                        val mo = database.getModelByKey(hit.providerId, hit.modelId)
                        val owner = database.getUserById(ownerId)
                        owner?.role == "admin" || mo == null || com.qitong.gateway.http.ModelVisibility.canSee(database, mo, ownerId, false, sharedKey)
                    }.getOrDefault(false)
                    if (visible) {
                        channelProviderId = hit.providerId
                        println("[Gateway] 通道前缀解析：$modelId → P${hit.providerId} / ${hit.modelId}")
                        modelId = hit.modelId
                    }
                }
            }
        }

        // 模型列表：管理员=全部；普通用户=公用+自己的+被授权+系统模型（★ v1.318.16 统一可见性判定）
        val allEnabled = database.getEnabledModels()
        val reqOwner = if (ownerId > 0) database.getUserById(ownerId) else null
        val models = allEnabled.filter { com.qitong.gateway.http.ModelVisibility.canSee(database, it, ownerId, reqOwner?.role == "admin", sharedKey) }

        // 路由规则转发目标
        var targetProviderOverride: Long? = null
        var targetModelOverride: String? = null
        if (rule != null && rule.action == "route") {
            if (rule.providerId != null) targetProviderOverride = rule.providerId
            if (rule.targetModelKey.isNotBlank()) targetModelOverride = rule.targetModelKey
        }
        // ★ v1.318.9 通道前缀命中：请求 p1-xxx 时强制锁定该服务商（优先级低于路由规则/映射，高于模糊匹配）
        if (targetProviderOverride == null && channelProviderId != null) {
            targetProviderOverride = channelProviderId
        }

        // ★ v1.160 模型映射：外部请求名命中映射 → 按映射 targets 有序列表路由（按序故障转移）
        // ★ v1.170 显示名需求：用户私有映射也能命中（全局 owner_id=0 + 该用户自己的）；别名人看不到他人的
        var mappingTargets: List<String>? = null
        if (targetModelOverride.isNullOrBlank()) {
            runCatching {
                val mp = database.getModelMapping(modelId)
                if (mp != null && (mp["enabled"] as? Boolean) == true) {
                    val mpOwner = mp["ownerId"] as? Long ?: 0L
                    // ★ v1.170 命中归属校验：全局映射(0)人人可用；私有映射仅属主可用
                    if (mpOwner == 0L || mpOwner == ownerId) {
                        val tgts = (mp["targets"] as? String ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }
                        if (tgts.isNotEmpty()) mappingTargets = tgts
                    }
                }
            }
        }
        // ★ v1.160 渠道分组：请求模型名命中组名 → 只在该组内选模型（qtai-sj 也支持组名）
        var groupFilter: String? = null
        if (mappingTargets == null && targetModelOverride.isNullOrBlank()) {
            runCatching {
                val grp = database.getChannelGroups().firstOrNull { (it["name"] as? String) == modelId }
                if (grp != null) groupFilter = modelId
            }
        }

        // qtai-sj 解析（传入 ownerId 实现用户级活跃模型/强制池隔离；★v97 传入用户消息做智能路由分档）
        val userMsg = runCatching {
            body["messages"]?.jsonArray?.lastOrNull()?.jsonObject?.get("content")?.jsonPrimitive?.content ?: ""
        }.getOrDefault("")
// ★ v1.160 记录原始请求是否为 qtai-sj（buildAttemptModels 据此决定是否整体走强制池）
        val isQtaiSj = modelId == "qtai-sj"
        // 映射命中：直接路由到映射列表（resolveModelId 对映射不适用）
        val resolvedModelId = targetModelOverride ?: if (mappingTargets != null) mappingTargets!!.first().substringAfter("::", mappingTargets!!.first()) else resolveModelId(modelId, models, ownerId, userMsg)
        modelId = resolvedModelId

        // ★ v1.299 智能调度大脑：qtai-sj + 开启调度 + 有候选 → 让绑定的大模型分析实时数据，选最优模型（决策缓存20s，失败自动回退）
        if (isQtaiSj && SmartDispatcher.isEnabled(database, ownerId)) {
            val brainKey = SmartDispatcher.brainModelKey(database, ownerId)
            if (brainKey.isNotBlank()) {
                val attempts = buildAttemptModels(models, modelId, targetProviderOverride, ownerId, modality, isQtaiSj, need)
                    .filter { it.isEnabled && !CapabilityRouter.excluded(it, need, database) }
                    .map { GatewayScheduler.routeKey(it.providerId, it.modelId) }
                    .distinct()
                // ★ v1.313.8 候选收窄：用户配了强制池，且池内还有健康模型时，大脑只能在池内挑。
                //   为什么：attemptModels 为了故障转移把池外几十个模型挂在后面，大脑看到的是"全库候选"，
                //   于是会出现綦桐说的「明明池里好好的，它突然跳去别的模型」。池外模型保留给故障转移用，
                //   但不该由大脑主动选。
                val poolKeys = forcedPoolKeysOf(ownerId, isQtaiSj)
                val poolCandidates = if (poolKeys.isEmpty()) attempts else attempts.filter { k ->
                    poolKeys.any { pk -> pk == k || pk.substringAfter("::", pk) == k.substringAfter("::", k) }
                }
                val healthyPoolCandidates = poolCandidates.filter { k ->
                    val parts = k.split("::")
                    val h = GatewayScheduler.healthOf(parts.getOrNull(0)?.toLongOrNull() ?: 0L, parts.getOrNull(1) ?: "")
                    h == null || h.isHealthy
                }
                val candidates = if (poolCandidates.isNotEmpty() && healthyPoolCandidates.isNotEmpty()) {
                    println("[SmartDispatch] 候选收窄到强制池 ${healthyPoolCandidates.size} 个（另有 ${attempts.size - healthyPoolCandidates.size} 个池外/不健康模型仅作故障转移）")
                    healthyPoolCandidates
                } else attempts
                val decided: String? = runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(14_000) {
                        // ★ v1.313.8 把「能力需求 + 真实调用成功率」一起交给大脑，并做输出校验
                        SmartDispatcher.decide(
                            database = database,
                            userId = ownerId,
                            candidates = candidates,
                            need = need,
                            currentKey = lastServedKey,
                            poolKeys = forcedPoolKeysOf(ownerId, isQtaiSj),
                            userIntent = userMsg,
                        )
                    }
                }.getOrNull()
                if (!decided.isNullOrBlank()) {
                    modelId = decided.substringAfter("::", decided)
                    println("[SmartDispatch] 大脑决策 → $decided（候选${candidates.size}个 · 需求=${need.describe()}）")
                }
            }
        }

        // 构建尝试列表（用户级池优先；映射命中则用映射目标列表；分组命中则只在该组内选）
        var attemptModels = if (mappingTargets != null) {
            // 映射 targets 转 AiModel 列表（按序，缺失跳过）
            mappingTargets!!.mapNotNull { rk ->
                val parts = rk.split("::")
                if (parts.size == 2) models.firstOrNull { it.isEnabled && it.providerId.toString() == parts[0] && it.modelId == parts[1] }
                else models.firstOrNull { it.isEnabled && it.modelId == rk }
            }.distinctBy { it.providerId to it.modelId }.ifEmpty {
                buildAttemptModels(models, modelId, targetProviderOverride, ownerId, modality, isQtaiSj, need)
            }
        } else if (groupFilter != null) {
            // 渠道分组：只在该组内按健康/权重排序选
            val grpModels = models.filter { it.isEnabled && it.channelGroup == groupFilter }
            if (grpModels.isNotEmpty()) {
                grpModels.sortedWith(compareByDescending<AiModel> { it.weight }.thenBy { GatewayScheduler.healthCache[GatewayScheduler.routeKey(it.providerId, it.modelId)]?.latencyMs ?: Long.MAX_VALUE })
            } else buildAttemptModels(models, modelId, targetProviderOverride, ownerId, modality, isQtaiSj, need)
        } else buildAttemptModels(models, modelId, targetProviderOverride, ownerId, modality, isQtaiSj, need)

        if (attemptModels.isEmpty()) {
            // ★ v1.296 额度耗尽体验：付费模型被额度过滤掉时，回「额度用完」提示而不是 404
            val quotaBlockedHere = ownerUser != null && runCatching {
                !database.canUsePaidModel(ownerUser, modelId)
            }.getOrDefault(false)
            if (quotaBlockedHere) {
                respondQuotaExhausted(call, database, ownerUser, modelId, stream)
                return
            }
            respondJson(call, openAIError(404, "No available model", "not_found"), 404)
            return
        }

        // ★ v1.318.4 【学习 APP 版预热切换】把「这次请求真实的故障转移候选序」交给预热管理器。
        //   为什么必须放这里（原来在 773 行，早于 attemptModels 构建）：
        //   旧版 predict() 只会看强制池/测速榜，而池首是 qtai-sj 的，所以「用户显式选了别的模型」时
        //   预热的根本不是这个请求要用的下一个候选 —— 等于白预热。
        //   现在把 attemptModels 的顺序（= 真出故障时会依次切过去的顺序）作为 candidates 传下去，
        //   predict() 就能在「本次请求」的候选里挑下一个，真正做到切换前连接已就绪（零感知）。

        // ★ v1.314 切换护栏（Sticky）：当前正在用的模型只要还健康、能满足本次能力、近期没失败，
        //   就不允许仅仅因为「另一个模型快几十毫秒」被换掉 —— 上来就切=每次都重新踩坑。
        //   只有挑战者综合分领先超过阈值（默认 12 分）才允许切。日志会打印保持/切换的真实分数。
        runCatching {
            val guarded = applyStickyGuard(attemptModels, need, database)
            if (guarded !== attemptModels) attemptModels = guarded
        }

        // ★ v92 响应缓存：非流式 chat/completions + 缓存开关开 → 同 model+messages 5 分钟内命中直接返回（省 token 省延迟）
        if (!stream && (path.endsWith("chat/completions") || path.endsWith("completions")) && cacheEnabled()) {
            val cacheKey = try {
                val msgs = body["messages"]?.toString() ?: body["prompt"]?.toString() ?: ""
                "v92:" + modelId + ":" + java.security.MessageDigest.getInstance("MD5").digest(msgs.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            } catch (_: Exception) { null }
            if (cacheKey != null) {
                val cached = runCatching { database.getResponseCache(cacheKey) }.getOrNull()
                if (!cached.isNullOrBlank()) {
                    // 命中：直接回（HTTP 200 + chat completion 原样）
                    respondJson(call, cached, HttpStatusCode.OK.value, ContentType.Application.Json)
                    return
                }
            }
        }

        // ★ v1.296 额度检查：付费模型 + 无任何可用额度（免费额度/套餐额度/订阅额度/开启扣余额且有余额）→ 拒绝（像AI回答提示）
        if (ownerUser != null) {
            // 查找请求模型的真实价格（按 modelId 匹配任意 provider）★v1.109 未设自定义价也用价格表默认价，均视为付费
            val requestedModel = models.firstOrNull { it.modelId == modelId }
            // ★ v1.160 优先读数据库自定义价格表 → 模型自定义价 → 内置价格表
            // ★ v1.192 表内有记录即全局生效（设 0 = 免费模型，不检查余额）；未收录才回落模型单价/内置价
            val dbPriceRec2 = runCatching { database.getModelPrice(modelId) }.getOrNull()
            val dbPrice2 = dbPriceRec2?.get("inputPrice") as? Double
            val requestedPrice = if (dbPriceRec2 != null) (dbPrice2 ?: 0.0)
                else requestedModel?.let { if (it.price > 0) it.price else if (it.price == -1.0) 0.0 else PricingTable.priceOf(it.modelId).takeIf { p -> p > 0 } ?: PricingTable.DEFAULT_PRICE } ?: 0.0
            // ★ v1.160 表达式计费：命中规则覆盖价/倍率（★v1.192 免费模型不套计费规则；★v1.230 -1=永久免费同样不套）
            val effRequestedPrice = if (requestedPrice <= 0) 0.0
                else applyPricingRule(requestedPrice, modelId, ownerUser.role)
            val requestedPaid = effRequestedPrice > 0
            val canPaid = runCatching { database.canUsePaidModel(ownerUser, modelId) }.getOrDefault(true)
            if (requestedPaid && !canPaid) {
                respondQuotaExhausted(call, database, ownerUser, modelId, stream)
                return
            }
        }

        // ★ v1.315.0 显式模型严格单模：非 qtai-sj、非映射/分组、且首选就一个模型时，
        //   连续失败未达阈值 → 禁止扩兜底池（不然就是「一次错就切到别的模型」，綦桐明确说要 20 次）。
        val explicitThreshold = runCatching {
            database.getConfig("model_failover_threshold", "20").trim().toInt()
        }.getOrDefault(20).coerceIn(1, 200)
        val explicitStreak = attemptModels.firstOrNull()?.let { m ->
            runCatching { ModelUsageStats.statOf(m.providerId, m.modelId)?.failStreak ?: 0 }.getOrDefault(0)
        } ?: 0
        val strictSingleModel = !isQtaiSj && mappingTargets == null && groupFilter == null &&
            attemptModels.size == 1 && explicitStreak < explicitThreshold
        if (strictSingleModel) {
            println("[Gateway] 显式模型严格模式：只试 ${attemptModels[0].modelId}（连续失败 $explicitStreak/$explicitThreshold），不扩兜底池")
        }
        // ★ v1.318.2 点灯保护期同样禁止扩兜底池：用户点名要用这个模型，就只试它，
        //   失败如实报错，不要偷偷换一个（那样用户会以为点灯没生效）。
        val litSingle = isQtaiSj && attemptModels.size == 1 && runCatching {
            val mAt = com.qitong.gateway.http.ActiveModelWriter.manualAt(database, ownerId)
            val lockMs = database.getConfig("lit_lock_seconds", "300").trim().toLong() * 1000L
            mAt > 0 && (System.currentTimeMillis() - mAt) < lockMs && attemptModels[0].modelId == modelId
        }.getOrDefault(false)

        // ★ v1.262 关键修复「qtai-sj 返回200空白/全失败」根因：强制池内模型全挂（429配额打光/参数错）时，
        //   自动扩到全量已启用模型按测速排行兜底，绝不让 3 个死模型拖死整个 qtai-sj。
        // ★ v1.318.9【修复「选了模型返回空白」真根因】线上取证：用户显式选 deepseek-flash[付费] 时，
        //   实际解析到 P2（綦桐合作商1rrx，单 key、key_pool_enabled=0），撞
        //   `429 RateLimitExceeded.EndpointTPMExceeded` 后 180s 模型冷却，而显式单模模式下
        //   poolExtended == attemptModels（没有任何备选）→ 直接落到「全部失败」→ 用户看到空白。
        //   但「用户选的是这个模型，不是这一家的这个模型」——同名的 deepseek-flash 挂在别的服务商下
        //   完全可以顶上（这就是「通道是通道」的语义）。所以严格单模模式也追加「同名模型的其他通道」
        //   作为备选：模型名不变、用户配置不变、点灯语义不变，只是换条线路继续跑。
        val sameModelOtherChannels = if (strictSingleModel || litSingle) {
            val head = attemptModels.firstOrNull()
            if (head == null) emptyList() else models.filter { m ->
                m.isEnabled && m.modelId == head.modelId && m.providerId != head.providerId &&
                    !GatewayScheduler.isCoolingDown(m.modelId, m.providerId) &&
                    !CapabilityRouter.excluded(m, need, database)
            }.sortedBy { GatewayScheduler.healthCache[GatewayScheduler.routeKey(it.providerId, it.modelId)]?.latencyMs ?: Long.MAX_VALUE }
        } else emptyList()
        if (sameModelOtherChannels.isNotEmpty()) {
            println("[Gateway] 同名模型其他通道备选 ${sameModelOtherChannels.size} 个：${sameModelOtherChannels.joinToString("、") { "${it.providerId}::${it.modelId}" }}")
        } else if (strictSingleModel || litSingle) {
            // ★ v1.318.12 【缺陷C】把「严格单模 + 没有任何同名通道备选」这种线上真实场景显式记日志，
            //   便于运维一眼看出：本次请求只有 1 个候选，重试耗尽后会直接给兜底提示（不再是空白）。
            val head = attemptModels.firstOrNull()
            println("[Gateway] 严格单模且无同名其他通道备选（${head?.providerId}::${head?.modelId}）→ 仅在自身上做等待重试，耗尽后返回可读提示")
        }
        val poolExtended = if (strictSingleModel || litSingle) attemptModels + sameModelOtherChannels else run {
            val poolKeys = attemptModels.map { it.providerId to it.modelId }.toSet()
            // ★ v1.265 兜底池：排除首选已含的 + 排除冷却中的（避免反复撞 429/故障模型），只取测速排行前 12
            // ★ v1.313.8 兜底池也必须过能力关：要工具的请求，兜底时同样优先「实测/声明有工具」的模型，
            //   否则兜底那一步就会把「快但不会用工具」的模型塞进来，等于前面的能力分层白做。
            val raw = models.filter {
                it.isEnabled && (it.providerId to it.modelId) !in poolKeys &&
                    !GatewayScheduler.isCoolingDown(it.modelId, it.providerId) &&
                    !CapabilityRouter.excluded(it, need, database)
            }
            val (capOk, capUnknown) = CapabilityRouter.splitByCapability(raw, need)
            val ordered = if (need.needsCapability) {
                CapabilityRouter.order(capOk, need, database) + CapabilityRouter.order(capUnknown, need, database)
            } else CapabilityRouter.order(raw, need, database)
            (attemptModels + ordered.take(12)).distinctBy { it.providerId to it.modelId }
        }
        var lastError: String? = null
        var lastStatusCode = 502
        val attemptedModels = mutableListOf<String>()

        // ★ v1.318.4 【学习 APP 版预热切换】把「本次请求真实的故障转移顺序」交给预热管理器。
        //   APP 版做法（GatewayForegroundService.PredictivePrewarmManager）：每次请求发出前就预测
        //   「下一个会切过去的模型」并把连接预热好，真发生切换时目标连接已就绪 → 切换零感知。
        //
        //   旧 Docker 版 predict() 只读强制池/测速榜，而池首是 qtai-sj 的 —— 用户显式选了别的模型时，
        //   预热的根本不是这个请求会切过去的目标，等于白做。
        //   现在把 poolExtended 的完整顺序（= 真的会依次切过去的顺序，含兜底池）作为 candidates 传下去。
        //   注意：即使 strictSingleModel/litSingle 只有单模（poolExtended=attemptModels），
        //   这里也显式补上「兜底池前几个」作为预热参考 —— 因为它就是失败后真正会去的方向。
        runCatching {
            val curModel = models.firstOrNull { it.modelId == modelId && (targetProviderOverride == null || it.providerId == targetProviderOverride) }
                ?: models.firstOrNull { it.modelId == modelId }
            val prewarmCandidates = if (poolExtended.size > attemptModels.size) {
                poolExtended
            } else {
                // 单模严格模式：拿不到"本次会切到谁"，就用测速榜/健康排序的头几个作为预热方向，
                // 保证真到失败需要切换（或用户下一轮换模型）时连接已热。
                val extra = GatewayScheduler.getSortedModels(models.filter { it.isEnabled })
                    .filter { GatewayScheduler.healthCache[GatewayScheduler.routeKey(it.providerId, it.modelId)]?.isHealthy != false }
                    .take(3)
                (attemptModels + extra).distinctBy { it.providerId to it.modelId }
            }
            com.qitong.gateway.http.PredictivePrewarm.notifyThinkingStarted(
                database = database,
                modelId = modelId,
                providerId = curModel?.providerId ?: 0L,
                requestType = modality,
                userId = ownerId,
                candidates = prewarmCandidates.map { GatewayScheduler.routeKey(it.providerId, it.modelId) },
            )
        }

        // ★ v1.262 关键修复：先试首选池（强制池/请求模型），首选全挂则自动扩到全量兜底池，
        //   彻底解决「qtai-sj 返回 200 但空白/全失败」（原池只有 3 个死模型，460+ 可用模型一个不试）
        println("[Gateway] 故障转移开始 model=$modelId 首选=${attemptModels.size} 兜底池=${poolExtended.size}")
        var usedList = attemptModels
        var idx = 0
        // ★ v1.315.0 实时在途追踪：首页「正在调用」卡片的数据源（请求结束即消失）
        val inflightReqId = InFlightTracker.newReqId()
        var attemptNo = 0
        // ★ v1.318.7 【防护层2】只有「真正的推理请求」才允许污染模型健康状态。
        //   原因：健康状态（healthCache / modelHistory / ModelUsageStats）代表的是「这个模型能不能推理」。
        //   如果拿一个非推理接口（如客户端轮询的 /v1/usage、/v1/files/xxx）去打上游，上游必然 404，
        //   而 404 被当成「模型坏了」写进健康状态 → 全站模型被逐轮拉黑 → 用户看到「线上总是掉」。
        //   防护层1（handleLocalOnlyEndpoint）已在入口拦掉已知的非推理端点；
        //   这里是通用兜底：将来漏掉任何新端点，也不会再把它算成模型的错。
        val isInferencePath = runCatching {
            val pp = path.trim()
            listOf(
                "/v1/chat/completions", "/chat/completions", "/v1/completions",
                "/v1/messages", "/v1/embeddings", "/v1/engines/", "/v1/rerank",
                "/v1/moderations", "/v1/audio/", "/v1/images/", "/v1/video",
                "/v1/videos", "/v1beta/models/", "/v1/responses"
            ).any { pp.startsWith(it) }
        }.getOrDefault(false)
        try {
        var outerRound = 0   // ★ v1.318.17 整池重试轮次
        while (idx < usedList.size) {
val targetModel = usedList[idx]
            val provider = database.getProviderById(targetModel.providerId)
            if (provider == null || !provider.isEnabled) {
                idx++; continue
            }
            // ★ v1.318.5 服务商限额闸门（rate_limit_rpm / max_concurrency）
            //   这两个字段以前只在后台表单里存着、从未执行 —— 纯摆设。现在真正生效，
            //   但受 totalswitch limits_enforced 控制：默认 false = 完全不拦（对齐 APP 版「默认不限制」）。
            //   开关打开且配置了上限时，超限的这次尝试直接跳过换下一个模型，而不是把 429 甩给用户。
            var providerSlotHeld = false
            if (provider.rateLimitRpm > 0 || provider.maxConcurrency > 0) {
                // ★ v1.318.9 改为「排队等待」而非直接拒绝：到上限挂起等名额（默认最多 25s），
                //   既不让用户看到「突然换了个差模型」，也不会因为瞬时并发把请求打回。
                val deny = runCatching {
                    com.qitong.gateway.rate.RateLimiter.acquireProviderAwait(
                        database, provider.id, provider.rateLimitRpm, provider.maxConcurrency
                    )
                }.getOrNull()
                if (deny != null) {
                    println("[Gateway] 服务商限额拦截 ${provider.name}：$deny → 跳过该模型换下一个")
                    lastError = deny
                    idx++; continue
                }
                providerSlotHeld = provider.maxConcurrency > 0
            }
            attemptedModels.add(targetModel.modelId)
            // ★ v1.313.8 真实调用计时：成功/失败都记进 ModelUsageStats（调度大脑与管家按它排序）
            val attemptStartMs = System.currentTimeMillis()
            attemptNo++
            runCatching {
                InFlightTracker.register(
                    inflightReqId, targetModel.providerId, provider.name, targetModel.modelId,
                    isQtaiSj, ownerId, attemptNo
                )
            }
            try {
                // ★ v1.126 每次上游尝试加总超时（流式读超时 + 余量）：上游挂起直接判失败走下一模型，杜绝卡死
                // ★ v1.262 非流式收紧到 25s：模型挂起时快速切换，避免用户等 100+ 秒看到空白/超时
                // ★ v1.318.1 【对齐 APP 版行为】綦桐：「APP 上游卡了或未回复会保持通话、不断话，
                //   现在出错就直接断开」。25 秒对「思考型模型 + 长上下文」明显不够（日志里 deepseek-flash
                //   经常在 25s 处被掐断再换下一家，用户看到的就是"出错断开"）。
                //   改为：非流式 120s。宁可多等，也不要在上游还在思考时把它判死。
                val attemptTimeoutMs = if (stream) 320_000L else 120_000L
                // ★ v1.318.9 【对齐用户需求「上游卡了可以自动等待重试」】
                //   旧实现：超时一次就立刻判这个模型死、换下一个模型（用户看到「中途断开/换模型」）。
                //   而且显式选模型模式下候选只有 1 个 → 一次超时 = 直接空白 fallback。
                //   现在：超时/网络抖动时，**同一个模型自动等待 retry_delay 后重试**，
                //   最多重试 same_model_retry 次（默认 1 次，可在网关设置里调 0~3）；
                //   仍失败才让外层换模型。这样「上游思考慢」不会变成「断线」。
                // ★ v1.318.12 【对齐 APP 版默认值（缺陷C）】APP GatewayForegroundService.getSameModelRetry() 默认 2
                //   （coerce 1..4），Docker 版原来默认 1 —— 上游偶发抖动时少等一次就判死，用户看到的就是断线。
                // ★ v1.318.17 【用户明确要求】「重试默认 10 次，10 次里有等待时间；除非重试无果几百上千次
                //   或官方直接强制，否则一直重试不放弃 —— 把那句『所有上游模型均不可用』留到最后」。
                //   旧默认 2 次太少：上游抖两下就落到兜底提示，用户看到「工作跑着跑着停了」。
                //   现在：同模型超时重试 & 限流重试默认各 10 次（可在网关设置里调 0~50）。
                val maxSameModelRetry = runCatching {
                    database.getConfig("same_model_retry", "10").trim().toInt()
                }.getOrDefault(10).coerceIn(0, 50)
                // ★ v1.318.12 【对齐 APP 版（缺陷C）】APP backoffMs 基数 600ms、上限 4000ms；
                //   Docker 版原来默认 1500ms，改成 600ms 与 APP 一致（首跳快、整体等待总量不降）。
                val retryDelayMs = runCatching {
                    database.getConfig("upstream_retry_delay_ms", "600").trim().toLong()
                }.getOrDefault(600L).coerceIn(200L, 30_000L)
                // ★ v1.318.9【429 限流也自动等待重试】线上实测：`2::deepseek-flash` 单通道撞
                //   `429 RateLimitExceeded.EndpointTPMExceeded`（tpm 配额窗口）后，显式选模型模式没有备选
                //   → 用户看到空白。这恰恰是用户说的「上游卡了自动等待重试」要解决的场景。
                //   现在：429/402（限流类，等一会儿就可能恢复）也纳入「同模型等待重试」，
                //   指数退避（delay * 2^round，上限 15s），与超时重试共用同一个重试计数。
                //   400/404/422 这类参数错不重试（等多久都没用），直接换下一个。
                // ★ v1.318.17 对齐用户要求：限流重试同样默认 10 次（原 2 次），退避上限 15s
                val maxRateLimitRetry = runCatching {
                    database.getConfig("rate_limit_retry", "10").trim().toInt()
                }.getOrDefault(10).coerceIn(0, 50)
                var success = false
                var attemptRound = 0
                var rlRound = 0
                // ★ v1.318.12 【单选返回空白 · 缺陷B】本次尝试专属的状态码容器（类级字段会被并发请求污染）
                val outcome = AttemptOutcome()
                // ★ v1.318.12 【缺陷B】循环结束后给「失败分类冷却」用的真实状态码（原先是类级 lastUpstreamCode）
                var finalUpstreamCode = 0
                while (!success) {
                    if (attemptRound > 0) {
                        val wait = (retryDelayMs shl (attemptRound - 1)).coerceAtMost(15_000L)
                        println("[Gateway] 上游超时 → 等待 ${wait}ms 后重试同一模型 ${targetModel.providerId}::${targetModel.modelId}（第 ${attemptRound}/$maxSameModelRetry 次重试）")
                        kotlinx.coroutines.delay(wait)
                    }
                    if (rlRound > 0) {
                        val wait = (retryDelayMs shl (rlRound - 1)).coerceAtMost(15_000L)
                        println("[Gateway] 上游限流 → 等待 ${wait}ms 后重试同一模型 ${targetModel.providerId}::${targetModel.modelId}（第 ${rlRound}/$maxRateLimitRetry 次限流重试）")
                        kotlinx.coroutines.delay(wait)
                    }
                    outcome.code = 0
                    val ok = kotlinx.coroutines.withTimeoutOrNull(attemptTimeoutMs) {
                        forwardToUpstream(call, provider, targetModel, bodyStr, body, modelId, stream, path, ownerUser, apiKeyLabel, need, inflightReqId, outcome)
                    }
                    if (ok == null) {
                        lastError = "上游响应超时（${targetModel.modelId}）"
                        lastStatusCode = 504
                        attemptRound++
                        if (attemptRound > maxSameModelRetry) {
                            if (isInferencePath) {
                                GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
                                GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                                ModelUsageStats.record(database, targetModel.providerId, targetModel.modelId, false,
                                    System.currentTimeMillis() - attemptStartMs, 504)
                            }
                            println("[Gateway] 上游重试 ${maxSameModelRetry} 次仍超时 → 判定 ${targetModel.modelId} 本轮失败")
                            break
                        }
                        continue
                    }
                    if (ok) { success = true; break }
                    // forwardToUpstream 返回 false：看上游真实状态码，限流类就先等等再试同一模型
                    val code = outcome.code
                    outcome.code = 0
                    // ★ v1.318.12 【缺陷B】记住本轮真实状态码：重试耗尽 break 后要交给失败分类冷却
                    finalUpstreamCode = code
                    if ((code == 429 || code == 402) && rlRound < maxRateLimitRetry) {
                        rlRound++
                        println("[Gateway] 上游限流 code=$code → ${targetModel.providerId}::${targetModel.modelId} 进入自动等待重试")
                        continue
                    }
                    break
                }
                if (success) {
                    ModelUsageStats.record(database, targetModel.providerId, targetModel.modelId, true,
                        System.currentTimeMillis() - attemptStartMs, if (outcome.code > 0) outcome.code else 200)
                    // 记录实际命中的模型，首页灯跟随它
                    // ★ v1.315.0 同时写全局与用户级（首页按登录用户隔离展示）
                    rememberServed(ownerId, "${targetModel.providerId}::${targetModel.modelId}")
                    // ★ v1.318.0 切换暂存 / 确认（对齐 APP 版 snapshotSwitch / commitSwitch）：
                    //   · 本次命中的模型与请求发起时在用的模型不同 → 这是一次真实切换，先暂存「旧模型」，
                    //     20 秒内如果下一次请求是发往同一个新模型（说明切换被验证）→ 由下一次请求的 commit 确认；
                    //   · 本次命中的模型 == 请求发起时在用的模型 → 说明这次切换被下一轮流量验证了，确认它。
                    runCatching {
                        val nowKey = "${targetModel.providerId}::${targetModel.modelId}"
                        // ★ v1.318.2 点灯优先：如果用户刚刚手动点灯（20 秒内），本次自动切换不参与暂存/回滚，
                        //   否则用户点了 A，流量却跑到 B，20 秒后又"回滚"成 B → 用户看到的就是"点灯没用"。
                        val manualAt = com.qitong.gateway.http.ActiveModelWriter.manualAt(database, ownerId)
                        val manualRecent = manualAt > 0 && (System.currentTimeMillis() - manualAt) < 60_000L
                        if (manualRecent) {
                            println("[SwitchStage] 用户刚手动点过灯（${(System.currentTimeMillis() - manualAt) / 1000}s 前），本次不暂存切换")
                            com.qitong.gateway.http.SwitchStaging.clear(ownerId)
                        } else if (keyAtRequestStart.isNotBlank() && keyAtRequestStart != nowKey) {
                            SwitchStaging.snapshotSwitch(ownerId, keyAtRequestStart, nowKey, "failover")
                        } else if (keyAtRequestStart == nowKey) {
                            SwitchStaging.commitSwitch(ownerId)
                        }
                    }
                    // ★ v1.172 预测式预热：切换完成登记。
                    // ★ v1.318.4 语义修正（对齐 APP 版 onSwitchCompleted）：只有「真的发生了模型切换」才清空预热态。
                    //   旧实现在每次请求成功都调一次 → 预热好的「下一个」立刻被清掉，永远等不到命中，
                    //   等于每轮都要重新预热。现在：本轮命中模型与请求发起时在用的模型不同才算一次切换。
                    runCatching {
                        val nowKey2 = "${targetModel.providerId}::${targetModel.modelId}"
                        if (keyAtRequestStart.isNotBlank() && keyAtRequestStart != nowKey2) {
                            com.qitong.gateway.http.PredictivePrewarm.notifySwitchCompleted(nowKey2)
                        }
                    }
                    // ★ v1.160 系统动态持久化：记录模型切换（去重：与上一条相同不重复记）
                    val newKey = lastServedKey
                    val lastLog = database.getGatewayLogs(1).firstOrNull()
                    val lastContent = lastLog?.get("content") as? String ?: ""
                    if (!lastContent.contains(newKey.substringAfter("::", ""))) {
                        database.addGatewayLog("switch", "自动切换 → ${newKey.substringAfter("::", "")} (P${targetModel.providerId})")
                    }
                    return
                }
                // 非流式失败时记录错误并切换到下一模型（间隔缩短到 150ms，切换更流畅）
                // ★ v1.265 失败分类冷却：优先用真实上游状态码（429→3min / 5xx→2min / 401→10min），否则用兜底 502
                val realCode = if (finalUpstreamCode > 0) finalUpstreamCode else lastStatusCode
                // ★ v1.318.7 防护层2：非推理端点失败不记冷却、不记失败统计、不拉黑模型
                if (isInferencePath) {
                    GatewayScheduler.markModelCooldown(targetModel.modelId, targetModel.providerId, realCode)
                    ModelUsageStats.record(database, targetModel.providerId, targetModel.modelId, false,
                        System.currentTimeMillis() - attemptStartMs, realCode)
                } else {
                    println("[Gateway] 非推理端点失败不计入模型健康（path=$path）：${targetModel.providerId}::${targetModel.modelId} code=$realCode")
                }
                println("[Gateway] 上游失败 ${targetModel.providerId}::${targetModel.modelId} code=$realCode err=${lastError ?: "空响应/非2xx"}")
                if (idx < usedList.size - 1) {
                    kotlinx.coroutines.delay(150)
                }
            } catch (e: Exception) {
                lastError = e.message
                lastStatusCode = 502
                // ★ v1.265 异常（网络/超时）也走冷却
                // ★ v1.318.7 防护层2：非推理端点异常同样不污染模型健康
                if (isInferencePath) {
                    GatewayScheduler.markModelCooldown(targetModel.modelId, targetModel.providerId, 0)
                    GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
                    GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                    ModelUsageStats.record(database, targetModel.providerId, targetModel.modelId, false,
                        System.currentTimeMillis() - attemptStartMs, 502)
                }
                println("[Gateway] 上游异常 ${targetModel.providerId}::${targetModel.modelId} → ${e.message}")
            } finally {
                // ★ v1.318.3 【不再在这里摘灯】旧实现在每次尝试的 finally 里 complete，
                //   导致故障转移期间首页卡片「消失→再出现」反复闪（綦桐：请求一次显示一次）。
                //   现在改为「按请求」追踪：切换模型只更新这条记录，整个请求结束才摘灯。
                //   摘灯动作统一放在 proxyRequest 的最外层 finally（见 reqInflightId）。
                // ★ v1.318.5 释放服务商并发名额（acquireProvider 放行后才会有占用）
                if (providerSlotHeld) {
                    runCatching {
                        com.qitong.gateway.rate.RateLimiter.releaseProvider(
                            database, provider.id, provider.maxConcurrency
                        )
                    }
                }
            }
            idx++
            // ★ v1.262 首选池试完仍无命中 → 自动扩到全量兜底池继续（彻底解决池小全挂就空白）
            if (idx >= usedList.size && usedList === attemptModels && poolExtended.size > attemptModels.size) {
                println("[Gateway] 首选池全失败 → 扩到兜底池 ${poolExtended.size} 个继续尝试")
                usedList = poolExtended
                idx = 0
            } else if (idx >= usedList.size && isInferencePath) {
                // ★ v1.318.17 【一直重试不放弃】整池（首选+兜底）全部尝试完一轮仍失败时不直接放弃：
                //   进入下一轮「整池重试」，间隔按轮次指数退避（默认 1s→2s→4s，上限 15s），
                //   默认最多 3 轮（gateway_config pool_retry_rounds）。只在用户明确要求的
                //   「重试几百上千次仍无果」前才会真正落到「所有上游模型均不可用」。
                val maxRounds = runCatching { database.getConfig("pool_retry_rounds", "3").trim().toInt() }
                    .getOrDefault(3).coerceIn(0, 20)
                if (outerRound < maxRounds) {
                    outerRound++
                    val baseWait = runCatching { database.getConfig("upstream_retry_delay_ms", "600").trim().toLong() }
                        .getOrDefault(600L).coerceIn(200L, 30_000L)
                    val wait = (baseWait shl (outerRound - 1)).coerceAtMost(15_000L)
                    println("[Gateway] 整池第 ${outerRound - 1} 轮全部失败 → 等待 ${wait}ms 后开始第 $outerRound / $maxRounds 轮整池重试")
                    kotlinx.coroutines.delay(wait)
                    // 下一轮把全量已启用模型都带上（含先前因冷却被过滤掉的），真正做到「一轮不行再整池重打」
                    usedList = (attemptModels + poolExtended + models.filter { it.isEnabled && !CapabilityRouter.excluded(it, need, database) })
                        .distinctBy { it.providerId to it.modelId }
                    idx = 0
                }
            }
        }
        } finally {
            // ★ v1.318.3 整个请求结束才摘灯（成功 return / 循环耗尽 / 异常 三条路径都会走到这里）
            runCatching { InFlightTracker.complete(inflightReqId) }
        }

        // 全部失败：返回中文友好提示（含尝试过的模型），格式像正常AI回答（HTTP 200 + chat completion），绝不报错/空白
        val triedList = attemptedModels.distinct().joinToString("、")
        // ★ v1.318.12 【单选返回空白 · 缺陷C】提示里带上真实失败原因与状态码，
        //   用户至少知道「是上游 429 配额打光了」还是「网络不通」，而不是只看到一句「不可用」。
        val reasonText = buildString {
            val c = lastStatusCode
            // ★ v1.318.12 文案不加嵌套括号（用户日常可见）：一律「原因 + 空格 + 码」
            when (c) {
                429 -> append("上游限流 429，配额/TPM 已用尽")
                402 -> append("上游余额或配额不足 402")
                401, 403 -> append("上游鉴权失败 $c")
                404 -> append("上游接口或模型不存在 404")
                504 -> append("上游响应超时 504")
                else -> if (c >= 500) append("上游服务异常 $c") else append("上游无有效返回")
            }
            val le = lastError
            if (!le.isNullOrBlank()) append("：").append(le.take(120))
        }
        val hint = "所有上游模型均不可用，已自动尝试：${triedList.ifBlank { "无可用模型" }}（$reasonText）。请稍后重试或检查服务商配置。"
        // 判断客户端请求路径类型，返回对应格式的"正常回答"
        val isChatPath = path.endsWith("chat/completions") || path.endsWith("completions")
        if (stream) {
            // 流式：以 SSE 格式返回一段友好提示（客户端正常显示）
            call.response.headers.append("Content-Type", "text/event-stream; charset=utf-8")
            call.response.headers.append("Cache-Control", "no-cache")
            call.response.headers.append("Connection", "keep-alive")
            try {
                call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                    val chunk = buildJsonObject {
                        put("id", JsonPrimitive("chatcmpl-fallback-" + System.currentTimeMillis()))
                        put("object", JsonPrimitive("chat.completion.chunk"))
                        put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                        put("model", JsonPrimitive(modelId))
                        put("choices", JsonArray(listOf(buildJsonObject {
                            put("index", JsonPrimitive(0))
                            put("delta", buildJsonObject { put("content", JsonPrimitive(hint)) })
                            put("finish_reason", JsonNull)
                        })))
                    }.toString()
                    // ★ v1.318.12 【单选返回空白 · 缺陷A】兜底提示必须带 "data: " 前缀。
                    //   旧代码直接 writeFully(chunk) —— 裸 JSON 不是合法 SSE 帧，客户端按 SSE 解析时
                    //   一个 data 帧都收不到 → 用户看到的就是「空白」。
                    //   （同文件 2126 行 v1.296b 早有同样教训：「SSE 必须带 data: 前缀，否则客户端解析不到内容」）
                    writeFully(("data: " + chunk + "\n\n").toByteArray(Charsets.UTF_8))
                    flush()
                    val done = "data: [DONE]\n\n"
                    writeFully(done.toByteArray(Charsets.UTF_8))
                    flush()
                }
            } catch (_: Exception) {}
        } else {
            val fallbackBody = if (isChatPath) {
                buildJsonObject {
                    put("id", JsonPrimitive("chatcmpl-fallback-" + System.currentTimeMillis()))
                    put("object", JsonPrimitive("chat.completion"))
                    put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                    put("model", JsonPrimitive(modelId))
                    put("choices", JsonArray(listOf(buildJsonObject {
                        put("index", JsonPrimitive(0))
                        put("message", buildJsonObject {
                            put("role", JsonPrimitive("assistant"))
                            put("content", JsonPrimitive(hint))
                        })
                        put("finish_reason", JsonPrimitive("stop"))
                    })))
                    put("usage", buildJsonObject {
                        put("prompt_tokens", JsonPrimitive(0))
                        put("completion_tokens", JsonPrimitive(hint.length))
                        put("total_tokens", JsonPrimitive(hint.length))
                    })
                }
            } else {
                buildJsonObject {
                    put("id", JsonPrimitive("cmpl-fallback-" + System.currentTimeMillis()))
                    put("object", JsonPrimitive("text_completion"))
                    put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                    put("model", JsonPrimitive(modelId))
                    put("choices", JsonArray(listOf(buildJsonObject {
                        put("index", JsonPrimitive(0))
                        put("text", JsonPrimitive(hint))
                        put("finish_reason", JsonPrimitive("stop"))
                    })))
                }
            }
            respondJson(call, fallbackBody.toString(), HttpStatusCode.OK.value)
        }
    }

    /** ★ v1.299 按服务商配置注入生成参数（temperature/top_p/max_tokens 等，仅启用项覆盖）
     *  genParams 结构：{"max_tokens":{"enabled":true,"value":4096},"temperature":{"enabled":true,"value":0.7},...}
     *  仅对 chat/completions 类请求（含 messages）生效；其它接口原样返回 */
    private fun applyProviderGenParams(provider: Provider, bodyStr: String, targetModel: AiModel): String {
        if (provider.genParams.isBlank()) return bodyStr
        val enabledMap = runCatching {
            val root = json.parseToJsonElement(provider.genParams).jsonObject
            root.entries.mapNotNull { (k, v) ->
                val obj = runCatching { v.jsonObject }.getOrNull() ?: return@mapNotNull null
                val en = runCatching { obj["enabled"]!!.jsonPrimitive.content.toBooleanStrictOrNull() ?: false }.getOrNull() ?: false
                if (!en) return@mapNotNull null
                val value = obj["value"] ?: return@mapNotNull null
                k to value
            }.toMap()
        }.getOrElse { emptyMap() }
        if (enabledMap.isEmpty()) return bodyStr
        return runCatching {
            val root = json.parseToJsonElement(bodyStr).jsonObject
            if (!root.containsKey("messages")) return bodyStr
            val mutable = root.toMutableMap()
            // max_tokens：若模型支持上下文且未指定，用 genParams；否则按配置
            enabledMap.forEach { (k, v) ->
                if (k == "max_tokens") {
                    // 上下文上限收缩：不超过服务商上下文上限（v1.316 起两字段合并，contextLen 作旧数据兜底）
                    val ctxCap = if (provider.maxContextLen > 0) provider.maxContextLen else provider.contextLen
                    val req = runCatching { v.jsonPrimitive.content.toLong() }.getOrNull() ?: 0L
                    val finalMax = if (ctxCap > 0 && req > ctxCap) ctxCap else req
                    if (finalMax > 0) mutable["max_tokens"] = JsonPrimitive(finalMax)
                } else {
                    mutable[k] = v
                }
            }
            JsonObject(mutable).toString()
        }.getOrElse { bodyStr }
    }

    // ===================== ★ v1.314 调度增强 =====================

    /** 返回体体检结论 */
    private data class RespVerdict(
        val hardFail: Boolean = false,
        val empty: Boolean = false,
        val truncated: Boolean = false,
        val toolMiss: Boolean = false,
    )

    /**
     * ★ v1.314 返回体自判：HTTP 200 不等于这次请求成功了。
     *   1) 空回复（没有正文、没有 tool_calls、finish_reason 也不是 tool_calls）→ 硬失败，换模型重试
     *   2) 请求带 tools，且 tool_choice 明确要求调用，却没有 tool_calls → 硬失败，撤销该模型工具位
     *   3) 请求带 tools 但 tool_choice=auto，模型选择直接回答 → 只记「工具没发起」的软信号，不打断用户
     *   4) finish_reason=length → 记截断信号（这次仍可用，但调度会知道它容易讲不完）
     */
    private fun inspectResponse(respBody: String, need: CapabilityRouter.Need, reqBody: JsonObject): RespVerdict {
        return runCatching {
            val root = json.parseToJsonElement(respBody).jsonObject
            val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return RespVerdict()
            val msg = choice["message"]?.jsonObject
            val content = msg?.get("content")?.let { if (it is JsonPrimitive) it.contentOrNull ?: "" else "" } ?: ""
            val toolCalls = runCatching { msg?.get("tool_calls")?.jsonArray }.getOrNull()
            val hasTools = toolCalls != null && toolCalls.isNotEmpty()
            val finish = choice["finish_reason"]?.jsonPrimitive?.contentOrNull ?: ""
            val strictTool = need.tool && runCatching {
                val s = reqBody["tool_choice"]?.toString() ?: ""
                s.contains("required") || (s.contains("\"type\":\"function\"") && !s.contains("auto"))
            }.getOrDefault(false)
            val truncated = finish == "length"
            // 纯文本请求只记截断信号，不做“空回复”硬判（有些推理模型把内容放 reasoning 字段）
            if (!need.needsCapability) return RespVerdict(truncated = truncated)
            val empty = content.isBlank() && !hasTools && finish != "tool_calls"
            val toolMiss = need.tool && !hasTools
            RespVerdict(
                hardFail = empty || (strictTool && toolMiss),
                empty = empty,
                truncated = truncated,
                toolMiss = toolMiss,
            )
        }.getOrDefault(RespVerdict())
    }

    /**
     * ★ v1.314 切换护栏：不因为「另一个模型快一点」就换掉正在干活的那个。
     *
     * 规则（按顺序）：
     *   1) 只对 qtai-sj 这类多候选场景生效（单候选直接返回）
     *   2) 当前模型必须在候选里、健康、不冷却、满足本次能力、没有连续失败
     *   3) 挑战者综合分必须领先 ≥ qtai_sj_switch_margin（默认 12 分，可配）才允许换
     *      —— 当前模型在该档需求下真实成功率高（≥80%）时，阈值再加 50%，越稳越不折腾
     *   4) 挑战者自己连续失败过 → 不换
     * 关掉护栏：qtai_sj_sticky_enabled=0；分数线：qtai_sj_switch_margin
     */
    private fun applyStickyGuard(list: List<AiModel>, need: CapabilityRouter.Need, database: Database): List<AiModel> {
        if (list.size < 2) return list
        if (database.getConfig("qtai_sj_sticky_enabled", "1").trim().let { it == "0" || it == "false" }) return list
        val curKey = lastServedKey
        if (curKey.isBlank()) return list
        val cur = list.firstOrNull { GatewayScheduler.routeKey(it.providerId, it.modelId) == curKey } ?: return list
        val curH = GatewayScheduler.healthOf(cur.providerId, cur.modelId)
        if (curH != null && !curH.isHealthy) return list
        if (GatewayScheduler.isCoolingDown(cur.modelId, cur.providerId)) return list
        if (!CapabilityRouter.satisfies(cur, need)) return list
        val curStat = ModelUsageStats.statOf(cur.providerId, cur.modelId)
        if (curStat != null && curStat.failStreak > 0) return list

        val challenger = list.firstOrNull { GatewayScheduler.routeKey(it.providerId, it.modelId) != curKey } ?: return list
        val chStat = ModelUsageStats.statOf(challenger.providerId, challenger.modelId)
        if (chStat != null && chStat.failStreak > 0) {
            println("[Sticky] 挑战者 ${challenger.modelId} 有连续失败，保持 $curKey")
            return listOf(cur) + list.filter { it !== cur }
        }
        val margin = runCatching { database.getConfig("qtai_sj_switch_margin", "12").trim().toDouble() }
            .getOrDefault(12.0).coerceIn(0.0, 40.0)
        val tag = when {
            need.tool -> "tool"; need.vision -> "vision"; need.audio -> "audio"; else -> ""
        }
        val curNeedRate = if (tag.isNotBlank() && curStat != null) curStat.rateOf(tag) else -1.0
        val effMargin = if (curNeedRate >= 0.8) margin * 1.5 else margin

        val curScore = CapabilityRouter.score(cur, curH, curStat, need)
        val chScore = CapabilityRouter.score(challenger, GatewayScheduler.healthOf(challenger.providerId, challenger.modelId), chStat, need)
        return if (chScore - curScore < effMargin) {
            println("[Sticky] 保持 ${cur.modelId}（${Math.round(curScore * 10) / 10.0}）而非 ${challenger.modelId}（${Math.round(chScore * 10) / 10.0}）：领先不足 ${Math.round(effMargin * 10) / 10.0} 分 · 需求=${need.describe()}")
            listOf(cur) + list.filter { it !== cur }
        } else {
            println("[Sticky] 允许切换 → ${challenger.modelId}（${Math.round(chScore * 10) / 10.0} vs ${Math.round(curScore * 10) / 10.0}，阈值 ${Math.round(effMargin * 10) / 10.0}）")
            list
        }
    }

    /** 转发单个上游（含流式/非流式处理），返回是否成功 */
    private suspend fun forwardToUpstream(
        call: ApplicationCall,
        provider: Provider,
        targetModel: AiModel,
        bodyStr: String,
        body: JsonObject,
        modelId: String,
        stream: Boolean,
        path: String,
        ownerUser: User? = null,
        apiKeyLabel: String = "",  // ★ v1.115 并发安全：调用方传入（原全局 volatile 会被并发请求覆盖）
        need: CapabilityRouter.Need = CapabilityRouter.Need(),  // ★ v1.314 本次需求（用于响应质检与分档统计）
        inflightReqId: String = "",  // ★ v1.318.3 请求级在途 id（首页「等待/调用中」用）
        outcome: AttemptOutcome = AttemptOutcome()  // ★ v1.318.12 按请求传递的真实上游状态码（替代类级字段）
    ): Boolean {
        val startMs = System.currentTimeMillis()
        val upstreamUrl = provider.resolvedBaseUrl.trimEnd('/')
        val chatPath = provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"

        // 转发路径：具体接口用固定路径，chat/completions用chatPath，其余透传
        val targetPath = when {
            path.endsWith("chat/completions") || path.endsWith("completions") -> chatPath
            path.endsWith("messages") && path.startsWith("/v1/") -> "/v1/messages"
            else -> path
        }

        // 替换body中的model为真实尝试的模型ID（★ v1.160 具体模型故障转移也要替换！否则上游收到不存在的模型名会报错/卡住）
        // 原逻辑只替换 qtai-sj；现在只要实际尝试的模型 ≠ 请求模型，就替换 body 的 model 字段
        val bodyModel = body["model"]?.jsonPrimitive?.content ?: ""
        val finalBody = if (bodyModel == "qtai-sj" || bodyModel.isBlank() || (targetModel.modelId != bodyModel)) {
            replaceModelInBody(bodyStr, targetModel.modelId)
        } else {
            sanitizeRequestBody(bodyStr)
        }

        // ★ v1.318.15 代理接入：按服务商查绑定的代理档案；命中就用该代理的客户端，没命中沿用旧逻辑
        //   v1.318.15 补充：改为调用统一入口 getClientForProvider（代理解析钩子在 Main 注入），
        //   避免这里有第二份重复的 ProxyConfig 组装逻辑。
        val client = runCatching {
            com.qitong.gateway.network.UpstreamClient.getClientForProvider(provider.id, targetModel.useProxy, stream)
        }.getOrElse {
            com.qitong.gateway.network.UpstreamClient.getClient(useProxy = targetModel.useProxy, stream = stream)
        }
        val uploadBytes = finalBody.toByteArray(Charsets.UTF_8).size.toLong()

        // ★ v1.318.9 【多 key 池改造】对齐用户需求「key 线路可以多线路同时连 / 上游卡了自动等待重试」
        //   旧实现（v1.299）只有「随机挑一个 key」，撞 429 就判模型失败换下一个模型 ——
        //   用户看到的就是「有时候通有时候不通」「突然空白」（线上实测 deepseek-flash 撞
        //   tpm exhausted / RateLimitExceeded.EndpointTPMExceeded 后直接 fallback）。
        //   现在改用 KeyPoolManager：
        //     · 轮转分配（round-robin）→ 每个 key 均匀用到，不会让某个 key 先耗尽；
        //     · 失败按状态码冷却（429→60s / 401·403→10min / 402→5min / 5xx→30s / 网络→15s）；
        //     · 一次请求内可换池内其他 key **重试**，全都失败才判该模型失败。
        //   池为空/未启用时退化为单 key（行为与旧版一致）。
        // ★ v1.318.17 多 Key 优先：先取「当前用户自己的多 key」→「系统多 key」→ 旧密钥池 → 服务商主 key。
        //   多 key 余额/积分优先扣减（用户明确要求：与默认服务商 key 重叠时优先匹配多 key 的额度）。
        //   额度耗尽的 key 会被自动跳过（额度到顶自动切别的线路/模型）。
        val keyCandList = runCatching {
            MultiKeyManager.keyCandidates(database, provider.id, ownerUser?.id ?: 0L, provider.apiKey, provider.keyPoolEnabled, provider.keyPool)
        }.getOrDefault(emptyList())
        val keyCandidates = keyCandList.map { it.key }.ifEmpty {
            runCatching {
                KeyPoolManager.candidates(provider.id, provider.apiKey, provider.keyPoolEnabled, provider.keyPool)
            }.getOrDefault(emptyList()).ifEmpty {
                listOfNotNull(provider.apiKey?.takeIf { it.isNotBlank() })
            }
        }
        var usedKeyId = 0L
        var usedKeyOwner = 0L
        val keyIdByValue: Map<String, Long> = keyCandList.associate { it.key to it.id }
        val keyOwnerByValue: Map<String, Long> = keyCandList.associate { it.key to it.ownerId }
        // 兼容旧变量名（上下文超限重试分支仍在用）
        val effectiveKey = keyCandidates.firstOrNull()

        // ★ v1.318.9【补齐服务商设置里「只存不生效」的字段：是否支持 system 角色】
        //   这个开关以前只在后台表单里存着、转发时从未读取 —— 纯摆设（綦桐要求「服务商设置里
        //   所有功能看是否已对接并可用」）。现在真正生效：
        //     · 服务商声明「不支持 system 角色」→ 把 messages 里的 system 内容合并进第一条 user，
        //       避免上游直接 400（部分国产/兼容实现只接受 user/assistant）。
        //     · 默认不勾 = 支持（保持原有行为，绝不改变现有正常链路）。
        val finalBodyStr0 = finalBody
        val bodyForProvider = runCatching {
            if (provider.supportsSystemRole) return@runCatching finalBodyStr0
            val root = json.parseToJsonElement(finalBodyStr0).jsonObject
            val msgs = root["messages"]?.jsonArray ?: return@runCatching finalBodyStr0
            if (msgs.none { (it as? kotlinx.serialization.json.JsonObject)?.get("role")?.jsonPrimitive?.content == "system" }) {
                return@runCatching finalBodyStr0
            }
            val sysTexts = msgs.mapNotNull { el ->
                val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                if (o["role"]?.jsonPrimitive?.content != "system") return@mapNotNull null
                o["content"]?.let { if (it is kotlinx.serialization.json.JsonPrimitive) it.content else it.toString() }
            }
            val rest = msgs.filterNot { (it as? kotlinx.serialization.json.JsonObject)?.get("role")?.jsonPrimitive?.content == "system" }
            val merged = buildJsonArray {
                val sysPrefix = sysTexts.joinToString("\n").trim()
                var prepended = false
                for (el in rest) {
                    val o = el as? kotlinx.serialization.json.JsonObject
                    if (!prepended && o != null && o["role"]?.jsonPrimitive?.content == "user") {
                        val c = o["content"]
                        val txt = if (c is kotlinx.serialization.json.JsonPrimitive) c.content else c?.toString() ?: ""
                        add(buildJsonObject {
                            o.forEach { (k, v) -> if (k != "content") put(k, v) }
                            put("content", kotlinx.serialization.json.JsonPrimitive("$sysPrefix\n\n$txt"))
                        })
                        prepended = true
                    } else add(el)
                }
                if (!prepended && sysPrefix.isNotBlank()) {
                    add(buildJsonObject {
                        put("role", kotlinx.serialization.json.JsonPrimitive("user"))
                        put("content", kotlinx.serialization.json.JsonPrimitive(sysPrefix))
                    })
                }
            }
            val outMap = root.toMutableMap()
            outMap["messages"] = merged
            println("[Gateway] 服务商 ${provider.name} 声明不支持 system 角色 → 已把 system 合并进 user（${sysTexts.size} 条）")
            kotlinx.serialization.json.JsonObject(outMap).toString()
        }.getOrElse { finalBodyStr0 }

        // ★ v1.316.0 【关键修复】转发前按模型上下文裁剪输入。
        //   之前 body 从不裁剪，20 万 token 的历史原样发给 20 万窗口的上游 → 必然 400：
        //   "maximum context length is 200000 tokens. However, your prompt contains at least 200001 input tokens"。
        //   现在超预算就先丢最旧历史、必要时截断最后一条，保住 system 与本次提问。
        val genParamsMaxOut = runCatching {
            val root = json.parseToJsonElement(provider.genParams).jsonObject
            val mt = root["max_tokens"]?.jsonObject
            val en = mt?.get("enabled")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            if (en) mt?.get("value")?.jsonPrimitive?.content?.toIntOrNull() ?: 0 else 0
        }.getOrDefault(0)
        val trimRes = runCatching {
            // ★ v1.318.6 【上下文限制总开关】
            //   context_limit_enabled=false（默认）→ 完全不裁剪、不排队，原样转发（真正「不拦 token」）
            //   context_limit_enabled=true         → 按模型/服务商上下文窗口裁剪，超出的进延迟队列（不删除）
            //   綦桐原话：「模型的单独上下文也按照 k，然后服务商的也按照 k，是给上下文限制装开关，
            //   开启就启用限速拦截，不开启不拦截 token，对于超出的 token 排队提交，但不要删除」
            val ctxLimitOn = runCatching { database.getConfig("context_limit_enabled", "false").toBoolean() }.getOrDefault(false)
            if (!ctxLimitOn) {
                ContextTrimmer.Result(bodyForProvider)
            } else {
                // 延迟队列按「用户 + 模型」隔离：不同用户的对话历史绝不串台
                val scopeUid = ownerUser?.id ?: 0L
                ContextTrimmer.trim(
                    bodyForProvider, targetModel, provider.maxContextLen, genParamsMaxOut,
                    queueScope = "u${scopeUid}:${targetModel.providerId}::${targetModel.modelId}"
                )
            }
        }.getOrElse { ContextTrimmer.Result(bodyForProvider) }
        if (trimRes.trimmed) {
            println("[Gateway] 上下文裁剪 ${targetModel.providerId}::${targetModel.modelId} " +
                "≈${trimRes.estBefore}→${trimRes.estAfter}tok（预算${trimRes.budget}，移出${trimRes.droppedMessages}条" +
                "，排队${trimRes.queuedMessages}条（队列共 ${ContextTrimmer.queueSize(trimRes.queueId)} 条）" +
                "${if (trimRes.note.isNotBlank()) "，${trimRes.note}" else ""}）")
        } else if (trimRes.note.isNotBlank() && trimRes.note != "非 messages 接口，跳过裁剪") {
            println("[Gateway] 上下文未裁剪 ${targetModel.providerId}::${targetModel.modelId}：${trimRes.note}")
        }
        val bodyAfterTrim = trimRes.body

        // ★ v1.299 注入服务商级生成参数 + 上下文长度（仅对启用的参数键生效）
        val finalBodyStr = applyProviderGenParams(provider, bodyAfterTrim, targetModel)
        // ★ v1.318.9 【多 key 池改造 · 核心】把「一次只用一把 key」改成「多把 key 依次尝试」
        //   一轮请求内：拿候选 key → 发请求 → 若失败且是 key 层面的错（429/401/402/5xx/网络），
        //   标记该 key 冷却 + 换下一把 key 立刻重试（不换模型、不让用户看到错误）。
        //   只有「所有 key 都失败」或「成功但不是 key 问题（如 400 参数错）」才跳出循环。
        //
        //   这样用户语义上就是「多线路同时在跑 / 一条不通自动换一条」，
        //   既不会因为单把 key 的 TPM 用完就断，也不会因为一次抖动就空白。
        var responseOrNull: okhttp3.Response? = null
        var usedKey = ""
        val keyTriedNotes = mutableListOf<String>()
        for ((keyIdx, tryKey) in keyCandidates.withIndex()) {
            val req = okhttp3.Request.Builder()
                .url("$upstreamUrl$targetPath")
                .post(finalBodyStr.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT))
                .apply {
                    if (tryKey.isNotBlank()) header("Authorization", "Bearer $tryKey")
                    if (stream) header("Accept", "text/event-stream")
                }
                .build()
            val r = withContext(Dispatchers.IO) { runCatching { client.newCall(req).execute() }.getOrNull() }
            if (r == null) {
                // 网络层失败（连不上/超时）：标记该 key 冷却，换下一把
                KeyPoolManager.markFailure(provider.id, tryKey, 0)
                keyTriedNotes.add("#${keyIdx + 1}网络失败")
                if (keyIdx < keyCandidates.size - 1) {
                    val waitMs = runCatching { database.getConfig("key_retry_delay_ms", "300").trim().toLong() }.getOrDefault(300L)
                    println("[Gateway] key#${keyIdx + 1} 网络失败 → ${waitMs}ms 后换下一把 key 重试（P${provider.id}::${targetModel.modelId}）")
                    kotlinx.coroutines.delay(waitMs)
                }
                continue
            }
            if (r.isSuccessful) {
                KeyPoolManager.markSuccess(provider.id, tryKey)
                responseOrNull = r
                usedKey = tryKey
                usedKeyId = keyIdByValue[tryKey] ?: 0L
                usedKeyOwner = keyOwnerByValue[tryKey] ?: 0L
                if (keyIdx > 0) {
                    println("[Gateway] key#${keyIdx + 1} 命中成功（前 ${keyIdx} 把失败：${keyTriedNotes.joinToString("、")}）")
                }
                break
            }
            // 非 2xx：判断是否「key 层面」的错，是则换 key 重试
            val code = r.code
            val errBody = runCatching { r.peekBody(300).string() }.getOrNull().orEmpty()
            val keyLevelError = code == 429 || code == 401 || code == 402 || code == 403 ||
                code in 500..599 || errBody.contains("tpm", true) || errBody.contains("rpm", true) ||
                errBody.contains("quota", true) || errBody.contains("rate_limit", true)
            if (keyLevelError && keyIdx < keyCandidates.size - 1) {
                val cdSec = KeyPoolManager.markFailure(provider.id, tryKey, code)
                runCatching { r.close() }
                keyTriedNotes.add("#${keyIdx + 1}code=$code")
                val waitMs = runCatching { database.getConfig("key_retry_delay_ms", "300").trim().toLong() }.getOrDefault(300L)
                println("[Gateway] key#${keyIdx + 1} 失败 code=$code（冷却 ${cdSec}s）→ ${waitMs}ms 后换下一把 key 重试（共 ${keyCandidates.size} 把）")
                kotlinx.coroutines.delay(waitMs)
                continue
            }
            // 非 key 层面错误 或 已是最后一把：保留该 response 交给外层逻辑（会让模型冷却/换模型）
            if (code == 429 || code == 401 || code == 402 || code == 403 || code in 500..599) {
                KeyPoolManager.markFailure(provider.id, tryKey, code)
            }
            responseOrNull = r
            usedKey = tryKey
            break
        }

        val resp0 = responseOrNull ?: run {
            // 所有 key 都网络层失败
            println("[Gateway] P${provider.id} 全部 ${keyCandidates.size} 把 key 均网络失败（${keyTriedNotes.joinToString("、")}）")
            return false
        }
        var response = resp0

        // ★ v1.316.0 isSuccess 必须可重算：上下文超限重试成功后 response 会换成 r2，
        //   若沿用重试前的旧值，会把「重试成功」误判成失败（本轮实测踩过：日志出现「上游失败 code=200」）。
        var isSuccess = response.isSuccessful
        recordTraffic(upload = uploadBytes)
        // ★ v1.265 供故障转移读取真实上游状态码（用于失败分类冷却：429/5xx/401 区分）
        outcome.code = response.code
        if (!isSuccess) {
            val errPreview = runCatching { response.peekBody(400).string() }.getOrNull().orEmpty()
            println("[Gateway] 上游返回非2xx: ${provider.id}::${targetModel.modelId} code=${response.code} body=${errPreview.take(160)}")
            // ★ v1.316.0 上下文超限兜底重试：模型声明的窗口可能小于上游真实限制（或估算偏小），
            //   上游明确报 context_length / maximum context 超限时，按「更小预算」强制再裁一次并立即重试一次。
            //   这样做的好处：用户不会看到那条英文 400 报错，而是一次自动恢复。
            if (response.code == 400 || response.code == 413) {
                val ctxLimitOn2 = runCatching { database.getConfig("context_limit_enabled", "false").toBoolean() }.getOrDefault(false)
                val low = errPreview.lowercase()
                val ctxOver = low.contains("context length") || low.contains("maximum context") ||
                    low.contains("prompt is too long") || low.contains("input tokens")
                // ★ v1.318.6 开关关闭时不自动强裁（用户明确要求「不开启不拦截 token」），
                //   只在开关打开时才做收缩重试。
                if (ctxOver && ctxLimitOn2) {
                    runCatching { response.close() }
                    println("[Gateway] 判定上游上下文超限 → 强制收缩预算后重试一次")
                    val shrink = (targetModel.contextWindow.toLong().takeIf { it > 0 }
                        ?: provider.maxContextLen.takeIf { it > 0 } ?: 0L)
                    val retryBudgetCap = if (shrink > 0) (shrink * 0.6).toLong() else 0L
                    val retryBody = runCatching {
                        ContextTrimmer.forceFit(bodyForProvider, retryBudgetCap)
                    }.getOrNull()
                    if (retryBody != null) {
                        // 重试请求复用同一套参数注入（不再二次裁剪，已经强裁过）
                        val retryFinal = runCatching { applyProviderGenParams(provider, retryBody, targetModel) }.getOrDefault(retryBody)
                        val retryReq = okhttp3.Request.Builder()
                                .url("$upstreamUrl$targetPath")
                                .post(retryFinal.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT))
                                .apply {
                                    // ★ v1.318.9 用本轮实际成功的那把 key（而不是候选第一把）
                                    val rk = usedKey.ifBlank { effectiveKey ?: "" }
                                    if (rk.isNotBlank()) header("Authorization", "Bearer $rk")
                                    if (stream) header("Accept", "text/event-stream")
                                }
                                .build()
                        val r2 = withContext(Dispatchers.IO) { runCatching { client.newCall(retryReq).execute() }.getOrNull() }
                        if (r2 != null && r2.isSuccessful) {
                            // ★ 重试成功：用 r2 覆盖 response 引用，让下方同一套成功处理逻辑接手
                            outcome.code = r2.code
                            println("[Gateway] 收缩重试成功 code=${r2.code} → 继续走成功分支")
                            response = r2
                            isSuccess = true   // 重算：否则下方仍按失败处理
                        } else {
                            println("[Gateway] 收缩重试仍失败 code=${r2?.code} body=${r2?.let { runCatching { it.peekBody(160).string() }.getOrNull() }}")
                            r2?.let { runCatching { it.close() } }
                            return false
                        }
                    } else {
                        return false
                    }
                }
            }
        }

        if (isSuccess) {
            GatewayScheduler.markModelSuccess(targetModel.modelId, targetModel.providerId, System.currentTimeMillis() - startMs)
            GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, true)

            val respContentType = response.header("Content-Type") ?: "application/json"
            val respCode = response.code

            // 用量统计变量（真实字节 + token）
            var downloadBytes = 0L
            var promptTokens = 0
            var completionTokens = 0
            var totalTokens = 0

            if (stream && respContentType.contains("text/event-stream")) {
                // ★ v1.107 修复空白bug：先探测上游响应体是否真的非空（200但空SSE=模型不可用，视为失败走故障转移/友好提示）
                val bufferedSrc = response.body?.source()
                val hasContent = runCatching {
                    withContext(Dispatchers.IO) {
                        if (bufferedSrc == null) false
                        else {
                            bufferedSrc.request(1)
                            !bufferedSrc.exhausted()
                        }
                    }
                }.getOrDefault(false)
                if (!hasContent) {
                    // 空响应=上游没产出，标记失败并返回 false（触发故障转移/友好提示，绝不空白）
                    GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
                    GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                    return false
                }
                // ★ v1.318.4 【首次空白修复 · 核心】预读门控 —— 必须在提交响应头之前判定。
                //   有的上游会正常返回 200 + `data: [DONE]`，但一个 content 都不给（额度耗尽/风控拦截/空模型），
                //   以前 `hasContent` 只判断「有没有字节」，于是空壳流被判成功 → 綦桐看到的「第一次请求直接空白」。
                //
                //   为什么要预读而不是边转边判：一旦写了响应头/推了字节，客户端就开始收，
                //   后面再判失败换模型，客户端会因为已收到 `data: [DONE]` 而停读，第二段内容看不到 → 还是空白。
                //   所以在提交响应头之前，先把上游字节读进 preBuf，确认「有正文」才真正开始转发；
                //   若读到 EOF 仍无正文 → 一个字节都没发出去，可以干净 return false 换模型重试。
                //
                // 判断一块 SSE 字节里是否含「真正的正文/工具调用」（排除只有 role 的空壳首块）
                fun chunkHasBody(s: String): Boolean {
                    if (!s.contains("\"content\"") && !s.contains("\"tool_calls\"")) return false
                    val deltaPart = s.substringAfter("\"delta\":", "")
                    if (deltaPart.contains("\"tool_calls\"")) return true
                    val cIdx = deltaPart.indexOf("\"content\":")
                    if (cIdx < 0) return false
                    val rest = deltaPart.substring(cIdx + "\"content\":".length)
                    // "content":null 不算正文
                    if (rest.startsWith("null")) return false
                    // 取出引号内字符串，非空才算正文
                    val q = rest.indexOf('"')
                    if (q < 0) return false
                    var i = q + 1
                    val sb2 = StringBuilder()
                    while (i < rest.length) {
                        val ch = rest[i]
                        if (ch == '\\' && i + 1 < rest.length) { sb2.append(rest[i + 1]); i += 2; continue }
                        if (ch == '"') break
                        sb2.append(ch); i++
                    }
                    return sb2.isNotEmpty()
                }
                val preBuf = java.io.ByteArrayOutputStream()
                var hadContent = false
                var preEof = false
                var preBroken = false
                // ★ v1.318.4 预读窗口：最多等 12 秒或 32KB。
                //   为什么要窗口：预读期间响应头未提交、心跳还没开始，客户端会干等。
                //   秒回空壳（绝大多数「首次空白」就是这种，上游 200+DONE 却一个 content 都不给）
                //   会在窗口内立刻被抓出来干净换模型；真慢热模型超窗就放行进正常转发，由心跳保活。
                val preDeadline = System.currentTimeMillis() + 12_000L
                runCatching {
                    withContext(Dispatchers.IO) {
                        val src = bufferedSrc
                        if (src != null) {
                            src.timeout().timeout(180, TimeUnit.SECONDS)
                            val pb = ByteArray(8192)
                            while (true) {
                                if (System.currentTimeMillis() > preDeadline) break
                                val pr = runCatching { src.read(pb) }
                                if (pr.isFailure) { preEof = true; preBroken = true; break }
                                val pn = pr.getOrDefault(-1)
                                if (pn < 0) { preEof = true; break }
                                if (pn > 0) {
                                    preBuf.write(pb, 0, pn)
                                    if (chunkHasBody(String(pb, 0, pn, Charsets.UTF_8))) { hadContent = true; break }
                                    if (preBuf.size() >= 32768) break
                                }
                                if (!src.request(1)) { preEof = true; break }
                            }
                        }
                    }
                }
                val preBytes = preBuf.toByteArray()
                // ★ v1.318.4 预读阶段就读到异常/EOF 且一个字正文都没有 → 这段流等于啥也没给，
                //   判失败换模型（此时响应头还没提交，客户端一个字节都没收到，能干净重试）。
                if (!hadContent && preEof) {
                    val why = if (preBroken) "流中断" else "正常收尾但无正文"
                    println("[Gateway] 上游空响应（${preBytes.size}B · $why）：${targetModel.providerId}::${targetModel.modelId}，判失败换模型")
                    GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
                    GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                    ModelUsageStats.recordQuality(targetModel.providerId, targetModel.modelId, true, false, false)
                    response.close()
                    return false
                }
                if (!hadContent && preBuf.size() >= 32768) {
                    println("[Gateway] 上游流无正文但持续产出（${preBytes.size}B，疑似非标准格式）：${targetModel.providerId}::${targetModel.modelId}，按放行处理")
                    hadContent = true
                }
                // ★ 流式 SSE 透传（字节流直通，最稳；对端断流不抛异常） ★
                call.response.headers.append("Content-Type", "text/event-stream; charset=utf-8")
                call.response.headers.append("Cache-Control", "no-cache")
                call.response.headers.append("Connection", "keep-alive")
                var sawToolDelta = false
                // ★ v1.318.3 上游流是否异常中断（区别于正常 EOF）——断流必须判失败走重试，
                //   否则用户看到的就是「跑着跑着就断了」但系统以为成功。
                var streamBroken = false
                // ★ v1.318.3 SSE 正常收尾标志：OpenAI 兼容流必须以 "data: [DONE]" 结束。
                //   上游半路掐连接时 read 只会返回 -1（EOF，不抛异常），光看异常抓不到断流，
                //   必须同时检查「有没有见到 [DONE]」。
                var sawDone = false
                // ★ v1.318.4 【首次空白修复】正文标志由上面的「预读门控」在提交响应头前判定完毕，
                //   这里沿用同一个 hadContent（true 表示上游确实吐出过正文/工具调用）。
                try {
                    call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                        // ★ v1.318.4 预读门控放行：先把前面扣住验证过的字节原样补发（role 首块 + 已有正文），
                        //   保证客户端收到的报文与上游一致，不丢首块/不丢 usage。
                        if (preBytes.isNotEmpty()) {
                            runCatching { writeFully(preBytes); flush() }
                            runCatching { InFlightTracker.markStreaming(inflightReqId) }
                            // ★ v1.318.12 【单选返回空白 · 缺陷E】预读阶段扣住的字节也要计入 downloadBytes，
                            //   否则「只收到首块/少量字节」的流会走到 downloadBytes == 0L 分支，
                            //   被误判成「上游没给数据」（recordTraffic/用量统计失真，且触发 2028 行的空输出误判）。
                            downloadBytes += preBytes.size.toLong()
                        }
                        val source = bufferedSrc
                        if (source != null) {
                            val buf = ByteArray(8192)
                            var n: Int
                            val sb = StringBuilder()   // ★ v1.108 流式 token 统计：捕获 SSE 文本提取 usage
                            // ★ v1.160 流式空闲超时：上游无数据视为挂起
                            // ★ v1.318.1 对齐 APP 版「保持通话」：60s 太短，思考型模型首 token 就可能超 60s，
                            //   一断就变成用户看到的「出错断开」。放宽到 180s，并配合下方心跳保活。
                            source.timeout().timeout(180, TimeUnit.SECONDS)
                            // v1.318.1 SSE 心跳（协程版）：上游思考期间没有字节可转发，也要每 15s 给客户端发一行注释，
                            //   否则 Nginx/客户端读超时会把连接掐断 —— 这就是「保持通话不断话」。
                            //   writeFully/flush 是挂起函数，必须在本协程内调用，不能用 java.util.Timer。
                            val lastWriteAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
                            val beatJob = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                while (true) {
                                    kotlinx.coroutines.delay(15_000L)
                                    if (System.currentTimeMillis() - lastWriteAt.get() < 15_000L) continue
                                    val sent = runCatching {
                                        writeFully(": keep-alive\n\n".toByteArray(Charsets.UTF_8)); flush(); true
                                    }.getOrDefault(false)
                                    if (!sent) break
                                    lastWriteAt.set(System.currentTimeMillis())
                                }
                            }
                            try {
                                while (true) {
                                    // ★ v1.318.3 【流中断识别】旧代码用 runCatching{...} ?: -1 把「读异常(断流)」
                                    //   当成「上游正常结束」，于是上游半路断流时用户看到的是「跑着跑着就断了」却判成功。
                                    //   现在把异常单独捕获：正常 EOF 才算结束，异常要标记 streamBroken 走失败重试。
                                    val readRes = runCatching { source.read(buf) }
                                    if (readRes.isFailure) {
                                        streamBroken = true
                                        println("[Gateway] 上游流中断 ${targetModel.providerId}::${targetModel.modelId} → ${readRes.exceptionOrNull()?.message}")
                                        break
                                    }
                                    n = readRes.getOrDefault(-1)
                                    if (n < 0) break
                                    if (n > 0) {
                                        downloadBytes += n
                                        // 提取 SSE 数据行中的 usage（OpenAI 流式结尾会带 usage）
                                        val chunk = String(buf, 0, n, Charsets.UTF_8)
                                        if (chunk.contains("[DONE]")) sawDone = true
                                        if (!sawToolDelta && (chunk.contains("tool_calls") || chunk.contains("function"))) sawToolDelta = true
                                        sb.append(chunk)
                                        runCatching { writeFully(buf, 0, n); flush() }
                                        lastWriteAt.set(System.currentTimeMillis())
                                        // ★ v1.318.3 首字节到达 → 首页从「⏳ 等待上游响应」切到「🟢 正在调用」
                                        runCatching { InFlightTracker.markStreaming(inflightReqId) }
                                        val s = sb.toString()
                                        val uIdx = s.lastIndexOf("usage")
                                        if (uIdx >= 0) {
                                            val brace = s.indexOf('{', uIdx)
                                            if (brace >= 0) {
                                                var depth = 0
                                                var end = -1
                                                for (j in brace until s.length) {
                                                    when (s[j]) {
                                                        '{' -> depth++
                                                        '}' -> { depth--; if (depth == 0) { end = j; break } }
                                                    }
                                                }
                                                if (end > brace) {
                                                    runCatching {
                                                        val uo = org.json.JSONObject(s.substring(brace, end + 1))
                                                        val pt = uo.optInt("prompt_tokens", 0)
                                                        val ct = uo.optInt("completion_tokens", 0)
                                                        if (pt > 0 || ct > 0) { promptTokens = pt; completionTokens = ct; totalTokens = pt + ct }
                                                    }
                                                    sb.setLength(0)
                                                }
                                            }
                                        }
                                        if (sb.length > 4096) sb.setLength(0)
                                    }
                                }
                            } finally {
                                // v1.318.1 心跳定时器必须停，否则线程泄漏
                                runCatching { beatJob.cancel() }
                            }
                            // ★ v1.318.3 【断流判失败】上游读异常（非正常 EOF）= 流中断，必须让上层走故障转移/重试。
                            //   注意：这里在 respondBytesWriter 的 lambda 内，不能直接 return false，
                            //   改为记录标志，由 lambda 退出后统一处理（见下方 streamBroken 判定）。
                            if (streamBroken) {
                                println("[Gateway] 上游流中断，判失败：${targetModel.providerId}::${targetModel.modelId}")
                            }
                        }
                    }
                } catch (e: Exception) {
                    // 客户端断开不影响上游标记成功（已完成内容已推流）
                }
                // ★ v1.318.3 【断流判失败】上游读异常 = 流中断（不是正常结束）。
                //   这里必须 return false，让上层走故障转移/重试；否则用户看到「跑着跑着就断了」，
                //   系统却当成正常完成，既不重试也不报错。
                // ★ v1.318.4 首次空白在「预读门控」阶段已判完（读到 EOF 无正文就换模型），
                //   走到这里必有正文（或已兜底放行），不再重复判空 —— 只判断流。
                if ((streamBroken || !sawDone) && downloadBytes > 0L) {
                    println("[Gateway] 上游流未正常收尾（streamBroken=$streamBroken sawDone=$sawDone output=${downloadBytes}B）：${targetModel.providerId}::${targetModel.modelId}")
                    GatewayScheduler.degradeChannel(targetModel.providerId, targetModel.modelId, GatewayScheduler.ChBit.TEXT, "流中途断开")
                }
                if ((streamBroken || !sawDone) && downloadBytes <= 0L) {
                    // 一个字节都没推出去就断了 → 完全失败，允许重试换模型
                    println("[Gateway] 上游流中断（未产出任何内容），判失败：${targetModel.providerId}::${targetModel.modelId}")
                    GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
                    GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                    return false
                }
                // ★ v1.314 流式无法回滚重试，但必须把"带工具有没有真发起调用"记进分档统计，
                //   下一轮调度才会知道这个模型在工具场景下到底靠不靠谱。
                if (need.tool) {
                    ModelUsageStats.recordNeed(targetModel.providerId, targetModel.modelId, "tool", sawToolDelta)
                    if (!sawToolDelta) {
                        ModelUsageStats.recordQuality(targetModel.providerId, targetModel.modelId, false, false, true)
                        GatewayScheduler.degradeChannel(targetModel.providerId, targetModel.modelId, GatewayScheduler.ChBit.TOOL, "流式带工具但没发起调用")
                    }
                }
                // 用量估算：取 ContentLength，避免 error
                if (downloadBytes == 0L) {
                    downloadBytes = (response.body?.contentLength() ?: 0L).takeIf { it > 0 } ?: 0L
                }
                recordTraffic(download = downloadBytes)
            } else {
                val respBody = response.body?.string() ?: "{}"
                downloadBytes = respBody.length.toLong()
                recordTraffic(download = downloadBytes)
                // ★ v1.314 返回体自判：光看 2xx 不算成功。空回复、带工具却一次没发起 tool_calls、
                //   finish_reason=length 被截断，都要在这里判出来 —— 「上游 200 但啥也没干」才是最坑的。
                val verdict = inspectResponse(respBody, need, body)
                ModelUsageStats.recordQuality(targetModel.providerId, targetModel.modelId,
                    verdict.empty, verdict.truncated, verdict.toolMiss)
                if (need.tool) ModelUsageStats.recordNeed(targetModel.providerId, targetModel.modelId, "tool", !verdict.toolMiss)
                if (need.vision) ModelUsageStats.recordNeed(targetModel.providerId, targetModel.modelId, "vision", true)
                if (need.audio) ModelUsageStats.recordNeed(targetModel.providerId, targetModel.modelId, "audio", true)
                if (verdict.hardFail) {
                    // 语义失败也走故障转移：不把这次"假成功"发给用户
                    if (verdict.toolMiss) GatewayScheduler.degradeChannel(targetModel.providerId, targetModel.modelId, GatewayScheduler.ChBit.TOOL, "带工具但没发起调用")
                    GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
                    GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                    println("[Gateway] 返回体检未通过 ${targetModel.providerId}::${targetModel.modelId} empty=${verdict.empty} toolMiss=${verdict.toolMiss} truncated=${verdict.truncated} → 换下一个")
                    outcome.code = 0
                    response.close()
                    return false
                }
                // ★ v1.318.12 【单选返回空白 · 缺陷D】客户端要 stream=true、上游却回普通 JSON。
                //   旧代码直接 respondJson 把 JSON 原样甩给 SSE 客户端 —— 没有 data: 帧，客户端解析不到任何内容 → 空白。
                //   对齐 APP 版 OpenAiStreamCompat.chatCompletionJsonToSse：这里转成完整 SSE 序列再发。
                //   注意：必须在 verdict 之后（已确认有正文/工具调用），否则会把空内容也当成功。
                if (stream) {
                    val sse = runCatching { chatCompletionJsonToSse(respBody) }.getOrNull()
                    if (sse != null) {
                        println("[Gateway] 上游忽略 stream=true 返回 JSON → 已本地转 SSE（${targetModel.providerId}::${targetModel.modelId}，${sse.size}B）")
                        call.response.headers.append("Cache-Control", "no-cache")
                        respondSse(call, sse)
                        // ★ v1.318.12 这条分支也要计流量/用量，否则统计成 0（与 else 分支对齐）
                        downloadBytes = sse.size.toLong()
                        recordTraffic(download = downloadBytes)
                    } else {
                        // 转换失败（无 choices/无正文）：按语义失败处理，换下一个模型
                        println("[Gateway] 上游 JSON 无法转 SSE（无 choices/正文）：${targetModel.providerId}::${targetModel.modelId} → 换下一个")
                        GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
                        GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                        outcome.code = 0
                        response.close()
                        return false
                    }
                } else {
                    respondJson(call, respBody, respCode, ContentType.parse(respContentType))
                }
                // ★ v92 写响应缓存（非流式 chat 成功响应缓存 5 分钟，命中省 token）
                if (!stream && (path.endsWith("chat/completions") || path.endsWith("completions")) && cacheEnabled() && respBody.length in 50..100_000) {
                    runCatching {
                        val msgs = body["messages"]?.toString() ?: body["prompt"]?.toString() ?: ""
                        val cacheKey = "v92:" + modelId + ":" + java.security.MessageDigest.getInstance("MD5").digest(msgs.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                        database.putResponseCache(cacheKey, respBody)
                    }
                }
                // 非流式：解析 usage 真实 token
                try {
                    val jobj = org.json.JSONObject(respBody)
                    val usage = jobj.optJSONObject("usage")
                    if (usage != null) {
                        promptTokens = usage.optInt("prompt_tokens", 0)
                        completionTokens = usage.optInt("completion_tokens", 0)
                        totalTokens = usage.optInt("total_tokens", 0)
                    }
                } catch (_: Exception) {}
            }

            // 用量统计（含商业化扣费）
            recordUsage(targetModel, modelId, uploadBytes, downloadBytes, ownerUser, promptTokens, completionTokens, totalTokens, apiKeyLabel)
            // ★ v1.318.17 多 Key / 积分池扣减 + 用量日志（user 维度，记「用了多少」）
            runCatching {
                val tk = if (totalTokens > 0) totalTokens.toLong()
                    else ((downloadBytes + uploadBytes) / 4).coerceAtLeast(1L)
                MultiKeyManager.chargeAfterUse(
                    database, targetModel.providerId, ownerUser?.id ?: 0L,
                    usedKeyId, targetModel.modelId, apiKeyLabel, tk
                )
            }
            // ★ v1.125 TPM 限流：记录实际 token 用量（供 per-minute token 限流）
            if (apiKeyLabel.isNotBlank() && totalTokens > 0) {
                com.qitong.gateway.rate.RateLimiter.recordTokens(apiKeyLabel, totalTokens)
            }
            response.close()
            return true
        } else {
            val errBody = response.body?.string() ?: ""
            response.close()
            // 2xx但空body → 触发故障转移
            if (response.code == 200 && errBody.isBlank()) {
                return false
            }
            return false
        }
    }

    /** ★ v1.296 额度耗尽统一响应：像正常 AI 回答一样给出可操作提示（非 500/404） */
    private suspend fun respondQuotaExhausted(
        call: io.ktor.server.application.ApplicationCall,
        database: com.qitong.gateway.db.Database,
        ownerUser: User?,
        modelId: String,
        stream: Boolean
    ) {
        val ov = ownerUser?.let { runCatching { database.getUserQuotaOverview(it.id) }.getOrNull() } ?: emptyMap()
        val bal = (ov["balance"] as? Number)?.toDouble() ?: (ownerUser?.balance ?: 0.0)
        val allowDebit = ov["allowDebitBalance"] == true
        val hint = if (!allowDebit)
            "您的额度已用完（免费额度、套餐额度、额度包均已耗尽）。\n\n如需继续使用付费模型，请任选其一：\n1. 到「个人中心 → 我的额度」开启「额度用完扣余额」，之后将自动从余额扣费（当前余额 ¥${"%.2f".format(bal)}）；\n2. 充值后同样可在该开关开启后继续使用；\n3. 购买对应模型的额度包，或升级套餐。\n\n请求模型：$modelId"
        else
            "您的额度与余额均已不足（当前余额 ¥${"%.2f".format(bal)}）。\n\n请先充值或购买额度包后再使用付费模型。\n请求模型：$modelId"
        if (stream) {
            call.response.headers.append("Content-Type", "text/event-stream; charset=utf-8")
            call.response.headers.append("Cache-Control", "no-cache")
            try {
                call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                    val chunk = buildJsonObject {
                        put("id", JsonPrimitive("chatcmpl-quota-" + System.currentTimeMillis()))
                        put("object", JsonPrimitive("chat.completion.chunk"))
                        put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                        put("model", JsonPrimitive(modelId))
                        put("choices", JsonArray(listOf(buildJsonObject {
                            put("index", JsonPrimitive(0))
                            put("delta", buildJsonObject { put("content", JsonPrimitive(hint)) })
                            put("finish_reason", JsonNull)
                        })))
                    }.toString()
                    // ★ v1.296b 修复：SSE 必须带 "data: " 前缀，否则客户端解析不到内容（显示空白）
                    writeFully(("data: " + chunk + "\n\n").toByteArray(Charsets.UTF_8)); flush()
                    writeFully("data: [DONE]\n\n".toByteArray(Charsets.UTF_8)); flush()
                }
            } catch (_: Exception) {}
        } else {
            val fallbackBody = buildJsonObject {
                put("id", JsonPrimitive("chatcmpl-quota-" + System.currentTimeMillis()))
                put("object", JsonPrimitive("chat.completion"))
                put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                put("model", JsonPrimitive(modelId))
                put("choices", JsonArray(listOf(buildJsonObject {
                    put("index", JsonPrimitive(0))
                    put("message", buildJsonObject {
                        put("role", JsonPrimitive("assistant"))
                        put("content", JsonPrimitive(hint))
                    })
                    put("finish_reason", JsonPrimitive("stop"))
                })))
                put("usage", buildJsonObject {
                    put("prompt_tokens", JsonPrimitive(0))
                    put("completion_tokens", JsonPrimitive(hint.length))
                    put("total_tokens", JsonPrimitive(hint.length))
                })
            }
            respondJson(call, fallbackBody.toString(), HttpStatusCode.OK.value)
        }
    }

    /** 记录流量 */
    private fun recordTraffic(upload: Long = 0, download: Long = 0) {
        synchronized(this) {
            totalUploadBytes += upload
            totalDownloadBytes += download
        }
    }

    /** 记录用量 + 商业化扣费/扣额度（真实上传/下载字节 + 真实token，对齐原APP TokenUsage） */
    private fun recordUsage(
        model: AiModel, usedModelId: String,
        uploadBytes: Long, downloadBytes: Long,
        ownerUser: User? = null,
        promptTokens: Int = 0, completionTokens: Int = 0, totalTokens: Int = 0,
        apiKeyLabel: String = ""  // ★ v1.115 并发安全：由调用方传入（原全局 volatile 会被并发请求覆盖→按密钥统计串号）
    ) {
        try {
            // token 缺省时按字节估算（兼容无 usage 字段的上游）
            val estTokens = if (totalTokens > 0) totalTokens.toLong()
                else ((downloadBytes + uploadBytes) / 4).coerceAtLeast(1)
            // ★ v1.109 成本计算：★v1.160 优先读数据库自定义价格表 → 模型自定义价 → 内置价格表
            // ★ v1.192 自定义价格表【设 0 = 免费】（表内有记录即全局生效，0 代表公益免费，不再回落默认价；未收录才回落）
            val dbPriceRec = runCatching { database.getModelPrice(model.modelId) }.getOrNull()
            val dbPrice = dbPriceRec?.get("inputPrice") as? Double
            val price = if (dbPriceRec != null) (dbPrice ?: 0.0)
                else if (model.price > 0) model.price
                else if (model.price == -1.0) 0.0
                else PricingTable.priceOf(model.modelId).takeIf { it > 0 } ?: PricingTable.DEFAULT_PRICE
            // ★ v1.160 表达式计费：命中规则覆盖价/倍率（★v1.192 明确免费模型不套计费规则；★v1.230 -1=永久免费同样不套）
            val effPrice = if (price <= 0) 0.0
                else applyPricingRule(price, model.modelId, ownerUser?.role ?: "user")
            val cost = estTokens / 1_000_000.0 * effPrice * PricingTable.OUTPUT_MULTIPLIER
            val userId = ownerUser?.id ?: 0

            // ★ v1.292 统一扣费（优先级：单模型订阅额度 → 套餐额度 → 余额）
            //   免费模型（cost<=0）不扣任何额度/余额
            var paidCost = 0.0
            if (ownerUser != null) {
                paidCost = runCatching {
                    database.chargeUsage(
                        ownerUser, model.providerId, model.modelId, estTokens, cost,
                        "模型调用扣费·${model.displayName}（${model.modelId}）"
                    )
                }.getOrDefault(0.0)
                // ★ v1.192 消费分佣（仅真实扣了余额才触发，双通道）：
                //  ① 下级消费 → 上级（inviter_id）按佣金比例返佣
                //  ② 别人用了我添加的模型（model.ownerId>0）→ 归属者按佣金比例分成
                if (paidCost > 0) {
                    runCatching { database.payConsumeCommission(ownerUser.id, paidCost, "模型调用·${model.modelId}") }
                    if (model.ownerId > 0 && model.ownerId != ownerUser.id) {
                        runCatching { database.payModelOwnerShare(model.ownerId, ownerUser.id, paidCost, "${model.displayName}（${model.modelId}）") }
                    }
                }
            }

            database.addTokenUsage(
                TokenUsage(
                    modelKey = "${model.providerId}::${model.modelId}",
                    modelName = model.displayName,
                    providerId = model.providerId,
                    promptTokens = promptTokens.toLong(),
                    completionTokens = completionTokens.toLong(),
                    totalTokens = totalTokens.toLong(),
                    uploadBytes = uploadBytes,
                    downloadBytes = downloadBytes,
                    apiKeyLabel = apiKeyLabel,
                    userId = userId,
                    cost = paidCost
                )
            )
         } catch (_: Exception) {}
    }

    @Volatile
    var currentApiKeyLabel: String = ""

    companion object {
        val ApiKeyEntryKey = AttributeKey<String>("apiKeyEntry")
        val ApiKeyLabelKey = AttributeKey<String>("apiKeyLabel")
        val ApiKeyOwnerKey = AttributeKey<Long>("apiKeyOwner")
        /** ★ v1.318.23 本次请求是否携带了「无属主的系统共享密钥」（api_keys.owner_id=0） */
        val ApiKeyNoOwnerKey = AttributeKey<Boolean>("apiKeyNoOwner")

        @Volatile
        var totalUploadBytes = 0L
        @Volatile
        var totalDownloadBytes = 0L
        @Volatile
        var startTime = System.currentTimeMillis()

        /** 网关运行状态（Docker版默认常驻，提供开关供展示） */
        @Volatile
        var running = true

        /** 最近一次实际成功转发的模型 key（providerId::modelId），用于首页"灯跟随实际命中"（全站） */
        @Volatile
        var lastServedKey: String = ""

        /** 最近一次实际命中时间戳 */
        @Volatile
        var lastServedAt: Long = 0L

        // ★ v1.315.0 按用户隔离的「最近命中」：原先只有全局 lastServedKey，普通用户在首页会看到
        //   别人（或管理员）跑的模型，违反「所有页面数据只显示当前登录用户自己的数据」产品原则。
        private val lastServedByUser = java.util.concurrent.ConcurrentHashMap<Long, String>()
        private val lastServedAtByUser = java.util.concurrent.ConcurrentHashMap<Long, Long>()

        /** 记录一次命中（ownerId<=0 记为全局） */
        fun rememberServed(ownerId: Long, key: String) {
            val now = System.currentTimeMillis()
            lastServedKey = key
            lastServedAt = now
            if (ownerId > 0L) {
                lastServedByUser[ownerId] = key
                lastServedAtByUser[ownerId] = now
            }
        }

        /**
         * ★ v1.318.6 点灯清「当前命中灯」：用户点了灯，灯就必须跟着点灯的模型走，
         *   不能再挂着「最近一次实际命中」的旧模型（那样看起来像点灯没生效）。
         *   ownerId<=0 清全局；>0 清该用户级（不清别人的）。
         */
        fun clearServed(ownerId: Long) {
            if (ownerId <= 0L) {
                lastServedKey = ""
                lastServedAt = 0L
            } else {
                lastServedByUser.remove(ownerId)
                lastServedAtByUser.remove(ownerId)
            }
        }

        /**
         * 取某用户视角的最近命中 key。
         * ★ v1.317 修正：本地/无 Key 请求（ownerId=0）只写全局，若用户级为空则回退全局，
         *   否则管理员在后台自己测试时的命中会“看不见”（灯不亮）。
         *   但只要该用户自己命中过，就以用户级为准，不会串号。
         */
        fun servedKeyOf(userId: Long): String {
            if (userId <= 0L) return lastServedKey
            val u = lastServedByUser[userId]
            return if (u.isNullOrBlank()) lastServedKey else u
        }

        /** 取某用户视角的最近命中时间戳（同上：用户级空则回退全局） */
        fun servedAtOf(userId: Long): Long {
            if (userId <= 0L) return lastServedAt
            val at = lastServedAtByUser[userId]
            return if (at == null || at <= 0L) lastServedAt else at
        }

        /** 自动测速协程句柄 */
        @Volatile
        var autoSpeedJob: kotlinx.coroutines.Job? = null

        /** 网关启停（Docker版进程常驻，这里做逻辑开关） */
        fun toggleGateway(action: String, database: com.qitong.gateway.db.Database): Boolean {
            running = when (action) {
                "start" -> true
                "stop" -> false
                else -> !running
            }
            return running
        }

        /** 自动测速调度：每 N 分钟跑一次全量测速 */
        fun setAutoSpeedTest(enabled: Boolean, intervalMin: Int, database: com.qitong.gateway.db.Database) {
            autoSpeedJob?.cancel()
            autoSpeedJob = null
            if (!enabled) return
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            autoSpeedJob = scope.launch {
                while (true) {
                    kotlinx.coroutines.delay(intervalMin * 60 * 1000L)
                    try {
                        GatewayScheduler.refreshHealthCache(database)
                        GatewayScheduler.buildPipelineSortedModels(database)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    /**
     * ★ v1.318.7 【本地终结端点】非对话类辅助接口在本进程内直接应答，绝不进上游故障转移循环。
     *
     * 背景（线上实证 2026-12-08）：客户端轮询 /v1/usage 时被 Main.kt 的兜底路由 post("/v1/{path...}")
     * 接住 → 交给 proxyRequest → forwardToUpstream 的「其余透传」分支 → 拿 /v1/usage 请求全部 56 个上游
     * → 全部 404 → 每一次 404 都执行 markModelFailed() + ModelUsageStats.record(false)，
     * 导致全站模型被逐轮拉黑、failStreak 冲破模型切换阈值 → 用户观感就是「线上总是掉」「点灯没用」。
     *
     * 判定原则（对齐 APP 版）：只放行「真正的推理端点」，其余一律本地答。
     * 这样即使将来客户端轮询任何未实现接口，也只会得到本地 404，绝不污染模型健康状态。
     *
     * @return true = 已在本进程内应答完毕，调用方必须立即 return，不能继续走上游。
     */
    private suspend fun handleLocalOnlyEndpoint(call: ApplicationCall, path: String): Boolean {
        // 推理/生成类端点白名单：只有这些才允许转发上游（含透传能力）
        val upstreamPrefixes = listOf(
            "/v1/chat/completions", "/chat/completions", "/v1/completions",
            "/v1/messages", "/v1/embeddings", "/v1/engines/", "/v1/rerank",
            "/v1/moderations", "/v1/audio/", "/v1/images/", "/v1/video",
            "/v1/videos", "/v1beta/models/", "/v1/responses"
        )
        val p = path.trim().substringBefore("?").ifBlank { "/" }
        if (upstreamPrefixes.any { p.startsWith(it) }) return false

        // 走到这里 = 非推理端点，全部本地处理
        val ownerId = runCatching { call.attributes[ApiKeyOwnerKey] as Long }.getOrDefault(0L)
        val owner = if (ownerId > 0) runCatching { database.getUserById(ownerId) }.getOrNull() else null
        fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
        val norm = p.removePrefix("/v1").ifBlank { "/" }
        println("[Gateway][Local] 本地终结非推理端点 $p（owner=${ownerId}），不转发上游（保护模型健康状态）")

        when {
            // ---- 用量 / 余额查询族：客户端轮询最频繁的一批 ----
            norm == "/usage" || norm == "/dashboard/billing/usage" || norm == "/billing/usage" -> {
                val balance = owner?.let { runCatching { database.getUserBalance(it.id) }.getOrDefault(0.0) } ?: 0.0
                val recharge = owner?.totalRecharge ?: 0.0
                val used = (recharge - balance).coerceAtLeast(0.0)
                val quotaUsed = owner?.quotaUsed?.coerceAtLeast(0L) ?: 0L
                val quotaLimit = owner?.quotaLimit ?: 0L
                respondJson(call, buildJsonObject {
                    put("object", JsonPrimitive("billing"))
                    put("total_usage", JsonPrimitive(r2(used)))
                    put("total_balance", JsonPrimitive(r2(balance)))
                    put("total_granted", JsonPrimitive(r2(recharge)))
                    put("quota_used_tokens", JsonPrimitive(quotaUsed))
                    put("quota_limit_tokens", JsonPrimitive(quotaLimit))
                    put("username", JsonPrimitive(owner?.username ?: ""))
                    put("data", buildJsonObject {
                        put("total_usage", JsonPrimitive(r2(used)))
                        put("total_balance", JsonPrimitive(r2(balance)))
                        put("quotaUsed", JsonPrimitive(quotaUsed))
                        put("quotaLimit", JsonPrimitive(quotaLimit))
                    })
                }.toString(), 200)
                return true
            }
            norm == "/credits" || norm == "/balance" || norm == "/user/balance" -> {
                val balance = owner?.let { runCatching { database.getUserBalance(it.id) }.getOrDefault(0.0) } ?: 0.0
                val recharge = owner?.totalRecharge ?: 0.0
                respondJson(call, buildJsonObject {
                    put("code", JsonPrimitive(0))
                    put("msg", JsonPrimitive("ok"))
                    put("object", JsonPrimitive("credit_grants"))
                    put("total_available", JsonPrimitive(r2(balance)))
                    put("total_granted", JsonPrimitive(r2(recharge)))
                    put("total_used", JsonPrimitive(r2((recharge - balance).coerceAtLeast(0.0))))
                    put("data", buildJsonObject {
                        put("total_usage", JsonPrimitive(r2((recharge - balance).coerceAtLeast(0.0))))
                        put("total_balance", JsonPrimitive(r2(balance)))
                        put("quotaUsed", JsonPrimitive(owner?.quotaUsed ?: 0L))
                        put("quotaLimit", JsonPrimitive(owner?.quotaLimit ?: 0L))
                        put("username", JsonPrimitive(owner?.username ?: ""))
                    })
                }.toString(), 200)
                return true
            }
            // ---- 模型列表：本地可答（避免上游 /v1/models 各家格式不一）----
            norm == "/models" -> {
                val list = runCatching { database.getEnabledModels() }.getOrDefault(emptyList())
                respondJson(call, buildJsonObject {
                    put("object", JsonPrimitive("list"))
                    put("data", kotlinx.serialization.json.JsonArray(list.map { m ->
                        buildJsonObject {
                            put("id", JsonPrimitive(m.modelId))
                            put("object", JsonPrimitive("model"))
                            put("owned_by", JsonPrimitive("qitong"))
                        }
                    }))
                }.toString(), 200)
                return true
            }
            // ---- 其余未知端点：本地 404，绝不打上游 ----
            else -> {
                respondJson(call, openAIError(404,
                    "Endpoint $p is not proxied to upstream models. Only inference endpoints (/v1/chat/completions etc.) are forwarded.",
                    "invalid_request_error"), 404)
                return true
            }
        }
    }

    // ============ 响应工具 ============
    private suspend fun respondJson(call: ApplicationCall, body: String, status: Int, contentType: ContentType = ContentType.Application.Json) {
        try {
            call.respondText(body, contentType.withCharset(Charsets.UTF_8), HttpStatusCode.fromValue(status))
        } catch (_: Exception) {}
    }

    /** ★ v1.318.12 直接写出已构造好的 SSE 字节（Content-Type 固定 text/event-stream） */
    private suspend fun respondSse(call: ApplicationCall, bytes: ByteArray, status: Int = 200) {
        try {
            call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.fromValue(status)) {
                writeFully(bytes)
                flush()
            }
        } catch (_: Exception) {}
    }

    /**
     * ★ v1.318.12 把普通 chat.completion JSON 转成完整 SSE 序列（对齐 APP 版 OpenAiStreamCompat）。
     *
     * 用途：客户端请求 stream=true，但上游忽略 stream 参数直接回普通 JSON（部分国产/兼容实现）。
     * 旧代码会把这段 JSON 原样发给 SSE 客户端 → 没有 data: 帧 → 客户端解析不到内容（空白）。
     *
     * 返回 null 表示无法转换（无 choices / 无正文无工具调用），调用方应按语义失败换下一个模型。
     * 支持 tool_calls-only 响应（content 为空但带 tool_calls 是函数调用的合法形态）。
     */
    private fun chatCompletionJsonToSse(body: String): ByteArray? {
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val choices = root["choices"]?.jsonArray ?: return@runCatching null
            val first = choices.firstOrNull()?.jsonObject ?: return@runCatching null
            val msg = first["message"]?.jsonObject
            val content = msg?.get("content").let { c ->
                when (c) {
                    null, is JsonNull -> ""
                    is JsonPrimitive -> c.contentOrNull ?: ""
                    is JsonArray -> c.mapNotNull { part ->
                        (part as? JsonObject)?.get("text")?.let { if (it is JsonPrimitive) it.contentOrNull else null }
                    }.filter { it.isNotBlank() }.joinToString("\n")
                    else -> ""
                }
            }.ifBlank { (first["text"] as? JsonPrimitive)?.contentOrNull ?: "" }
            val toolCalls = msg?.get("tool_calls") as? JsonArray
            val hasToolCalls = toolCalls != null && toolCalls.isNotEmpty()
            if (content.isBlank() && !hasToolCalls) return@runCatching null

            val id = root["id"]?.jsonPrimitive?.contentOrNull ?: ("chatcmpl-" + UUID.randomUUID().toString().take(8))
            val created = root["created"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: (System.currentTimeMillis() / 1000)
            val modelName = root["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val finishReason = if (hasToolCalls) "tool_calls"
                else (first["finish_reason"]?.jsonPrimitive?.contentOrNull ?: "stop")

            val contentChunk = buildJsonObject {
                put("id", JsonPrimitive(id))
                put("object", JsonPrimitive("chat.completion.chunk"))
                put("created", JsonPrimitive(created))
                put("model", JsonPrimitive(modelName))
                put("choices", JsonArray(listOf(buildJsonObject {
                    put("index", JsonPrimitive(0))
                    put("delta", buildJsonObject {
                        put("role", JsonPrimitive("assistant"))
                        if (content.isNotBlank()) put("content", JsonPrimitive(content))
                        if (hasToolCalls) put("tool_calls", toolCalls!!)
                    })
                    put("finish_reason", JsonNull)
                })))
            }
            val stopChunk = buildJsonObject {
                put("id", JsonPrimitive(id))
                put("object", JsonPrimitive("chat.completion.chunk"))
                put("created", JsonPrimitive(created))
                put("model", JsonPrimitive(modelName))
                put("choices", JsonArray(listOf(buildJsonObject {
                    put("index", JsonPrimitive(0))
                    put("delta", buildJsonObject { })
                    put("finish_reason", JsonPrimitive(finishReason))
                })))
            }
            val sb = StringBuilder()
            sb.append("data: ").append(json.encodeToString(JsonObject.serializer(), contentChunk)).append("\n\n")
            sb.append("data: ").append(json.encodeToString(JsonObject.serializer(), stopChunk)).append("\n\n")
            sb.append("data: [DONE]\n\n")
            sb.toString().toByteArray(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun openAIError(status: Int, message: String, type: String = "invalid_request_error", code: Int? = null): String {
        return buildJsonObject {
            put("error", buildJsonObject {
                put("message", JsonPrimitive(message))
                put("type", JsonPrimitive(type))
                put("param", JsonNull)
                put("code", if (code != null) JsonPrimitive(code) else JsonNull)
            })
        }.toString()
    }

    /** 生成 OpenAI 标准 chat.completion 响应（内置聊天用） */
    fun makeChatCompletionResponse(modelId: String, content: String, stream: Boolean = false): String {
        val id = "chatcmpl-${UUID.randomUUID().toString().take(8)}"
        val created = System.currentTimeMillis() / 1000
        if (stream) {
            return buildJsonObject {
                put("id", JsonPrimitive(id))
                put("object", JsonPrimitive("chat.completion.chunk"))
                put("created", JsonPrimitive(created))
                put("model", JsonPrimitive(modelId))
                put("choices", JsonArray(listOf(buildJsonObject {
                    put("index", JsonPrimitive(0))
                    put("delta", buildJsonObject {
                        put("role", JsonPrimitive("assistant"))
                        put("content", JsonPrimitive(content))
                    })
                    put("finish_reason", JsonPrimitive("stop"))
                })))
            }.toString()
        }
        return buildJsonObject {
            put("id", JsonPrimitive(id))
            put("object", JsonPrimitive("chat.completion"))
            put("created", JsonPrimitive(created))
            put("model", JsonPrimitive(modelId))
            put("choices", JsonArray(listOf(buildJsonObject {
                put("index", JsonPrimitive(0))
                put("message", buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonPrimitive(content))
                })
                put("finish_reason", JsonPrimitive("stop"))
            })))
            put("usage", buildJsonObject {
                put("prompt_tokens", JsonPrimitive(0))
                put("completion_tokens", JsonPrimitive(content.length))
                put("total_tokens", JsonPrimitive(content.length))
            })
        }.toString()
    }

    /** 从消息content提取纯文本（支持字符串和多模态数组） */
    fun extractTextContent(content: JsonElement?): String {
        if (content == null) return ""
        return try {
            content.jsonPrimitive.content
        } catch (_: Exception) {
            try {
                content.jsonArray.joinToString("\n") { part ->
                    try {
                        val obj = part.jsonObject
                        if (obj["type"]?.jsonPrimitive?.content == "text") obj["text"]?.jsonPrimitive?.content ?: "" else ""
                    } catch (_: Exception) { "" }
                }.trim()
            } catch (_: Exception) { "" }
        }
    }
}

private fun ContentType.Companion.parse(s: String): ContentType =
    try { io.ktor.http.ContentType.parse(s) } catch (_: Exception) { ContentType.Application.Json }