/*
 * Agent V2 · 装配入口（Bootstrap）
 *
 * 把四层（适配器 → 流水线 → Agent 引擎 → 工具/沙盒/记忆/调度）组装成可用运行时。
 *
 * 设计原则：
 *  1. 默认关闭、开关可控：config `agent.v2.enabled=1` 才真正接管 QQ/微信入站，
 *     否则现有 askModel 逻辑继续跑，零风险上线。
 *  2. 装配失败不拖垮网关：全 runCatching，异常只打日志，网关照常服务。
 *  3. 依赖注入而非硬编码：发送实现由 QQ/微信 Manager 侧提供 adapter，
 *     这样 v2 模块不直接依赖 3000 行的 QqBotManager。
 */
package com.qitong.gateway.agent.v2

import com.qitong.gateway.agent.v2.adapter.PlatformAdapter
import com.qitong.gateway.agent.v2.adapter.QQOfficialAdapter
import com.qitong.gateway.agent.v2.adapter.WeChatIlinkAdapter
import com.qitong.gateway.agent.v2.db.AgentV2Store
import com.qitong.gateway.agent.v2.memory.FactExtractor
import com.qitong.gateway.agent.v2.memory.RecallPolicy
import com.qitong.gateway.agent.v2.memory.SessionSummarizer
import com.qitong.gateway.agent.v2.pipeline.PipelineScheduler
import com.qitong.gateway.agent.v2.pipeline.Stage
import com.qitong.gateway.agent.v2.pipeline.UnifiedBotEvent
import com.qitong.gateway.agent.v2.pipeline.stages.ContentSafetyStage
import com.qitong.gateway.agent.v2.pipeline.stages.PreProcessStage
import com.qitong.gateway.agent.v2.pipeline.stages.RateLimitStage
import com.qitong.gateway.agent.v2.pipeline.stages.WhitelistStage
import com.qitong.gateway.agent.v2.runtime.AgentLoop
import com.qitong.gateway.agent.v2.runtime.InterruptController
import com.qitong.gateway.agent.v2.runtime.QtaiPlanner
import com.qitong.gateway.agent.v2.runtime.SubAgentRunner
import com.qitong.gateway.agent.v2.sandbox.SandboxPool
import com.qitong.gateway.agent.v2.scheduler.CronDispatcher
import com.qitong.gateway.agent.v2.scheduler.OutboundSessionLedger
import com.qitong.gateway.agent.v2.skill.BuiltinSkills
import com.qitong.gateway.agent.v2.skill.Skill
import com.qitong.gateway.agent.v2.skill.SkillLoader
import com.qitong.gateway.agent.v2.tool.ToolExecutor
import com.qitong.gateway.agent.v2.tool.ToolRegistry
import com.qitong.gateway.agent.v2.tool.tools.GatewayService
import com.qitong.gateway.agent.v2.tool.tools.GatewayServiceAdapter
import com.qitong.gateway.agent.v2.tool.tools.GatewayTools
import com.qitong.gateway.agent.v2.tool.tools.PlatformTool
import com.qitong.gateway.agent.v2.tool.tools.SandboxTools
import com.qitong.gateway.db.Database
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.File

private val log = LoggerFactory.getLogger("AgentV2Runtime")

/**
 * 全局运行时单例（进程级）。Main 启动时 install 一次，QQ/微信侧通过 tryDispatch 进入。
 */
object AgentV2Runtime {

    @Volatile private var installed = false

    @Volatile private var db: Database? = null
    @Volatile private var store: AgentV2Store? = null
    @Volatile private var registry: ToolRegistry? = null
    @Volatile private var sandbox: SandboxPool? = null
    @Volatile private var pipeline: PipelineScheduler? = null
    @Volatile private var adapters: Map<String, PlatformAdapter> = emptyMap()
    @Volatile private var ledger: OutboundSessionLedger? = null
    @Volatile private var cron: CronDispatcher? = null
    @Volatile private var interrupt: InterruptController? = null
    @Volatile private var agentLoop: AgentLoop? = null
    @Volatile private var factExtractor: FactExtractor? = null
    @Volatile private var skills: List<Skill> = emptyList()
    @Volatile private var summarizerRef: com.qitong.gateway.agent.v2.memory.SessionSummarizer? = null
    @Volatile private var recallRef: com.qitong.gateway.agent.v2.memory.RecallPolicy? = null

    fun sandboxBackendName(): String = sandbox?.backendName ?: "none"

    /** 是否启用 V2 接管：config `agent.v2.enabled`（默认 "0"） */
    fun isEnabled(database: Database): Boolean =
        runCatching { database.getConfig("agent.v2.enabled", "0") == "1" }.getOrDefault(false)

    /** 影子模式：只跑不接管（对比观察用）：config `agent.v2.shadow=1` */
    fun isShadow(database: Database): Boolean =
        runCatching { database.getConfig("agent.v2.shadow", "0") == "1" }.getOrDefault(false)

    /**
     * 装配。Main 启动时调用一次。
     */
    fun install(
        database: Database,
        qqSender: QQOfficialAdapter.QQSender,
        wxSender: WeChatIlinkAdapter.WxSender,
        ownerOpenids: Set<String> = emptySet(),
        ownerWxids: Set<String> = emptySet(),
        gatewayPort: Int = 18889,
    ) {
        if (installed) {
            log.info("[AgentV2] 已装配，跳过")
            return
        }
        try {
            db = database

            // ① 建表
            database.initAgentV2Tables()
            val st = AgentV2Store(database)
            store = st

            // ② 沙盒（按环境自动选后端）
            val sbx = SandboxPool(
                maxConcurrent = 4,
                recorder = { job, code -> st.saveSandboxJob(job, code) },
            )
            sandbox = sbx
            log.info("[AgentV2] 沙盒后端 = {}", sbx.backendName)

            // ③ 记忆 / 规划器
            val summarizer = SessionSummarizer(st)
            val planner = QtaiPlanner(gatewayPort = gatewayPort)
            val recall = RecallPolicy(st)
            summarizerRef = summarizer
            recallRef = recall
            val factEx = FactExtractor(st) { turns ->
                planner.complete(FactExtractor.promptFor(turns), "请抽取", maxTokens = 400)
            }
            factExtractor = factEx

            // ④ 工具注册表
            val reg = ToolRegistry()
            registry = reg
            val svc: GatewayService = GatewayServiceAdapter(database)
            reg.registerObject(GatewayTools(svc))
            reg.registerObject(SandboxTools(sbx))

            // ⑤ 平台适配器
            val adapterMap = mutableMapOf<String, PlatformAdapter>()
            adapterMap[com.qitong.gateway.agent.v2.adapter.Platform.QQ_OFFICIAL.keyPrefix] =
                QQOfficialAdapter(database, ownerOpenids, emptySet(), qqSender)
            adapterMap[com.qitong.gateway.agent.v2.adapter.Platform.WECHAT_ILINK.keyPrefix] =
                WeChatIlinkAdapter(database, ownerWxids, wxSender)
            adapters = adapterMap

            // ⑥ 调度 / 主动消息账本
            val lb = OutboundSessionLedger(st)
            ledger = lb
            val cr = CronDispatcher(store = st, onFire = { sessionKey, text ->
                val prefix = sessionKey.substringBefore(":")
                val ad = adapters[prefix]
                if (ad != null && ad.isReady() &&
                    lb.tryAcquire(sessionKey, ad.caps.proactiveRatePerMinute.coerceAtLeast(1))
                ) {
                    runCatching {
                        ad.send(
                            com.qitong.gateway.agent.v2.adapter.OutboundMessage(
                                sessionKey = sessionKey,
                                segments = listOf(com.qitong.gateway.agent.v2.pipeline.Seg.Text(text)),
                            )
                        )
                    }
                }
            })
            cron = cr
            reg.registerObject(PlatformTool(adapters, lb, cr))

            // ⑦ 技能（目录即技能）
            val skillRoot = File(System.getenv("SKILLS_DIR") ?: "skills")
            // ★ v1.308 内置技能自动播种：首次启动时 skills/ 不存在或为空 → 自动写入一套自带技能。
            //   解决「系统不自带工具技能绑定」——过去必须手工往容器里塞目录，容器重建就全丢。
            //   已存在的同名技能目录一律不覆盖，用户自定义的改动不会被冲掉。
            runCatching { BuiltinSkills.seedIfEmpty(skillRoot) }
                .onFailure { log.warn("[AgentV2] 内置技能播种失败（不影响启动）: {}", it.message) }
            val loaded = runCatching { SkillLoader(skillRoot).loadAll() }.getOrElse { emptyList() }
            skills = loaded
            loaded.forEach { skill -> reg.registerSkillPrompt(skill.name, skill.body) }
            log.info("[AgentV2] 加载技能 {} 个（{}）", loaded.size, skillRoot.absolutePath)

            // ⑧ 执行器（权限 + 审计 + 重试）
            val executor = ToolExecutor(reg, audit = { entry -> st.saveAudit(entry) })
            executor.sandboxPool = sbx

            // ⑨ 中断控制器
            val ic = InterruptController()
            interrupt = ic

            // ⑩ 子代理
            val subRunner = SubAgentRunner(
                llm = planner,
                executor = { name, args, perm, traceId ->
                    executor.call(name, args, perm, null, traceId)
                },
                registrySchemas = { perm -> reg.schemasFor(perm) },
            )

            // ⑪ AgentLoop（进度推送）
            val loop = AgentLoop(
                registry = reg,
                executor = executor,
                llm = planner,
                summarizer = summarizer,
                recall = recall,
                interrupt = ic,
                store = st,
                sandbox = sbx,
                subAgentRunner = subRunner,
                onProgress = { event, text ->
                    val ad = adapters[event.platform.keyPrefix]
                    if (ad != null && ad.isReady()) {
                        runCatching {
                            ad.send(
                                com.qitong.gateway.agent.v2.adapter.OutboundMessage(
                                    sessionKey = event.sessionKey,
                                    segments = listOf(
                                        com.qitong.gateway.agent.v2.pipeline.Seg.Text("💭 $text")
                                    ),
                                )
                            )
                        }
                    }
                },
            )
            agentLoop = loop

            // ⑫ 九段流水线
            val stages: List<Stage> = listOf(
                WhitelistStage(),
                RateLimitStage(maxPerMinute = 20),
                ContentSafetyStage(),
                PreProcessStage(
                    registry = reg,
                    summarizer = summarizer,
                    recall = recall,
                    personaPrompt = runCatching {
                        database.getConfig("agent.v2.persona", "")
                    }.getOrDefault(""),
                    sandboxHint = { sbx.capabilityHint() },
                ),
            )

            val pl = PipelineScheduler(
                adapters = adapters,
                stages = stages,
                agentLoop = loop,
                interrupt = ic,
                store = st,
                postHook = { event, _ ->
                    runCatching {
                        val turns = st.recentTurns(event.sessionKey, 8)
                        factEx.extractAndStore(event.sessionKey, event.userId, turns)
                    }
                },
            )
            pipeline = pl

            // ⑬ 启动定时轮询
            cr.start()

            installed = true
            log.info(
                "[AgentV2] 装配完成：tools={}, adapters={}, skills={}, sandbox={}, 接管开关={}",
                reg.size(), adapters.keys, loaded.size, sbx.backendName,
                if (isEnabled(database)) "已开启" else "未开启(agent.v2.enabled=0)",
            )
        } catch (e: Exception) {
            log.error("[AgentV2] 装配失败（不影响网关主流程）: {}", e.message, e)
        }
    }

    /**
     * 入站统一入口。QQ/微信侧收到消息后调用。
     * @return true = 已被 V2 接管（调用方不要再走旧逻辑）；false = 未接管
     */
    suspend fun tryDispatch(platformKey: String, raw: Any): Boolean {
        if (!installed) return false
        val database = db ?: return false
        if (!isEnabled(database)) return false

        val adapter = adapters[platformKey] ?: return false
        val event: UnifiedBotEvent =
            runCatching { adapter.parseInbound(raw) }.getOrNull() ?: return false
        val pl = pipeline ?: return false

        if (isShadow(database)) {
            runCatching {
                pl.dispatch(
                    event.copy(sessionKey = "shadow:" + event.sessionKey)
                )
            }
            return false
        }

        runCatching { ledger?.markSeen(event.sessionKey, platformKey) }

        runCatching { pl.dispatch(event) }
            .onFailure { log.warn("[AgentV2] dispatch 异常: {}", it.message) }
        return true
    }

    /**
     * 同步判断「这条消息能否被 V2 接管」。
     *
     * 用于 QQ/微信入口在**同一线程**内做决策，再决定走 V2 还是旧逻辑，
     * 避免异步接管带来的「两边都回」或「两边都不回」。
     */
    fun shouldTakeOver(platformKey: String, raw: Any): Boolean {
        if (!installed) return false
        val database = db ?: return false
        if (!isEnabled(database)) return false
        val adapter = adapters[platformKey] ?: return false
        return runCatching { adapter.parseInbound(raw) != null }.getOrDefault(false)
    }

    /** 共享 IO 作用域（避免每次接管都新建 CoroutineScope） */
    private val ioScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob()
    )

    /** 异步接管一条消息（调用前先 shouldTakeOver 确认） */
    fun takeOverAsync(platformKey: String, raw: Any) {
        ioScope.launch {
            runCatching { tryDispatch(platformKey, raw) }
                .onFailure { log.warn("[AgentV2] takeOver 异常: {}", it.message) }
        }
    }

    /** 群白名单（config `agent.v2.groups`，逗号分隔；空=群聊必须 @ 才响应） */
    fun allowedGroups(): Set<String> {
        val d = db ?: return emptySet()
        val raw = runCatching { d.getConfig("agent.v2.groups", "") }.getOrDefault("")
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /**
     * 验收测试：直接跑一遍完整 Agent 循环（不外发消息），返回 trace。
     *
     * 用途：后台「试跑」按钮、自动化验收、排查模型为什么没调工具。
     */
    suspend fun testRun(
        text: String,
        permName: String = "OWNER",
        sessionKey: String? = null,
        /**
         * 自动确认高危操作。
         * 仅供后台「试跑/验收」使用：遇到 NeedConfirm 时自动带 confirmed=true 重入一次，
         * 以便端到端验证沙盒链路。线上真实会话永远走 PipelineScheduler 的「确认」二字重入，
         * 绝不使用本开关（否则等于取消高危闸门）。
         */
        autoConfirm: Boolean = false,
        /** 自动确认次数上限（防止模型反复触发高危工具导致死循环） */
        maxAutoConfirm: Int = 2,
    ): Map<String, Any?> {
        val loop = agentLoop ?: return mapOf("error" to "Agent V2 未装配")
        val reg = registry ?: return mapOf("error" to "工具未注册")
        val sm = summarizerRef ?: return mapOf("error" to "记忆未初始化")
        val rc = recallRef ?: return mapOf("error" to "召回未初始化")
        val sb = sandbox ?: return mapOf("error" to "沙盒未初始化")

        val perm = runCatching { enumValueOf<com.qitong.gateway.agent.v2.pipeline.Perm>(permName.uppercase()) }
            .getOrDefault(com.qitong.gateway.agent.v2.pipeline.Perm.OWNER)
        val sk = sessionKey ?: "test:agentv2:${System.currentTimeMillis()}"
        val traceId = "test-${System.currentTimeMillis()}"

        val event = UnifiedBotEvent(
            platform = com.qitong.gateway.agent.v2.adapter.Platform.QQ_OFFICIAL,
            sessionKey = sk,
            userId = "test-owner",
            perm = perm,
            segments = listOf(com.qitong.gateway.agent.v2.pipeline.Seg.Text(text)),
            caps = com.qitong.gateway.agent.v2.adapter.PlatformCapability.QQ_OFFICIAL,
            traceId = traceId,
        )

        // 用与线上完全一致的 PreProcessStage 生成系统提示词
        val stage = com.qitong.gateway.agent.v2.pipeline.stages.PreProcessStage(
            registry = reg,
            summarizer = sm,
            recall = rc,
            personaPrompt = db?.let { runCatching { it.getConfig("agent.v2.persona", "") }.getOrDefault("") } ?: "",
            sandboxHint = { sb.capabilityHint() },
        )
        val ctx = com.qitong.gateway.agent.v2.pipeline.PipelineContext(event)
        runCatching { stage.handle(ctx) }

                // 试跑主循环：支持「自动确认高危操作」以便端到端验证
        var reply = loop.run(event, perm, ctx.systemPrompt)
        var confirmUsed = 0
        if (autoConfirm) {
            while (reply is com.qitong.gateway.agent.v2.runtime.AgentReply.NeedConfirm &&
                confirmUsed < maxAutoConfirm
            ) {
                val nc = reply as com.qitong.gateway.agent.v2.runtime.AgentReply.NeedConfirm
                confirmUsed++
                // ★ resume=true：复用同一个 traceId 的轨迹与 history，
                //   模型才知道自己上一轮已经调过这个工具、参数错在哪
                reply = loop.run(
                    event, perm, ctx.systemPrompt,
                    forceConfirmTool = nc.tool,
                    resume = true,
                )
            }
        }
        val trace = loop.traceOf(traceId)

        // 轨迹已在 AgentLoop 内累积（resume 复用同一 trace 对象），直接映射即可
        val steps = (trace?.steps ?: emptyList()).mapIndexed { i, sr ->
            mapOf(
                "index" to (i + 1),
                "plan" to runCatching {
                    com.qitong.gateway.agent.v2.pipeline.PipelineScheduler.planToText(sr.plan)
                }.getOrDefault(""),
                "observation" to (sr.result?.observation?.take(1500) ?: ""),
                "ok" to (sr.result?.ok ?: false),
            )
        }

        return mapOf(
            "traceId" to traceId,
            "sessionKey" to sk,
            "perm" to perm.name,
            "status" to (trace?.status?.name ?: "UNKNOWN"),
            "stepCount" to steps.size,
            "steps" to steps,
            "autoConfirmUsed" to confirmUsed,
            "reply" to when (reply) {
                is com.qitong.gateway.agent.v2.runtime.AgentReply.Text -> reply.content
                is com.qitong.gateway.agent.v2.runtime.AgentReply.Progress -> "[进度] " + reply.content
                is com.qitong.gateway.agent.v2.runtime.AgentReply.NeedConfirm -> "[待确认] " + reply.prompt
                else -> ""
            },
            "sandbox" to sb.backendName,
            "toolCount" to reg.size(),
        )
    }

    /** 用户发「停」时由外部调用 */
    fun cancelSession(sessionKey: String): Boolean {
        val ic = interrupt ?: return false
        val loop = agentLoop ?: return false
        return ic.cancelBySession({ loop.activeTraceOf(it) }, sessionKey)
    }

    fun recentTraces(limit: Int = 50): List<Map<String, Any?>> =
        store?.recentTraces(limit) ?: emptyList()

    fun traceSteps(traceId: String): List<Map<String, Any?>> =
        store?.traceSteps(traceId) ?: emptyList()

    fun recentSandboxJobs(limit: Int = 50): List<Map<String, Any?>> =
        store?.recentSandboxJobs(limit) ?: emptyList()

    fun userFacts(userId: String): List<Map<String, Any?>> =
        store?.listFacts(userId) ?: emptyList()

    fun deleteFact(userId: String, key: String): Boolean =
        store?.deleteFact(userId, key) ?: false

    fun toolCatalog(): List<Map<String, Any?>> =
        registry?.all()?.map {
            mapOf(
                "name" to it.name,
                "group" to it.group,
                "perm" to it.minPerm.name,
                "risk" to it.risk.name,
                "desc" to it.desc,
                "params" to it.params.joinToString(",") { p -> "${p.name}:${p.type}" },
            )
        } ?: emptyList()

    fun skillCatalog(): List<Map<String, Any?>> =
        skills.map {
            mapOf(
                "name" to it.name,
                "desc" to it.desc,
                "trigger" to (it.trigger ?: ""),
                "perm" to it.perm.name,
                "hasScript" to (it.script != null),
                "dir" to it.dir,
            )
        }

    fun isInstalled(): Boolean = installed

    fun pendingReminders(sessionKey: String? = null): List<Map<String, Any?>> =
        cron?.pending(sessionKey) ?: emptyList()
}