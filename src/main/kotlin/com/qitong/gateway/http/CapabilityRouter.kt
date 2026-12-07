package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import com.qitong.gateway.model.AiModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * ★ v1.313.8 能力感知路由（Capability-Aware Routing）
 *
 * 要解决的问题（綦桐亲述的真实故障）：
 *   智能调度大脑只按「TTFT/TPS/健康/通道数」选模型，完全不看这次请求**需要什么能力**。
 *   于是一个带 tools 的 Agent 请求可能被切到「速度快但不会函数调用」的模型 ——
 *   失败后故障转移又跳到另一个同类模型，表现为「脑子跟没脑子一样：换了个快啥也干不了的」。
 *
 * 本类的职责，就是把「能不能干这件事」变成一层**先于速度的硬约束**：
 *   1. Need   ：从请求体识别这次到底需要工具/图片/语音/视频/长上下文中的哪些能力
 *   2. Cap    ：从「实测通道位掩码」+「模型能力声明」解析出每个模型的可用能力，并标注可信来源
 *   3. 分级   ：能力满足度分三档（实测通过 > 声明支持 > 未知），排序时永远优先满足度高的
 *   4. Score  ：把「真实调用成功率、速度、能力可信度、权重」合成一个 0~100 的综合分
 *
 * ★ 设计红线：
 *   1. 绝不因为能力数据缺失就把模型整个排除（会饿死路由）；缺失只降档。
 *   2. 实测位（channelMask）优先于声明位：声明可能骗人，实测不会。
 *   3. 只做排序与筛选，不改变故障转移安全网（全挂仍会扩到兜底池）。
 */
object CapabilityRouter {

    /** 能力来源：2=实测通过 1=声明支持 0=未知 */
    const val SRC_MEASURED = 2
    const val SRC_DECLARED = 1
    const val SRC_UNKNOWN = 0

    /** ★ 工具通道实测位的每小时刷新开关（配置键，供管家与后台共用） */
    const val K_STRICT = "cap_router_strict"                    // 1=工具类请求优先实测通过的模型（默认 1）
    const val K_RESERVE_CTX = "cap_router_ctx_guard"            // 1=上下文装不下就排除（默认 1）

    // ===================== 请求需要什么 =====================
    /**
     * @param tool   需要函数调用（tools/functions/tool_choice/tool 角色消息任一出现）
     * @param vision 需要看图
     * @param audio  需要听音频
     * @param video  需要看视频
     * @param estTokens 粗略估算的输入 token（用于上下文护栏）
     */
    data class Need(
        val tool: Boolean = false,
        val vision: Boolean = false,
        val audio: Boolean = false,
        val video: Boolean = false,
        val estTokens: Int = 0,
        val stream: Boolean = false,
    ) {
        /** 是否带「特殊能力」要求（纯文本请求不参与能力分级） */
        val needsCapability: Boolean get() = tool || vision || audio || video
        val anyModality: Boolean get() = vision || audio || video

        fun describe(): String = buildList {
            if (tool) add("工具调用")
            if (vision) add("图片")
            if (audio) add("语音")
            if (video) add("视频")
            if (estTokens > 0) add("≈${estTokens}tok")
        }.joinToString("+").ifBlank { "纯文本" }
    }

    /**
     * 从请求体识别需求。modality 用 GatewayProxy.detectModality 的结果（vision/audio/video）。
     * 全部包在 runCatching 里：识别失败一律退化成「纯文本」，绝不影响转发。
     */
    fun needOf(body: JsonObject, modality: String, bodyStr: String = "", stream: Boolean = false): Need =
        runCatching {
            val tool = (body["tools"]?.let { it.jsonArray.isNotEmpty() } == true) ||
                (body["functions"]?.let { it.jsonArray.isNotEmpty() } == true) ||
                runCatching {
                    val tc = body["tool_choice"]?.jsonPrimitive?.content
                    !tc.isNullOrBlank() && tc != "none"
                }.getOrDefault(false) ||
                runCatching {
                    body["messages"]?.jsonArray?.any { m ->
                        val o = m.jsonObject
                        o["role"]?.jsonPrimitive?.content == "tool" || o["tool_calls"] != null
                    } == true
                }.getOrDefault(false)
            val vision = modality == "vision"
            val audio = modality == "audio"
            val video = modality == "video"
            val est = estimateInputTokens(body, bodyStr)
            Need(tool, vision, audio, video, est, stream)
        }.getOrDefault(Need(stream = stream))

    /** 粗略估输入 token：中文按 0.65，其余按 1/4 —— 只要能挡住"明显超上下文"就够 */
    fun estimateInputTokens(body: JsonObject, bodyStr: String = ""): Int = runCatching {
        val text = if (bodyStr.isNotBlank()) bodyStr else body.toString()
        val chinese = text.count { it in '\u4e00'..'\u9fa5' }
        val other = text.length - chinese
        (chinese * 0.65 + other / 4.0).toInt()
    }.getOrDefault(0)

    // ===================== 模型有什么能力 =====================
    data class Cap(
        val tool: Boolean, val toolSrc: Int,
        val vision: Boolean, val visionSrc: Int,
        val audio: Boolean, val audioSrc: Int,
        val video: Boolean, val videoSrc: Int,
        val contextWindow: Int,
    ) {
        /** 某能力是否满足（tool 级别 src>0 才算满足） */
        fun toolOk(): Boolean = tool && toolSrc > 0
        fun srcOf(need: Need): Int = when {
            need.tool -> toolSrc
            need.vision -> visionSrc
            need.audio -> audioSrc
            need.video -> videoSrc
            else -> SRC_MEASURED
        }

        /** 满足度分档：所需能力全部实测通过=2，全部有声明=1，存在未知=0 */
        fun tierFor(need: Need): Int {
            if (!need.needsCapability) return SRC_MEASURED
            val list = buildList {
                if (need.tool) add(toolSrc)
                if (need.vision) add(visionSrc)
                if (need.audio) add(audioSrc)
                if (need.video) add(videoSrc)
            }
            return list.minOrNull() ?: SRC_MEASURED
        }
    }

    /**
     * 解析模型能力。
     * ★ 实测位（channelMask）优先：v1.285 起 TOOL=16 探针会真发一个必调函数请求，
     *   通过才置位；v1.288 起测速还会把实测结果回写 supports* 声明字段，所以声明也可用但优先级低。
     */
    fun capOf(model: AiModel, h: GatewayScheduler.ModelHealth?): Cap {
        val mask = h?.channelMask ?: 0
        fun pick(bit: Int, declared: Boolean): Pair<Boolean, Int> = when {
            (mask and bit) != 0 -> true to SRC_MEASURED
            declared -> true to SRC_DECLARED
            else -> false to SRC_UNKNOWN
        }
        val t = pick(GatewayScheduler.ChBit.TOOL, model.supportsTool)
        val v = pick(GatewayScheduler.ChBit.VISION, model.supportsVision)
        val a = pick(GatewayScheduler.ChBit.AUDIO, model.supportsAudio)
        val vd = pick(GatewayScheduler.ChBit.VIDEO, model.supportsVideo)
        return Cap(
            tool = t.first, toolSrc = t.second,
            vision = v.first, visionSrc = v.second,
            audio = a.first, audioSrc = a.second,
            video = vd.first, videoSrc = vd.second,
            contextWindow = model.contextWindow,
        )
    }

    fun strictTools(db: Database?): Boolean =
        db == null || cfg(db, K_STRICT, true)

    fun ctxGuard(db: Database?): Boolean =
        db == null || cfg(db, K_RESERVE_CTX, true)

    private fun cfg(db: Database, key: String, default: Boolean): Boolean {
        val raw = runCatching { db.getConfig(key, if (default) "1" else "0") }.getOrDefault("")
        if (raw.isBlank()) return default
        return when (raw.trim().lowercase()) {
            "1", "true", "yes", "on", "y" -> true
            "0", "false", "no", "off", "n" -> false
            else -> default
        }
    }

    /**
     * 上下文护栏：估算 token 明显超过模型上下文就排除（默认 92% 阈值，给输出留余量）。
     * 只在 ctxGuard 开启且模型声明了上下文窗口时生效。
     */
    fun contextFits(model: AiModel, need: Need, guard: Boolean): Boolean {
        if (!guard || need.estTokens <= 0) return true
        val win = model.contextWindow
        if (win <= 0) return true
        return need.estTokens <= (win * 0.92).toInt()
    }

    /**
     * 是否把该模型剔除出候选。
     * ★ 只有「确实装不下上下文」才硬剔除；能力未知只降档不剔除（否则池小的时候会直接 404）。
     *   但在 strict 模式下，若请求明确要工具，而模型**既没实测也没声明**工具能力，
     *   这类模型会被排在候选末尾（见 order 的分级），不会跑到最前面。
     */
    fun excluded(model: AiModel, need: Need, db: Database?): Boolean =
        runCatching { !contextFits(model, need, ctxGuard(db)) }.getOrDefault(false)

    // ===================== 综合评分 =====================
    /**
     * 综合分（0~100），用于排行榜展示与池内调序：
     *   真实成功率 40% · 速度 30% · 能力可信度 20% · 权重 10%
     *
     * ★ 为什么真实成功率权重最高：綦桐的原话是「要真正被调用、能用」，
     *   合成探针只能证明"能回一句话"，证明不了"能干活"。真实调用数据才是最可信的。
     */
    fun score(
        model: AiModel,
        h: GatewayScheduler.ModelHealth?,
        stat: ModelUsageStats.Stat?,
        need: Need = Need(),
    ): Double {
        val success = successScore(stat, need)
        val speed = speedScore(h)
        val capConf = capConfidence(model, h, need)
        val weight = (model.weight.coerceIn(0, 100)) / 100.0 * 100.0
        return (success * 0.40 + speed * 0.30 + capConf * 0.20 + weight * 0.10)
            .coerceIn(0.0, 100.0)
    }

    /**
     * 贝叶斯平滑后的真实成功率（无数据时给 50 分中性，不奖不罚）。
     * ★ v1.314 按需求分档：工具请求看「带工具的真实成功率」，图片看图片档，
     *   样本≥3 时该档占 70% 权重 —— 总成功率会把工具失败摊平，看不出「快但干不了活」。
     */
    fun successScore(stat: ModelUsageStats.Stat?, need: Need = Need()): Double {
        if (stat == null || stat.calls == 0) return 50.0
        val overall = (stat.ok + 1.0) / (stat.calls + 2.0)
        val tag = when {
            need.tool -> "tool"
            need.vision -> "vision"
            need.audio -> "audio"
            else -> ""
        }
        val tier = if (tag.isNotBlank()) stat.rateOf(tag) else -1.0
        val rate = if (tier >= 0.0) tier * 0.70 + overall * 0.30 else overall
        return (rate * 100.0).coerceIn(0.0, 100.0)
    }

    /** 速度分：TTFT 占 55%，TPS 占 45%；无测速数据给 45 分中性 */
    fun speedScore(h: GatewayScheduler.ModelHealth?): Double {
        if (h == null || !h.isHealthy) return if (h == null) 45.0 else 0.0
        val ttft = h.ttftMs
        val tps = h.tps
        val ttftScore = when {
            ttft < 0 -> 45.0
            ttft <= 300 -> 100.0
            ttft <= 800 -> 85.0
            ttft <= 1500 -> 65.0
            ttft <= 3000 -> 40.0
            else -> 15.0
        }
        val tpsScore = when {
            tps <= 0 -> 45.0
            tps >= 50 -> 100.0
            tps >= 25 -> 82.0
            tps >= 12 -> 64.0
            tps >= 5 -> 42.0
            else -> 20.0
        }
        return ttftScore * 0.55 + tpsScore * 0.45
    }

    /** 能力可信度：所需能力实测通过=100，仅声明=75，无要求=80 */
    fun capConfidence(model: AiModel, h: GatewayScheduler.ModelHealth?, need: Need): Double {
        val tier = capOf(model, h).tierFor(need)
        return when (tier) {
            SRC_MEASURED -> 100.0
            SRC_DECLARED -> 75.0
            else -> 30.0
        }
    }

    // ===================== 排序 =====================
    /**
     * 按能力满足度切两段：能干的 / 未知的（保留各自原有相对顺序，用于"池序不被破坏"的场景）。
     * 无能力要求时全部算"能干的"。
     */
    fun splitByCapability(models: List<AiModel>, need: Need): Pair<List<AiModel>, List<AiModel>> {
        if (!need.needsCapability || models.size <= 1) return models to emptyList()
        val ok = mutableListOf<AiModel>()
        val unknown = mutableListOf<AiModel>()
        for (m in models) {
            val tier = capOf(m, GatewayScheduler.healthOf(m.providerId, m.modelId)).tierFor(need)
            if (tier > SRC_UNKNOWN) ok.add(m) else unknown.add(m)
        }
        return ok to unknown
    }

    /** 该模型是否满足请求能力（tier > 0；无能力要求时恒 true） */
    fun satisfies(model: AiModel, need: Need): Boolean {
        if (!need.needsCapability) return true
        val tier = capOf(model, GatewayScheduler.healthOf(model.providerId, model.modelId)).tierFor(need)
        return tier > SRC_UNKNOWN
    }

    /**
     * 能力感知排序。顺序规则（逐层比较，前面的层永远压过后面的层）：
     *   1. 上下文装不下的沉底
     *   2. 能力满足度（实测 > 声明 > 未知）—— 只在请求有特殊能力要求时生效
     *   3. 健康（冷却中的沉底）
     *   4. 综合分（真实成功率+速度+能力+权重）
     */
    fun order(
        models: List<AiModel>,
        need: Need,
        db: Database? = null,
        stats: (String) -> ModelUsageStats.Stat? = { ModelUsageStats.statOf(it) },
    ): List<AiModel> {
        if (models.size <= 1) return models
        val guard = ctxGuard(db)
        val scored = models.map { m ->
            val key = GatewayScheduler.routeKey(m.providerId, m.modelId)
            val h = GatewayScheduler.healthOf(m.providerId, m.modelId)
            val cap = capOf(m, h)
            Triple(m, key, cap)
        }
        return scored.sortedWith(Comparator { (ma, ka, ca), (mb, kb, cb) ->
            // 1. 上下文
            val fa = contextFits(ma, need, guard)
            val fb = contextFits(mb, need, guard)
            if (fa != fb) return@Comparator if (fa) -1 else 1

            // 2. 能力满足度（只在有要求时才算）
            if (need.needsCapability) {
                val ta = ca.tierFor(need)
                val tb = cb.tierFor(need)
                if (ta != tb) return@Comparator tb.compareTo(ta)
            }

            // 3. 健康 / 冷却
            val ha = healthTier(ma, ka)
            val hb = healthTier(mb, kb)
            if (ha != hb) return@Comparator ha.compareTo(hb)

            // 4. 综合分
            val sa = score(ma, GatewayScheduler.healthOf(ma.providerId, ma.modelId), stats(ka), need)
            val sb = score(mb, GatewayScheduler.healthOf(mb.providerId, mb.modelId), stats(kb), need)
            if (sa != sb) return@Comparator sb.compareTo(sa)

            // 5. 权重 / 名称（稳定排序，避免每轮翻转）
            if (ma.weight != mb.weight) return@Comparator mb.weight.compareTo(ma.weight)
            ma.modelId.compareTo(mb.modelId)
        }).map { it.first }
    }

    /** 健康档：0=健康 1=未测 2=冷却中/失败 */
    private fun healthTier(m: AiModel, key: String): Int {
        val h = GatewayScheduler.healthOf(m.providerId, m.modelId)
        if (h != null && !h.isHealthy) return 2
        if (h == null) return 1
        if (GatewayScheduler.isCoolingDown(m.modelId, m.providerId)) return 2
        return 0
    }

    /**
     * 供 UI 展示的分解（排行榜「综合分」列的 tooltip 用）。
     */
    fun breakdown(model: AiModel, stat: ModelUsageStats.Stat?, need: Need = Need()): Map<String, Any?> {
        val h = GatewayScheduler.healthOf(model.providerId, model.modelId)
        val cap = capOf(model, h)
        return mapOf(
            "score" to Math.round(score(model, h, stat, need) * 10) / 10.0,
            "successScore" to Math.round(successScore(stat) * 10) / 10.0,
            "speedScore" to Math.round(speedScore(h) * 10) / 10.0,
            "capConfidence" to Math.round(capConfidence(model, h, need) * 10) / 10.0,
            "capTool" to cap.tool,
            "capToolSrc" to cap.toolSrc,
            "capVision" to cap.vision,
            "capVisionSrc" to cap.visionSrc,
            "capAudio" to cap.audio,
            "capAudioSrc" to cap.audioSrc,
            "capVideo" to cap.video,
            "capVideoSrc" to cap.videoSrc,
            "realCalls" to (stat?.calls ?: 0),
            "realOk" to (stat?.ok ?: 0),
            "realFail" to (stat?.fail ?: 0),
            "realRate" to if ((stat?.calls ?: 0) > 0) Math.round((stat!!.ok.toDouble() / stat.calls) * 1000) / 1000.0 else -1.0,
            "latencyEma" to Math.round((stat?.emaLatencyMs ?: 0.0) * 10) / 10.0,
            "toolCalls" to (stat?.toolCalls ?: 0),
            "toolRate" to (if ((stat?.toolCalls ?: 0) > 0) Math.round(stat!!.toolOk.toDouble() / stat.toolCalls * 1000) / 1000.0 else -1.0),
            "emptyReply" to (stat?.emptyReply ?: 0),
            "truncated" to (stat?.truncated ?: 0),
            "lastFailAt" to (stat?.lastFailAt ?: 0L),
        )
    }
}
