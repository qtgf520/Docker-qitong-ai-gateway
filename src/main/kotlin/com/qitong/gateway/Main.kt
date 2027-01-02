package com.qitong.gateway

import com.qitong.gateway.http.SmartDispatcher

import com.qitong.gateway.auth.AuthManager
import com.qitong.gateway.auth.authUser
import com.qitong.gateway.auth.requireAuth
import com.qitong.gateway.db.Database
import com.qitong.gateway.http.AdminApi
import com.qitong.gateway.http.GatewayProxy
import com.qitong.gateway.http.GatewayScheduler
import com.qitong.gateway.http.Ownership
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.http.content.staticResources
import io.ktor.server.http.content.staticFiles
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/** 登录失败计数（按IP，暴力破解告警用） */
private val loginFailCount = java.util.concurrent.ConcurrentHashMap<String, Int>()

/**
 * 全局测速任务（测速页离开后仍在后台跑，回来看结果）
 * 状态保存在内存，前端轮询 /api/speedtest/progress
 */
object SpeedTaskRunner {
    data class TaskState(
        var running: Boolean = false,
        var total: Int = 0,
        var current: Int = 0,
        var currentKey: String = "",
        var currentName: String = "",
        var done: Int = 0,
        var passed: Int = 0,
        var failed: Int = 0,
        var results: MutableList<Map<String, Any?>> = mutableListOf(),
        var startedAt: Long = 0,
        var finishedAt: Long = 0,
        var error: String = ""
    )
    @Volatile var state = TaskState()
    private val lock = Any()

    fun snapshot(): Map<String, Any?> = synchronized(lock) {
        val s = state
        mapOf(
            "running" to s.running,
            "total" to s.total,
            "current" to s.current,
            "currentKey" to s.currentKey,
            "currentName" to s.currentName,
            "done" to s.done,
            "passed" to s.passed,
            "failed" to s.failed,
            "results" to s.results.toList(),
            "startedAt" to s.startedAt,
            "finishedAt" to s.finishedAt,
            "progress" to (if (s.total > 0) (s.done * 100 / s.total) else 0),
            "error" to s.error
        )
    }

    fun start(total: Int) = synchronized(lock) {
        state = TaskState(running = true, total = total, startedAt = System.currentTimeMillis())
    }

    fun markCurrent(idx: Int, key: String, name: String) = synchronized(lock) {
        state.current = idx; state.currentKey = key; state.currentName = name
    }

    fun addResult(r: Map<String, Any?>) = synchronized(lock) {
        state.results.add(r); state.done = state.results.size
        if ((r["isHealthy"] as? Boolean) == true) state.passed++ else state.failed++
    }

    fun finish() = synchronized(lock) {
        state.running = false; state.finishedAt = System.currentTimeMillis()
    }
    fun fail(msg: String) = synchronized(lock) {
        state.running = false; state.error = msg; state.finishedAt = System.currentTimeMillis()
    }

    // ★ v1.268 停止测速：置取消标记，测速循环检测到即 break（已跑完的结果保留）
    @Volatile var cancelRequested: Boolean = false
        private set
    fun requestStop(): Boolean = synchronized(lock) {
        if (!state.running) return false
        cancelRequested = true
        true
    }
    /** 测速循环每次迭代检查；true=应停止 */
    fun shouldStop(): Boolean = cancelRequested
    fun consumeCancelFlag() { cancelRequested = false }
}

/**
 * 綦桐AI网关 · Docker 服务器版 v1.290
 * Web后台(18080) + 网关API(18889)
 */
fun main(args: Array<String>) {
    val webPort = System.getenv("WEB_PORT")?.toIntOrNull() ?: 18080
    val gatewayPort = System.getenv("GATEWAY_PORT")?.toIntOrNull() ?: 18889
    // ★ v1.290 修正：DB 路径原本默认写死 /data/qitong/gateway.db，与 DATA_DIR 脱钩。
    //   一旦 DATA_DIR 指向别的持久化卷，数据库仍留在 /data/qitong → 数据分家、备份漏库。
    //   现优先级：DB_PATH 显式指定 > DATA_DIR 下 gateway.db > 默认 /data/qitong/gateway.db
    val dataDir = System.getenv("DATA_DIR")?.trim()?.takeIf { it.isNotBlank() } ?: "/data/qitong"
    val dbPath = System.getenv("DB_PATH")?.trim()?.takeIf { it.isNotBlank() } ?: "$dataDir/gateway.db"

    File(dbPath).parentFile?.mkdirs()

    println("""
        ╔══════════════════════════════════════════════╗
        ║   綦桐AI网关 · Docker Server v${com.qitong.gateway.model.AppInfo.version}
        ╠══════════════════════════════════════════════╣
        ║  Web后台 : :$webPort  |  网关API : :$gatewayPort  ║
        ║  数据库  : $dbPath
        ╚══════════════════════════════════════════════╝
    """.trimIndent())

    val database = Database(dbPath)
    // ★ v1.318.15 代理绑定注入：UpstreamClient 通过该钩子查「该服务商绑定了哪个代理」，
    //   主转发 / 测速 / 调度大脑 / 连接预热 四条出站路径共用同一判定。
    runCatching {
        com.qitong.gateway.network.UpstreamClient.setConfigReader { k, def -> database.getConfig(k, def) }
    }.onFailure { e -> System.err.println("[Gateway] 配置读取钩子注入失败: ${e.message}") }
    runCatching {
        com.qitong.gateway.network.UpstreamClient.setProxyResolver { providerId ->
            database.findProxyForProvider(providerId)?.let { row ->
                com.qitong.gateway.network.UpstreamClient.ProxyConfig(
                    type = (row["type"] as? String) ?: "HTTP",
                    host = (row["host"] as? String) ?: "",
                    port = ((row["port"] as? Number)?.toInt()) ?: 0,
                    username = (row["username"] as? String) ?: "",
                    password = (row["password"] as? String) ?: "",
                    enabled = true
                )
            }
        }
    }.onFailure { e -> System.err.println("[Gateway] 代理解析钩子注入失败: ${e.message}") }
    // ★ v1.232 P0-B Agent 运行持久化：挂载落盘 + 启动时把上次崩溃残留的 running 标记为 interrupted
    runCatching {
        com.qitong.gateway.http.AgentRunTracker.attach(database)
        database.markRunsInterrupted()
        println("[Gateway] v1.232 Agent 运行持久化已挂载（上次 running 已标记 interrupted）")
    }.onFailure { e -> System.err.println("[Gateway] Agent 运行持久化挂载失败: ${e.message}") }
    // ★ v1.178 统一消息管道 + 平台适配器：初始化注册（三渠道共用一套管道编排）
    runCatching {
        com.qitong.gateway.pipeline.PipelineSetup.install(database)
        println("[Gateway] v1.218 统一消息管道已就绪（白名单→限流→Agent→回复，事件总线已挂载）")
    }.onFailure { e -> System.err.println("[Gateway] v1.218 管道初始化失败: ${e.message}") }
    // ★ v1.218 插件系统初始化（目录扫描 + manifest 加载）
    runCatching {
        println("[Gateway] ${com.qitong.gateway.plugin.PluginManager.init()}")
    }.onFailure { e -> System.err.println("[Gateway] 插件系统初始化失败: ${e.message}") }
    // ★ v1.218 Telegram 平台适配器启动（多平台架构第一站；无配置则不启动）
    runCatching {
        com.qitong.gateway.tg.TgBotManager.startAll(database, 18889)
    }.onFailure { e -> System.err.println("[Gateway] Telegram 适配器启动失败: ${e.message}") }

    // ★ v1.248 渠道定时推送（cron）
    runCatching { com.qitong.gateway.platform.ChannelScheduler.start(database) }
        .onFailure { e -> System.err.println("[Gateway] 渠道定时推送启动失败: ${e.message}") }

    // ★ v85 播种更新历史（首次启动写入，前端/QQ/微信/qtai-sj 可查）
    runCatching { database.migrateMultimodal() }
    // ★ v1.126 启动时恢复自动测速（config 持久化，重启后协程要跟着起来）
    runCatching {
        val autoOn = database.getConfig("auto_speedtest", "false").toBoolean()
        if (autoOn) {
            val interval = database.getConfig("speed_interval_min", "240").toIntOrNull() ?: 240
            com.qitong.gateway.http.GatewayProxy.setAutoSpeedTest(true, interval, database)
            println("[Gateway] 自动测速已恢复（每 ${interval} 分钟）")
        }
    }
    runCatching { database.seedUpdateLogsIfEmpty() }
    // ★ v1.318.17 多 Key 独立管理 + 积分池：确保三张表存在
    runCatching { com.qitong.gateway.http.MultiKeyManager.ensureSchema(database) }
    // ★ v1.166 免费用户额度补全（老库 plan='free' 且 quota_limit=0 的用户补 10 万，与新注册逻辑对齐）
    runCatching {
        val fixed = database.fixFreeUserQuotas()
        if (fixed > 0) println("[Gateway] 已补全 $fixed 个免费用户额度（10万 token）")
    }
    // ★ v1.104 SSH 配置持久化：启动时绑定 DB（加载已保存的 SSH 连接，重启不丢）
    runCatching { com.qitong.gateway.http.TerminalManager.bindSshDb(database) }
    // ★ v1.174 Linux 终端系统：确保 qtai-sj 专属永久终端存在（不可删除，Agent 可操作）
    runCatching { com.qitong.gateway.http.LinuxSystemManager.ensureQtaiTerminal() }

    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    // ★ v1.275 启动即用 speed_history 预热 healthCache（零网络零token），消除重启后 30s 测速空白
    try { GatewayScheduler.warmupFromHistory(database) } catch (e: Exception) { println("warmup err: " + e.message) }
    // ★ v1.313.8 真实调用统计：加载历史 + 启动落盘线程（能力感知路由/调度大脑/线路管家共用）
    runCatching { com.qitong.gateway.http.ModelUsageStats.attach(database) }
        .onFailure { println("[Gateway] 真实调用统计启动失败: ${it.message}") }
    if (database.getConfig("auto_failover", "true").toBoolean()) {
        scope.launch {
            // ★ v1.262 延迟 30s 再测速：等服务完全就绪、避开启动瞬间业务高峰，防测速抢占上游配额
            kotlinx.coroutines.delay(30000)
            try {
                println("⚡ 启动自动测速...")
                GatewayScheduler.refreshHealthCache(database)
                GatewayScheduler.buildPipelineSortedModels(database)
                println("✅ 自动测速完成")
            } catch (e: Exception) {
                println("⚠️ 自动测速失败: ${e.message}")
            }
        }
    }

    // ★ v1.303 qtai-sj 自主线路管家：后台巡检（只测强制池内模型，定期刷新健康数据并自愈）
    runCatching { com.qitong.gateway.sandbox.QtaiSjSteward.start(database) }
        .onFailure { e -> System.err.println("[Gateway] qtai-sj 线路管家启动失败: ${e.message}") }
    // v1.300 Agent V2（机器人 Agent 化）：装配运行时（默认不接管，agent.v2.enabled=1 才接管）
    runCatching {
        com.qitong.gateway.agent.v2.AgentV2Runtime.install(
            database = database,
            qqSender = object : com.qitong.gateway.agent.v2.adapter.QQOfficialAdapter.QQSender {
                override fun sendToGroup(groupOpenid: String, text: String, msgId: String?): Boolean =
                    com.qitong.gateway.qq.QqBotManager.sendActiveGreetToGroup(groupOpenid, text)
                override fun sendToUser(userOpenid: String, text: String): Boolean =
                    com.qitong.gateway.qq.QqBotManager.sendToUserC2C(userOpenid, text)
                override fun recallGroup(groupOpenid: String, messageId: String): Boolean = false
            },
            wxSender = object : com.qitong.gateway.agent.v2.adapter.WeChatIlinkAdapter.WxSender {
                override fun sendToUser(wxid: String, text: String): Boolean =
                    com.qitong.gateway.weixin.WeixinBotManager.sendActiveGreet(wxid, text)
            },
            gatewayPort = gatewayPort,
        )
    }.onFailure { e -> System.err.println("[Gateway] Agent V2 装配失败: ${e.message}") }

    // QQ 开放平台机器人：启动所有已启用的 Bot 长连接
    com.qitong.gateway.qq.QqBotManager.startAll(scope, database, gatewayPort)

    // ★ v69 微信 ilink 机器人：启动所有已启用的微信 Bot 长轮询
    com.qitong.gateway.weixin.WeixinBotManager.startAll(database, gatewayPort)


    val gatewayServer = embeddedServer(Netty, port = gatewayPort) { moduleGateway(database) }
    val webServer = embeddedServer(Netty, port = webPort) { moduleWeb(database) }

    Runtime.getRuntime().addShutdownHook(Thread {
        println("🛑 正在关闭...")
        gatewayServer.stop(500, 2000)
        webServer.stop(500, 2000)
        database.close()
    })

    try {
        gatewayServer.start(wait = false)
        webServer.start(wait = false)
        // ★ v1.318.7 启动即自愈：清掉 v1.318.7 之前「非推理端点被透传给上游」留下的假失败记录。
        //   必须在对外服务后立刻做 —— 用户升级完第一眼看到首页，就不该再是全站模型不可用。
        //   幂等（内部 healDone 门闩），只复位失败计数，不动成功统计/速度数据/用户数据。
        runCatching { com.qitong.gateway.http.ModelUsageStats.healOnStartup(database) }
            .onFailure { println("[Startup] 自愈跳过: ${it.message}") }
        println("🚀 启动完成！后台: :$webPort  网关: :$gatewayPort")
        Thread.currentThread().join()
    } catch (e: Exception) {
        println("❌ 启动失败: ${e.message}")
        e.printStackTrace()
    }
}

fun Application.moduleGateway(database: Database) {
    val proxy = GatewayProxy(database)

    install(CORS) {
        anyHost()
        allowHeader("Content-Type")
        allowHeader("Authorization")
        allowHeader("x-api-key")
        allowHeader("anthropic-version")
        allowHeader("x-goog-api-key")
        allowMethod(io.ktor.http.HttpMethod.Options)
        allowMethod(io.ktor.http.HttpMethod.Get)
        allowMethod(io.ktor.http.HttpMethod.Post)
        allowMethod(io.ktor.http.HttpMethod.Put)
        allowMethod(io.ktor.http.HttpMethod.Delete)
    }
    install(DefaultHeaders)

    routing {
        get("/health") {
            val models = database.getEnabledModels()
            val healthJson = buildJsonObject {
                put("status", JsonPrimitive("ok"))
                put("service", JsonPrimitive("qitong-ai-gateway-docker"))
                put("version", JsonPrimitive(com.qitong.gateway.model.AppInfo.version))
                put("running", JsonPrimitive(true))
                put("port", JsonPrimitive(System.getenv("GATEWAY_PORT")?.toIntOrNull() ?: 18889))
                put("failover", JsonPrimitive(database.getConfig("auto_failover", "true").toBoolean()))
                put("models_count", JsonPrimitive(models.size))
                put("uptime_seconds", JsonPrimitive((System.currentTimeMillis() - GatewayProxy.startTime) / 1000))
                put("require_api_key", JsonPrimitive(database.getConfig("require_api_key", "true").toBoolean()))
            }
            call.respondText(healthJson.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
        }

        options("/{path...}") {
            call.respondText("", ContentType.Application.Json, HttpStatusCode.OK)
        }

        get("/v1/models") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            // ★ v1.105 按 API Key 属主隔离模型列表（管理员=全部；普通用户=公用+自己的+被授权的）
            // ★ v1.174 本地免鉴权请求也读 Authorization 头里的 API Key：有 key 则按 key 属主过滤隐藏模型（内网/回环也可验证）
            var ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            // ★ v1.318.23 系统共享密钥（有 key 但 owner_id=0）标记：不能等同「本地免 key 全量可见」
            var sharedKey = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyNoOwnerKey] as Boolean }.getOrDefault(false)
            if (ownerId == 0L && !sharedKey) {
                val auth = call.request.headers["Authorization"]
                if (auth != null && auth.startsWith("Bearer ")) {
                    val keyTry = runCatching { database.validateApiKey(auth.removePrefix("Bearer ").trim()) }.getOrNull()
                    if (keyTry != null) { ownerId = keyTry.ownerId; sharedKey = keyTry.ownerId <= 0L }
                }
            }
            val ownerUser = if (ownerId > 0) database.getUserById(ownerId) else null
            val allModels = database.getEnabledModels()
            // ★ v1.174 隐藏的模型跟停用同理：对 API Key 属主彻底过滤（隐藏了就不出现在 /v1/models）
            val hiddenIds = database.getHiddenModelIds(ownerId)
            val models = allModels
                .filter { m -> com.qitong.gateway.http.ModelVisibility.canSee(database, m, ownerId, ownerUser?.role == "admin", sharedKey) }
                .filter { !hiddenIds.contains(it.id) }
            // ★ v1.107 按测速健康排序：能用的在前（健康+延迟低优先），并附健康状态
            val sortedModels = com.qitong.gateway.http.GatewayScheduler.getSortedModels(models)
            val modelList = sortedModels.map { m ->
                // ★ v1.106 对外展示带服务商 P 标识：让对接方知道模型挂在后台哪个服务商下
                val provider = database.getProviderById(m.providerId)
                val pLabel = if (provider != null && provider.customId.isNotBlank()) provider.customId
                    else "P${m.providerId}"
                val pName = provider?.name ?: ""
                val health = com.qitong.gateway.http.GatewayScheduler.healthOf(m.providerId, m.modelId)
                // ★ v1.318.9【对外命名规则】对齐需求「默认显示 p1-模型名，自定义名不加前缀」
                //   · 有 customAlias（模型自身的对外别名）→ id / display_name 都用别名，绝不加通道前缀；
                //   · 否则 → id / display_name 统一用 "{通道标识}-{模型名}"（如 p1-deepseek-flash）。
                //   请求侧 GatewayProxy 会剥掉前缀反查真实模型，裸 model_id 仍完全兼容（向后兼容）。
                val hasAlias = m.customAlias.isNotBlank()
                val chLabel = pLabel.lowercase()
                val rawName = if (m.displayName.isNotBlank()) m.displayName else m.modelId
                val extId = if (hasAlias) m.customAlias else "$chLabel-${m.modelId}"
                val extName = if (hasAlias) m.customAlias else "$chLabel-$rawName"
                buildJsonObject {
                    put("id", JsonPrimitive(extId))
                    put("object", JsonPrimitive("model"))
                    put("owned_by", JsonPrimitive("custom"))
                    put("model_id", JsonPrimitive(m.modelId))         // 真实模型名（对接方可直接用它调用）
                    put("raw_model_id", JsonPrimitive(m.modelId))     // 同上，语义更明确
                    put("channel_model_id", JsonPrimitive(extId))     // 带通道前缀的对外 id
                    put("is_alias", JsonPrimitive(hasAlias))
                    // 显示名（统一 p1-模型名 / 自定义别名）
                    put("display_name", JsonPrimitive(extName))
                    put("provider_id", JsonPrimitive(m.providerId))
                    put("provider_label", JsonPrimitive(pLabel))   // ★ v1.106 P几标识
                    put("provider_name", JsonPrimitive(pName))     // ★ v1.106 服务商名
                    put("healthy", JsonPrimitive(health?.isHealthy ?: true))  // ★ v1.107 健康状态
                }
            }
            val finalList = modelList + buildJsonObject {
                put("id", JsonPrimitive("qtai-sj"))
                put("object", JsonPrimitive("model"))
                put("owned_by", JsonPrimitive("qitong"))
                put("model_id", JsonPrimitive("qtai-sj"))
                put("display_name", JsonPrimitive("🔄 自动化切换"))
            }
            // ★ v1.170 模型自定义显示名（对外别名）：在真实模型后追加别名条目，外部 APP 拉列表看到的就是自定义名
            //   id=别名（外部请求时直接用这个名）、display_name=自定义显示名；用别名请求时网关自动反查映射到真实模型
            //   归属隔离：全局映射(owner_id=0)人人可见；普通用户还能看到自己的私有映射；管理员能看到全部
            val mappingsForList = runCatching {
                if (ownerId > 0 && ownerUser?.role != "admin") database.getModelMappings(ownerId)
                // ★ v1.318.23 系统共享 key / 匿名请求只看全局映射（owner_id=0），不再把全部私有别名暴露出去
                else if (ownerId <= 0 && (sharedKey || ownerUser?.role != "admin"))
                    database.getModelMappings(0L).filter { (it["ownerId"] as? Long ?: 0L) == 0L }
                else database.getModelMappings()
            }.getOrDefault(emptyList())
            val aliasEntries = mappingsForList.filter { (it["enabled"] as? Boolean) == true }.map { mp ->
                val alias = mp["alias"] as? String ?: ""
                val tgts = (mp["targets"] as? String ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }
                val firstTarget = tgts.firstOrNull() ?: ""
                // 目标真实模型信息（健康状态跟随真实模型）
                val tModel = sortedModels.firstOrNull { sm ->
                    firstTarget == sm.modelId || firstTarget == "${sm.providerId}::${sm.modelId}"
                }
                val tHealth = if (tModel != null) com.qitong.gateway.http.GatewayScheduler.healthOf(tModel.providerId, tModel.modelId)?.isHealthy else null
                buildJsonObject {
                    put("id", JsonPrimitive(alias))
                    put("object", JsonPrimitive("model"))
                    put("owned_by", JsonPrimitive("qitong-alias"))
                    put("model_id", JsonPrimitive(firstTarget))
                    put("display_name", JsonPrimitive(alias))
                    put("alias_of", JsonPrimitive(firstTarget))
                    put("healthy", JsonPrimitive(tHealth ?: true))
                }
            }
            // ★ v1.172 模型配置的 customAlias（单独模型的别名）也直接作为对外别名生效——与 model_mappings 同样逻辑，
            //   唯一区别是 customAlias 是挂在模型自身上的，改配置实时生效（findModelByAlias 实时查库）
            // ★ v1.318.9 去重：上面主列表里带 customAlias 的模型，对外 id 已经就是别名本身
            //   （extId = customAlias），这里不再重复输出一份同 id 条目，避免客户端拉列表出现重复模型。
            val emittedIds = modelList.mapNotNull { it["id"]?.jsonPrimitive?.content }.toSet()
            val customAliasEntries = sortedModels.filter { it.customAlias.isNotBlank() && !emittedIds.contains(it.customAlias) }.map { m ->
                val tHealth = com.qitong.gateway.http.GatewayScheduler.healthOf(m.providerId, m.modelId)?.isHealthy
                buildJsonObject {
                    put("id", JsonPrimitive(m.customAlias))
                    put("object", JsonPrimitive("model"))
                    put("owned_by", JsonPrimitive("qitong-alias"))
                    put("model_id", JsonPrimitive(m.modelId))
                    put("display_name", JsonPrimitive(m.customAlias))
                    put("alias_of", JsonPrimitive(m.modelId))
                    put("healthy", JsonPrimitive(tHealth ?: true))
                }
            }
            call.respondText(
                buildJsonObject {
                    put("object", JsonPrimitive("list"))
                    put("data", JsonArray(finalList + aliasEntries + customAliasEntries))
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }

        // ★ v1.170 OpenAI 兼容余额查询：GET /v1/dashboard/billing/credit_grants
        //   按 API Key 属主隔离：普通用户只看自己的余额/累计充值/配额用量；管理员看全局可加 /v1/dashboard/billing/usage
        get("/v1/dashboard/billing/credit_grants") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            val ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            val ownerUser = if (ownerId > 0) database.getUserById(ownerId) else null
            // 归属：有 Key 属主 → 查该用户；无属主（本地/免key）→ 只返回空壳不泄露
            val targetUser = ownerUser
            // 金额统一取 2 位小数（余额精准，避免浮点长尾）
            fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
            if (targetUser == null) {
                val empty = buildJsonObject {
                    put("object", JsonPrimitive("credit_grants"))
                    put("total_granted", JsonPrimitive(0.0))
                    put("total_used", JsonPrimitive(0.0))
                    put("total_available", JsonPrimitive(0.0))
                    put("grants", JsonArray(emptyList()))
                }
                call.respondText(empty.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                return@get
            }
            val balance = database.getUserBalance(targetUser.id)
            val totalRecharge = targetUser.totalRecharge
            val quotaUsed = targetUser.quotaUsed.coerceAtLeast(0L)
            val quotaLimit = targetUser.quotaLimit
            val grants = listOf(
                buildJsonObject {
                    put("object", JsonPrimitive("grant"))
                    put("id", JsonPrimitive("balance"))
                    put("grant_amount", JsonPrimitive(r2(balance)))
                    put("used_amount", JsonPrimitive(r2((totalRecharge - balance).coerceAtLeast(0.0))))
                    put("effective_at", JsonPrimitive(targetUser.createdAt))
                    put("expires_at", JsonPrimitive(0))
                }
            )
            call.respondText(
                buildJsonObject {
                    put("object", JsonPrimitive("credit_grants"))
                    put("total_granted", JsonPrimitive(r2(totalRecharge)))
                    put("total_used", JsonPrimitive(r2((totalRecharge - balance).coerceAtLeast(0.0))))
                    put("total_available", JsonPrimitive(r2(balance)))
                    put("quota_used_tokens", JsonPrimitive(quotaUsed))
                    put("quota_limit_tokens", JsonPrimitive(quotaLimit))
                    put("username", JsonPrimitive(targetUser.username))
                    put("grants", JsonArray(grants))
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }

        // ★ v1.278 通用余额查询（对齐外部 APP/客户端的简洁配置习惯）
        //   截图里的消费方配的是 {{baseUrl}}/credits + Authorization: Bearer {{apiKey}} + data.total_usage
        //   这类扁平格式，与 OpenAI 嵌套 credit_grants 不兼容。新增两个通用接口覆盖两种消费习惯：
        //   - GET /v1/credits            扁平：{code,msg,data:{balance,used,totalRecharge,quotaUsed,quotaLimit,username}}
        //   - GET /v1/billing/usage      OpenAI 兼容：{data:{total_usage,total_balance,...}}
        //   两者均按 API Key 属主隔离；本地/免 key 请求只返回空壳不泄露他人余额
        get("/v1/credits") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            val ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            val targetUser = if (ownerId > 0) database.getUserById(ownerId) else null
            fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
            if (targetUser == null) {
                val empty = buildJsonObject {
                    put("code", JsonPrimitive(0))
                    put("msg", JsonPrimitive("ok"))
                    put("data", JsonObject(emptyMap()))
                }
                call.respondText(empty.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                return@get
            }
            val balance = database.getUserBalance(targetUser.id)
            val totalRecharge = targetUser.totalRecharge
            val used = (totalRecharge - balance).coerceAtLeast(0.0)
            call.respondText(
                buildJsonObject {
                    put("code", JsonPrimitive(0))
                    put("msg", JsonPrimitive("ok"))
                    put("data", buildJsonObject {
                        put("balance", JsonPrimitive(r2(balance)))
                        put("used", JsonPrimitive(r2(used)))
                        put("totalRecharge", JsonPrimitive(r2(totalRecharge)))
                        put("quotaUsed", JsonPrimitive(targetUser.quotaUsed.coerceAtLeast(0L)))
                        put("quotaLimit", JsonPrimitive(targetUser.quotaLimit))
                        put("username", JsonPrimitive(targetUser.username))
                    })
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }

        get("/v1/billing/usage") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            val ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            val targetUser = if (ownerId > 0) database.getUserById(ownerId) else null
            fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
            if (targetUser == null) {
                val empty = buildJsonObject {
                    put("object", JsonPrimitive("billing"))
                    put("data", buildJsonObject {
                        put("total_usage", JsonPrimitive(0.0))
                        put("total_balance", JsonPrimitive(0.0))
                    })
                }
                call.respondText(empty.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                return@get
            }
            val balance = database.getUserBalance(targetUser.id)
            val totalRecharge = targetUser.totalRecharge
            val used = (totalRecharge - balance).coerceAtLeast(0.0)
            call.respondText(
                buildJsonObject {
                    put("object", JsonPrimitive("billing"))
                    put("data", buildJsonObject {
                        put("total_usage", JsonPrimitive(r2(used)))
                        put("total_balance", JsonPrimitive(r2(balance)))
                        put("total_recharge", JsonPrimitive(r2(totalRecharge)))
                        put("quota_used_tokens", JsonPrimitive(targetUser.quotaUsed.coerceAtLeast(0L)))
                        put("quota_limit_tokens", JsonPrimitive(targetUser.quotaLimit))
                        put("username", JsonPrimitive(targetUser.username))
                    })
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }

        // ★ v1.280 余额接口无 /v1 前缀兼容别名
        //   现象：外部 APP 只配 {{baseUrl}}/credits（baseUrl 不带 /v1），请求打到 /credits → 404，余额拿不到
        //   方案：同一套逻辑注册无前缀别名，baseUrl 带不带 /v1 都能命中（用户体验根治，不让用户猜路径）
        suspend fun respondCreditsFlat(call: ApplicationCall) {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return
            }
            val ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            val targetUser = if (ownerId > 0) database.getUserById(ownerId) else null
            fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
            if (targetUser == null) {
                call.respondText(
                    buildJsonObject {
                        put("code", JsonPrimitive(0))
                        put("msg", JsonPrimitive("ok"))
                        put("data", JsonObject(emptyMap()))
                    }.toString(),
                    ContentType.Application.Json.withCharset(Charsets.UTF_8)
                )
                return
            }
            val balance = database.getUserBalance(targetUser.id)
            val totalRecharge = targetUser.totalRecharge
            val used = (totalRecharge - balance).coerceAtLeast(0.0)
            call.respondText(
                buildJsonObject {
                    put("code", JsonPrimitive(0))
                    put("msg", JsonPrimitive("ok"))
                    put("data", buildJsonObject {
                        put("balance", JsonPrimitive(r2(balance)))
                        put("used", JsonPrimitive(r2(used)))
                        put("totalRecharge", JsonPrimitive(r2(totalRecharge)))
                        put("quotaUsed", JsonPrimitive(targetUser.quotaUsed.coerceAtLeast(0L)))
                        put("quotaLimit", JsonPrimitive(targetUser.quotaLimit))
                        put("username", JsonPrimitive(targetUser.username))
                        // OpenAlex/第三方常见扁平别名字段，一并给全，减少对接摩擦
                        put("quota", JsonPrimitive(r2(balance)))
                        put("remain", JsonPrimitive(r2(balance)))
                    })
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }
        suspend fun respondBillingUsage(call: ApplicationCall) {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return
            }
            val ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            val targetUser = if (ownerId > 0) database.getUserById(ownerId) else null
            fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
            if (targetUser == null) {
                call.respondText(
                    buildJsonObject {
                        put("object", JsonPrimitive("billing"))
                        put("data", buildJsonObject {
                            put("total_usage", JsonPrimitive(0.0))
                            put("total_balance", JsonPrimitive(0.0))
                        })
                    }.toString(),
                    ContentType.Application.Json.withCharset(Charsets.UTF_8)
                )
                return
            }
            val balance = database.getUserBalance(targetUser.id)
            val totalRecharge = targetUser.totalRecharge
            val used = (totalRecharge - balance).coerceAtLeast(0.0)
            call.respondText(
                buildJsonObject {
                    put("object", JsonPrimitive("billing"))
                    put("data", buildJsonObject {
                        put("total_usage", JsonPrimitive(r2(used)))
                        put("total_balance", JsonPrimitive(r2(balance)))
                        put("total_recharge", JsonPrimitive(r2(totalRecharge)))
                        put("quota_used_tokens", JsonPrimitive(targetUser.quotaUsed.coerceAtLeast(0L)))
                        put("quota_limit_tokens", JsonPrimitive(targetUser.quotaLimit))
                        put("username", JsonPrimitive(targetUser.username))
                    })
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }
        // ★ v1.281 DeepSeek 官方余额格式（顶级平铺，无 code/msg/data 外壳）
        //   规格参考：GET https://api.deepseek.com/user/balance
        //   响应：{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"x.yy","granted_balance":"0.00","topped_up_balance":"x.yy"}]}
        //   用途：大量第三方客户端/APP 的"DeepSeek 余额查询"模板就是按这个结构解析的，返回扁平 {code,msg,data} 会解析失败读不到数
        suspend fun respondDeepSeekBalance(call: ApplicationCall) {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return
            }
            val ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            val targetUser = if (ownerId > 0) database.getUserById(ownerId) else null
            fun money(v: Double): String = String.format(java.util.Locale.US, "%.2f", if (v.isFinite()) v else 0.0)
            if (targetUser == null) {
                call.respondText(
                    buildJsonObject {
                        put("is_available", JsonPrimitive(false))
                        put("balance_infos", JsonArray(emptyList()))
                    }.toString(),
                    ContentType.Application.Json.withCharset(Charsets.UTF_8)
                )
                return
            }
            val balance = database.getUserBalance(targetUser.id).coerceAtLeast(0.0)
            val totalRecharge = targetUser.totalRecharge.coerceAtLeast(0.0)
            call.respondText(
                buildJsonObject {
                    // 余额 > 0 视为可用
                    put("is_available", JsonPrimitive(balance > 0.0))
                    put("balance_infos", buildJsonArray {
                        add(buildJsonObject {
                            put("currency", JsonPrimitive("CNY"))
                            put("total_balance", JsonPrimitive(money(balance)))
                            // 网关无"赠送额度/充值额度"区分，统一按充值额计，保证 total = granted + topped_up 自洽
                            put("granted_balance", JsonPrimitive(money(0.0)))
                            put("topped_up_balance", JsonPrimitive(money(totalRecharge)))
                        })
                    })
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }
        // 无 /v1 前缀别名（外部 APP baseUrl 不带 /v1 时命中）
        get("/credits") { respondCreditsFlat(call) }
        get("/billing/usage") { respondBillingUsage(call) }
        // ★ v1.281 对齐 DeepSeek 官方：/user/balance 与 /v1/user/balance 一律返回 DeepSeek 原生格式
        get("/user/balance") { respondDeepSeekBalance(call) }
        get("/v1/user/balance") { respondDeepSeekBalance(call) }
        // 其余通用别名保持扁平格式
        get("/balance") { respondCreditsFlat(call) }
        get("/v1/balance") { respondCreditsFlat(call) }
        // 注意：根路由 get("/") 已由 Web 界面层占用（750 行区域），此处勿重复注册，避免 Ktor 崩溃
        get("/v1/chat/completions") {
            cors(call)
            call.respondText(
                openAIErrorRaw(400, "This endpoint requires a POST request.", "invalid_request_error"),
                ContentType.Application.Json, HttpStatusCode.BadRequest
            )
        }

        post("/chat/completions") {
            cors(call)
            proxy.proxyRequest(call, "/v1/chat/completions", call.remoteIp())
        }

        listOf(
            "/v1/chat/completions",
            "/v1/completions",
            "/v1/messages",
            "/v1/embeddings",
            "/v1/rerank",
            "/v1/moderations",
            "/v1/audio/speech",
            "/v1/images/generations",
            "/v1/videos",
            "/v1/video/generations",
            "/v1beta/models/{model}:generateContent",
            "/v1/engines/{model}/embeddings"
        ).forEach { path ->
            post(path) {
                cors(call)
                if (!proxy.validateApiKey(call, call.remoteIp())) {
                    call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                    return@post
                }
                proxy.proxyRequest(call, path, call.remoteIp())
            }
        }

        get("/v1/video/generations/{task_id}") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            proxy.proxyRequest(call, "/v1/video/generations", call.remoteIp())
        }

        get("/v1/files") {
            call.respondText(
                openAIErrorRaw(501, "This endpoint is not implemented.", "not_implemented"),
                ContentType.Application.Json, HttpStatusCode.NotImplemented
            )
        }

        post("/v1/{path...}") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@post
            }
            val path = "/v1/" + (call.parameters.getAll("path")?.joinToString("/") ?: "")
            proxy.proxyRequest(call, path, call.remoteIp())
        }

        get("/v1/{path...}") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            val path = "/v1/" + (call.parameters.getAll("path")?.joinToString("/") ?: "")
            proxy.proxyRequest(call, path, call.remoteIp())
        }

        // ★ v1.264 MCP 服务端（网关端口 18889 版）：让 MCP 客户端直连网关端口即可远控全站能力
        post("/mcp") {
            // ★ v1.264 用 receive<ByteArray>() 读原始字节（避开 ContentNegotiation 的 String 反序列化问题）
            val bodyFinal = runCatching {
                String(call.receive<ByteArray>(), Charsets.UTF_8)
            }.getOrElse { runCatching { call.receiveText() }.getOrElse { "" } }
            // ★ v1.318.13 统一身份解析：6 位账号授权码 → API Key(sk-) → 匿名只读降级
            val ma = resolveMcpAuth(database, call)
            val resp = com.qitong.gateway.http.McpServer.handle(
                database, bodyFinal, ma.userId, ma.isAdmin, ma.anonymous, ma.label
            )
            if (resp.isBlank()) { call.respondText("", ContentType.Application.Json, HttpStatusCode.NoContent); return@post }
            call.respondText(resp, ContentType.Application.Json)
        }
        get("/mcp") {
            call.respondText(
                "{\"name\":\"qitong-gateway-mcp\",\"version\":\"" + com.qitong.gateway.model.AppInfo.version + "\",\"transport\":\"http-jsonrpc\",\"endpoint\":\"POST /mcp\",\"auth\":\"Authorization: Bearer <6位账号授权码|网关API Key>（不带凭证=匿名只读）\",\"tools\":\"POST {jsonrpc:2.0,method:tools/list}\"}",
                ContentType.Application.Json
            )
        }
    }
}

fun Application.moduleWeb(database: Database) {
    install(ContentNegotiation) { json() }
    install(CallLogging)
    install(DefaultHeaders)

    routing {
        // 静态资源（layui）— 目录结构 static/assets/layui，天然匹配 /assets/layui 前缀
        staticResources("/assets", "static/assets")

        get("/") {
            call.response.headers.append("Cache-Control", "no-store, no-cache, must-revalidate")
            call.response.headers.append("Pragma", "no-cache")
            // ★ v1.313 架构纠正（v1.311.2 踩坑后的彻底修复）
            //
            // ── 为什么不能在这里做服务端鉴权 ──────────────────
            // 本项目的登录态是「localStorage.qt_token + 前端 fetch 时手动加 Authorization 头」，
            // 浏览器发起**页面导航**时不会带这个头，也不会带 cookie（登录接口从未 Set-Cookie）。
            // 所以任何在页面路由里调 call.authUser() 的判断，对浏览器来说永远是「未登录」：
            //   · v1.311 把 / 改成按角色分流 → 管理员被当成普通用户，只剩 14 项导航
            //   · v1.311.2 让 /dev 要求登录 → 管理员点「开发者面板」直接被踢回 /login
            //   这两次事故根子都是同一个：在拿不到身份的请求上做身份判断。
            //
            // ── 正确架构 ────────────────────────────────────
            // 页面路由只负责「发页面」，身份与权限由前端 JS 调 /api/auth/me 拿，
            // 真正的安全边界在 **API 层**（每个 API 都校验 token + 角色），不在页面层。
            // 页面层做强鉴权既无效（可绕）又会把自己锁在门外。
            call.respondText(WebUi.portalHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
        }
        // ★ v1.318.14 官网首页恢复：/ 改成纯前端分流门户后，官网挪到显式路径 /landing
        //   未登录访问 / 会被前端 location.replace 到这里；已登录直接进 /admin。
        get("/landing") {
            call.response.headers.append("Cache-Control", "no-store, no-cache, must-revalidate")
            call.respondText(WebUi.landingHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
        }
        get("/login") { call.response.headers.append("Cache-Control", "no-store"); call.respondText(WebUi.loginHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8)) }
        get("/admin") {
            call.response.headers.append("Cache-Control", "no-store")
            // ★ v1.313 同上：/admin 现在与 / 完全等价，一律发全量开发者壳。
            //   原 ?shell=user 保留兼容，但改由前端根据角色自行决定显示哪套导航。
            call.respondText(WebUi.devHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
        }
        // ★ v1.313 /dev 与 /admin 等价（保留该路径兼容旧书签与外部链接）
        //   不再在页面层拦「未登录」或「非管理员」——代价是把管理员自己踢出后台，收益为零。
        get("/dev") {
            call.response.headers.append("Cache-Control", "no-store")
            call.respondText(WebUi.devHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
        }
        get("/app") { call.response.headers.append("Cache-Control", "no-store"); call.respondText(WebUi.adminHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8)) }

        // 认证
        post("/api/auth/register") {
            val body = call.receiveJsonObjectLoose()
            val uname = body["username"]?.jsonPrimitive?.content ?: ""
            // ★ v1.289 安全修复：公开注册默认关闭（防任何人注册后直接用 /api/linux/* 开 shell）
            //   管理员可后台 setConfig allow_public_register=true 临时开启（需配合邀请码）
            val allowReg = database.getConfig("allow_public_register", "false").equals("true", ignoreCase = true)
            val invite = body["inviteCode"]?.jsonPrimitive?.content?.trim().orEmpty()
            val isInvited = invite.isNotBlank() && database.getUserByInviteCode(invite.trim()) != null
            if (!allowReg && !isInvited) {
                AdminApi.fail(call, "系统已关闭公开注册，请使用管理员分发的邀请码，或联系管理员开通", 403)
                return@post
            }
            val result = AuthManager.register(
                database,
                uname,
                body["password"]?.jsonPrimitive?.content ?: "",
                body["displayName"]?.jsonPrimitive?.content ?: "",
                invite
            )
            if (result.isSuccess) {
                // 新用户注册通知管理员（钉钉/邮箱）- 异步线程
                Thread {
                    try { kotlinx.coroutines.runBlocking { com.qitong.gateway.notify.NotificationManager.notify(
                        database, "🆕 新用户注册",
                        "新用户注册: $uname\n时间: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(java.util.Date())}"
                    ) } } catch (_: Exception) {}
                }.start()
                AdminApi.ok(call, "注册成功")
            }
            else AdminApi.fail(call, result.exceptionOrNull()?.message ?: "注册失败", 400)
        }
        post("/api/auth/login") {
            val body = call.receiveJsonObjectLoose()
            // ★ v1.290 安全加固：登录防爆破（v1.289 之前只在第 5 次失败发告警，但不锁定 → 可无限尝试）
            //   现同一 IP 连续 5 次失败锁定 15 分钟，且在校验密码前就拦截，避免无谓的密码哈希开销。
            val clientIp = call.request.local.remoteHost
            com.qitong.gateway.security.SecurityGuard.checkLoginBlocked(clientIp)?.let {
                AdminApi.fail(call, it, 429); return@post
            }
            val result = AuthManager.loginWithTotp(
                database,
                body["username"]?.jsonPrimitive?.content ?: "",
                body["password"]?.jsonPrimitive?.content ?: "",
                body["totpCode"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            )
            if (result.needTotp) {
                // ★ v1.166 2FA：密码正确但需动态码，前端弹验证码输入
                AdminApi.ok(call, mapOf("needTotp" to true), "请输入两步验证码")
            } else if (result.token != null) {
                com.qitong.gateway.security.SecurityGuard.recordLoginSuccess(clientIp)
                val user = AuthManager.getUserByToken(database, result.token)
                val loginIp = clientIp
                if (user != null) {
                    database.addOpLog(user.id, user.username, "登录", "后台登录成功", loginIp)
                    database.addLoginLog(user.id, user.username, true, loginIp, "登录成功")
                }
                AdminApi.ok(call, mapOf(
                    "token" to result.token,
                    "user" to (user?.let { mapOf("id" to it.id, "username" to it.username, "role" to it.role, "displayName" to it.displayName, "totpEnabled" to (it.totpSecret.isNotBlank())) })
                ), "登录成功")
            } else {
                // 记录失败登录日志（宝塔风格：失败 + IP + 原因）
                val failIp = clientIp
                val failUser = body["username"]?.jsonPrimitive?.content ?: ""
                // 尝试匹配用户名对应的用户ID
                val failUserId = database.getUserByUsername(failUser)?.id ?: 0L
                database.addLoginLog(failUserId, failUser, false, failIp, "密码错误或用户不存在")
                database.addOpLog(failUserId, failUser, "登录失败", "密码错误或用户不存在", failIp)
                // ★ v1.290 失败计数 + 自动锁定；原 v1.289 的 loginFailCount 仅用于告警，现已并入 SecurityGuard
                val failCount = com.qitong.gateway.security.SecurityGuard.recordLoginFail(failIp)
                loginFailCount.computeIfAbsent(failIp) { 0 }.let { loginFailCount[failIp] = it + 1 }
                if (failCount == 5) {
                    Thread {
                        try { kotlinx.coroutines.runBlocking {
                            com.qitong.gateway.notify.NotificationManager.notify(
                                database, "🚨 疑似暴力破解（已自动锁定）",
                                "IP ${failIp} 连续 5 次登录失败，已自动锁定该 IP 15 分钟。请检查是否有人尝试破解后台。"
                            )
                        } } catch (_: Exception) {}
                    }.start()
                } else if (failCount > 20) {
                    loginFailCount.remove(failIp)  // 计数重置，避免无限告警
                }
                if (failCount >= 5) {
                    AdminApi.fail(call, "密码错误，且该 IP 因多次失败已被锁定 15 分钟", 429)
                } else {
                    AdminApi.fail(call, (result.error ?: "登录失败") + "（还可尝试 ${5 - failCount} 次）", 401)
                }
            }
        }
        post("/api/auth/logout") {
            val token = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim()
            AuthManager.logout(database, token ?: "")
            AdminApi.ok(call, null, "已退出")
        }
        // ★ v1.166 两步验证：生成密钥（返回 otpauth URI 供扫码）/ 绑定（校验验证码后生效）/ 解绑
        get("/api/auth/totp/generate") {
            val user = call.requireAuth(database) ?: return@get
            val secret = com.qitong.gateway.auth.Totp.generateSecret()
            // 先临时保存，绑定成功才正式生效（未绑定直接用这密钥）
            AdminApi.ok(call, mapOf(
                "secret" to secret,
                "otpauth" to com.qitong.gateway.auth.Totp.otpauthUri(secret, user.username)
            ), "请用身份验证器扫码，并输入6位动态码完成绑定")
        }
        post("/api/auth/totp/bind") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val secret = body["secret"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "密钥缺失", 400); return@post }
            val code = body["code"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "验证码缺失", 400); return@post }
            if (!com.qitong.gateway.auth.Totp.verify(secret, code)) { AdminApi.fail(call, "验证码错误，请重试", 400); return@post }
            database.setTotpSecret(user.id, secret)
            database.addOpLog(user.id, user.username, "安全", "开启两步验证(2FA)", call.request.local.remoteHost)
            AdminApi.ok(call, null, "两步验证已开启，下次登录需输入动态码")
        }
        post("/api/auth/totp/disable") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val code = body["code"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "验证码缺失", 400); return@post }
            if (user.totpSecret.isBlank()) { AdminApi.fail(call, "未开启两步验证", 400); return@post }
            if (!com.qitong.gateway.auth.Totp.verify(user.totpSecret, code)) { AdminApi.fail(call, "验证码错误", 400); return@post }
            database.setTotpSecret(user.id, "")
            database.addOpLog(user.id, user.username, "安全", "关闭两步验证(2FA)", call.request.local.remoteHost)
            AdminApi.ok(call, null, "两步验证已关闭")
        }
        get("/api/auth/me") {
            val user = call.authUser(database)
            if (user == null) AdminApi.fail(call, "未登录", 401)
            else AdminApi.ok(call, user, "ok")
        }
        post("/api/auth/change-password") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val oldPwd = body["oldPassword"]?.jsonPrimitive?.content ?: ""
            val newPwd = body["newPassword"]?.jsonPrimitive?.content ?: ""
            val result = AuthManager.changePassword(database, user, oldPwd, newPwd)
            if (result.isSuccess) AdminApi.ok(call, null, "密码修改成功，请重新登录")
            else AdminApi.fail(call, result.exceptionOrNull()?.message ?: "修改失败", 400)
        }

        // 服务商
        get("/api/providers") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, AdminApi.getVisibleProviders(database, u)) }
        post("/api/providers") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val id = AdminApi.saveProvider(database, body, u)
            if (id < 0) AdminApi.fail(call, "无权限管理该服务商", 403)
            else AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/providers/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteProvider(database, id, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该服务商", 403)
        }
        // ★ v1.241 服务商连通性探测：GET {base}/models，校验地址+Key 是否可用（不用真跑对话，秒回）
        post("/api/providers/{id}/probe") {
            val u = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            val pv = database.getProviderById(id)
            if (pv == null) { AdminApi.fail(call, "服务商不存在", 404); return@post }
            var base = pv.baseUrl.trim().trimEnd('/')
            val cp = (pv.chatPath ?: "").trim()
            val probeUrl = when {
                cp.contains("/chat/completions") -> base + cp.substringBefore("/chat/completions") + "/models"
                cp.isNotBlank() && cp.startsWith("/") -> base + cp.replace(Regex("/chat.*$"), "/models")
                else -> base + "/v1/models"
            }
            val t0 = System.currentTimeMillis()
            val result = runCatching {
                val rb = okhttp3.Request.Builder().url(probeUrl).get()
                    .addHeader("Accept", "application/json")
                pv.apiKey?.takeIf { it.isNotBlank() }?.let { rb.addHeader("Authorization", "Bearer $it") }
                com.qitong.gateway.network.WebToolClient.http.newBuilder()
                    .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
                    .newCall(rb.build()).execute().use { resp ->
                        val code = resp.code
                        val body = resp.body?.string() ?: ""
                        var cnt = 0
                        runCatching {
                            val o = org.json.JSONObject(body)
                            cnt = o.optJSONArray("data")?.length() ?: o.optJSONArray("models")?.length() ?: 0
                        }
                        Triple(code, cnt, body.take(120))
                    }
            }
            val ms = System.currentTimeMillis() - t0
            result.onSuccess { (code, cnt, body) ->
                if (code in 200..299) AdminApi.ok(call, mapOf("url" to probeUrl, "code" to code, "models" to cnt, "ms" to ms),
                    "✅ 连通正常（HTTP $code，可用模型 $cnt 个，${ms}ms）")
                else AdminApi.fail(call, "❌ 连通失败 HTTP $code（${ms}ms）：$body")
            }.onFailure { e ->
                AdminApi.fail(call, "❌ 请求失败（${ms}ms）：${e.message ?: e::class.simpleName}")
            }
        }

        // ★ v1.318.16 获取上游模型清单（只获取、不入库）→ 前端弹窗展示 → 可手动测速 → 勾选 → 再批量添加
        post("/api/providers/{id}/fetch-models") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val provider = database.getProviderById(id)
            if (provider == null || (!AdminApi.canManageResource(u, AdminApi.Perm.P_MANAGE, provider.ownerId))) {
                AdminApi.fail(call, "无权限获取该服务商模型", 403); return@post
            }
            val r = AdminApi.fetchUpstreamModels(database, id)
            if (r.error != null) { AdminApi.fail(call, "获取失败：${r.error}", 400); return@post }
            AdminApi.ok(call, mapOf(
                "models" to r.models.map {
                    mapOf(
                        "modelId" to it.modelId, "displayName" to it.displayName,
                        "contextWindow" to it.contextWindow, "exists" to it.exists, "isEnabled" to it.isEnabled
                    )
                },
                "total" to r.models.size,
                "existing" to r.models.count { it.exists },
                "channel" to r.channel
            ), "获取到 ${r.models.size} 个模型（其中 ${r.models.count { it.exists }} 个已在库）")
        }
        // ★ v1.318.16 按勾选批量添加模型（获取→测速→勾选→添加 的最后一步）
        post("/api/providers/{id}/add-models") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val provider = database.getProviderById(id)
            if (provider == null || (!AdminApi.canManageResource(u, AdminApi.Perm.P_MANAGE, provider.ownerId))) {
                AdminApi.fail(call, "无权限向该服务商添加模型", 403); return@post
            }
            val body = call.receiveJsonObjectLoose()
            val items = body["items"]?.jsonArray?.mapNotNull { el ->
                runCatching {
                    val o = el.jsonObject
                    mapOf<String, Any?>(
                        "modelId" to (o["modelId"]?.jsonPrimitive?.content ?: ""),
                        "displayName" to (o["displayName"]?.jsonPrimitive?.content ?: ""),
                        "contextWindow" to (o["contextWindow"]?.jsonPrimitive?.content?.toIntOrNull() ?: 4096),
                        "isEnabled" to (o["isEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true)
                    )
                }.getOrNull()
            } ?: emptyList()
            if (items.isEmpty()) { AdminApi.fail(call, "请先勾选要添加的模型", 400); return@post }
            val r = AdminApi.addProviderModels(database, id, items, u)
            val added = (r["added"] as? Int) ?: 0
            val skipped = (r["skipped"] as? List<*>)?.size ?: 0
            AdminApi.ok(call, r, if (skipped > 0) "已添加 $added 个模型（$skipped 个已存在，跳过）" else "已添加 $added 个模型")
        }
        // ===== ★ v1.318.17 多 Key 独立管理 + 积分池 + 用量日志 API =====
        // 权限：普通用户只能看/改自己的（ownerId == 自己）；管理员看全部。
        // ★ v1.318.18 多 key 页的服务商下拉数据源：按「该用户可用的服务商」返回最小字段（不回 apiKey/baseUrl）
        get("/api/multikey/providers") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf("providers" to com.qitong.gateway.http.MultiKeyManager.usableProviders(database, u)))
        }
        get("/api/multikey/keys") {
            val u = call.requireAuth(database) ?: return@get
            val pid = call.request.queryParameters["providerId"]?.toLongOrNull()
            AdminApi.ok(call, mapOf("keys" to com.qitong.gateway.http.MultiKeyManager.listKeys(database, pid, u)))
        }
        post("/api/multikey/keys") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val (id, msg) = com.qitong.gateway.http.MultiKeyManager.saveKey(database, body, u)
            if (id < 0) AdminApi.fail(call, msg, 403)
            else AdminApi.ok(call, mapOf("id" to id), msg)
        }
        delete("/api/multikey/keys/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val (ok, msg) = com.qitong.gateway.http.MultiKeyManager.deleteKey(database, id, u)
            if (ok) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg, 403)
        }
        post("/api/multikey/keys/{id}/reset") {
            val u = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            if (com.qitong.gateway.http.MultiKeyManager.resetKeyUsage(database, id, u)) AdminApi.ok(call, null, "已重置用量")
            else AdminApi.fail(call, "无权限重置该 Key", 403)
        }
        get("/api/multikey/pools") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf("pools" to com.qitong.gateway.http.MultiKeyManager.listPools(database, u)))
        }
        post("/api/multikey/pools") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val (id, msg) = com.qitong.gateway.http.MultiKeyManager.savePool(database, body, u)
            if (id < 0) AdminApi.fail(call, msg, 403)
            else AdminApi.ok(call, mapOf("id" to id), msg)
        }
        delete("/api/multikey/pools/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val (ok, msg) = com.qitong.gateway.http.MultiKeyManager.deletePool(database, id, u)
            if (ok) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg, 403)
        }
        get("/api/multikey/usage") {
            val u = call.requireAuth(database) ?: return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            AdminApi.ok(call, mapOf(
                "usage" to com.qitong.gateway.http.MultiKeyManager.usageLogs(database, u, limit),
                "summary" to com.qitong.gateway.http.MultiKeyManager.summary(database, u)
            ))
        }
        post("/api/providers/{id}/sync") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val provider = database.getProviderById(id)
            if (provider == null || (!AdminApi.canManageResource(u, AdminApi.Perm.P_MANAGE, provider.ownerId))) {
                AdminApi.fail(call, "无权限同步该服务商", 403); return@post
            }
            val result = AdminApi.syncProviderModels(database, id)
            if (result.error == null) AdminApi.ok(call, mapOf("synced" to result.count), "同步成功 ${result.count} 个模型")
            else AdminApi.fail(call, "同步失败：${result.error}", 400)
        }
        // ★ v1.173 密码验证提取服务商完整 Key（私有=属主本人；系统=有权限管理员，验证各自登录密码）
        post("/api/providers/{id}/reveal") {
            val id = call.parameters["id"]?.toLongOrNull() ?: run { AdminApi.fail(call, "服务商ID无效", 400); return@post }
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val password = body["password"]?.jsonPrimitive?.content ?: ""
            val (ok, result) = AdminApi.revealProviderKey(database, u, id, password)
            if (!ok) { AdminApi.fail(call, result ?: "验证失败", 403); return@post }
            AdminApi.ok(call, mapOf("apiKey" to (result ?: "")), "验证通过，已提取完整Key")
        }

        // 模型
        get("/api/models") {
            val u = call.requireAuth(database) ?: return@get
            val includeHidden = call.request.queryParameters["includeHidden"] == "1"
            AdminApi.ok(call, AdminApi.getVisibleModels(database, u, includeHidden))
        }
        post("/api/models") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val id = AdminApi.saveModel(database, body, u)
            if (id < 0) AdminApi.fail(call, "无权限管理该模型", 403)
            else AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/models/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteModel(database, id, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该模型", 403)
        }
        // 模型启用/停用
        post("/api/models/toggle") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "模型ID无效", 400); return@post }
            val model = database.getModelById(id) ?: run { AdminApi.fail(call, "模型不存在", 404); return@post }
            if (!AdminApi.canManageResource(u, AdminApi.Perm.M_MANAGE, model.ownerId)) { AdminApi.fail(call, "无权限操作该模型", 403); return@post }
            val newEnabled = body["enabled"]?.let {
                when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> !model.isEnabled }
            } ?: !model.isEnabled
            database.updateModel(model.copy(isEnabled = newEnabled))
            AdminApi.ok(call, mapOf("id" to id, "enabled" to newEnabled), if (newEnabled) "模型已启用" else "模型已停用")
        }
        // ★ v1.173 模型按用户隐藏/显示（纯按当前用户隔离，非全局；管理员/代理/普通用户各自生效）
        post("/api/models/hide") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "模型ID无效", 400); return@post }
            val model = database.getModelById(id)
            if (model == null) { AdminApi.fail(call, "模型不存在", 404); return@post }
            // ★ v1.173 布尔/字符串双兼容解析（JsonPrimitive 布尔与字符串 content 均为 true/false，直接按 content 判断）
            val hidden = body["hidden"]?.let {
                when {
                    it is JsonPrimitive -> it.content == "true" || it.content == "1"
                    else -> true
                }
            } ?: true
            if (hidden) database.hideModel(u.id, id) else database.unhideModel(u.id, id)
            AdminApi.ok(call, mapOf("id" to id, "hidden" to hidden), if (hidden) "已隐藏该模型（仅你自己看不到）" else "已恢复显示")
        }
        // 批量测速（原APP方式：逐个串行，通过自动启用，失败可选自动关闭）
        post("/api/speedtest/batch") {
            val u = call.requireAuth(database) ?: return@post
            // 系统级测速需权限：admin 或 system.speedtest
            if (!AdminApi.hasPerm(u, AdminApi.Perm.SYS_SPEED)) { AdminApi.fail(call, "无权限执行全局测速", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val autoClose = body["autoClose"]?.let {
                when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> false }
            } ?: false
            val results = AdminApi.batchSpeedTest(database, autoClose)
            AdminApi.ok(call, results, "批量测速完成")
        }
        // ★ v1.318.16 上游未入库模型的单次探针测速（不写缓存、不入库；获取模型弹窗里手动测速用）
        post("/api/providers/{id}/probe-model") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val provider = database.getProviderById(id)
            if (provider == null || (!AdminApi.canManageResource(u, AdminApi.Perm.P_MANAGE, provider.ownerId))) {
                AdminApi.fail(call, "无权限测速该服务商模型", 403); return@post
            }
            val body = call.receiveJsonObjectLoose()
            val modelId = body["modelId"]?.jsonPrimitive?.content ?: ""
            if (modelId.isBlank()) { AdminApi.fail(call, "模型名不能为空", 400); return@post }
            val r = AdminApi.probeUpstreamModel(database, id, modelId)
            val ok = (r["isHealthy"] as? Boolean) ?: false
            val msg = if (ok) {
                "正常 ${(((r["tps"] as? Number)?.toDouble() ?: 0.0)).let { if (it > 0) String.format("%.1ft/s ", it) else "" }}${(r["totalMs"] as? Number)?.toLong() ?: -1L}ms"
            } else "不通 ${(r["failReason"] as? String)?.takeIf { it.isNotBlank() } ?: ""}".trim()
            AdminApi.ok(call, r, msg)
        }
        post("/api/models/sync/{providerId}") {
            val pid = call.parameters["providerId"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val provider = database.getProviderById(pid)
            if (provider == null || (!AdminApi.canManageResource(u, AdminApi.Perm.M_MANAGE, provider.ownerId))) {
                AdminApi.fail(call, "无权限同步该模型", 403); return@post
            }
            val result = AdminApi.syncProviderModels(database, pid)
            if (result.error == null) AdminApi.ok(call, mapOf("synced" to result.count), "同步成功 ${result.count} 个模型")
            else AdminApi.fail(call, "同步失败：${result.error}", 400)
        }

        // 测速
        post("/api/speedtest") {
            val u = call.requireAuth(database) ?: return@post
            if (!AdminApi.hasPerm(u, AdminApi.Perm.SYS_SPEED)) { AdminApi.fail(call, "无权限执行全局测速", 403); return@post }
            AdminApi.ok(call, AdminApi.speedTest(database), "测速完成")
        }
        // 待测速模型列表（测速页默认渲染当前用户可见的已启用模型为"待测速"）
        get("/api/speedtest/models") {
            val u = call.requireAuth(database) ?: return@get
            // ★ v1.277 支持 scope：ranked(默认，排行视图) / enabled(只看已启用) / all(全部)
            val scope = call.request.queryParameters["scope"] ?: "ranked"
            AdminApi.ok(call, AdminApi.getSpeedTestModels(database, u, scope), "ok")
        }
        // 单模型测速（前端逐个调用，测一个显示一个，对齐原APP缓冲流式刷新）
        post("/api/speedtest/one") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: -1
            val modelId = body["modelId"]?.jsonPrimitive?.content ?: ""
            // 权限：管理员可测全部；普通用户只能测自己可见的模型（公用+自己的）
            // ★ v1.285 测速自动添加模型：autoAdd=true 且库里没有 → 先入库再测（测速排行不再只认已存在的模型）
            val autoAdd = body["autoAdd"]?.let { it is JsonPrimitive && (it.content == "true" || it.content == "1") } ?: false
            var model = database.getModelByKey(providerId, modelId)
            if (model == null && autoAdd && providerId > 0 && modelId.isNotBlank()) {
                val newId = AdminApi.saveModel(database, buildJsonObject {
                    put("providerId", providerId)
                    put("modelId", modelId)
                    put("displayName", body["displayName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: modelId)
                    put("isEnabled", true)
                    put("isPublic", u.role == "admin")
                }, u)
                if (newId > 0) {
                    model = database.getModelByKey(providerId, modelId)
                    println("[SpeedTest] 自动添加模型 $providerId::$modelId (id=$newId)")
                }
            }
            if (model == null) { AdminApi.fail(call, "模型不存在", 404); return@post }
            val visible = com.qitong.gateway.http.ModelVisibility.canSee(database, model, u.id, u.role == "admin")
            if (!visible) { AdminApi.fail(call, "无权限测速该模型", 403); return@post }
            AdminApi.ok(call, AdminApi.speedTestOneModel(database, providerId, modelId), "ok")
        }
        // ★ v1.285 测速目标 CRUD：添加（模型不存在则自动入库）→ 可选立即测速；删除/修改复用 /api/models
        post("/api/speedtest/targets") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            fun flag(k: String, def: Boolean): Boolean = body[k]?.let {
                when { it is JsonPrimitive -> it.content == "true" || it.content == "1"; else -> def }
            } ?: def
            val providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: -1
            val modelId = (body["modelId"]?.jsonPrimitive?.content ?: "").trim()
            if (providerId <= 0 || modelId.isEmpty()) { AdminApi.fail(call, "请选择服务商并填写模型ID", 400); return@post }
            val provider = database.getProviderById(providerId) ?: run { AdminApi.fail(call, "服务商不存在", 404); return@post }
            if (!AdminApi.canManageResource(u, AdminApi.Perm.M_MANAGE, provider.ownerId)) { AdminApi.fail(call, "无权限操作该服务商的模型", 403); return@post }
            val existed = database.getModelByKey(providerId, modelId)
            val id = if (existed != null) existed.id else AdminApi.saveModel(database, buildJsonObject {
                put("providerId", providerId)
                put("modelId", modelId)
                put("displayName", body["displayName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: modelId)
                put("isEnabled", flag("isEnabled", true))
                put("isPublic", flag("isPublic", u.role == "admin"))
                put("supportsVision", flag("supportsVision", false))
                put("supportsAudio", flag("supportsAudio", false))
                put("supportsVideo", flag("supportsVideo", false))
                put("supportsTool", flag("supportsTool", false))
            }, u)
            if (id < 0) { AdminApi.fail(call, "添加失败：无权限", 403); return@post }
            val test = if (flag("autoTest", true)) AdminApi.speedTestOneModel(database, providerId, modelId) else null
            AdminApi.ok(call, mapOf(
                "id" to id,
                "providerId" to providerId,
                "modelId" to modelId,
                "created" to (existed == null),
                "test" to test
            ), when {
                existed != null -> "模型已存在，已按当前配置测速"
                flag("autoTest", true) -> "已自动添加模型并完成测速"
                else -> "已自动添加模型（未测速）"
            })
        }
        // 启动后台批量测速（离开页面也在跑，回来看进度/结果；★v1.230 支持两个自动启停开关）
        post("/api/speedtest/start") {
            val u = call.requireAuth(database) ?: return@post
            if (SpeedTaskRunner.state.running) { AdminApi.ok(call, SpeedTaskRunner.snapshot(), "测速已在运行中"); return@post }
            val models = AdminApi.getSpeedTestModels(database, u, "all")
            if (models.isEmpty()) { AdminApi.fail(call, "暂无待测速的模型", 400); return@post }
            val body = call.receiveJsonObjectLoose()
            // ★ v1.231 统一用 content 判断：JSON 布尔 true 的 content="true"、字符串 "true" 也是 "true"、数字 1 是 "1"
            fun boolOf(k: String, def: Boolean): Boolean = body[k]?.let {
                when {
                    it is JsonPrimitive -> it.content == "true" || it.content == "1"
                    else -> def
                }
            } ?: def
            val autoClose = boolOf("autoClose", false)
            val autoEnable = boolOf("autoEnable", true)
            SpeedTaskRunner.start(models.size)
            SpeedTaskRunner.consumeCancelFlag()  // ★ v1.268 新一轮开始先清取消标记
            // 后台协程逐个测速（不阻塞请求，前端轮询进度）
            kotlinx.coroutines.GlobalScope.launch {
                try {
                    for ((i, m) in models.withIndex()) {
                        // ★ v1.268 用户点「停止测速」→ 立即中断（已跑完的结果保留）
                        if (SpeedTaskRunner.shouldStop()) { println("[SpeedTest] 用户手动停止，已测 ${SpeedTaskRunner.state.done}/${SpeedTaskRunner.state.total}"); break }
                        SpeedTaskRunner.markCurrent(i, "${m["providerId"]}::${m["modelId"]}", (m["displayName"] as? String) ?: "")
                        val providerId = (m["providerId"] as? Number)?.toLong() ?: -1
                        val modelId = m["modelId"] as? String ?: ""
                        // ★ v1.318.24 单模型异常隔离：旧实现整轮 try/catch 包住循环，
                        //   任何一个模型抛异常都会中断整轮测速（剩下一半模型测不到）。
                        //   现在每个模型独立 runCatching，失败也写入结果，流程继续。
                        val r = runCatching {
                            AdminApi.speedTestOneModel(database, providerId, modelId, autoClose, autoEnable)
                        }.getOrElse { e ->
                            println("[SpeedTest] ${providerId}::$modelId 测速异常中断：${e.message}")
                            mapOf(
                                "modelId" to modelId, "providerId" to providerId,
                                "isHealthy" to false, "ttftMs" to -1L, "tps" to 0.0, "totalMs" to -1L,
                                "displayName" to ((m["displayName"] as? String) ?: modelId),
                                "failReason" to "测速异常:${e.message?.take(40) ?: ""}",
                                "msg" to "测速异常"
                            )
                        }
                        SpeedTaskRunner.addResult(r)
                        kotlinx.coroutines.delay(150) // 轻微间隔，避免上游风暴
                    }
                    // ★ v1.266 测速完成全量同步：重建首页排行/故障转移候选池（原缺这步 → 测速结果不生效）
                    runCatching {
                        GatewayScheduler.buildPipelineSortedModels(database)
                        println("[SpeedTest] 测速完成，已同步首页排行/故障转移候选池（${models.size} 个模型）")
                    }
                    SpeedTaskRunner.finish()
                } catch (e: Exception) {
                    SpeedTaskRunner.fail("测速异常: ${e.message}")
                }
            }
            AdminApi.ok(call, SpeedTaskRunner.snapshot(), "后台测速已启动")
        }
        // 轮询测速进度（离开页面后回来也能看到结果）
        get("/api/speedtest/progress") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, SpeedTaskRunner.snapshot(), "ok")
        }
        // ★ v1.268 停止测速（已跑完的结果保留，测速循环检测标记后 break）
        post("/api/speedtest/stop") {
            val u = call.requireAuth(database) ?: return@post
            val accepted = SpeedTaskRunner.requestStop()
            if (accepted) AdminApi.ok(call, SpeedTaskRunner.snapshot(), "已发送停止信号，当前模型测完即停")
            else AdminApi.ok(call, SpeedTaskRunner.snapshot(), "当前没有运行中的测速任务")
        }
        // 健康缓存（模型页每行显示测过状态）
        get("/api/speedtest/health") {
            val u = call.requireAuth(database) ?: return@get
            val cache = com.qitong.gateway.http.GatewayScheduler.healthCacheSnapshot()
            AdminApi.ok(call, cache, "ok")
        }
        // ★ v1.255 测速排行（查询接口）
        get("/api/speedtest/rank") {
            val u = call.requireAuth(database) ?: return@get
            val health = com.qitong.gateway.http.GatewayScheduler.healthCacheSnapshot()
                .associateBy { "${it["providerId"]}::${it["modelId"]}" }
            val rows = database.getEnabledModels().filter {
                com.qitong.gateway.http.ModelVisibility.canSee(database, it, u.id, u.role == "admin")
            }
                .map { m ->
                    val key = "${m.providerId}::${m.modelId}"
                    val h = health[key]
                    mapOf<String, Any?>(
                        "modelKey" to key, "providerId" to m.providerId, "modelId" to m.modelId,
                        "displayName" to m.displayName.ifBlank { m.modelId },
                        "isHealthy" to (h?.get("isHealthy") as? Boolean ?: true),
                        "ttftMs" to ((h?.get("ttftMs") as? Number)?.toLong() ?: -1L),
                        "tps" to ((h?.get("tps") as? Number)?.toDouble() ?: 0.0),
                        "totalMs" to ((h?.get("totalMs") as? Number)?.toLong() ?: -1L),
                        "lastCheckTime" to ((h?.get("lastCheckTime") as? Number)?.toLong() ?: 0L),
                        // ★ v1.275 补齐通道字段（与 /api/speedtest/models 对齐，供外部与调试消费）
                        "channelMask" to ((h?.get("channelMask") as? Number)?.toInt() ?: 0),
                        "channelCount" to ((h?.get("channelCount") as? Number)?.toInt() ?: 0),
                        "measured" to (h != null)
                    )
                }.sortedWith(compareByDescending<Map<String, Any?>> { it["isHealthy"] == true }
                    .thenByDescending { (it["tps"] as? Double) ?: 0.0 }
                    .thenBy { if ((it["ttftMs"] as? Long ?: -1L) < 0) Long.MAX_VALUE else (it["ttftMs"] as Long) })
            AdminApi.ok(call, mapOf("models" to rows, "best" to com.qitong.gateway.http.GatewayScheduler.bestSnapshot(), "count" to rows.size), "ok")
        }
        // ★ v1.255 故障切换状态
        get("/api/failover/status") {
            val u = call.requireAuth(database) ?: return@get
            val active = if (u.role == "admin") database.getConfig("active_model_key", "")
                else database.getUserConfig(u.id, "active_model_key", "")
            val pool = (if (u.role == "admin") database.getConfig("forced_pool_keys", "")
                else database.getUserConfig(u.id, "forced_pool_keys", "")).split(",").filter { it.isNotBlank() }
            val health = com.qitong.gateway.http.GatewayScheduler.healthCacheSnapshot()
            val healthy = health.filter { it["isHealthy"] == true }.sortedBy { (it["ttftMs"] as? Number)?.toLong() ?: Long.MAX_VALUE }
            val failing = health.filter { it["isHealthy"] != true }
            AdminApi.ok(call, mapOf(
                "autoFailover" to database.getConfig("auto_failover", "true").toBoolean(),
                "activeModelKey" to active,
                "forcedPool" to pool,
                "best" to com.qitong.gateway.http.GatewayScheduler.bestSnapshot(),
                "healthyCount" to healthy.size,
                "failingCount" to failing.size,
                "healthyCandidates" to healthy.take(10),
                "failingModels" to failing.take(10),
                "enabledModels" to database.getEnabledModels().size
            ), "ok")
        }
        // ★ v1.255 故障切换开关
        post("/api/failover/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val en = body["enabled"]?.let { it is JsonPrimitive && (it.content == "true" || it.content == "1") } ?: true
            database.setConfig("auto_failover", en.toString())
            database.addOpLog(u.id, u.username, "故障切换", "自动故障转移 ${if (en) "开启" else "关闭"}", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("autoFailover" to en), if (en) "自动故障转移已开启" else "自动故障转移已关闭")
        }
        // ★ v1.255 手动切换活跃模型
        post("/api/failover/switch") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val key = body["modelKey"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (key.isBlank()) { AdminApi.fail(call, "modelKey 不能为空", 400); return@post }
            val pid = key.substringBefore("::").toLongOrNull()
            val mid = key.substringAfter("::", "")
            val model = if (pid != null && mid.isNotBlank()) database.getModelByKey(pid, mid) else null
            if (model == null || !model.isEnabled) { AdminApi.fail(call, "模型不存在或未启用：$key", 400); return@post }
            // ★ v1.310 改走统一写入层：校验 + 写正确层级（管理员=全局并清用户级 / 普通用户=自己）+ 版本号 +1
            val r = com.qitong.gateway.http.ActiveModelWriter
                .setActive(database, u.id, key, isAdmin = (u.role == "admin"))
            if (!r.ok) { AdminApi.fail(call, r.reason, 400); return@post }
            // 点灯后清大脑决策缓存，避免 20 秒旧决策盖回去
            if (u.role == "admin") com.qitong.gateway.http.SmartDispatcher.invalidate(0L, 0L)
            else com.qitong.gateway.http.SmartDispatcher.invalidate(u.id)
            database.addOpLog(u.id, u.username, "故障切换", "活跃模型手动切换为 ${r.activeKey}（${r.scope}）", call.request.local.remoteHost)
            AdminApi.ok(
                call,
                mapOf("activeModelKey" to r.activeKey, "activeVersion" to r.version, "scope" to r.scope),
                "已切换到 ${model.displayName.ifBlank { model.modelId }}",
            )
        }
        // 传输明细（每次调用一条：上传/下载/token，对齐原APP TokenUsage；admin=全部，普通用户=自己）
        get("/api/usage/recent") {
            val u = call.requireAuth(database) ?: return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
            AdminApi.ok(call, AdminApi.getUsageRecent(database, u, limit), "ok")
        }
        // 清理用量：普通用户清自己的；管理员清全部（用户独立管理）
        post("/api/usage/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role == "admin") database.clearTokenUsage()
            else database.clearTokenUsageByUser(u.id)
            AdminApi.ok(call, null, "用量已清理")
        }
        // ★ v1.107 按 API Key label 删除用量（普通用户只能删自己的；管理员可删任意）
        post("/api/usage/clear-key") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val label = body["label"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "密钥标识无效", 400); return@post }
            val n = if (u.role == "admin") database.deleteTokenUsageByApiKey(label)
                else database.deleteTokenUsageByApiKey(label, u.id)
            AdminApi.ok(call, mapOf("deleted" to n), "已删除 $n 条记录")
        }
        // 删除单条用量记录：普通用户只能删自己的；管理员可删任何
        post("/api/usage/delete") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "记录ID无效", 400); return@post }
            val ok = if (u.role == "admin") database.deleteTokenUsage(id)
                else database.deleteTokenUsage(id, u.id)
            if (ok) AdminApi.ok(call, null, "记录已删除")
            else AdminApi.fail(call, "删除失败（只能删自己的记录）", 403)
        }
        // 按模型清理用量：普通用户删自己该模型；管理员删任意
        post("/api/usage/clear-model") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "模型Key无效", 400); return@post }
            val n = if (u.role == "admin") database.deleteTokenUsageByModel(modelKey)
                else database.deleteTokenUsageByModel(modelKey, u.id)
            AdminApi.ok(call, mapOf("deleted" to n), "已清理 $n 条记录")
        }

        // 配置
        get("/api/config") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可查看网关配置", 403); return@get }
            AdminApi.ok(call, AdminApi.getAllConfig(database))
        }
        // ★ v85 更新历史（前端/QQ/微信/qtai-sj 都能查更新了啥）
        get("/api/update-logs") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getUpdateLogs(50), "ok")
        }
        post("/api/config") {
            val u = call.requireAuth(database) ?: return@post
            // 修改系统配置需权限：admin 或 system.config
            if (!AdminApi.hasPerm(u, AdminApi.Perm.SYS_CONFIG)) { AdminApi.fail(call, "无权限修改系统配置", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            AdminApi.setConfigs(database, body)
            AdminApi.ok(call, null, "已保存")
        }
        // ★ v93 响应缓存统计/清理（后台设置页 + 沙盒 cache_stats 共用）
        get("/api/config/cache-stats") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val (total, hits) = database.getResponseCacheStats()
            AdminApi.ok(call, mapOf("total" to total, "hits" to hits), "ok")
        }
        post("/api/config/cache-clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            database.clearResponseCache()
            AdminApi.ok(call, null, "缓存已清空")
        }

        // 统计（admin=全量，普通用户=自己）
        get("/api/stats") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.respondJson(call, buildJsonObject {
                put("code", JsonPrimitive(0)); put("msg", JsonPrimitive("ok"))
                put("data", AdminApi.getStats(database, u))
            }, 200)
        }
                // ★ v1.166 套餐统计报表（管理员）：各套餐用户分布 + 续费收入 + 到期预警
        get("/api/admin/plan-stats") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val users = database.getUsers()
            val now = System.currentTimeMillis()
            val names = mapOf("free" to "免费版", "quota" to "额度版", "subscription" to "订阅版", "agent" to "代理版", "business" to "商业版")
            val dist = LinkedHashMap<String, Int>()
            var activePaid = 0; var expired = 0; var expiringSoon = 0
            for (usr in users) {
                dist[usr.plan] = (dist[usr.plan] ?: 0) + 1
                if (usr.plan != "free") {
                    if (usr.planExpireAt == 0L || usr.planExpireAt > now) activePaid++
                    else expired++
                    if (usr.planExpireAt > now && usr.planExpireAt - now < 7L*24*3600*1000) expiringSoon++
                }
            }
            val planRows = dist.map { (pl, cnt) -> mapOf("plan" to pl, "name" to (names[pl] ?: pl), "count" to cnt) }
            AdminApi.ok(call, mapOf(
                "totalUsers" to users.size,
                "distribution" to planRows,
                "activePaid" to activePaid,
                "expired" to expired,
                "expiringSoon" to expiringSoon,
                "totalRecharge" to users.sumOf { it.totalRecharge },
                "totalBalance" to users.sumOf { it.balance }
            ), "ok")
        }
        // ★ v1.126 全部模型价格表（前端「模型价格表」菜单；★v1.166 管理员可增删改自定义价格）
        get("/api/prices") {
            val u = call.requireAuth(database) ?: return@get
            val isAdmin = u.role == "admin"
            // 合并：内置表 + 数据库自定义表（自定义覆盖同名校内置）
            val builtin = com.qitong.gateway.http.PricingTable.table()
            val custom = database.getAllModelPrices()
            val merged = builtin.toMutableMap()
            custom.forEach { c ->
                val mid = (c["modelId"] as? String) ?: return@forEach
                merged[mid] = mapOf(
                    "input" to (c["inputPrice"] ?: 0.0),
                    "output" to (c["outputPrice"] ?: 0.0),
                    "default" to false,
                    "custom" to true
                )
            }
            AdminApi.ok(call, mapOf(
                "defaultPrice" to com.qitong.gateway.http.PricingTable.DEFAULT_PRICE,
                "outputMultiplier" to com.qitong.gateway.http.PricingTable.OUTPUT_MULTIPLIER,
                "table" to merged,
                "customList" to custom,   // 自定义价格明细（管理员增删改用）
                "isAdmin" to isAdmin
            ), "ok")
        }
        // ★ v1.166 管理员保存/新增模型价格
        post("/api/prices") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可维护价格表", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val modelId = body["modelId"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "模型ID不能为空", 400); return@post }
            val inputPrice = body["inputPrice"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val outputPrice = body["outputPrice"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: (inputPrice * com.qitong.gateway.http.PricingTable.OUTPUT_MULTIPLIER)
            if (inputPrice < 0 || outputPrice < 0) { AdminApi.fail(call, "价格不能为负数", 400); return@post }
            database.saveModelPrice(modelId.trim(), inputPrice, outputPrice)
            database.addOpLog(u.id, u.username, "价格表", "保存模型价格 $modelId：¥$inputPrice/$outputPrice", call.request.local.remoteHost)
            AdminApi.ok(call, null, "价格已保存（$modelId：输入¥$inputPrice / 输出¥$outputPrice）")
        }
        // ★ v1.166 管理员删除模型价格
        delete("/api/prices/{modelId}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可维护价格表", 403); return@delete }
            val modelId = call.parameters["modelId"] ?: return@delete
            val ok = database.deleteModelPrice(modelId)
            if (ok) { database.addOpLog(u.id, u.username, "价格表", "删除模型价格 $modelId", call.request.local.remoteHost); AdminApi.ok(call, null, "已删除 $modelId 自定义价格") }
            else AdminApi.fail(call, "该模型没有自定义价格", 404)
        }
        // ★ v1.166 管理员清空全部自定义价格
        post("/api/prices/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可维护价格表", 403); return@post }
            val n = database.clearAllModelPrices()
            database.addOpLog(u.id, u.username, "价格表", "清空全部自定义价格 $n 条", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("deleted" to n), "已清空 $n 条自定义价格")
        }
        // ★ v1.166 模型映射（外部请求名 -> 内部模型有序列表，按序故障转移）
        // ★ v1.170 显示名需求：普通用户也能管理自己的别名映射（管理员=全局全部；用户=全局+自己的）
        get("/api/model-mappings") {
            val u = call.requireAuth(database) ?: return@get
            // ★ v1.170 管理员看全部；普通用户只看全局+自己的（不含他人私有别名）
            val ownerId = if (u.role == "admin") 0L else u.id
            AdminApi.ok(call, database.getModelMappings(ownerId), "ok")
        }
        post("/api/model-mappings") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val alias = body["alias"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "映射名不能为空", 400); return@post }
            val targets = body["targets"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "目标模型不能为空", 400); return@post }
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            // ★ v1.170 归属：管理员(或显式全局)→ownerId=0 全局共享；普通用户→自己的 owner_id
            val ownerId = if (u.role == "admin" && (body["isGlobal"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() != false)) 0L else u.id
            // 撞名检查：别名已被他人占用 → 拒绝（不给提示信息以免泄露他人别名存在）
            database.saveModelMapping(alias, targets, enabled, ownerId)
            database.addOpLog(u.id, u.username, "模型映射", "保存 $alias -> $targets", call.request.local.remoteHost)
            AdminApi.ok(call, null, "映射 $alias 已保存")
        }
        delete("/api/model-mappings/{alias}") {
            val u = call.requireAuth(database) ?: return@delete
            val alias = call.parameters["alias"] ?: return@delete
            // ★ v1.170 归属保护：管理员可删任意；普通用户只能删自己的
            val ownerId = if (u.role == "admin") 0L else u.id
            if (database.deleteModelMapping(alias, ownerId)) { database.addOpLog(u.id, u.username, "模型映射", "删除 $alias", call.request.local.remoteHost); AdminApi.ok(call, null, "已删除映射 $alias") }
            else AdminApi.fail(call, "映射不存在或无权限", 404)
        }
        post("/api/model-mappings/clear") {
            val u = call.requireAuth(database) ?: return@post
            // ★ v1.170 管理员清全部；普通用户只清自己的
            val n = if (u.role == "admin") database.clearModelMappings() else database.clearModelMappings(u.id)
            AdminApi.ok(call, mapOf("deleted" to n), "已清空 $n 条映射")
        }
        // ★ v1.166 表达式计费规则（条件：模型/角色/时段 → 覆盖价或倍率）
        get("/api/pricing-rules") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getPricingRules(), "ok")
        }
        post("/api/pricing-rules") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "规则名不能为空", 400); return@post }
            val modelPattern = body["modelPattern"]?.jsonPrimitive?.content?.trim() ?: ""
            val role = body["role"]?.jsonPrimitive?.content?.trim() ?: ""
            val timeRange = body["timeRange"]?.jsonPrimitive?.content?.trim() ?: ""
            val price = body["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: -1.0
            val multiplier = body["multiplier"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 1.0
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            database.savePricingRule(id, name, modelPattern, role, timeRange, price, multiplier, enabled)
            database.addOpLog(u.id, u.username, "计费规则", "保存 $name", call.request.local.remoteHost)
            AdminApi.ok(call, null, "计费规则 $name 已保存")
        }
        delete("/api/pricing-rules/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deletePricingRule(id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/pricing-rules/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val n = database.clearPricingRules()
            AdminApi.ok(call, mapOf("deleted" to n), "已清空 $n 条规则")
        }
        // ★ v1.166 渠道分组（用户选组不选具体模型；模型可归组）
        get("/api/channel-groups") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf(
                "groups" to database.getChannelGroups(),
                "models" to database.getModels().map { m -> mapOf("id" to m.id, "modelId" to m.modelId, "channelGroup" to m.channelGroup) }
            ), "ok")
        }
        post("/api/channel-groups") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "组名不能为空", 400); return@post }
            val description = body["description"]?.jsonPrimitive?.content?.trim() ?: ""
            database.saveChannelGroup(name, description)
            AdminApi.ok(call, null, "渠道分组 $name 已保存")
        }
        delete("/api/channel-groups/{name}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val name = call.parameters["name"] ?: return@delete
            database.deleteChannelGroup(name)
            AdminApi.ok(call, null, "已删除分组 $name")
        }
        // 给模型设置渠道分组
        post("/api/models/{id}/group") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val body = call.receiveJsonObjectLoose()
            val group = body["group"]?.jsonPrimitive?.content?.trim() ?: ""
            val m = database.getModelById(id) ?: run { AdminApi.fail(call, "模型不存在", 404); return@post }
            database.updateModel(m.copy(channelGroup = group))
            AdminApi.ok(call, null, "模型 ${m.modelId} 已归入分组「$group」")
        }
        // ★ v1.126 系统监控（实时快照：CPU/内存/磁盘/网络/负载）
        get("/api/monitor") {
            call.requireAuth(database) ?: return@get
            AdminApi.ok(call, com.qitong.gateway.monitor.SystemMonitor.snapshot(), "ok")
        }
        // ★ v1.124 备份中心：列表 / 执行备份 / 恢复
        get("/api/backups") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, mapOf("list" to com.qitong.gateway.monitor.BackupManager.listBackups()), "ok")
        }
        post("/api/backups") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            runCatching {
                val path = com.qitong.gateway.monitor.BackupManager.backup(database.jdbcUrl())
                AdminApi.ok(call, mapOf("path" to path), "备份完成")
            }.getOrElse { e -> AdminApi.fail(call, "备份失败：${e.message}", 500) }
        }
        post("/api/backups/restore") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content ?: ""
            if (name.isBlank()) { AdminApi.fail(call, "备份名不能为空", 400); return@post }
            val ok = runCatching { com.qitong.gateway.monitor.BackupManager.restore(name, database.dbPath()) }.getOrDefault(false)
            if (ok) AdminApi.ok(call, null, "已恢复，重启容器生效")
            else AdminApi.fail(call, "恢复失败（备份文件不存在）", 400)
        }

        // 密钥
        get("/api/keys") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, AdminApi.getVisibleApiKeys(database, u)) }
        post("/api/keys") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            if (AdminApi.addApiKey(database, body, u)) AdminApi.ok(call, null, "添加成功")
            else AdminApi.fail(call, "密钥已存在或无效", 400)
        }
        delete("/api/keys/{key}") {
            val key = call.parameters["key"] ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteApiKey(database, key, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该密钥", 403)
        }

        // 路由规则
        get("/api/rules") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, AdminApi.getVisibleRules(database, u)) }
        post("/api/rules") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val id = AdminApi.saveRule(database, body, u)
            if (id < 0) AdminApi.fail(call, "无权限管理该规则", 403)
            else AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/rules/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteRule(database, id, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该规则", 403)
        }

        // ============ ★ v1.193 微信公众号（webhook 回调模式，仅管理员管理） ============
        fun requireAdminMp(u: com.qitong.gateway.model.User): Boolean = u.role == "admin"

        // ★ 公众号 webhook 接收：GET=URL验证，POST=消息
        get("/mp/webhook/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val bot = database.getMpBotById(id) ?: return@get
            val token = (bot["token"] as? String) ?: ""
            val signature = call.request.queryParameters["signature"] ?: ""
            val timestamp = call.request.queryParameters["timestamp"] ?: ""
            val nonce = call.request.queryParameters["nonce"] ?: ""
            val echostr = call.request.queryParameters["echostr"] ?: ""
            if (token.isBlank()) { call.respondText("fail"); return@get }
            val echo = com.qitong.gateway.mpx.MpBotManager.handleVerify(token, signature, timestamp, nonce, echostr)
            call.respondText(if (echo.isBlank()) "signature error" else echo)
        }
        post("/mp/webhook/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val bot = database.getMpBotById(id) ?: run { call.respondText(""); return@post }
            // 微信服务器带 query 参数过来（安全模式还带 encrypt_type/msg_signature），body 是 XML
            val xmlText = call.receiveText()
            val isEncrypted = call.request.queryParameters["encrypt_type"] == "aes"
            val reply = com.qitong.gateway.mpx.MpBotManager.handleMessage(
                database, bot, xmlText, isEncrypted,
                call.request.queryParameters["msg_signature"],
                call.request.queryParameters["timestamp"] ?: "",
                call.request.queryParameters["nonce"] ?: ""
            )
            call.respondText(reply, ContentType.Text.Xml.withCharset(Charsets.UTF_8))
        }

        // 公众号列表
        get("/api/mp/bots") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            AdminApi.ok(call, database.getMpBots(), "ok")
        }
        // 保存公众号（新增/编辑）
        post("/api/mp/bots") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            // 编辑时不留空覆盖：token/secret 未填则保留原值
            val old = if (id > 0) database.getMpBotById(id) else null
            val appid = body["appid"]?.jsonPrimitive?.content?.trim().orEmpty()
            var appSecret = body["appSecret"]?.jsonPrimitive?.content?.trim().orEmpty()
            var token = body["token"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (appSecret.isEmpty() && old != null) appSecret = (old["appSecret"] as? String).orEmpty()
            if (token.isEmpty() && old != null) token = (old["token"] as? String).orEmpty()
            if (appid.isEmpty() || (token.isEmpty() && appSecret.isEmpty())) {
                AdminApi.fail(call, "AppID 不能为空，且 Token/AppSecret 至少填一个", 400)
                return@post
            }
            val encodingAesKey = body["encodingAesKey"]?.jsonPrimitive?.content?.trim().orEmpty()
            val encryptMode = body["encryptMode"]?.jsonPrimitive?.content ?: "plain"
            val botId = database.saveMpBot(mapOf(
                "id" to id,
                "name" to (body["name"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { appid }),
                "appid" to appid,
                "appSecret" to appSecret,
                "token" to token,
                "encodingAesKey" to encodingAesKey,
                "encryptMode" to encryptMode,
                "enabled" to (body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true),
                "aiModel" to (body["aiModel"]?.jsonPrimitive?.content?.trim()?.ifBlank { "qtai-sj" } ?: "qtai-sj"),
                "systemPrompt" to (body["systemPrompt"]?.jsonPrimitive?.content ?: ""),
                "welcome" to (body["welcome"]?.jsonPrimitive?.content ?: ""),
                "aiEnabled" to (body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true),
                "keywordEnabled" to (body["keywordEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true),
                "defaultReply" to (body["defaultReply"]?.jsonPrimitive?.content ?: ""),
                "bindAccountId" to (body["bindAccountId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L)
            ))
            database.addOpLog(u.id, u.username, "公众号", "保存公众号 ${appid}（id=$botId）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to botId), "公众号已保存")
        }
        // 删除公众号
        delete("/api/mp/bots/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteMpBot(id)
            database.addOpLog(u.id, u.username, "公众号", "删除公众号 id=$id", call.request.local.remoteHost)
            AdminApi.ok(call, null, "已删除")
        }
        // 公众号关键词规则列表
        get("/api/mp/keywords") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            if (botId <= 0) { AdminApi.fail(call, "缺少 botId", 400); return@get }
            AdminApi.ok(call, database.getMpKeywords(botId), "ok")
        }
        // 保存关键词规则
        post("/api/mp/keywords") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val kid = database.saveMpKeyword(mapOf(
                "id" to id,
                "botId" to (body["botId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L),
                "trigger" to (body["trigger"]?.jsonPrimitive?.content ?: ""),
                "matchType" to (body["matchType"]?.jsonPrimitive?.content ?: "contains"),
                "action" to (body["action"]?.jsonPrimitive?.content ?: "reply"),
                "content" to (body["content"]?.jsonPrimitive?.content ?: ""),
                "enabled" to (body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true)
            ))
            AdminApi.ok(call, mapOf("id" to kid), "关键词已保存")
        }
        // 删除关键词
        delete("/api/mp/keywords/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteMpKeyword(id)
            AdminApi.ok(call, null, "已删除")
        }
        // 公众号粉丝列表
        get("/api/mp/fans") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            if (botId <= 0) { AdminApi.fail(call, "缺少 botId", 400); return@get }
            AdminApi.ok(call, database.getMpFans(botId), "ok")
        }
        // 公众号日志
        get("/api/mp/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            AdminApi.ok(call, database.getMpLogs(botId, 50), "ok")
        }

        // ============ ★ v1.194 知识库（RAG：多库/文档上传分块/检索） ============
        // 知识库列表（管理员全部；普通用户=全局+自己的+公开）
        get("/api/kb/bases") {
            val u = call.requireAuth(database) ?: return@get
            val isAdmin = u.role == "admin"
            AdminApi.ok(call, database.getKbBases(if (isAdmin) 0L else u.id), "ok")
        }
        // 新建知识库
        post("/api/kb/bases") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "知识库名称不能为空", 400); return@post }
            val description = body["description"]?.jsonPrimitive?.content ?: ""
            val isPublic = body["isPublic"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            val id = database.createKbBase(name, description, if (u.role == "admin") 0L else u.id, isPublic)
            database.addOpLog(u.id, u.username, "知识库", "创建知识库 $name", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to id), "知识库「$name」已创建")
        }
        // 更新知识库
        post("/api/kb/bases/{id}") {
            val u = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val kb = database.getKbBaseById(id) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            // 权限：管理员或 owner
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "名称不能为空", 400); return@post }
            val description = body["description"]?.jsonPrimitive?.content ?: ""
            val isPublic = body["isPublic"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            database.updateKbBase(id, name, description, isPublic)
            AdminApi.ok(call, null, "已更新")
        }
        // 删除知识库
        delete("/api/kb/bases/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val kb = database.getKbBaseById(id) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@delete }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@delete }
            database.deleteKbBase(id)
            database.addOpLog(u.id, u.username, "知识库", "删除知识库 ${kb["name"]}", call.request.local.remoteHost)
            AdminApi.ok(call, null, "已删除")
        }
        // 知识库文档列表
        get("/api/kb/docs") {
            val u = call.requireAuth(database) ?: return@get
            val kbId = call.queryParameters["kbId"]?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@get }
            AdminApi.ok(call, database.getKbDocs(kbId), "ok")
        }
        // 上传文档到知识库（文本内容直接入库分块；接收 JSON {kbId, title, content}）
        post("/api/kb/docs") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val kbId = body["kbId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@post }
            val title = body["title"]?.jsonPrimitive?.content?.trim().orEmpty()
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val kb = database.getKbBaseById(kbId) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            if (content.isBlank()) { AdminApi.fail(call, "文档内容不能为空", 400); return@post }
            val docName = title.ifBlank { "文档${System.currentTimeMillis() % 100000}" }
            val docId = database.addKbDoc(kbId, docName, "$docName.txt", content.length.toLong())
            val chunks = com.qitong.gateway.kb.KBEngine.chunkText(content)
            database.addKbChunks(kbId, docId, chunks)
            database.clearKbVectors(kbId)
            database.addOpLog(u.id, u.username, "知识库", "上传文档 $docName（${chunks.size} 分块）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("docId" to docId, "chunks" to chunks.size), "已上传并分块 ${chunks.size} 段")
        }
        // ★ v1.246 上传文件到知识库（JSON + Base64，支持 PDF/DOCX/TXT/MD；前端选文件自动转 Base64）
        post("/api/kb/upload") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val kbId = body["kbId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@post }
            val kb = database.getKbBaseById(kbId) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            val fileName = (body["filename"]?.jsonPrimitive?.content ?: "").trim().ifBlank { "文档.txt" }
            val b64 = body["contentBase64"]?.jsonPrimitive?.content ?: ""
            if (b64.isBlank()) { AdminApi.fail(call, "文件内容为空", 400); return@post }
            if (b64.length > 40_000_000) { AdminApi.fail(call, "文件过大（上限约 25MB）", 413); return@post }
            val bytes = runCatching { java.util.Base64.getDecoder().decode(b64.replace(Regex("\\s"), "")) }
                .getOrElse { AdminApi.fail(call, "文件编码无效", 400); return@post }
            if (bytes.size > 25 * 1024 * 1024) { AdminApi.fail(call, "文件过大（上限 25MB）", 413); return@post }
            val text = runCatching { com.qitong.gateway.kb.DocumentParser.parse(fileName, bytes) }
                .getOrElse { e -> AdminApi.fail(call, e.message ?: "解析失败", 400); return@post }
            if (text.isBlank()) { AdminApi.fail(call, "文件解析后没有文字内容", 400); return@post }
            val docName = (body["title"]?.jsonPrimitive?.content ?: "").trim().ifBlank { fileName.substringBeforeLast('.') }
            val docId = database.addKbDoc(kbId, docName, fileName, text.length.toLong())
            val chunks = com.qitong.gateway.kb.KBEngine.chunkText(text)
            database.addKbChunks(kbId, docId, chunks)
            database.clearKbVectors(kbId)
            database.addOpLog(u.id, u.username, "知识库", "上传文件 $fileName（${chunks.size} 分块）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("docId" to docId, "chunks" to chunks.size, "chars" to text.length, "title" to docName), "已解析 $fileName，分块 ${chunks.size} 段")
        }
        // 删除文档
        delete("/api/kb/docs/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val docId = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val kbId = call.queryParameters["kbId"]?.toLongOrNull() ?: 0L
            database.deleteKbDoc(docId, kbId)
            database.clearKbVectors(kbId)
            AdminApi.ok(call, null, "文档已删除")
        }
        // 清空知识库文档
        post("/api/kb/bases/{id}/clear") {
            val u = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val kb = database.getKbBaseById(id) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            database.clearKbDocs(id)
            database.clearKbVectors(id)
            AdminApi.ok(call, null, "知识库已清空")
        }
        // ★ v1.249 知识库语义检索配置（embedding 模型 + 重建向量）
        get("/api/kb/embedding") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val cfg = database.getConfig("kb_embedding_model", "")
            val model = com.qitong.gateway.kb.KBEngine.resolveEmbeddingModel(database)
            val models = runCatching { database.getModels().filter { it.isEnabled } }.getOrDefault(emptyList())
            AdminApi.ok(call, mapOf(
                "configured" to cfg,
                "activeModel" to (model?.modelId ?: ""),
                "activeName" to (model?.displayName ?: ""),
                "models" to models.map { mapOf("modelId" to it.modelId, "displayName" to it.displayName) }
            ), "ok")
        }
        post("/api/kb/embedding") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val model = body["model"]?.jsonPrimitive?.content?.trim().orEmpty()
            database.setConfig("kb_embedding_model", model)
            val active = com.qitong.gateway.kb.KBEngine.resolveEmbeddingModel(database)
            AdminApi.ok(call, mapOf("activeModel" to (active?.modelId ?: "")), if (model.isBlank()) "已改为自动识别（当前：${active?.modelId ?: "无可用模型"}）" else "已指定 embedding 模型：$model")
        }
        post("/api/kb/reindex") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val kbId = body["kbId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@post }
            val (n, msg) = com.qitong.gateway.kb.KBEngine.reindex(database, kbId)
            AdminApi.ok(call, mapOf("count" to n), msg)
        }

        // ===== ★ v1.247 消息渠道：飞书 / 钉钉 / Slack / Discord / 自定义 Webhook =====
        get("/api/channels") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, database.getChannels(), "ok")
        }
        post("/api/channels") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "渠道名称不能为空", 400); return@post }
            val type = (body["type"]?.jsonPrimitive?.content ?: "custom").trim().lowercase()
            val allowed = setOf("feishu", "lark", "dingtalk", "slack", "discord", "custom")
            if (type !in allowed) { AdminApi.fail(call, "不支持的渠道类型：$type", 400); return@post }
            val webhookUrl = body["webhookUrl"]?.jsonPrimitive?.content?.trim().orEmpty()
            val secret = body["secret"]?.jsonPrimitive?.content?.trim().orEmpty()
            val aiEnabled = body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                ?: body["aiEnabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val newId = database.saveChannel(id, name, type, webhookUrl, secret, aiEnabled)
            database.addOpLog(u.id, u.username, "消息渠道", "${if (id > 0) "更新" else "创建"}渠道 $name（$type）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to newId), if (id > 0) "渠道已更新" else "渠道已创建")
        }
        delete("/api/channels/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteChannel(id)
            AdminApi.ok(call, null, "渠道已删除")
        }
        post("/api/channels/{id}/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val text = "🔔 綦桐AI网关测试消息（渠道「${ch["name"]}」已连通）"
            val (ok, detail) = com.qitong.gateway.platform.ChannelManager.send(ch, text)
            database.addChannelLog(id, "out", text, ok, detail)
            AdminApi.ok(call, mapOf("ok" to ok, "detail" to detail), if (ok) "测试消息已发送：$detail" else "发送失败：$detail")
        }
        post("/api/channels/{id}/send") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val body = call.receiveJsonObjectLoose()
            val text = body["text"]?.jsonPrimitive?.content ?: ""
            if (text.isBlank()) { AdminApi.fail(call, "消息内容不能为空", 400); return@post }
            val (ok, detail) = com.qitong.gateway.platform.ChannelManager.send(ch, text)
            database.addChannelLog(id, "out", text, ok, detail)
            AdminApi.ok(call, mapOf("ok" to ok, "detail" to detail), if (ok) "已发送" else "发送失败：$detail")
        }
        // ★ v1.248 渠道定时推送（cron 5 字段）
        get("/api/channels/{id}/schedules") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val list = database.getChannelSchedules(id).map { m ->
                HashMap(m).apply { put("nextRun", com.qitong.gateway.platform.ChannelScheduler.nextRunOf(database, m["id"] as Long, m["cron"] as? String ?: "") ?: 0L) }
            }
            AdminApi.ok(call, list, "ok")
        }
        post("/api/channels/{id}/schedules") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val channelId = call.parameters["id"]?.toLongOrNull() ?: return@post
            if (database.getChannelById(channelId) == null) { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "定时推送" }
            val cron = body["cron"]?.jsonPrimitive?.content?.trim().orEmpty()
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val aiPrompt = body["aiPrompt"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (cron.isBlank() || com.qitong.gateway.sandbox.CronExpression.parse(cron) == null) {
                AdminApi.fail(call, "cron 格式不对，示例：0 8 * * *（每天 8:00）", 400); return@post
            }
            if (content.isBlank() && aiPrompt.isBlank()) { AdminApi.fail(call, "推送内容或 AI 提示词至少要填一个", 400); return@post }
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                ?: body["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val targetType = (body["targetType"]?.jsonPrimitive?.content ?: "channel").trim().lowercase()
            val targetId = body["targetId"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (targetType != "channel" && targetId.isBlank()) { AdminApi.fail(call, "QQ群/微信推送要填目标 ID", 400); return@post }
            val newId = database.saveChannelSchedule(id, channelId, name, cron, content, aiPrompt, targetType, targetId, enabled)
            database.addOpLog(u.id, u.username, "消息渠道", "保存定时推送 $name（$cron）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to newId), "定时推送已保存")
        }
        delete("/api/schedules/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteChannelSchedule(id)
            AdminApi.ok(call, null, "定时推送已删除")
        }
        post("/api/schedules/{id}/run") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val sch = database.getChannelSchedules().firstOrNull { (it["id"] as Long) == id }
                ?: run { AdminApi.fail(call, "计划不存在", 404); return@post }
            val targetType = (sch["targetType"] as? String ?: "channel").lowercase()
            val targetId = (sch["targetId"] as? String).orEmpty()
            val ch = if (targetType == "channel") database.getChannelById(targetId.toLongOrNull() ?: (sch["channelId"] as Long)) else null
            if (targetType == "channel" && ch == null) { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val aiPrompt = (sch["aiPrompt"] as? String).orEmpty().trim()
            val text = if (aiPrompt.isNotBlank()) com.qitong.gateway.platform.ChannelManager.generate(database, aiPrompt)
                else com.qitong.gateway.platform.ChannelScheduler.render((sch["content"] as? String).orEmpty(), ch ?: mapOf("name" to targetId), sch)
            val (ok, detail) = when (targetType) {
                "qq_group" -> {
                    val r = com.qitong.gateway.qq.QqBotManager.sendActiveGreetToGroup(targetId, text)
                    r to (if (r) "QQ群 $targetId 已发送" else "QQ群发送失败（群 openid 不对或 QQ 机器人未启用/离线）")
                }
                "weixin" -> {
                    val r = com.qitong.gateway.weixin.WeixinBotManager.sendActiveGreet(targetId, text)
                    r to (if (r) "微信 $targetId 已发送" else "微信发送失败（openid 不对或微信机器人离线）")
                }
                else -> com.qitong.gateway.platform.ChannelManager.send(ch!!, text)
            }
            if (ch != null) database.addChannelLog(ch["id"] as Long, "sched", text, ok, detail)
            if (ok) database.markChannelScheduleRun(id, System.currentTimeMillis())
            AdminApi.ok(call, mapOf("ok" to ok, "detail" to detail), if (ok) "已立即推送：$detail" else "推送失败：$detail")
        }
        get("/api/channels/{id}/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val limit = call.queryParameters["limit"]?.toIntOrNull() ?: 50
            AdminApi.ok(call, database.getChannelLogs(id, limit), "ok")
        }
        post("/api/channels/broadcast") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val text = body["text"]?.jsonPrimitive?.content ?: ""
            if (text.isBlank()) { AdminApi.fail(call, "消息内容不能为空", 400); return@post }
            val ids = body["ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.toLongOrNull() } ?: emptyList()
            val targets = database.getChannels().filter { ids.isEmpty() || (it["id"] as Long) in ids }
            if (targets.isEmpty()) { AdminApi.fail(call, "没有可发送的渠道", 400); return@post }
            val results = targets.map { ch ->
                val (ok, detail) = com.qitong.gateway.platform.ChannelManager.send(ch, text)
                database.addChannelLog(ch["id"] as Long, "out", text, ok, detail)
                mapOf("id" to ch["id"], "name" to ch["name"], "ok" to ok, "detail" to detail)
            }
            val okCount = results.count { it["ok"] == true }
            AdminApi.ok(call, results, "群发完成：成功 $okCount / ${results.size}")
        }
        // 入站回调（无需登录，靠 token 鉴权；飞书 URL 校验 challenge 也走这里）
        // ★ v1.290 安全修复 V4：原逻辑 `if (secret.isNotBlank() && token != secret)` 在 secret 为空时直接放行，
        //   攻击者可找到未配 secret 的渠道免鉴权 POST → 触发 ChannelManager.reply → 消耗用户 LLM 余额（烧钱攻击）。
        //   现统一走 SecurityGuard.checkInboundToken：未配 secret 时必须提供渠道派生令牌，且常量时间比较；
        //   同时按 IP 限流（每 IP 每分钟 60 次），阻断批量刷入。
        get("/api/channels/{id}/inbound") {
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@get }
            val clientIp = call.request.local.remoteHost
            if (!com.qitong.gateway.security.SecurityGuard.allowRate(clientIp, 60, "inbound")) {
                AdminApi.fail(call, "请求过于频繁，请稍后再试", 429); return@get
            }
            val token = call.queryParameters["token"] ?: (call.request.headers["X-Channel-Token"] ?: "")
            val secret = (ch["secret"] as? String).orEmpty()
            com.qitong.gateway.security.SecurityGuard.checkInboundToken(secret, token, id)?.let {
                AdminApi.fail(call, it, 403); return@get
            }
            val challenge = call.queryParameters["challenge"] ?: ""
            if (challenge.isNotBlank()) { call.respondText(org.json.JSONObject().put("challenge", challenge).toString(), contentType = io.ktor.http.ContentType.Application.Json); return@get }
            AdminApi.ok(call, mapOf("channel" to ch["name"], "type" to ch["type"]), "入站地址正常，请用 POST 发送消息")
        }
        post("/api/channels/{id}/inbound") {
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val clientIp = call.request.local.remoteHost
            if (!com.qitong.gateway.security.SecurityGuard.allowRate(clientIp, 60, "inbound")) {
                AdminApi.fail(call, "请求过于频繁，请稍后再试", 429); return@post
            }
            val token = call.queryParameters["token"] ?: (call.request.headers["X-Channel-Token"] ?: "")
            val secret = (ch["secret"] as? String).orEmpty()
            com.qitong.gateway.security.SecurityGuard.checkInboundToken(secret, token, id)?.let {
                AdminApi.fail(call, it, 403); return@post
            }
            val raw = call.receiveText()
            val challenge = runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.jsonObject?.get("challenge")?.jsonPrimitive?.contentOrNull
            if (!challenge.isNullOrBlank()) { call.respondText(org.json.JSONObject().put("challenge", challenge).toString(), contentType = io.ktor.http.ContentType.Application.Json); return@post }
            val type = (ch["type"] as? String ?: "custom")
            val text = com.qitong.gateway.platform.ChannelManager.extractText(raw, type)
            if (text.isBlank()) { AdminApi.ok(call, null, "空消息已忽略"); return@post }
            val user = runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.jsonObject?.get("user")?.jsonPrimitive?.contentOrNull
                ?: "channel-user"
            val group = runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.jsonObject?.get("group")?.jsonPrimitive?.contentOrNull ?: ""
            val aiEnabled = (ch["aiEnabled"] as? Boolean) ?: true
            val reply = if (aiEnabled) com.qitong.gateway.platform.ChannelManager.reply(database, type, text, user, group)
                else (runCatching { com.qitong.gateway.plugin.PluginManager.onMessage(text, "channel:$type", user, group, user) }.getOrNull() ?: "")
            database.addChannelLog(id, "in", text, true, "user=$user")
            if (reply.isNotBlank() && (ch["webhookUrl"] as? String ?: "").isNotBlank()) {
                val (ok, detail) = runCatching { com.qitong.gateway.platform.ChannelManager.send(ch, reply) }.getOrElse { false to (it.message ?: "发送失败") }
                database.addChannelLog(id, "out", reply, ok, detail)
            }
            AdminApi.ok(call, mapOf("reply" to reply), "已处理")
        }
        // 知识库检索测试（管理页/调试用）
        get("/api/kb/search") {
            val u = call.requireAuth(database) ?: return@get
            val kbId = call.queryParameters["kbId"]?.toLongOrNull() ?: 0L
            val query = call.queryParameters["query"] ?: ""
            if (kbId <= 0 || query.isBlank()) { AdminApi.fail(call, "需要 kbId + query", 400); return@get }
            val kb = database.getKbBaseById(kbId) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@get }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id && (kb["isPublic"] as? Boolean) != true) { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.kb.KBEngine.search(database, kbId, query, 5), "ok")
        }

        // ★ v1.195 多子 Agent 任务管理（管理员看全部；普通用户看自己的）
        get("/api/subagent/tasks") {
            val u = call.requireAuth(database) ?: return@get
            val status = call.queryParameters["status"]?.takeIf { it.isNotBlank() }
            AdminApi.ok(call, database.getSubagentTasks(if (u.role == "admin") 0L else u.id, status, 30), "ok")
        }
        delete("/api/subagent/tasks/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val task = database.getSubagentTaskById(id) ?: run { AdminApi.fail(call, "任务不存在", 404); return@delete }
            if (u.role != "admin" && (task["parentUserId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@delete }
            database.deleteSubagentTask(id)
            AdminApi.ok(call, null, "已删除")
        }

        // ============ QQ 开放平台机器人（仅管理员） ============
        fun requireAdminQQ(u: com.qitong.gateway.model.User): Boolean = u.role == "admin"

        get("/api/qq/bots") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@get }
            val list = database.getQqBots().map { row ->
                val id = row["id"] as Long
                val st = com.qitong.gateway.qq.QqBotManager.statusOf(id)
                row + mapOf(
                    "online" to (st.status == com.qitong.gateway.qq.QqBotStatus.ONLINE),
                    "status" to st.status.name,
                    "lastError" to st.lastError,
                    "messagesHandled" to st.messagesHandled,
                    "readyAt" to st.readyAt
                )
            }
            AdminApi.ok(call, list, "ok")
        }
        post("/api/qq/bots") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val appid = body["appid"]?.jsonPrimitive?.content?.trim().orEmpty()
            var token = body["token"]?.jsonPrimitive?.content?.trim().orEmpty()
            var appSecret = body["appSecret"]?.jsonPrimitive?.content?.trim().orEmpty()
            val useSandbox = body["useSandbox"]?.jsonPrimitive?.content?.toBoolean() ?: false
            if (appid.isBlank()) { AdminApi.fail(call, "AppID 不能为空", 400); return@post }
            // 编辑已有机器人时，Token/AppSecret 留空则沿用原值
            val existing = database.getQqBotByAppid(appid)
            if (token.isBlank()) token = (existing?.get("token") as? String).orEmpty()
            if (appSecret.isBlank()) appSecret = (existing?.get("appSecret") as? String).orEmpty()
            if (token.isBlank() && appSecret.isBlank()) { AdminApi.fail(call, "AppID、Token/AppSecret 不能同时为空", 400); return@post }
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            val aiModel = body["aiModel"]?.jsonPrimitive?.content?.trim()?.ifBlank { "qtai-sj" } ?: "qtai-sj"
            val systemPrompt = body["systemPrompt"]?.jsonPrimitive?.content ?: ""
            val welcome = body["welcome"]?.jsonPrimitive?.content ?: ""
            val id = database.upsertQqBot(appid, token, appSecret, useSandbox, name, enabled, aiModel, systemPrompt, welcome)
            // 保存后立即按启用状态拉起/停止
            val fresh = database.getQqBotById(id)
            if (fresh != null) {
                if (enabled) {
                    com.qitong.gateway.qq.QqBotManager.startBot(com.qitong.gateway.qq.QqBot(
                        id = id, appid = appid, token = token, appSecret = appSecret, useSandbox = useSandbox,
                        name = name, enabled = true, aiModel = aiModel, systemPrompt = systemPrompt, welcome = welcome
                    ))
                } else {
                    com.qitong.gateway.qq.QqBotManager.stopBot(id)
                }
            }
            AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/qq/bots/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@delete }
            com.qitong.gateway.qq.QqBotManager.stopBot(id)
            database.deleteQqBot(id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/qq/bots/{id}/toggle") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@post }
            val row = database.getQqBotById(id) ?: run { AdminApi.fail(call, "机器人不存在", 404); return@post }
            val nowOn = !(row["enabled"] as Boolean)
            database.setQqBotEnabled(id, nowOn)
            if (nowOn) com.qitong.gateway.qq.QqBotManager.restartBot(id)
            else com.qitong.gateway.qq.QqBotManager.stopBot(id)
            AdminApi.ok(call, mapOf("enabled" to nowOn), if (nowOn) "已启用" else "已停用")
        }
        post("/api/qq/bots/{id}/restart") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@post }
            com.qitong.gateway.qq.QqBotManager.restartBot(id)
            AdminApi.ok(call, null, "已重启")
        }
        get("/api/qq/groups") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可查看群配置", 403); return@get }
            AdminApi.ok(call, database.getQqGroups(), "ok")
        }
        post("/api/qq/groups/update") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可修改群配置", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (groupOpenid.isBlank()) { AdminApi.fail(call, "groupOpenid 不能为空", 400); return@post }
            val aiEnabled = body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val welcomeEnabled = body["welcomeEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val greeting = body["greeting"]?.jsonPrimitive?.content
            val adminMute = body["adminMute"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val adminKick = body["adminKick"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val adminManage = body["adminManage"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val groupName = body["groupName"]?.jsonPrimitive?.content
            val groupPrompt = body["groupPrompt"]?.jsonPrimitive?.content
            // ★ v1.318.11 补上 cardMode：原来 API 完全忽略该字段，后台存了也永远改不了卡片/文本模式
            val cardMode = body["cardMode"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            database.updateQqGroup(groupOpenid, aiEnabled, welcomeEnabled, greeting, adminMute, adminKick, adminManage, groupName, groupPrompt, cardMode)
            AdminApi.ok(call, null, "群配置已保存")
        }
        // 删除群配置（含该群下用户记录）
        delete("/api/qq/groups/{openid}") {
            val openid = call.parameters["openid"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqGroup(openid)
            AdminApi.ok(call, null, "群已删除")
        }
        // 删除单个用户
        delete("/api/qq/users/{openid}") {
            val openid = call.parameters["openid"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqUser(openid)
            AdminApi.ok(call, null, "用户已删除")
        }
        // 按群设置用户权限（群隔离）
        post("/api/qq/users/perm-group") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val level = body["level"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val flags = body["flags"]?.jsonPrimitive?.content ?: ""
            database.setQqUserPermByGroup(openid, groupOpenid, level, flags)
            AdminApi.ok(call, null, "权限已保存")
        }
        // ============ ★ v1.166 微信用户管理（对齐 QQ 全套接口） ============
        // 微信用户列表（含 openid/备注/绑定账号/权限/创建时间）
        get("/api/weixin/users") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getWeixinUsers(), "ok")
        }
        // 微信用户权限设置（level: 0禁止 1查询 2操作 3管理 4全部）
        post("/api/weixin/users/perm") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            val level = body["level"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            database.setWeixinUserPerm(openid, level)
            AdminApi.ok(call, null, "权限已保存")
        }
        // 更新微信用户（备注/权限）
        post("/api/weixin/users/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            val displayName = body["displayName"]?.jsonPrimitive?.content?.trim()
            val permLevel = body["permLevel"]?.jsonPrimitive?.content?.toIntOrNull()
            val permFlags = body["permFlags"]?.jsonPrimitive?.content
            database.updateWeixinUser(openid, displayName, permLevel, permFlags)
            AdminApi.ok(call, null, "用户已更新")
        }
        // 删除微信用户（解绑）
        delete("/api/weixin/users/{openid}") {
            val openid = call.parameters["openid"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteWeixinUser(openid)
            AdminApi.ok(call, null, "用户已删除")
        }
        // ★ v1.166 微信用户记忆明细（对齐 QQ memory/detail；支持 botId 区分多 bot）
        get("/api/weixin/users/memory/detail") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            AdminApi.ok(call, database.getWxBrainMemoryItems(openid, limit = 100, botId = botId), "ok")
        }
        // ★ v1.166 删除微信用户单条记忆
        delete("/api/weixin/users/memory/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteWxBrainMemoryById(id)
            AdminApi.ok(call, null, "该条记忆已删除")
        }
        // ============ 微信 ilink 机器人（v69，对齐 QQ 管理） ============
        get("/api/weixin/bots") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val list = database.getWeixinBots().map { b ->
                val st = com.qitong.gateway.weixin.WeixinBotManager.statusOf(b.id)
                mapOf(
                    "id" to b.id, "name" to b.name, "enabled" to b.enabled,
                    "aiModel" to b.aiModel, "ilinkBotId" to b.ilinkBotId,
                    "systemPrompt" to (b.systemPrompt ?: ""),
                    "hasToken" to b.botToken.isNotBlank(),
                    "online" to (st.status == com.qitong.gateway.weixin.WeixinBotStatus.ONLINE),
                    "status" to st.status.name, "lastError" to st.lastError,
                    "messagesHandled" to st.messagesHandled
                )
            }
            AdminApi.ok(call, list, "ok")
        }
        get("/api/weixin/qrcode") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            try {
                val (qrcode, url) = com.qitong.gateway.weixin.WeixinBotManager.getQrCode()
                AdminApi.ok(call, mapOf("qrcode" to qrcode, "qrcodeUrl" to url), "二维码已生成（5分钟内有效）")
            } catch (e: Exception) {
                AdminApi.fail(call, "二维码获取失败：${e.message}", 500)
            }
        }
        // ★ v69b 扫码确认闭环：轮询直到微信 bot 扫码 confirmed，自动保存并启动
        post("/api/weixin/qrcode/confirm") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val qrcode = body["qrcode"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (qrcode.isBlank()) { AdminApi.fail(call, "缺少 qrcode 参数", 400); return@post }
            // 长轮询最多 5 分钟：用协程跑避免阻塞请求线程（简化：直接同步最多 35s 轮询几轮，前端定时刷新）
            AdminApi.ok(call, mapOf("result" to com.qitong.gateway.weixin.WeixinBotManager.confirmQrLogin(qrcode)), "ok")
        }
        post("/api/weixin/bots") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
            // ★ v70 编辑保存不覆盖 token：botToken 为空且已存在 → 保留原 token（防止编辑后机器人死）
            val old = if (id > 0) database.getWeixinBotById(id) else null
            val newToken = body["botToken"]?.jsonPrimitive?.content ?: ""
            val botToken = if (newToken.isBlank() && old != null) old.botToken else newToken
            val bot = com.qitong.gateway.weixin.WeixinBot(
                id = id,
                name = body["name"]?.jsonPrimitive?.content ?: "微信机器人",
                botToken = botToken,
                ilinkBotId = body["ilinkBotId"]?.jsonPrimitive?.content ?: old?.ilinkBotId ?: "",
                enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: (old?.enabled ?: true),
                aiModel = body["aiModel"]?.jsonPrimitive?.content ?: "qtai-sj",
                systemPrompt = body["systemPrompt"]?.jsonPrimitive?.content ?: ""
            )
            database.saveWeixinBot(bot)
            // ★ v70 保存后取真实 id（不能用 name 匹配——重名会取错）
            val saved = if (id > 0) {
                database.getWeixinBotById(id)
            } else {
                database.getWeixinBots().lastOrNull { it.ilinkBotId == bot.ilinkBotId && it.name == bot.name }
            } ?: bot
            if (saved.enabled && saved.botToken.isNotBlank()) com.qitong.gateway.weixin.WeixinBotManager.startBot(saved)
            else com.qitong.gateway.weixin.WeixinBotManager.stopBot(saved.id)
            AdminApi.ok(call, mapOf("id" to saved.id, "token" to saved.botToken.isNotBlank()), "微信机器人已保存")
        }
        delete("/api/weixin/bots/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            com.qitong.gateway.weixin.WeixinBotManager.stopBot(id)
            database.deleteWeixinBot(id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/weixin/bots/{id}/restart") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            com.qitong.gateway.weixin.WeixinBotManager.restartBot(id)
            AdminApi.ok(call, null, "已重连")
        }
        // ★ v69e 启停切换
        post("/api/weixin/bots/{id}/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val bot = database.getWeixinBotById(id) ?: run { AdminApi.fail(call, "机器人不存在", 404); return@post }
            val nowOn = !bot.enabled
            database.saveWeixinBot(bot.copy(enabled = nowOn))
            if (nowOn) com.qitong.gateway.weixin.WeixinBotManager.startBot(bot.copy(enabled = true))
            else com.qitong.gateway.weixin.WeixinBotManager.stopBot(id)
            AdminApi.ok(call, mapOf("enabled" to nowOn), if (nowOn) "已启用" else "已停用")
        }
        get("/api/weixin/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getWeixinLogs(limit = 200), "ok")
        }
        // ★ v72 微信动态概览（对齐 QQ overview）
        get("/api/weixin/overview") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val bots = database.getWeixinBots()
            val totalMsgs = com.qitong.gateway.weixin.WeixinBotManager.allStatus().values.sumOf { it.messagesHandled }
            val onlineCount = com.qitong.gateway.weixin.WeixinBotManager.allStatus().values.count { it.status == com.qitong.gateway.weixin.WeixinBotStatus.ONLINE }
            // ★ v87 实时动态：最近微信日志（消息/状态/命令）供动态预览流展示
            val recent = database.getWeixinLogs(20).map { l ->
                val lt = l["type"] as? String ?: "info"
                mapOf(
                    "type" to if (lt == "bot_status") "status" else if (lt == "think") "think" else lt,
                    "content" to ((l["content"] as? String) ?: ""),
                    "createdAt" to ((l["created_at"] as? Number)?.toLong() ?: 0L)
                )
            }
            AdminApi.ok(call, mapOf(
                "bots" to bots.map { b ->
                    val st = com.qitong.gateway.weixin.WeixinBotManager.statusOf(b.id)
                    mapOf("id" to b.id, "name" to b.name, "online" to (st.status == com.qitong.gateway.weixin.WeixinBotStatus.ONLINE),
                        "status" to st.status.name, "lastError" to st.lastError, "messagesHandled" to st.messagesHandled)
                },
                "overview" to mapOf("totalMessages" to totalMsgs, "onlineBots" to onlineCount, "totalBots" to bots.size),
                "recent" to recent
            ), "ok")
        }
        // ★ v72 微信日志单条删除
        delete("/api/weixin/logs/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteWeixinLog(id)
            AdminApi.ok(call, null, "日志已删除")
        }
        // ★ v72 微信日志清空
        post("/api/weixin/logs/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            database.clearWeixinLogs()
            AdminApi.ok(call, null, "日志已清空")
        }

        // ===== ★ v1.218 平台设置（QQ/微信/公众号 三渠道 AI开关/消息记录/主动问候/欢迎语/模型/人设） =====
        get("/api/platform/settings") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val channel = call.request.queryParameters["channel"] ?: ""
            if (channel !in listOf("qq", "weixin", "mp")) { AdminApi.fail(call, "channel 必须是 qq/weixin/mp", 400); return@get }
            AdminApi.ok(call, database.getPlatformSettings(channel), "ok")
        }
        post("/api/platform/settings") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val channel = body["channel"]?.jsonPrimitive?.content ?: ""
            if (channel !in listOf("qq", "weixin", "mp")) { AdminApi.fail(call, "channel 必须是 qq/weixin/mp", 400); return@post }
            val updates = mutableMapOf<String, Any?>()
            body["aiEnabled"]?.jsonPrimitive?.content?.let { updates["aiEnabled"] = it.toBoolean() }
            body["msgRecord"]?.jsonPrimitive?.content?.let { updates["msgRecord"] = it.toBoolean() }
            body["proactiveEnabled"]?.jsonPrimitive?.content?.let { updates["proactiveEnabled"] = it.toBoolean() }
            body["groupJoin"]?.jsonPrimitive?.content?.let { updates["groupJoin"] = it.toBoolean() }
            body["groupJoinProb"]?.jsonPrimitive?.content?.toIntOrNull()?.let { updates["groupJoinProb"] = it }
            body["atReply"]?.jsonPrimitive?.content?.let { updates["atReply"] = it.toBoolean() }
            body["wakePrefix"]?.jsonPrimitive?.content?.let { updates["wakePrefix"] = it }
            body["ignoreAtAll"]?.jsonPrimitive?.content?.let { updates["ignoreAtAll"] = it.toBoolean() }
            body["ignoreSelf"]?.jsonPrimitive?.content?.let { updates["ignoreSelf"] = it.toBoolean() }
            body["c2cAuto"]?.jsonPrimitive?.content?.let { updates["c2cAuto"] = it.toBoolean() }
            body["noPermReply"]?.jsonPrimitive?.content?.let { updates["noPermReply"] = it.toBoolean() }
            body["quoteReply"]?.jsonPrimitive?.content?.let { updates["quoteReply"] = it.toBoolean() }
            body["blacklist"]?.jsonPrimitive?.content?.let { updates["blacklist"] = it }
            body["whitelist"]?.jsonPrimitive?.content?.let { updates["whitelist"] = it }
            body["joinCooldownSec"]?.jsonPrimitive?.content?.toIntOrNull()?.let { updates["joinCooldownSec"] = it }
            body["replyFreqLimit"]?.jsonPrimitive?.content?.toIntOrNull()?.let { updates["replyFreqLimit"] = it }
            body["atAsker"]?.jsonPrimitive?.content?.let { updates["atAsker"] = it.toBoolean() }
            body["welcome"]?.jsonPrimitive?.content?.let { updates["welcome"] = it }
            body["aiModel"]?.jsonPrimitive?.content?.let { updates["aiModel"] = it }
            body["systemPrompt"]?.jsonPrimitive?.content?.let { updates["systemPrompt"] = it }
            database.setPlatformSettings(channel, updates)
            AdminApi.ok(call, database.getPlatformSettings(channel), "设置已保存")
        }

        // ===== ★ v1.218 统一消息记录中心（QQ/微信/公众号 三渠道收发记录查询/清空） =====
        get("/api/platform/messages") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val channel = call.request.queryParameters["channel"] ?: ""
            val direction = call.request.queryParameters["direction"] ?: ""
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            AdminApi.ok(call, database.getPlatformMessages(channel, direction, limit), "ok")
        }
        post("/api/platform/messages/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body: JsonObject? = runCatching { call.receiveJsonObjectLoose() }.getOrNull()
            val channel = body?.get("channel")?.jsonPrimitive?.content ?: ""
            val n = database.clearPlatformMessages(channel)
            AdminApi.ok(call, null, "已清空 $n 条消息记录")
        }

        // ===== ★ v1.218 插件系统（目录扫描/热重载/on_message/市场预留） =====
        get("/api/plugins") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, mapOf("plugins" to com.qitong.gateway.plugin.PluginManager.list().map { p ->
                mapOf("id" to p.id, "name" to p.name, "version" to p.version, "desc" to p.desc,
                    "author" to p.author, "enabled" to p.enabled, "triggers" to p.triggers,
                    "commands" to p.commands, "match" to p.match, "cooldown" to p.cooldown, "priority" to p.priority,
                    "action" to p.action, "content" to p.content,
                    "tool" to p.tool, "toolName" to p.toolName, "toolDesc" to p.toolDesc)
            }), "ok")
        }
        // ★ v1.239 插件调试：直接模拟一条消息走插件匹配，返回命中结果（不真的发消息）
        post("/api/plugins/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val text = body["text"]?.jsonPrimitive?.content ?: ""
            val channel = body["channel"]?.jsonPrimitive?.content ?: "qq"
            val r = com.qitong.gateway.plugin.PluginManager.onMessage(text, channel, "test_user", "test_group", "测试同学")
            AdminApi.ok(call, mapOf("hit" to (r != null), "reply" to (r ?: "")), if (r == null) "没有插件命中（会继续走 AI）" else "命中插件")
        }

        // ★ v1.240 市场列表（结构化，供后台卡片式市场渲染）
        get("/api/plugins/market/list") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val url = call.request.queryParameters["url"]?.takeIf { it.isNotBlank() }
                ?: "https://cdn.jsdelivr.net/gh/qtgf520/Docker-qitong-ai-gateway@master/market/plugins.json"
            AdminApi.ok(call, mapOf("url" to url, "plugins" to com.qitong.gateway.plugin.PluginManager.marketList(url)), "ok")
        }

        // ★ v1.250 插件工具化：给模型/外部 Agent 用的工具清单与调用
        get("/api/plugins/tools") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.plugin.PluginManager.toolSpecs().map { Json.parseToJsonElement(it.toString()) }, "ok")
        }
        post("/api/plugins/invoke") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "缺少工具名", 400); return@post }
            val argsObj = body["args"]?.jsonObject
            val args = argsObj?.keys?.associateWith { argsObj[it]?.jsonPrimitive?.contentOrNull ?: "" } ?: emptyMap()
            val r = com.qitong.gateway.plugin.PluginManager.invokeTool(name, args, "admin", u.id.toString())
                ?: run { AdminApi.fail(call, "工具不存在或未开启 tool：$name", 404); return@post }
            AdminApi.ok(call, mapOf("result" to r), "ok")
        }
        post("/api/plugins/reload") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            AdminApi.ok(call, null, com.qitong.gateway.plugin.PluginManager.reload())
        }
        post("/api/plugins/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            val ok = com.qitong.gateway.plugin.PluginManager.setEnabled(id, enabled)
            if (ok) AdminApi.ok(call, null, "插件 ${if (enabled) "已启用" else "已停用"}")
            else AdminApi.fail(call, "插件不存在", 404)
        }
        post("/api/plugins/remove") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content ?: ""
            val ok = com.qitong.gateway.plugin.PluginManager.remove(id)
            if (ok) AdminApi.ok(call, null, "插件已卸载")
            else AdminApi.fail(call, "插件不存在", 404)
        }
        post("/api/plugins/install") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val url = body["url"]?.jsonPrimitive?.content ?: ""
            val msg = com.qitong.gateway.plugin.PluginManager.installFromUrl(url)
            if (msg.startsWith("✅")) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg)
        }

        post("/api/plugins/market") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val url = body["url"]?.jsonPrimitive?.content ?: ""
            val install = body["install"]?.jsonPrimitive?.content?.toBoolean() == true
            AdminApi.ok(call, null, com.qitong.gateway.plugin.PluginManager.marketPull(url, install))
        }

        // ===== ★ v1.218 Telegram 平台适配器（多平台架构第一站） =====
        get("/api/tg/status") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, mapOf("status" to com.qitong.gateway.tg.TgBotManager.status()), "ok")
        }
        post("/api/tg/bot") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val token = body["botToken"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (token.isBlank()) { AdminApi.fail(call, "botToken 必填（Telegram @BotFather 创建）", 400); return@post }
            val cur = database.getConfig("tg_bots", "").split(",").filter { it.isNotBlank() }.toMutableList()
            if (cur.contains(token)) AdminApi.ok(call, null, "Telegram bot 已存在")
            else {
                cur.add(token)
                database.setConfig("tg_bots", cur.joinToString(","))
                val b = com.qitong.gateway.tg.TgBotManager.TgBot(System.currentTimeMillis() % 100000, "tg-" + token.takeLast(8), token, true)
                com.qitong.gateway.tg.TgBotManager.startBot(b)
                AdminApi.ok(call, null, "Telegram bot 已保存并启动（长轮询收消息→网关 AI 回复）")
            }
        }

        // QQ 动态概览（流动面板数据源）
        get("/api/qq/overview") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val bots = database.getQqBots().map { b ->
                val st = com.qitong.gateway.qq.QqBotManager.statusOf(b["id"] as Long)
                mapOf("id" to b["id"], "name" to b["name"], "appid" to b["appid"],
                    "aiModel" to (b["aiModel"] ?: "qtai-sj"),
                    "systemPrompt" to (b["systemPrompt"] ?: ""),
                    "welcome" to (b["welcome"] ?: ""),
                    "online" to (st.status == com.qitong.gateway.qq.QqBotStatus.ONLINE),
                    "messagesHandled" to st.messagesHandled, "lastError" to st.lastError)
            }
            val ov = database.qqOverview()
            val recent = database.getQqLogs(limit = 30)
            AdminApi.ok(call, mapOf("overview" to ov, "bots" to bots, "recent" to recent), "ok")
        }
        // ===== 沙盒 Linux 终端（临时会话，仅管理员） =====
        get("/api/terminal/sessions") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            // ★ v79 沙盒用户隔离：管理员看全部
            val list = com.qitong.gateway.http.TerminalManager.list().map { s ->
                mapOf("id" to s.id, "label" to s.label, "createdAt" to s.createdAt, "lastActiveAt" to s.lastActiveAt, "commands" to s.commands, "output" to s.output.toString(), "ttlMinutes" to s.ttlMinutes, "ownerUserId" to s.ownerUserId)
            }
            AdminApi.ok(call, list, "ok")
        }
        post("/api/terminal/create") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val label = body["label"]?.jsonPrimitive?.content?.trim().orEmpty()
            val ttl = body["ttlMinutes"]?.jsonPrimitive?.content?.toIntOrNull() ?: 30
            // ★ v79 沙盒用户隔离：创建时记录归属人
            val s = com.qitong.gateway.http.TerminalManager.create(label, ttl, u.id)
            val ttlTxt = if (ttl == 0) "永久" else "${ttl} 分钟"
            val msg = if (ttl == 0) "终端已创建（永久会话，不会自动清理）" else "终端已创建（$ttlTxt 无操作自动清理）"
            AdminApi.ok(call, mapOf("id" to s.id, "label" to s.label, "ttlMinutes" to s.ttlMinutes, "ownerUserId" to s.ownerUserId), msg)
        }
        // 调整终端会话时长（0=永久；>0=分钟）
        post("/api/terminal/set-ttl") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content.orEmpty()
            val ttl = body["ttlMinutes"]?.jsonPrimitive?.content?.toIntOrNull() ?: 30
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            // ★ v79 归属校验
            if (!com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作该终端", 403); return@post }
            if (com.qitong.gateway.http.TerminalManager.setTtl(id, ttl)) {
                AdminApi.ok(call, mapOf("ttlMinutes" to ttl), if (ttl == 0) "已设为永久会话（不会自动清理）" else "已设为 $ttl 分钟无操作自动清理")
            } else AdminApi.fail(call, "会话不存在", 404)
        }
        // ★ v1.174 Linux 系统安装状态（面板轮询进度）
        get("/api/linux/distros") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.http.LinuxSystemManager.allInstallStates(), "ok")
        }
        post("/api/linux/install") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可安装系统", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val distroId = body["distroId"]?.jsonPrimitive?.content?.trim().orEmpty()
            val (okd, msg) = com.qitong.gateway.http.LinuxSystemManager.install(distroId)
            if (okd) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg, 400)
        }
        post("/api/linux/remove") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可卸载系统", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val distroId = body["distroId"]?.jsonPrimitive?.content?.trim().orEmpty()
            val (okd, msg) = com.qitong.gateway.http.LinuxSystemManager.remove(distroId)
            if (okd) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg, 400)
        }
        // Linux 会话管理（创建/列表/执行/删除/设置永久；仅管理员，防普通用户开 shell）
        get("/api/linux/sessions") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.http.LinuxSystemManager.linuxSessionsJson(if (u.role == "admin") 0L else u.id), "ok")
        }
        post("/api/linux/create") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val distroId = body["distroId"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (distroId.isBlank()) { AdminApi.fail(call, "请选择系统（如 alpine/debian）", 400); return@post }
            val label = body["label"]?.jsonPrimitive?.content?.trim().orEmpty()
            val s = com.qitong.gateway.http.LinuxSystemManager.create(distroId, label, if (u.role == "admin") 0L else u.id)
            AdminApi.ok(call, mapOf("id" to s.id, "label" to s.label, "distroId" to s.distroId), "Linux 终端已创建")
        }
        post("/api/linux/exec") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            val cmd = body["cmd"]?.jsonPrimitive?.content.orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            if (!com.qitong.gateway.http.LinuxSystemManager.canAccess(id, if (u.role == "admin") 0L else u.id)) { AdminApi.fail(call, "无权操作该 Linux 终端", 403); return@post }
            val (okd, out) = com.qitong.gateway.http.LinuxSystemManager.execLinux(id, cmd)
            if (okd) AdminApi.ok(call, mapOf("output" to out, "id" to id), "ok") else AdminApi.fail(call, out, 400)
        }
        post("/api/linux/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            if (!com.qitong.gateway.http.LinuxSystemManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作", 403); return@post }
            val s = com.qitong.gateway.http.LinuxSystemManager.getSession(id)
            if (s != null && s.permanent) { AdminApi.fail(call, "该终端为永久终端，不可删除", 400); return@post }
            com.qitong.gateway.http.LinuxSystemManager.removeSession(id)
            AdminApi.ok(call, null, "已删除 Linux 终端")
        }
        post("/api/linux/set-permanent") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            val permanent = body["permanent"]?.let {
                when { it is JsonPrimitive -> it.content == "true" || it.content == "1"; else -> false }
            } ?: false
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            if (com.qitong.gateway.http.LinuxSystemManager.setPermanent(id, permanent)) {
                AdminApi.ok(call, mapOf("permanent" to permanent), if (permanent) "已设为永久终端（不自动清理、不可删除）" else "已取消永久（超时自动清理）")
            } else AdminApi.fail(call, "操作失败（永久终端不可取消或会话不存在）", 400)
        }
        // ★ v1.174 Agent 实时运行状态（沙盒可视化；管理员=全部，普通用户=自己的）
        // ★ v1.232 P0-B：?include=interrupted 时合并库里上次中断记录
        get("/api/agent/runs") {
            val u = call.requireAuth(database) ?: return@get
            val includeInterrupted = call.request.queryParameters["include"] == "interrupted"
            AdminApi.ok(call, com.qitong.gateway.http.AgentRunTracker.snapshot(if (u.role == "admin") 0L else u.id, includeInterrupted), "ok")
        }
        // AI 智能操作终端：自然语言 -> 大模型生成命令 -> 执行
        post("/api/terminal/ai-exec") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val req = body["req"]?.jsonPrimitive?.content?.trim().orEmpty()
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (req.isBlank()) { AdminApi.fail(call, "请描述你的需求", 400); return@post }
            // ★ v79 沙盒用户隔离：创建/复用时带归属
            val sessionId = if (id.isNotBlank() && com.qitong.gateway.http.TerminalManager.get(id) != null &&
                com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) id
                else com.qitong.gateway.http.TerminalManager.create("AI终端-" + u.username, 30, u.id).id
            // 2) 大模型把自然语言转成 Linux 命令（网关本机 /v1/chat/completions）
            val cmd = com.qitong.gateway.http.AiTermHelper.genCommand(req)
            if (cmd.isBlank()) { AdminApi.fail(call, "AI 无法生成命令，换个说法试试", 400); return@post }
            // 3) 危险拦截
            val dangerous = listOf("rm -rf /", "mkfs", "dd if=", "shutdown", "reboot", ":(){", "format", "fdisk")
            if (dangerous.any { cmd.contains(it) }) { AdminApi.fail(call, "⛔ 生成命令涉及危险操作已拦截", 400); return@post }
            // 4) 执行
            val (ok, out) = com.qitong.gateway.http.TerminalManager.exec(sessionId, cmd)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "AI终端", "需求:$req -> 命令:$cmd", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("cmd" to cmd, "sessionId" to sessionId, "output" to out), "ok")
        }
        post("/api/terminal/exec") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content.orEmpty()
            val cmd = body["cmd"]?.jsonPrimitive?.content.orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            // ★ v79 归属校验
            if (!com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作该终端", 403); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.exec(id, cmd)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端执行", "会话$id 执行: $cmd", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        post("/api/terminal/close") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content.orEmpty()
            // ★ v79 归属校验
            val closed = if (id.isBlank()) { com.qitong.gateway.http.TerminalManager.closeAll(); true }
                else if (!com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作该终端", 403); return@post }
                else com.qitong.gateway.http.TerminalManager.close(id)
            AdminApi.ok(call, null, if (closed) "终端已关闭" else "会话不存在")
        }
        // ===== ★ v1.290 实时终端（真实时滚动日志，对齐 OpenClaw 那套终端体感） =====
        // 1) 启动长命令（后台跑，立即返回 taskId；输出边走边存，不等结束）
        post("/api/terminal/run-async") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val cmd = body["cmd"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (cmd.isBlank()) { AdminApi.fail(call, "命令为空", 400); return@post }
            val msg = com.qitong.gateway.http.TerminalManager.startAsync(cmd)
            if (!msg.startsWith("✅")) { AdminApi.fail(call, msg, 400); return@post }
            val taskId = msg.lineSequence().firstOrNull { it.contains("ID:") }?.substringAfter("ID:")?.trim().orEmpty()
            database.addOpLog(u.id, u.username, "终端", "异步执行: ${cmd.take(120)}", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("taskId" to taskId, "cmd" to cmd, "msg" to msg), "已启动（输出实时可查）")
        }
        // 2) 实时流（SSE）：?id=task-xxxx&offset=0 ，每 300ms 推新增输出，任务结束自动关闭
        //    ★ v1.290 鉴权修正：浏览器原生 EventSource 无法携带 Authorization 头，
        //      因此这里额外接受 ?token=xxx（与 Bearer 等价），否则前端 SSE 一律 401。
        get("/api/terminal/stream") {
            val qToken = call.request.queryParameters["token"]?.trim()?.takeIf { it.isNotBlank() }
            val qUser = qToken?.let { com.qitong.gateway.auth.AuthManager.getUserByToken(database, it) }
            val u = qUser ?: call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            if (!com.qitong.gateway.security.SecurityGuard.allowRate(call.request.local.remoteHost, 120, "term-stream")) {
                AdminApi.fail(call, "请求过于频繁，请稍后再试", 429); return@get
            }
            val id = call.request.queryParameters["id"]?.trim().orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "缺少 id", 400); return@get }
            if (com.qitong.gateway.http.TerminalManager.asyncStatusData(id) == null) {
                AdminApi.fail(call, "任务不存在（$id）", 404); return@get
            }
            var offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            call.response.headers.append("Cache-Control", "no-cache")
            call.response.headers.append("X-Accel-Buffering", "no") // 关 nginx 缓冲，保证真流式
            try {
                call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                    val enc = Charsets.UTF_8
                    // 首帧：任务元信息
                    val meta = com.qitong.gateway.http.TerminalManager.asyncStatusData(id)
                    runCatching {
                        val mb = "data: ${org.json.JSONObject(meta ?: emptyMap<String, Any?>()).put("type", "meta").toString()}\n\n".toByteArray(enc)
                        writeFully(mb, 0, mb.size); flush()
                    }
                    var idleTicks = 0
                    // ★ v1.290 硬上限：单条 SSE 最多挂 30 分钟，防连接被永久占用拖垮线程池
                    val deadLine = System.currentTimeMillis() + 30 * 60 * 1000L
                    while (System.currentTimeMillis() < deadLine) {
                        val delta = com.qitong.gateway.http.TerminalManager.asyncDelta(id, offset) ?: break
                        val (done, chunk, next) = delta
                        if (chunk.isNotEmpty()) {
                            offset = next
                            idleTicks = 0
                            // 多行输出按 SSE 规范逐行 data:
                            val payload = org.json.JSONObject()
                                .put("type", "out").put("chunk", chunk).put("offset", offset).put("done", done)
                                .toString()
                            val bytes = "data: $payload\n\n".toByteArray(enc)
                            runCatching { writeFully(bytes, 0, bytes.size); flush() }
                        } else {
                            idleTicks++
                            // 心跳，防中间代理 30s 断连
                            if (idleTicks % 20 == 0) {
                                val hb = "data: {\"type\":\"ping\"}\n\n".toByteArray(enc)
                                runCatching { writeFully(hb, 0, hb.size); flush() }
                            }
                        }
                        if (done && chunk.isEmpty()) {
                            val end = "data: {\"type\":\"end\",\"offset\":$offset,\"ok\":true}\n\n".toByteArray(enc)
                            runCatching { writeFully(end, 0, end.size); flush() }
                            break
                        }
                        Thread.sleep(300)
                    }
                }
            } catch (_: Exception) {
                // 客户端断开是常态（用户关页面），不当作错误
            }
        }
        // 3) 结构化状态（前端轮询兜底，SSE 不可用时用这个）
        get("/api/terminal/async-status") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val id = call.request.queryParameters["id"]?.trim().orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "缺少 id", 400); return@get }
            val data = com.qitong.gateway.http.TerminalManager.asyncStatusData(id)
                ?: run { AdminApi.fail(call, "任务不存在或已过期", 404); return@get }
            AdminApi.ok(call, data, "ok")
        }
        // 4) 异步任务列表（排查用）
        get("/api/terminal/async-list") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.http.TerminalManager.listAsync(), "ok")
        }
        // 5) ★ v1.290 中止异步任务（长命令打断，不用干等 5 分钟超时）
        post("/api/terminal/async-stop") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "缺少 id", 400); return@post }
            val (found, msg) = com.qitong.gateway.http.TerminalManager.stopAsync(id)
            if (!found) { AdminApi.fail(call, msg, 404); return@post }
            database.addOpLog(u.id, u.username, "终端", "中止异步任务: $id", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to id), msg)
        }
        // ===== ★ v1.104 终端文件管理（真实服务器目录，即容器挂载卷） =====
        get("/api/terminal/files") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val path = call.request.queryParameters["path"] ?: "/data/qitong"
            AdminApi.ok(call, mapOf("path" to path, "output" to com.qitong.gateway.http.TerminalManager.listDir(path).second), "ok")
        }
        post("/api/terminal/file/read") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank()) { AdminApi.fail(call, "路径为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.readFile(path)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            AdminApi.ok(call, mapOf("path" to path, "content" to out), "ok")
        }
        post("/api/terminal/file/write") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            val content = body["content"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank()) { AdminApi.fail(call, "路径为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.writeFile(path, content)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端文件", "写入 $path", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("path" to path), out)
        }
        post("/api/terminal/file/glob") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val path = body["path"]?.jsonPrimitive?.content ?: "/data/qitong"
            val kw = body["keyword"]?.jsonPrimitive?.content.orEmpty()
            val (ok, out) = com.qitong.gateway.http.TerminalManager.globFiles(path, kw)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        // ★ v1.104 文件重命名/删除（文件管理器增强）
        post("/api/terminal/file/rename") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            val newName = body["newName"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank() || newName.isBlank()) { AdminApi.fail(call, "路径/新名称不能为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.renameFile(path, newName)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端文件", "重命名 $path → $newName", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), out)
        }
        post("/api/terminal/file/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank()) { AdminApi.fail(call, "路径为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.deleteFile(path)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端文件", "删除 $path", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), out)
        }
        // ===== ★ v1.104 SSH 远程终端（本地沙盒 + 远程SSH 多后端） =====
        get("/api/terminal/ssh/list") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.http.TerminalManager.listSshConfigs(), "ok")
        }
        post("/api/terminal/ssh/save") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val cfg = com.qitong.gateway.http.TerminalManager.SshConfig(
                name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty(),
                host = body["host"]?.jsonPrimitive?.content?.trim().orEmpty(),
                port = body["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 22,
                username = body["username"]?.jsonPrimitive?.content?.trim().orEmpty(),
                password = body["password"]?.jsonPrimitive?.content ?: ""
            )
            if (!com.qitong.gateway.http.TerminalManager.saveSshConfig(cfg)) { AdminApi.fail(call, "名称/主机/用户名不能为空", 400); return@post }
            database.addOpLog(u.id, u.username, "SSH配置", "保存 ${cfg.name} -> ${cfg.host}", call.request.local.remoteHost)
            AdminApi.ok(call, null, "SSH 配置已保存")
        }
        post("/api/terminal/ssh/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content.orEmpty()
            AdminApi.ok(call, null, if (com.qitong.gateway.http.TerminalManager.deleteSshConfig(name)) "已删除" else "配置不存在")
        }
        post("/api/terminal/ssh/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content.orEmpty()
            val (ok, out) = com.qitong.gateway.http.TerminalManager.sshTest(name)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        post("/api/terminal/ssh/exec") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content.orEmpty()
            val cmd = body["cmd"]?.jsonPrimitive?.content.orEmpty()
            val workdir = body["workdir"]?.jsonPrimitive?.content.orEmpty()
            val (ok, out) = com.qitong.gateway.http.TerminalManager.sshExec(name, cmd, workdir)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "SSH执行", "$name: $cmd", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        // ===== 技能库（独立管理界面：触发器 -> 动作） =====
        get("/api/skills") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getSkills(if (u.role == "admin") 0 else u.id), "ok")
        }
        post("/api/skills") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && !AdminApi.hasPerm(u, AdminApi.Perm.SYS_SPEED)) { AdminApi.fail(call, "仅管理员可管理技能", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val trigger = body["trigger"]?.jsonPrimitive?.content?.trim().orEmpty()
            val matchType = body["matchType"]?.jsonPrimitive?.content ?: "exact"
            val action = body["action"]?.jsonPrimitive?.content ?: "skill"
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            // v48：技能启停切换时只传 id+enabled（name/trigger 可为空）
            if (id == null && name.isBlank() && trigger.isBlank()) { AdminApi.fail(call, "名称或触发词不能为空", 400); return@post }
            val sid = database.saveSkill(id, name, trigger, matchType, action, content, enabled, if (u.role == "admin") 0 else u.id)
            AdminApi.ok(call, mapOf("id" to sid), "技能已保存")
        }
        delete("/api/skills/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteSkill(id)
            AdminApi.ok(call, null, "技能已删除")
        }
        // 测试技能执行
        post("/api/skills/run") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val skillId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "技能ID无效", 400); return@post }
            val skill = database.getSkills(0).firstOrNull { it["id"] as Long == skillId }
                ?: run { AdminApi.fail(call, "技能不存在", 404); return@post }
            val result = com.qitong.gateway.http.WorkflowEngine.runStep(database, skill["action"] as? String ?: "reply", skill["content"] as? String ?: "")
            AdminApi.ok(call, mapOf("result" to result), "ok")
        }

        // ★ v1.264 MCP 服务端：把网关全站能力以标准 MCP 协议暴露，供 Claude Desktop/Cursor/其他 Agent 远程调用
        //   端点：POST /mcp（JSON-RPC 2.0）；鉴权：Authorization: Bearer <网关API Key> 或管理员会话
        post("/mcp") {
            // ★ v1.264 用 receive<ByteArray>() 读原始字节（moduleWeb 装了 ContentNegotiation，receiveText 读不到 body）
            val body = runCatching { String(call.receive<ByteArray>(), Charsets.UTF_8) }.getOrElse { "" }
            // ★ v1.318.13 鉴权顺序：6 位账号授权码 → API Key（sk-xxx）→ 会话 Cookie/Header → 匿名只读降级
            //   注意：这里用 authUser（无副作用）而不是 requireAuth——后者会在未登录时直接回 401，
            //   而匿名只读降级要求「不带凭证也能查」，所以必须走无副作用的读取
            val ma = resolveMcpAuth(database, call)
            var userId = ma.userId
            var isAdmin = ma.isAdmin
            if (userId == 0L) {
                val u = call.authUser(database)
                if (u != null) { userId = u.id; isAdmin = u.role == "admin" }
            }
            val resp = com.qitong.gateway.http.McpServer.handle(
                database, body, userId, isAdmin,
                anonymous = userId <= 0L, accountLabel = ma.label
            )
            // 通知类请求无需响应体（返回 204）
            if (resp.isBlank()) { call.respondText("", ContentType.Application.Json, HttpStatusCode.NoContent); return@post }
            call.respondText(resp, ContentType.Application.Json)
        }
        // GET /mcp 用于探活/说明（部分客户端会先 GET）
        get("/mcp") {
            call.respondText(
                "{\"name\":\"qitong-gateway-mcp\",\"version\":\"" + com.qitong.gateway.model.AppInfo.version + "\",\"transport\":\"http-jsonrpc\",\"endpoint\":\"POST /mcp\",\"note\":\"需携带 Authorization: Bearer <6位账号授权码|网关API Key>；不带凭证=匿名只读查询\"}",
                ContentType.Application.Json
            )
        }

        // ===== MCP 服务器管理（独立界面：对接外部 MCP，编辑/删除/启停） =====
        get("/api/mcp") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getMcpConfigs(), "ok")
        }
        post("/api/mcp") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val serverType = body["serverType"]?.jsonPrimitive?.content ?: "http"
            val url = body["url"]?.jsonPrimitive?.content?.trim().orEmpty()
            val authToken = body["authToken"]?.jsonPrimitive?.content.orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            if (name.isBlank() || url.isBlank()) { AdminApi.fail(call, "名称和URL必填", 400); return@post }
            val mid = database.saveMcpConfig(id, name, serverType, url, authToken, enabled)
            AdminApi.ok(call, mapOf("id" to mid), "MCP已保存")
        }
        delete("/api/mcp/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteMcpConfig(id)
            AdminApi.ok(call, null, "MCP已删除")
        }
        // 测试 MCP 连接
        post("/api/mcp/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val url = body["url"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (url.isBlank()) { AdminApi.fail(call, "URL必填", 400); return@post }
            val ok = try {
                val req = okhttp3.Request.Builder().url(url).get().build()
                okhttp3.OkHttpClient.Builder().connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS).readTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
            } catch (e: Exception) { false }
            AdminApi.ok(call, mapOf("ok" to ok), if (ok) "MCP 连接正常" else "MCP 连接失败")
        }
        // ★ v48 MCP 工具列表：握手后列出该服务器可调用的所有工具（对齐 Kai 展开）
        get("/api/mcp/{id}/tools") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val cfg = database.getMcpConfigs().firstOrNull { (it["id"] as? Number)?.toLong() == id }
                ?: run { AdminApi.fail(call, "MCP不存在", 404); return@get }
            val server = com.qitong.gateway.sandbox.McpClient.McpServer(
                id,
                (cfg["name"] as? String ?: ""),
                (cfg["serverType"] as? String ?: "http"),
                (cfg["url"] as? String ?: ""),
                (cfg["authToken"] as? String ?: "")
            )
            // ★ v79 结构化返回（含入参 schema / 连接状态），前端渲染成展开面板
            val r = com.qitong.gateway.sandbox.McpClient.listToolsJson(server)
            val toolsJson: String = r.optJSONArray("tools")?.toString() ?: "[]"
            val okFlag: Boolean = r.optBoolean("ok")
            val errMsg: String = r.optString("error")
            AdminApi.ok(call, mapOf("tools" to toolsJson, "ok" to okFlag, "error" to errMsg), "ok")
        }

        // ===== ★ v1.318.13 MCP 总开关 + 工具总览（本站作为 MCP 服务端对外暴露的能力） =====
        get("/api/mcp/settings") {
            val u = call.requireAuth(database) ?: return@get
            val enabled = database.getConfig("mcp_server_enabled", "true").toBoolean()
            val knowledge = runCatching { org.json.JSONArray(com.qitong.gateway.sandbox.SandboxEngine.KNOWLEDGE_JSON) }.getOrNull()
            val total = knowledge?.length() ?: 0
            var readOnly = 0; var adminOnly = 0; var userAll = 0
            if (knowledge != null) {
                for (i in 0 until knowledge.length()) {
                    val f = knowledge.optJSONObject(i) ?: continue
                    if (f.optString("risk_level", "read") == "read" && f.optString("permission", "user") != "admin") readOnly++
                    if (f.optString("permission", "user") == "admin") adminOnly++ else userAll++
                }
            }
            val gwPort = database.getConfig("gateway_port", "18889")
            val reqHost = call.request.headers["Host"] ?: ""
            val domain = reqHost.substringBefore(":").trim()
            AdminApi.ok(call, mapOf(
                "enabled" to enabled,
                "toolTotal" to total,
                "toolReadOnly" to readOnly,
                "toolAdminOnly" to adminOnly,
                "toolUser" to userAll,
                "endpoint" to "/mcp",
                "gatewayEndpoint" to "http://<节点域名>:$gwPort/mcp",
                "currentHost" to domain,
                "authNote" to "不带凭证=匿名只读查询；带 Authorization: Bearer <6位账号授权码> = 按该账号权限操作",
                "isAdmin" to (u.role == "admin")
            ), "ok")
        }
        post("/api/mcp/settings") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            if (enabled == null) { AdminApi.fail(call, "enabled 必填（true/false）", 400); return@post }
            database.setConfig("mcp_server_enabled", if (enabled) "true" else "false")
            database.addOpLog(u.id, u.username, "MCP 管理开关", if (enabled) "启用" else "停用", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("enabled" to enabled), if (enabled) "MCP 服务已启用" else "MCP 服务已停用（外部接入将返回 403）")
        }
        // ===== ★ v1.318.13 账号授权码（6 位）管理：自己的码，管理员可看全部 =====
        get("/api/mcp/tokens") {
            val u = call.requireAuth(database) ?: return@get
            val all = call.request.queryParameters["all"] == "1" && u.role == "admin"
            val list = database.getMcpTokens(if (all) 0L else u.id)
            AdminApi.ok(call, mapOf("tokens" to list, "all" to all), "ok")
        }
        post("/api/mcp/tokens") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val rotate = body["rotate"]?.jsonPrimitive?.content?.toBoolean() ?: false
            val label = body["label"]?.jsonPrimitive?.content?.trim().orEmpty()
            val code = if (rotate) database.rotateMcpToken(u.id, label) else database.ensureMcpToken(u.id, label)
            database.addOpLog(u.id, u.username, if (rotate) "轮换 MCP 授权码" else "生成 MCP 授权码", "标签=$label", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("code" to code, "rotated" to rotate),
                if (rotate) "授权码已轮换（旧码立即失效）" else "授权码已就绪（6 位，可长期使用）")
        }
        post("/api/mcp/tokens/toggle") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val code = body["code"]?.jsonPrimitive?.content?.trim().orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            if (code.length != 6 || !code.all { it.isDigit() }) { AdminApi.fail(call, "授权码格式错误（需 6 位数字）", 400); return@post }
            val owner = database.getMcpTokens(0L).firstOrNull { it["code"] == code }?.get("ownerId") as? Long ?: 0L
            if (owner != u.id && u.role != "admin") { AdminApi.fail(call, "只能操作自己的授权码", 403); return@post }
            database.setMcpTokenEnabled(code, enabled)
            AdminApi.ok(call, null, if (enabled) "授权码已启用" else "授权码已停用")
        }
        delete("/api/mcp/tokens/{code}") {
            val u = call.requireAuth(database) ?: return@delete
            val code = call.parameters["code"]?.trim().orEmpty()
            if (code.length != 6 || !code.all { it.isDigit() }) { AdminApi.fail(call, "授权码格式错误", 400); return@delete }
            val owner = database.getMcpTokens(0L).firstOrNull { it["code"] == code }?.get("ownerId") as? Long ?: 0L
            if (owner != u.id && u.role != "admin") { AdminApi.fail(call, "只能删除自己的授权码", 403); return@delete }
            database.deleteMcpToken(code)
            AdminApi.ok(call, null, "授权码已删除")
        }
        // ===== ★ v1.318.13 MCP 全部工具清单（后台「查看全部工具清单」用） =====
        get("/api/mcp/tools-all") {
            val u = call.requireAuth(database) ?: return@get
            val knowledge = runCatching { org.json.JSONArray(com.qitong.gateway.sandbox.SandboxEngine.KNOWLEDGE_JSON) }.getOrNull()
            val tools = mutableListOf<Map<String, Any?>>()
            if (knowledge != null) {
                for (i in 0 until knowledge.length()) {
                    val f = knowledge.optJSONObject(i) ?: continue
                    val name = f.optString("function_name", "")
                    if (name.isBlank()) continue
                    tools.add(mapOf(
                        "name" to name,
                        "desc" to f.optString("desc", ""),
                        "permission" to f.optString("permission", "user"),
                        "risk" to f.optString("risk_level", "read")
                    ))
                }
            }
            AdminApi.ok(call, mapOf("tools" to tools, "count" to tools.size), "ok")
        }
        // ===== ★ v1.318.13 MCP 服务器批量操作（批量启用/停用/删除） =====
        post("/api/mcp/batch") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val action = body["action"]?.jsonPrimitive?.content?.trim().orEmpty()
            val ids = body["ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content.toLongOrNull() } ?: emptyList()
            if (ids.isEmpty()) { AdminApi.fail(call, "请先勾选要操作的 MCP 服务器", 400); return@post }
            val all = database.getMcpConfigs()
            var okCount = 0
            for (id in ids) {
                val cfg = all.firstOrNull { (it["id"] as? Number)?.toLong() == id } ?: continue
                when (action) {
                    "enable", "disable" -> {
                        database.saveMcpConfig(id, cfg["name"] as? String ?: "", cfg["serverType"] as? String ?: "http",
                            cfg["url"] as? String ?: "", cfg["authToken"] as? String ?: "", action == "enable")
                        okCount++
                    }
                    "delete" -> { database.deleteMcpConfig(id); okCount++ }
                    else -> { AdminApi.fail(call, "不支持的批量动作：$action", 400); return@post }
                }
            }
            val label = when (action) { "enable" -> "批量启用"; "disable" -> "批量停用"; else -> "批量删除" }
            database.addOpLog(u.id, u.username, "$label MCP 服务器", "$okCount 个", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("count" to okCount), "$label 完成（$okCount 个）")
        }

        // ===== ★ v1.318.13 节点 MCP 地址（首页每个节点都标注支持 MCP 对接） =====
        get("/api/mcp/nodes") {
            val u = call.requireAuth(database) ?: return@get
            val enabled = database.getConfig("mcp_server_enabled", "true").toBoolean()
            val gwPort = database.getConfig("gateway_port", "18889")
            val list = database.getEnabledNodeDomains().map { n ->
                val domain = n["domain"] as? String ?: ""
                val port = n["port"] as? Int ?: 80
                val proto = if (port == 443 || port == 8443) "https" else "http"
                val host = if (port == 80 || port == 443) domain else "$domain:$port"
                mapOf(
                    "id" to (n["id"] as? Long ?: 0L),
                    "domain" to domain,
                    "isDefault" to ((n["isDefault"] as? Boolean) == true),
                    "v1" to "$proto://$host/v1",
                    "mcp" to "$proto://$host/mcp",
                    "mcpGatewayPort" to "http://$domain:$gwPort/mcp",
                    "mcpSupported" to enabled
                )
            }
            AdminApi.ok(call, mapOf("nodes" to list, "mcpEnabled" to enabled), "ok")
        }

        // ===== ★ v1.318.15 代理配置（HTTP/HTTPS/SOCKS5）+ 绑定服务商多选 =====
        get("/api/proxies") {
            val u = call.requireAuth(database) ?: return@get
            // ★ v1.318.15 代理属基础设施敏感信息（地址/端口/账号），仅管理员可读；普通用户只回空列表不泄露
            val isAdmin = u.role == "admin"
            val list = if (isAdmin) database.getProxyProfiles() else emptyList<Map<String, Any?>>()
            // 服务商下拉候选（管理员全量 / 普通用户只看可见的）
            val provs = AdminApi.getVisibleProviders(database, u).map { any ->
                val m = any as? Map<*, *>
                mapOf("id" to (m?.get("id") ?: 0L), "name" to (m?.get("name") ?: ""), "baseUrl" to (m?.get("baseUrl") ?: ""))
            }
            AdminApi.ok(call, mapOf("proxies" to list, "providers" to provs, "isAdmin" to isAdmin), "ok")
        }
        post("/api/proxies") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理代理", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val type = (body["type"]?.jsonPrimitive?.content?.trim().orEmpty()).ifBlank { "HTTP" }.uppercase()
            val host = body["host"]?.jsonPrimitive?.content?.trim().orEmpty()
            val port = body["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            val username = body["username"]?.jsonPrimitive?.content?.trim().orEmpty()
            val passwordRaw = body["password"]?.jsonPrimitive?.content ?: "__KEEP__"
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            // 绑定服务商：支持数组或逗号分隔字符串
            val bindRaw = body["bindProviders"]?.toString() ?: ""
            val bindIds = Regex("\\d+").findAll(bindRaw).map { it.value }.toList().distinct().joinToString(",")
            val remark = body["remark"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank() || host.isBlank() || port <= 0) {
                AdminApi.fail(call, "请填写代理名称、地址与端口", 400); return@post
            }
            if (type !in listOf("HTTP", "HTTPS", "SOCKS5", "SOCKS")) {
                AdminApi.fail(call, "代理类型只支持 HTTP / HTTPS / SOCKS5", 400); return@post
            }
            val newId = database.saveProxyProfile(id, name, type, host, port, username, passwordRaw, enabled, bindIds, remark)
            com.qitong.gateway.network.UpstreamClient.clearProxyCache()
            database.addOpLog(u.id, u.username, if (id > 0) "编辑代理" else "新增代理",
                "$name $type://$host:$port 绑定服务商=[${bindIds.ifBlank { "未绑定" }}]", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to newId, "bindProviders" to bindIds), "代理已保存")
        }
        post("/api/proxies/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理代理", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (id <= 0) { AdminApi.fail(call, "id 必填", 400); return@post }
            database.deleteProxyProfile(id)
            com.qitong.gateway.network.UpstreamClient.clearProxyCache()
            database.addOpLog(u.id, u.username, "删除代理", "id=$id", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to id), "代理已删除")
        }
        post("/api/proxies/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理代理", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            if (id <= 0) { AdminApi.fail(call, "id 必填", 400); return@post }
            database.setProxyProfileEnabled(id, enabled)
            com.qitong.gateway.network.UpstreamClient.clearProxyCache()
            AdminApi.ok(call, mapOf("id" to id, "enabled" to enabled), if (enabled) "代理已启用" else "代理已停用")
        }
        post("/api/proxies/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可测试代理", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val row = database.getProxyProfileRaw(id)
            if (row == null) { AdminApi.fail(call, "代理不存在", 404); return@post }
            val pCfg = com.qitong.gateway.network.UpstreamClient.ProxyConfig(
                type = (row["type"] as? String) ?: "HTTP",
                host = (row["host"] as? String) ?: "",
                port = ((row["port"] as? Number)?.toInt()) ?: 0,
                username = (row["username"] as? String) ?: "",
                password = (row["password"] as? String) ?: "",
                enabled = true
            )
            // 连通性探测：经代理请求一个轻量目标，能拿到 HTTP 响应即算通
            val t0 = System.currentTimeMillis()
            val probeUrl = body["url"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "http://api.openai.com/" }
            val result = runCatching {
                val cli = com.qitong.gateway.network.UpstreamClient.getClientForProxy(pCfg, true)
                val req = okhttp3.Request.Builder().url(probeUrl).head().build()
                cli.newCall(req).execute().use { resp -> resp.code }
            }
            val ms = System.currentTimeMillis() - t0
            result.fold(
                onSuccess = { code -> AdminApi.ok(call, mapOf("reachable" to true, "httpCode" to code, "ms" to ms, "url" to probeUrl), "代理连通（HTTP $code，${ms}ms）") },
                onFailure = { e -> AdminApi.fail(call, "代理不通：${e.message ?: e.javaClass.simpleName}（${ms}ms）", 200) }
            )
        }

        // ===== 工作流（可做任何事的自动化：触发条件 -> 动作序列；qtai-sj 可创建/修改/执行） =====
        get("/api/workflows") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getWorkflows(if (u.role == "admin") 0 else u.id), "ok")
        }
        post("/api/workflows") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val description = body["description"]?.jsonPrimitive?.content.orEmpty()
            val triggerType = body["triggerType"]?.jsonPrimitive?.content ?: "manual"
            val triggerText = body["triggerText"]?.jsonPrimitive?.content.orEmpty()
            val steps = body["steps"]?.jsonPrimitive?.content ?: "[]"
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            if (name.isBlank()) { AdminApi.fail(call, "工作流名称必填", 400); return@post }
            val wid = database.saveWorkflow(id, name, description, triggerType, triggerText, steps, enabled, if (u.role == "admin") 0 else u.id)
            AdminApi.ok(call, mapOf("id" to wid), "工作流已保存")
        }
        delete("/api/workflows/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteWorkflow(id)
            AdminApi.ok(call, null, "工作流已删除")
        }
        // 执行工作流（逐步执行 steps JSON 数组）
        post("/api/workflows/run") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val wid = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "工作流ID无效", 400); return@post }
            val wf = database.getWorkflows(0).firstOrNull { it["id"] as Long == wid }
                ?: run { AdminApi.fail(call, "工作流不存在", 404); return@post }
            val stepsJson = try { org.json.JSONArray(wf["steps"] as? String ?: "[]") } catch (e: Exception) { org.json.JSONArray() }
            val results = mutableListOf<Map<String, Any?>>()
            for (i in 0 until stepsJson.length()) {
                val step = stepsJson.optJSONObject(i) ?: continue
                val stepType = step.optString("type", "reply")
                val stepContent = step.optString("content", "")
                val out = com.qitong.gateway.http.WorkflowEngine.runStep(database, stepType, stepContent)
                results.add(mapOf("index" to i, "type" to stepType, "output" to out))
            }
            database.addOpLog(u.id, u.username, "工作流", "执行 ${wf["name"]}：${results.size}步", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("results" to results), "工作流执行完成")
        }

        // ===== 群级自动化（单群独立：自定义提醒/自动化任务） =====
        get("/api/qq/automation") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val groupOpenid = call.queryParameters["group"]
            AdminApi.ok(call, database.getGroupAutomation(groupOpenid), "ok")
        }
        post("/api/qq/automation") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val type = body["type"]?.jsonPrimitive?.content ?: "reminder"
            val content = body["content"]?.jsonPrimitive?.content.orEmpty()
            val cron = body["cron"]?.jsonPrimitive?.content.orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            if (groupOpenid.isBlank() || name.isBlank()) { AdminApi.fail(call, "群和名称必填", 400); return@post }
            val aid = database.saveGroupAutomation(id, groupOpenid, name, type, content, cron, enabled)
            AdminApi.ok(call, mapOf("id" to aid), "群自动化已保存")
        }
        delete("/api/qq/automation/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteGroupAutomation(id)
            AdminApi.ok(call, null, "已删除")
        }

        // QQ 插件指令
        get("/api/qq/commands") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getQqCommands(), "ok")
        }
        post("/api/qq/commands") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val trigger = body["trigger"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (trigger.isBlank()) { AdminApi.fail(call, "触发词不能为空", 400); return@post }
            val cid = database.upsertQqCommand(
                id, name, trigger,
                body["matchType"]?.jsonPrimitive?.content ?: "exact",
                body["action"]?.jsonPrimitive?.content ?: "reply",
                body["content"]?.jsonPrimitive?.content ?: "",
                body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true,
                body["cooldown"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5,
                body["priority"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            )
            AdminApi.ok(call, mapOf("id" to cid), "已保存")
        }
        delete("/api/qq/commands/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqCommand(id)
            AdminApi.ok(call, null, "已删除")
        }
        // ===== QQ 插件包（上传 zip 安装，含名字/描述/菜单） =====
        get("/api/qq/plugins") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getQqPlugins(), "ok")
        }
        post("/api/qq/plugins/upload") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val pluginName = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val description = body["description"]?.jsonPrimitive?.content.orEmpty()
            val version = body["version"]?.jsonPrimitive?.content.orEmpty().ifBlank { "1.0.0" }
            val menu = body["menu"]?.jsonPrimitive?.content.orEmpty()
            val author = body["author"]?.jsonPrimitive?.content.orEmpty()
            val b64 = body["data"]?.jsonPrimitive?.content.orEmpty()
            if (pluginName.isBlank()) { AdminApi.fail(call, "插件名不能为空", 400); return@post }
            if (b64.length < 4) { AdminApi.fail(call, "压缩包内容为空", 400); return@post }
            // 解压到插件目录
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${pluginName.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            pluginDir.mkdirs()
            try {
                val clean = b64.replace(Regex("^data:.*;base64,"), "")
                val bytes = java.util.Base64.getDecoder().decode(clean)
                val zipFile = java.io.File(pluginDir, "plugin.zip")
                zipFile.writeBytes(bytes)
                // 解压 zip
                java.util.zip.ZipFile(zipFile).use { zf ->
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        val outFile = java.io.File(pluginDir, e.name)
                        if (e.isDirectory) { outFile.mkdirs(); continue }
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(e).use { input -> outFile.outputStream().use { output -> input.copyTo(output) } }
                    }
                }
                zipFile.delete()
            } catch (e: Exception) {
                AdminApi.fail(call, "解压失败: ${e.message}", 400); return@post
            }
            database.upsertQqPlugin(pluginName, description, version, menu, author)
            database.addOpLog(u.id, u.username, "QQ插件", "安装插件 $pluginName v$version", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("name" to pluginName), "插件「$pluginName」安装成功")
        }
        delete("/api/qq/plugins/{name}") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqPlugin(name)
            // 删除插件目录
            runCatching {
                val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
                java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}").deleteRecursively()
            }
            AdminApi.ok(call, null, "插件已删除")
        }
        // 插件启停切换
        post("/api/qq/plugins/{name}/toggle") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            database.setQqPluginEnabled(name, enabled)
            database.addOpLog(u.id, u.username, "QQ插件", if (enabled) "启用插件 $name" else "停用插件 $name", call.request.local.remoteHost)
            AdminApi.ok(call, null, if (enabled) "插件已启用" else "插件已停用")
        }
        // 插件配置更新（标题/描述/版本/菜单/作者）
        post("/api/qq/plugins/{name}/config") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            database.updateQqPluginConfig(name,
                body["description"]?.jsonPrimitive?.content,
                body["version"]?.jsonPrimitive?.content,
                body["menu"]?.jsonPrimitive?.content,
                body["author"]?.jsonPrimitive?.content)
            database.addOpLog(u.id, u.username, "QQ插件", "更新插件配置 $name", call.request.local.remoteHost)
            AdminApi.ok(call, null, "插件配置已保存")
        }
        // 插件文件列表（游戏/菜单 txt 文件）
        get("/api/qq/plugins/{name}/files") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            if (!pluginDir.isDirectory) { AdminApi.fail(call, "插件目录不存在", 404); return@get }
            val files = pluginDir.walkTopDown().filter { it.isFile && it.extension in setOf("txt", "json", "md") }
                .map { it.relativeTo(pluginDir).path }
                .toList().sorted()
            AdminApi.ok(call, files, "ok")
        }
        // 读取插件文件内容
        get("/api/qq/plugins/{name}/file") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val rel = call.queryParameters["path"].orEmpty()
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            val f = java.io.File(pluginDir, rel)
            if (!f.isFile || !f.canonicalPath.startsWith(pluginDir.canonicalPath)) { AdminApi.fail(call, "文件不存在", 404); return@get }
            val content = runCatching { f.readText(Charsets.UTF_8) }
                .getOrElse { runCatching { f.readText(java.nio.charset.Charset.forName("GBK")) }.getOrDefault("") }
            AdminApi.ok(call, mapOf("path" to rel, "content" to content), "ok")
        }
        // 保存插件文件内容
        post("/api/qq/plugins/{name}/file") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val rel = body["path"]?.jsonPrimitive?.content.orEmpty()
            val content = body["content"]?.jsonPrimitive?.content.orEmpty()
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            val f = java.io.File(pluginDir, rel)
            if (!f.canonicalPath.startsWith(pluginDir.canonicalPath)) { AdminApi.fail(call, "非法路径", 400); return@post }
            f.parentFile?.mkdirs()
            f.writeText(content, Charsets.UTF_8)
            database.addOpLog(u.id, u.username, "QQ插件", "修改插件文件 $name/$rel", call.request.local.remoteHost)
            AdminApi.ok(call, null, "文件已保存")
        }
        // QQ 用户（独立隔离）
        get("/api/qq/users") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getQqUsers(), "ok")
        }
        // QQ 用户权限设置（level: 0禁止 1查询 2操作 3管理 4全部；flags细分）
        post("/api/qq/users/perm") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val level = body["level"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val flags = body["flags"]?.jsonPrimitive?.content ?: ""
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            database.setQqUserPerm(openid, level.coerceIn(0, 4), flags)
            database.addOpLog(u.id, u.username, "QQ用户权限", "设置 $openid 权限=$level flags=$flags", call.request.local.remoteHost)
            AdminApi.ok(call, null, "权限已保存")
        }
        post("/api/qq/users/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            database.updateQqUser(openid,
                body["displayName"]?.jsonPrimitive?.content,
                body["persona"]?.jsonPrimitive?.content,
                body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull())
            AdminApi.ok(call, null, "用户已更新")
        }
        // QQ 运行日志
        get("/api/qq/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val type = call.queryParameters["type"]
            AdminApi.ok(call, database.getQqLogs(limit = 300, type = type), "ok")
        }
        delete("/api/qq/logs/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteQqLog(id)
            AdminApi.ok(call, null, "日志已删除")
        }
        post("/api/qq/logs/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            database.clearQqLogs()
            AdminApi.ok(call, null, "日志已清空")
        }
        // ★ 按群清理聊天记录（群聊天记录单独管理）
        post("/api/qq/logs/clear-group") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content.orEmpty()
            if (groupOpenid.isBlank()) { AdminApi.fail(call, "群不能为空", 400); return@post }
            database.clearQqLogsByGroup(groupOpenid)
            AdminApi.ok(call, null, "该群聊天记录已清空")
        }
        // ★ 用户记忆管理：查某用户记忆明细（带 id）/ 删除单条 / 清空
        get("/api/qq/users/memory/detail") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            AdminApi.ok(call, database.getQqBrainMemoryItems(openid, limit = 100), "ok")
        }
        delete("/api/qq/users/memory/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteQqBrainMemoryById(id)
            AdminApi.ok(call, null, "该条记忆已删除")
        }
        // QQ 积分排行/调整（按群隔离）
        get("/api/qq/points") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val groupOpenid = call.queryParameters["group"].orEmpty()
            AdminApi.ok(call, database.getAllQqPoints(groupOpenid), "ok")
        }
        post("/api/qq/points/adjust") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val delta = body["delta"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content ?: ""
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            database.adjustQqPoints(openid, delta, groupOpenid)
            AdminApi.ok(call, null, "已调整 $delta 积分")
        }
        // QQ 用户长期记忆
        get("/api/qq/users/memory") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            AdminApi.ok(call, database.getQqBrainMemories(openid, limit = 50), "ok")
        }
        post("/api/qq/users/memory/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            database.clearQqBrainMemories(openid)
            AdminApi.ok(call, null, "记忆已清空")
        }
        // ★ v1.119 微信用户长期记忆（管理员管理；★v1.166 支持 botId 区分多微信 bot）
        get("/api/weixin/users/memory") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            AdminApi.ok(call, database.getWxBrainMemoryItems(openid, limit = 100, botId = botId), "ok")
        }
        post("/api/weixin/users/memory/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val botId = body["botId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            database.clearWxBrainMemories(openid, botId)
            AdminApi.ok(call, null, "记忆已清空")
        }
        // ★ v1.119 群级公共记忆（管理员管理）
        get("/api/groups/memory") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val groupOpenid = call.queryParameters["groupOpenid"].orEmpty()
            AdminApi.ok(call, database.getGroupBrainMemories(groupOpenid, limit = 50), "ok")
        }
        post("/api/groups/memory/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            database.clearGroupBrainMemories(groupOpenid)
            AdminApi.ok(call, null, "群记忆已清空")
        }

        // 用户（admin=全部；代理=自己的下级用户；普通用户无权限）
        get("/api/users") {
            val u = call.requireAuth(database) ?: return@get
            // 代理自动拥有管理自己下级的权限（即使未显式配置 users.manage）
            val isAgentOrAdmin = u.role == "admin" || u.role == "agent"
            if (!isAgentOrAdmin && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) AdminApi.fail(call, "无权限", 403)
            else {
                // 代理：只看自己的下级；管理员：看全部
                val users = if (u.role == "admin") AdminApi.getUsers(database)
                    else if (u.role == "agent") AdminApi.getUsersByInviter(database, u.id)
                    else emptyList()
                AdminApi.ok(call, users, "ok")
            }
        }
        // ★ v1.318.22 授权对象候选（任何登录用户可读，仅 id+用户名，不泄露额度/余额/权限等敏感字段）
        //   背景：模型「单独授权」对普通用户也开放，但 /api/users 只给 admin/agent，普通用户在弹窗里选不到人
        get("/api/users/brief") {
            val u = call.requireAuth(database) ?: return@get
            val list = AdminApi.getUsersBrief(database, excludeId = u.id)
            AdminApi.ok(call, list, "ok")
        }
        // 编辑用户（昵称/角色/额度/绑定模型/权限/重置密码；管理员=全部，代理=自己的下级）
        post("/api/users/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            val user = database.getUserById(userId) ?: run { AdminApi.fail(call, "用户不存在", 404); return@post }
            // 代理只能管理自己的下级
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            // 代理不能把下级改成代理/管理员（权限隔离）
            val newRole = body["role"]?.jsonPrimitive?.content ?: user.role
            if (u.role != "admin" && (newRole == "admin" || newRole == "agent")) { AdminApi.fail(call, "无权变更角色", 403); return@post }
            val updated = user.copy(
                displayName = body["displayName"]?.jsonPrimitive?.content ?: user.displayName,
                role = body["role"]?.jsonPrimitive?.content ?: user.role,
                quotaLimit = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: user.quotaLimit,
                quotaUsed = body["quotaUsed"]?.jsonPrimitive?.content?.toLongOrNull() ?: user.quotaUsed,
                plan = body["plan"]?.jsonPrimitive?.content ?: user.plan,
                planExpireAt = body["planExpireAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: user.planExpireAt,
                // ★ v1.192 佣金比例（0~1，管理员可改代理/用户的返佣/分成比例；默认0.1=10%）
                commissionRate = body["commissionRate"]?.jsonPrimitive?.content?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: user.commissionRate,
                bindModels = body["bindModels"]?.let {
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { user.bindModels }
                } ?: user.bindModels,
                permissions = body["permissions"]?.let {
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { user.permissions }
                } ?: user.permissions
            )
            database.updateUser(updated)
            // 可选重置密码
            body["newPassword"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { np ->
                if (np.length >= 6) {
                    database.updateUserPassword(userId, org.mindrot.jbcrypt.BCrypt.hashpw(np, org.mindrot.jbcrypt.BCrypt.gensalt()))
                }
            }
            AdminApi.ok(call, null, "用户已更新")
        }
        // 删除用户（管理员=全部；代理=自己的下级）
        post("/api/users/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            if (userId == u.id) { AdminApi.fail(call, "不能删除自己", 400); return@post }
            // 代理只能删自己的下级
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            database.deleteUser(userId)
            AdminApi.ok(call, null, "用户已删除")
        }
        // 管理员直接创建用户（可指定角色/初始余额/额度）
        post("/api/users/create") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可直接开通账号", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val uname = body["username"]?.jsonPrimitive?.content?.trim().orEmpty()
            val pwd = body["password"]?.jsonPrimitive?.content?.orEmpty() ?: ""
            val displayName = body["displayName"]?.jsonPrimitive?.content?.trim().orEmpty()
            val role = body["role"]?.jsonPrimitive?.content ?: "user"
            val quotaLimit = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val balance = body["balance"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            if (uname.length < 3) { AdminApi.fail(call, "用户名至少3个字符", 400); return@post }
            if (pwd.length < 6) { AdminApi.fail(call, "密码至少6个字符", 400); return@post }
            if (database.getUserByUsername(uname) != null) { AdminApi.fail(call, "用户名已存在", 400); return@post }
            val reg = AuthManager.register(database, uname, pwd, displayName, "")
            if (reg.isFailure) { AdminApi.fail(call, reg.exceptionOrNull()?.message ?: "创建失败", 400); return@post }
            val newUser = database.getUserByUsername(uname)
            if (newUser != null) {
                database.updateUser(newUser.copy(role = role, quotaLimit = quotaLimit))
                if (balance > 0) database.rechargeBalance(newUser.id, balance)
                database.addOpLog(u.id, u.username, "开通账号", "为 $uname 开通账号（角色=$role，余额¥$balance）", call.request.local.remoteHost)
            }
            AdminApi.ok(call, null, "账号已创建")
        }
        // 用户充值（admin / 代理自己的下级）
        post("/api/users/recharge") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            // 代理只能给自己的下级充值
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "金额无效", 400); return@post }
            if (amount <= 0) { AdminApi.fail(call, "金额必须大于0", 400); return@post }
            if (database.rechargeBalance(userId, amount)) {
                val bal = database.getUserBalance(userId)
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "用户充值", "给 ${target?.username ?: "用户$userId"} 充值 ¥$amount（当前余额 ¥$bal）", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("balance" to bal), "充值成功，当前余额 ¥$bal")
            } else AdminApi.fail(call, "充值失败", 400)
        }
        // 管理员手动扣款（admin / 代理自己的下级）
        post("/api/users/deduct") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            // 代理只能给自己的下级扣款
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "金额无效", 400); return@post }
            if (amount <= 0) { AdminApi.fail(call, "金额必须大于0", 400); return@post }
            if (database.deductBalanceAdmin(userId, amount)) {
                val bal = database.getUserBalance(userId)
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "用户扣款", "给 ${target?.username ?: "用户$userId"} 扣款 ¥$amount（当前余额 ¥$bal）", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("balance" to bal), "已扣款 ¥$amount，当前余额 ¥$bal")
            } else AdminApi.fail(call, "扣款失败", 400)
        }
        // ★ v1.107 管理员直接设置余额（精确值）
        post("/api/users/set-balance") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val newBalance = body["balance"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "余额无效", 400); return@post }
            if (database.setUserBalance(userId, newBalance)) {
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "调整余额", "将 ${target?.username ?: "用户$userId"} 余额调整为 ¥$newBalance", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("balance" to newBalance), "余额已调整为 ¥$newBalance")
            } else AdminApi.fail(call, "调整失败", 400)
        }
        // ★ v1.107 管理员直接设置累计充值
        post("/api/users/set-total-recharge") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val newTotal = body["totalRecharge"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "累计充值无效", 400); return@post }
            if (database.setUserTotalRecharge(userId, newTotal)) {
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "调整累计充值", "将 ${target?.username ?: "用户$userId"} 累计充值调整为 ¥$newTotal", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("totalRecharge" to newTotal), "累计充值已调整为 ¥$newTotal")
            } else AdminApi.fail(call, "调整失败", 400)
        }
        // ★ v1.136 管理员设置用户套餐（plan + 到期时间；代理需为下级）
        post("/api/users/set-plan") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val target = database.getUserById(userId) ?: run { AdminApi.fail(call, "用户不存在", 404); return@post }
            val newPlan = body["plan"]?.jsonPrimitive?.content ?: target.plan
            val validPlans = listOf("free", "quota", "subscription", "agent", "business")
            if (newPlan !in validPlans) { AdminApi.fail(call, "无效套餐：$newPlan（可选 ${validPlans.joinToString("/")}）", 400); return@post }
            val expireAt = body["planExpireAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: target.planExpireAt
            // ★ v1.166 套餐权益自动填充：未显式传额度时，按套餐档位套用默认权益（额度 + 限速）
            val planDefaults = mapOf(
                "free" to Triple(100000L, "30", "3000"),        // 免费版：10万 token 额度，QPS 30，每日 3000 次
                "quota" to Triple(10000000L, "120", "20000"),   // 额度版：1000万 token，QPS 120，每日 2 万次
                "subscription" to Triple(50000000L, "300", "100000"), // 订阅版：5000万 token，QPS 300，每日 10 万次
                "agent" to Triple(20000000L, "200", "50000"),   // 代理版：2000万 token，QPS 200，每日 5 万次
                "business" to Triple(0L, "0", "0")              // 商业版：不限额度，不限速
            )
            val dflt = planDefaults[newPlan] ?: Triple(0L, "60", "10000")
            val newQuota = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: dflt.first
            database.updateUser(target.copy(plan = newPlan, planExpireAt = expireAt, quotaLimit = newQuota))
            // 应用限速权益（QPS / 每日次数；0 表示不限）
            val qps = dflt.second; val daily = dflt.third
            if (body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() == null) {
                runCatching {
                    database.setUserConfig(userId, "rate_qps", qps)
                    database.setUserConfig(userId, "rate_daily", daily)
                }
            }
            database.addOpLog(u.id, u.username, "设置套餐", "将 ${target.username} 套餐设为 $newPlan（到期 $expireAt，额度 $newQuota，QPS $qps，日限 $daily）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("plan" to newPlan, "planExpireAt" to expireAt, "quotaLimit" to newQuota, "rateQps" to qps, "rateDaily" to daily), "套餐已设为 $newPlan")
        }
        // ★ v1.166 套餐月费表（元/月）：免费版 0，其余按档收费
        // 订阅续费：从用户余额扣月费，延长套餐到期时间（months 个月）
        post("/api/users/subscribe") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: u.id
            if (u.role != "admin" && !database.isSubordinate(u.id, userId) && userId != u.id) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val target = database.getUserById(userId) ?: run { AdminApi.fail(call, "用户不存在", 404); return@post }
            val plan = body["plan"]?.jsonPrimitive?.content ?: target.plan
            val months = body["months"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            if (months !in 1..36) { AdminApi.fail(call, "续费月数无效（1-36）", 400); return@post }
            // ★ v1.166 从 plan_defs 读取套餐定义（支持管理员自定义套餐）
            val planDef = database.getPlanDef(plan) ?: run { AdminApi.fail(call, "无效套餐：$plan", 400); return@post }
            if (planDef["enabled"] != true) { AdminApi.fail(call, "套餐已下架：$plan", 400); return@post }
            val monthPrice = (planDef["price"] as? Number)?.toDouble() ?: 0.0
            val total = monthPrice * months
            val selfPay = (userId == u.id)
            // 扣费：为自己续费扣自己余额；管理员为他人开通可走免扣（管理操作）
            if (selfPay && total > 0) {
                if (!database.deductBalance(userId, total, "订阅续费·$plan ${months}个月")) { AdminApi.fail(call, "余额不足（需 ¥$total），请先充值", 400); return@post }
            }
            // 延长到期时间：从当前到期时间（或现在）起顺延 months 个月（按 30 天/月）
            val base = if (target.planExpireAt > System.currentTimeMillis()) target.planExpireAt else System.currentTimeMillis()
            val newExpire = base + months * 30L * 24 * 3600 * 1000
            // ★ v1.166 续费后套用套餐权益（额度 + 限速）
            val q = (planDef["quotaLimit"] as? Number)?.toLong() ?: target.quotaLimit
            val rq = (planDef["rateQps"] as? Number)?.toInt() ?: 60
            val rd = (planDef["rateDaily"] as? Number)?.toInt() ?: 10000
            database.updateUser(target.copy(plan = plan, planExpireAt = newExpire, quotaLimit = q))
            runCatching { database.setUserConfig(userId, "rate_qps", rq.toString()); database.setUserConfig(userId, "rate_daily", rd.toString()) }
            database.addOpLog(u.id, u.username, "订阅续费", "${target.username} 套餐 $plan 续费 ${months} 个月（¥$total，到期 $newExpire）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("plan" to plan, "planExpireAt" to newExpire, "paid" to total, "months" to months), "续费成功：$plan ${months} 个月")
        }

        // ★ v1.166 套餐定义列表（用户可看已上架的；管理员可看全部）——供订阅预览
        get("/api/plans") {
            val u = call.requireAuth(database) ?: return@get
            val onlyEnabled = u.role != "admin"
            AdminApi.ok(call, database.getPlanDefs(onlyEnabled), "ok")
        }
        // ★ v1.166 管理员新增/编辑套餐定义
        post("/api/admin/plan/save") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val code = body["code"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (code.isBlank() || !code.matches(Regex("[a-zA-Z0-9_]{2,32}"))) { AdminApi.fail(call, "套餐标识无效（字母数字下划线 2-32 位）", 400); return@post }
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { code }
            val price = body["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val months = body["months"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val quotaLimit = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val rateQps = body["rateQps"]?.jsonPrimitive?.content?.toIntOrNull() ?: 60
            val rateDaily = body["rateDaily"]?.jsonPrimitive?.content?.toIntOrNull() ?: 10000
            val intro = body["intro"]?.jsonPrimitive?.content?.trim().orEmpty()
            val sort = body["sort"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            database.upsertPlanDef(code, name, price, months, quotaLimit, rateQps, rateDaily, intro, sort, enabled)
            database.addOpLog(u.id, u.username, "保存套餐", "套餐 $code（$name）价¥$price 额度$quotaLimit", call.request.local.remoteHost)
            AdminApi.ok(call, null, "套餐已保存")
        }
        // ★ v1.166 管理员删除套餐（内置不可删）
        post("/api/admin/plan/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val code = body["code"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (code.isBlank()) { AdminApi.fail(call, "标识无效", 400); return@post }
            if (database.deletePlanDef(code)) {
                database.addOpLog(u.id, u.username, "删除套餐", "套餐 $code", call.request.local.remoteHost)
                AdminApi.ok(call, null, "套餐已删除")
            } else AdminApi.fail(call, "内置套餐不可删除", 400)
        }
        // ★ v1.292 单模型订阅额度：货架（用户看已上架 / 管理员看全部）
        get("/api/sub-packs") {
            val u = call.requireAuth(database) ?: return@get
            val onlyEnabled = u.role != "admin"
            AdminApi.ok(call, database.getSubPacks(onlyEnabled), "ok")
        }
        // 管理员新增/编辑订阅货架包
        post("/api/admin/sub-pack/save") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val modelId = body["modelId"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "请填写包名称", 400); return@post }
            if (modelId.isBlank()) { AdminApi.fail(call, "请选择模型", 400); return@post }
            val providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val quotaLimit = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (quotaLimit <= 0) { AdminApi.fail(call, "额度必须大于 0", 400); return@post }
            val price = body["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val days = body["days"]?.jsonPrimitive?.content?.toIntOrNull() ?: 30
            val intro = body["intro"]?.jsonPrimitive?.content?.trim().orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            val sort = body["sort"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            val pid = database.upsertSubPack(id, name, providerId, modelId, quotaLimit, price, days, intro, enabled, sort)
            database.addOpLog(u.id, u.username, "保存模型订阅包", "$name（$modelId 额度$quotaLimit ¥$price）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to pid), "订阅包已保存")
        }
        // 管理员删除订阅货架包
        post("/api/admin/sub-pack/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (id <= 0) { AdminApi.fail(call, "参数无效", 400); return@post }
            if (database.deleteSubPack(id)) {
                database.addOpLog(u.id, u.username, "删除模型订阅包", "包 #$id", call.request.local.remoteHost)
                AdminApi.ok(call, null, "订阅包已删除")
            } else AdminApi.fail(call, "订阅包不存在", 400)
        }
        // 用户购买订阅包（扣自己余额；管理员可为指定用户开通）
        post("/api/sub-packs/buy") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val packId = body["packId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (packId <= 0) { AdminApi.fail(call, "请选择额度包", 400); return@post }
            val targetId = body["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: u.id
            if (targetId != u.id && u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val selfPay = (targetId == u.id)
            val subId = database.purchaseSubPack(targetId, packId, selfPay)
            if (subId < 0) { AdminApi.fail(call, "购买失败（余额不足或订阅包已下架）", 400); return@post }
            AdminApi.ok(call, mapOf("subscriptionId" to subId, "balance" to database.getUserBalance(targetId)), "购买成功")
        }
        // 我的订阅额度列表
        get("/api/me/subscriptions") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getUserSubscriptions(u.id), "ok")
        }
        // 管理员查看全部订阅记录
        get("/api/admin/subscriptions") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, database.getAllSubscriptions(), "ok")
        }
        // ★ v1.299 管理员编辑某个用户订阅订单（额度/到期/模型/启用）
        post("/api/admin/subscription/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (id <= 0) { AdminApi.fail(call, "订单无效", 400); return@post }
            val patch = mutableMapOf<String, Any?>()
            body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull()?.let { patch["quotaLimit"] = it }
            body["quotaUsed"]?.jsonPrimitive?.content?.toLongOrNull()?.let { patch["quotaUsed"] = it }
            body["expireAt"]?.jsonPrimitive?.content?.toLongOrNull()?.let { patch["expireAt"] = it }
            body["modelId"]?.jsonPrimitive?.content?.let { if (it.isNotBlank()) patch["modelId"] = it }
            body["providerId"]?.jsonPrimitive?.content?.toLongOrNull()?.let { patch["providerId"] = it }
            body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()?.let { patch["enabled"] = it }
            body["packName"]?.jsonPrimitive?.content?.let { if (it.isNotBlank()) patch["packName"] = it }
            if (patch.isEmpty()) { AdminApi.fail(call, "没有需要修改的字段", 400); return@post }
            if (!database.updateSubscription(id, patch)) { AdminApi.fail(call, "订单不存在或修改失败", 400); return@post }
            database.addOpLog(u.id, u.username, "修改订阅订单", "订单 #$id 字段 ${patch.keys.joinToString(",")}", call.request.local.remoteHost)
            AdminApi.ok(call, null, "订单已修改")
        }
        // ★ v1.299 管理员删除订阅订单（单/批量）
        post("/api/admin/subscription/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val ids = runCatching { body["ids"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() } }.getOrNull()
                ?: body["id"]?.jsonPrimitive?.content?.toLongOrNull()?.let { listOf(it) }
                ?: emptyList()
            if (ids.isEmpty()) { AdminApi.fail(call, "请选择要删除的订单", 400); return@post }
            val n = database.deleteSubscriptions(ids)
            database.addOpLog(u.id, u.username, "删除订阅订单", "删除 $n 条订单", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("deleted" to n), "已删除 $n 条订单")
        }
        // 我的分销信息（邀请码/邀请人数/累计佣金）——空码自动生成并持久化
        get("/api/me/distribution") {
            val u = call.requireAuth(database) ?: return@get
            val inviteCount = database.getInvitedCount(u.id)
            val inviteCode = database.ensureInviteCode(u.id)
            AdminApi.ok(call, mapOf(
                "inviteCode" to inviteCode,
                "inviteCount" to inviteCount,
                "commissionRate" to (u.commissionRate * 100),
                "balance" to u.balance,
                "totalRecharge" to u.totalRecharge,
                // ★ v1.192 累计佣金（充值返佣 + 消费返佣 + 模型归属分成）
                "totalCommission" to database.getTotalCommission(u.id)
            ), "ok")
        }
        // ★ v1.166 佣金提现申请（从余额扣减，记流水；最低 10 元）
        post("/api/me/withdraw") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            if (amount < 10.0) { AdminApi.fail(call, "提现金额不能低于 ¥10", 400); return@post }
            val acct = body["account"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (acct.isBlank()) { AdminApi.fail(call, "请填写收款账号", 400); return@post }
            if (!database.deductBalance(u.id, amount, "佣金提现到 $acct")) { AdminApi.fail(call, "余额不足（当前 ¥${u.balance}）", 400); return@post }
            database.addOpLog(u.id, u.username, "提现申请", "提现 ¥$amount 到 $acct", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("amount" to amount, "balance" to database.getUserBalance(u.id)), "提现申请已提交，管理员审核后到账")
        }
        // ★ v1.166 管理员生成充值卡密（★ v1.299 支持模型额度卡 kind=model_quota）
        post("/api/admin/gen-cards") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val kind = body["kind"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "balance" }
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val count = body["count"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val batch = body["batch"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "B" + System.currentTimeMillis() }
            val modelId = body["modelId"]?.jsonPrimitive?.content?.trim().orEmpty()
            val providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val quotaTokens = body["quotaTokens"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val validDays = body["validDays"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            if (kind == "balance" && amount <= 0) { AdminApi.fail(call, "金额无效", 400); return@post }
            if (kind == "model_quota" && (modelId.isBlank() || quotaTokens <= 0)) { AdminApi.fail(call, "模型额度卡需指定模型与额度", 400); return@post }
            val codes = database.genRechargeCards(
                amount, count, batch, u.id, kind, modelId, providerId, quotaTokens, validDays
            )
            val desc = if (kind == "model_quota") "生成 ${codes.size} 张模型额度卡（$modelId ${quotaTokens} tokens）" else "生成 ${codes.size} 张 ¥$amount 卡密（批次 $batch）"
            database.addOpLog(u.id, u.username, "生成卡密", desc, call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("batch" to batch, "count" to codes.size, "codes" to codes), "已生成 ${codes.size} 张卡密")
        }
        // ★ v1.166 卡密列表（管理员）
        get("/api/admin/cards") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val batch = call.request.queryParameters["batch"] ?: ""
            AdminApi.ok(call, database.getRechargeCards(batch), "ok")
        }
        // ★ v1.299 删除卡密（管理员，支持单个/批量/已用）
        post("/api/admin/cards/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val codes = (body["codes"]?.let { el ->
                runCatching { el.jsonArray.map { it.jsonPrimitive.content } }.getOrNull()
            }) ?: body["code"]?.jsonPrimitive?.content?.let { listOf(it) } ?: emptyList()
            if (codes.isEmpty()) { AdminApi.fail(call, "请选择要删除的卡密", 400); return@post }
            val n = database.deleteRechargeCards(codes)
            database.addOpLog(u.id, u.username, "删除卡密", "删除 $n 张卡密", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("deleted" to n), "已删除 $n 张卡密")
        }
        // ★ v1.166 兑换卡密（用户）★ v1.299 支持模型额度卡
        post("/api/me/redeem") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val code = body["code"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (code.isBlank()) { AdminApi.fail(call, "请输入卡密", 400); return@post }
            val ex = database.redeemRechargeCardEx(code, u.id)
            if (ex == null) AdminApi.fail(call, "卡密无效或已被使用", 400)
            else AdminApi.ok(call, mapOf("amount" to ex.first, "balance" to database.getUserBalance(u.id), "msg" to ex.second), ex.second)
        }
        // 当前用户余额查询
        get("/api/me/balance") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf(
                "balance" to u.balance,
                "totalRecharge" to u.totalRecharge,
                "quotaLimit" to u.quotaLimit,
                "quotaUsed" to u.quotaUsed,
                "plan" to u.plan,
                "planExpireAt" to u.planExpireAt
            ), "ok")
        }
        // ★ v1.296 我的额度总览（免费额度 / 套餐额度 / 订阅额度 / 余额 / 余额扣费开关）
        get("/api/me/quota") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getUserQuotaOverview(u.id), "ok")
        }
        // ★ v1.296 开关：额度用完是否自动扣余额（默认关闭）
        post("/api/me/quota/debit-switch") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val allow = body["allow"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            database.setBalanceDebitAllowed(u.id, allow)
            database.addOpLog(u.id, u.username, "余额扣费开关", if (allow) "开启" else "关闭", call.request.local.remoteHost)
            AdminApi.ok(call, database.getUserQuotaOverview(u.id), if (allow) "已开启：额度用完自动扣余额" else "已关闭：额度用完将停止扣费")
        }
        // ★ v1.296 管理员：设置某用户免费额度
        post("/api/admin/user/free-quota") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val targetId = body["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val limit = body["limit"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (targetId <= 0) { AdminApi.fail(call, "用户无效", 400); return@post }
            if (!database.setFreeQuotaLimit(targetId, limit)) { AdminApi.fail(call, "用户不存在", 400); return@post }
            val t = database.getUserById(targetId)
            database.addOpLog(u.id, u.username, "设置免费额度", "${t?.username ?: targetId} → $limit token", call.request.local.remoteHost)
            AdminApi.ok(call, database.getUserQuotaOverview(targetId), "免费额度已设为 $limit token")
        }
        // ★ v1.296 管理员：查看某用户额度总览
        get("/api/admin/user/quota") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val id = call.request.queryParameters["userId"]?.toLongOrNull() ?: 0L
            if (id <= 0) { AdminApi.fail(call, "用户无效", 400); return@get }
            AdminApi.ok(call, database.getUserQuotaOverview(id), "ok")
        }
        // ★ v1.311 管理员：余额 加 / 减 / 覆盖 + 改名（四接口，reason 必填、全程留痕）
        post("/api/admin/user/balance/add") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val b = call.receiveJsonObjectLoose()
            val targetId = b["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val amount = b["amount"]?.jsonPrimitive?.content?.toDoubleOrNull()
            val reason = b["reason"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (targetId <= 0) { AdminApi.fail(call, "userId 缺失", 400); return@post }
            if (amount == null || amount <= 0) { AdminApi.fail(call, "amount 必须为正数", 400); return@post }
            if (reason.isBlank()) { AdminApi.fail(call, "请填写变动原因", 400); return@post }
            if (database.getUserById(targetId) == null) { AdminApi.fail(call, "用户不存在", 404); return@post }
            val r = database.adjustBalance(targetId, amount, allowNegative = false, adminId = u.id, adminName = u.username, reason = reason)
            if (!r.ok) { AdminApi.fail(call, r.reason, 400); return@post }
            database.addOpLog(u.id, u.username, "余额增加", "#$targetId +%.2f：%s".format(amount, reason), call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("balanceAfter" to r.balanceAfter), "已加 ${"%.2f".format(amount)}")
        }
        post("/api/admin/user/balance/sub") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val b = call.receiveJsonObjectLoose()
            val targetId = b["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val amount = b["amount"]?.jsonPrimitive?.content?.toDoubleOrNull()
            val reason = b["reason"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (targetId <= 0) { AdminApi.fail(call, "userId 缺失", 400); return@post }
            if (amount == null || amount <= 0) { AdminApi.fail(call, "amount 必须为正数", 400); return@post }
            if (reason.isBlank()) { AdminApi.fail(call, "请填写变动原因", 400); return@post }
            if (database.getUserById(targetId) == null) { AdminApi.fail(call, "用户不存在", 404); return@post }
            val r = database.adjustBalance(targetId, -kotlin.math.abs(amount), allowNegative = false, adminId = u.id, adminName = u.username, reason = reason)
            if (!r.ok) { AdminApi.fail(call, r.reason, 400); return@post }
            database.addOpLog(u.id, u.username, "余额扣减", "#$targetId -%.2f：%s".format(amount, reason), call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("balanceAfter" to r.balanceAfter), "已减 ${"%.2f".format(amount)}")
        }
        post("/api/admin/user/balance/set") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val b = call.receiveJsonObjectLoose()
            val targetId = b["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val balance = b["balance"]?.jsonPrimitive?.content?.toDoubleOrNull()
            val reason = b["reason"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (targetId <= 0) { AdminApi.fail(call, "userId 缺失", 400); return@post }
            if (balance == null || balance < 0) { AdminApi.fail(call, "balance 必须为非负数", 400); return@post }
            if (reason.isBlank()) { AdminApi.fail(call, "请填写变动原因", 400); return@post }
            // 改自己余额需二次确认（防手滑把自己清零）
            if (targetId == u.id && b["confirmSelf"]?.jsonPrimitive?.content != "true") {
                AdminApi.fail(call, "修改自己的余额需二次确认（confirmSelf=true）", 400); return@post
            }
            if (database.getUserById(targetId) == null) { AdminApi.fail(call, "用户不存在", 404); return@post }
            val before = database.getUserBalance(targetId)
            if (!database.setBalance(targetId, balance, u.id, u.username, reason)) {
                AdminApi.fail(call, "操作失败（用户不存在或余额非法）", 400); return@post
            }
            database.addOpLog(u.id, u.username, "覆盖余额", "#$targetId %.2f → %.2f：%s".format(before, balance, reason), call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("balanceBefore" to before, "balanceAfter" to balance), "余额已覆盖为 ${"%.2f".format(balance)}")
        }
        post("/api/admin/user/rename") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val b = call.receiveJsonObjectLoose()
            val targetId = b["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = b["username"]?.jsonPrimitive?.content.orEmpty()
            if (targetId <= 0) { AdminApi.fail(call, "userId 缺失", 400); return@post }
            val old = database.getUserById(targetId)?.username ?: ""
            val r = database.renameUser(targetId, name)
            if (!r.ok) { AdminApi.fail(call, r.reason, 400); return@post }
            database.addOpLog(u.id, u.username, "改名", "#$targetId $old → ${name.trim()}", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("username" to name.trim()), "用户名已更新")
        }
        // ★ v1.311 额度包：管理员覆盖某订阅实例剩余额度
        post("/api/admin/user/sub/quota/set") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val b = call.receiveJsonObjectLoose()
            val subId = b["subId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val remain = b["remaining"]?.jsonPrimitive?.content?.toLongOrNull()
            val reason = b["reason"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (subId <= 0) { AdminApi.fail(call, "subId 缺失", 400); return@post }
            if (remain == null || remain < 0) { AdminApi.fail(call, "remaining 必须为非负数", 400); return@post }
            if (reason.isBlank()) { AdminApi.fail(call, "请填写变动原因", 400); return@post }
            if (!database.setSubQuotaRemaining(subId, remain, u.id, reason)) {
                AdminApi.fail(call, "操作失败（订阅不存在或剩余超过上限）", 400); return@post
            }
            database.addOpLog(u.id, u.username, "调整额度包剩余", "订阅#$subId → $remain：$reason", call.request.local.remoteHost)
            AdminApi.ok(call, null, "剩余额度已设为 $remain")
        }
        // ★ v1.311 额度包全站水位（管理员）
        get("/api/admin/subs/watermark") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val rows = database.subPackWatermark()
            var totalQuota = 0L; var totalSold = 0L; var cnt = 0L
            rows.forEach {
                totalQuota += (it["quota"] as? Number)?.toLong() ?: 0L
                totalSold += (it["sold"] as? Number)?.toLong() ?: 0L
                cnt += (it["cnt"] as? Number)?.toLong() ?: 0L
            }
            AdminApi.ok(call, mapOf(
                "totalQuota" to totalQuota,
                "totalSold" to totalSold,
                "activeCount" to cnt,
                "byPack" to rows,
            ), "ok")
        }
        // ★ v1.311 我的额度包（用户视图：只返回自己的，不含价格与全站数据）
        get("/api/me/subscriptions") {
            val u = call.requireAuth(database) ?: return@get
            val rows = database.userSubscriptions(u.id).map { m ->
                m.filterKeys { k -> k != "price" }   // 用户侧屏蔽货架价
            }
            AdminApi.ok(call, rows, "ok")
        }
        // ★ v1.311 Agent 执行轨迹回放（只读，含归属校验，防止越权读他人轨迹）
        get("/api/agent/runs/active") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, com.qitong.gateway.http.AgentReplay.activeTracesOf(database, u), "ok")
        }
        get("/api/agent/traces/recent") {
            val u = call.requireAuth(database) ?: return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 30
            AdminApi.ok(call, com.qitong.gateway.http.AgentReplay.recentTracesOf(database, u, limit), "ok")
        }
        get("/api/agent/runs/{runId}/replay") {
            val u = call.requireAuth(database) ?: return@get
            val runId = call.parameters["runId"].orEmpty()
            if (runId.isBlank()) { AdminApi.fail(call, "runId 缺失", 400); return@get }
            // 归属校验：非本人且非管理员 → 404，不泄露存在性
            if (!com.qitong.gateway.http.AgentReplay.ownsTrace(database, runId, u)) {
                AdminApi.fail(call, "任务不存在", 404); return@get
            }
            val replay = com.qitong.gateway.http.AgentReplay.buildReplayOrNull(database, runId)
            if (replay == null) { AdminApi.fail(call, "任务不存在", 404); return@get }
            AdminApi.ok(call, com.qitong.gateway.http.AgentReplay.toMap(replay), "ok")
        }
        post("/api/agent/runs/{runId}/cancel") {
            val u = call.requireAuth(database) ?: return@post
            val runId = call.parameters["runId"].orEmpty()
            if (runId.isBlank()) { AdminApi.fail(call, "runId 缺失", 400); return@post }
            if (!com.qitong.gateway.http.AgentReplay.ownsTrace(database, runId, u)) {
                AdminApi.fail(call, "任务不存在", 404); return@post
            }
            // 复用现有中断机制：按 sessionKey 取消（trace 记录里带 session_key）
            val sessionKey = runCatching {
                database.v2Query("SELECT session_key FROM agent_traces WHERE trace_id=?", runId)
                    .firstOrNull()?.get("session_key") as? String
            }.getOrNull().orEmpty()
            val ok = if (sessionKey.isNotBlank()) {
                runCatching {
                    com.qitong.gateway.agent.v2.AgentV2Runtime.cancelSession(sessionKey)
                }.getOrDefault(false)
            } else false
            database.addOpLog(u.id, u.username, "中断Agent", "trace=$runId 结果=${if (ok) "已中断" else "未找到活动任务"}",
                call.request.local.remoteHost)
            if (ok) AdminApi.ok(call, null, "已发送中断信号") else AdminApi.fail(call, "任务已结束或不存在", 409)
        }
        // 当前用户余额账单（充值/扣费/返佣流水）
        get("/api/me/balance-logs") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getBalanceLogs(u.id), "ok")
        }
        // 个人中心：我的资料（邮箱/昵称/通知开关）
        get("/api/me/profile") {
            val u = call.requireAuth(database) ?: return@get
            val inviteCode = database.ensureInviteCode(u.id)  // 空码自动生成持久化
            AdminApi.ok(call, mapOf(
                "id" to u.id,
                "username" to u.username,
                "displayName" to u.displayName,
                "role" to u.role,
                "email" to u.email,
                "notifyEnabled" to u.notifyEnabled,
                "balance" to u.balance,
                "totalRecharge" to u.totalRecharge,
                // ★ v1.192 累计佣金（充值/消费返佣 + 模型归属分成）
                "totalCommission" to database.getTotalCommission(u.id),
                "inviteCode" to inviteCode,
                "createdAt" to u.createdAt,
                "commissionRate" to u.commissionRate,
                // ★ v1.166 个人中心套餐卡片字段
                "plan" to u.plan,
                "planExpireAt" to u.planExpireAt,
                "quotaLimit" to (if (u.plan==="free" && u.quotaLimit<=0) (database.getPlanDef("free")?.get("quotaLimit") as? Number)?.toLong() ?: 100000L else u.quotaLimit),
                "quotaUsed" to u.quotaUsed,
                // ★ v1.166 返回套餐定义（名称/介绍/价格），免费版补齐默认额度供前端显示
                "planName" to (database.getPlanDef(u.plan)?.get("name") as? String ?: u.plan),
                "planIntro" to (database.getPlanDef(u.plan)?.get("intro") as? String ?: ""),
                "planPrice" to ((database.getPlanDef(u.plan)?.get("price") as? Number)?.toDouble() ?: 0.0),
                "totpEnabled" to (u.totpSecret.isNotBlank())
            ), "ok")
        }
        // 个人中心：更新邮箱/昵称/通知开关
        post("/api/me/profile") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val email = body["email"]?.jsonPrimitive?.content ?: u.email
            val displayName = body["displayName"]?.jsonPrimitive?.content ?: u.displayName
            val notifyEnabled = body["notifyEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: u.notifyEnabled
            // 简单邮箱校验
            if (email.isNotBlank() && !email.contains("@")) { AdminApi.fail(call, "邮箱格式不正确", 400); return@post }
            database.updateUserEmail(u.id, email.trim(), notifyEnabled)
            database.updateUserDisplayName(u.id, displayName.trim())
            database.addOpLog(u.id, u.username, "更新个人中心", "邮箱/昵称", call.request.local.remoteHost)
            AdminApi.ok(call, null, "个人资料已更新")
        }
        // ★ v1.318.13 账号授权码（原「QQ 绑定码」）：统一成 6 位长期码，一个码同时用于
        //   ① 在 QQ/微信群发「账号授权码 123456」绑定登录  ② 外部 Agent 以 Authorization: Bearer 123456 调 MCP
        post("/api/me/bind-code") {
            val u = call.requireAuth(database) ?: return@post
            val code = database.ensureMcpToken(u.id, "账号授权码")
            AdminApi.ok(call, mapOf("code" to code, "account" to u.username, "role" to u.role), "账号授权码已就绪（长期有效，群内发「账号授权码 $code」完成绑定）")
        }
        // 限流配置：读取（QPS/每日配额，0=不限）
        get("/api/me/rate") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf(
                "qps" to database.getUserConfig(u.id, "rate_qps", "60"),
                "daily" to database.getUserConfig(u.id, "rate_daily", "10000")
            ), "ok")
        }
        // 限流配置：保存
        post("/api/me/rate") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val qps = body["qps"]?.jsonPrimitive?.content?.toIntOrNull() ?: 60
            val daily = body["daily"]?.jsonPrimitive?.content?.toIntOrNull() ?: 10000
            if (qps < 0 || daily < 0) { AdminApi.fail(call, "限流值不能为负数", 400); return@post }
            database.setUserConfig(u.id, "rate_qps", qps.toString())
            database.setUserConfig(u.id, "rate_daily", daily.toString())
            AdminApi.ok(call, null, "限流配置已保存（0=不限流）")
        }
        // 人格配置：读取/保存
        get("/api/persona") {
            val user = call.requireAuth(database) ?: return@get
            val persona = database.getPersona(user.id)
            if (persona != null) AdminApi.ok(call, persona, "ok")
            else AdminApi.ok(call, mapOf<String, Any?>(), "暂无配置")
        }
        post("/api/persona") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val p = com.qitong.gateway.model.Persona(
                userId = user.id,
                name = body["name"]?.jsonPrimitive?.content ?: "",
                age = body["age"]?.jsonPrimitive?.content ?: "",
                personality = body["personality"]?.jsonPrimitive?.content ?: "",
                tone = body["tone"]?.jsonPrimitive?.content ?: "",
                background = body["background"]?.jsonPrimitive?.content ?: "",
                openness = body["openness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                conscientiousness = body["conscientiousness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                extraversion = body["extraversion"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                agreeableness = body["agreeableness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                neuroticism = body["neuroticism"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                memoryEnabled = body["memoryEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            )
            database.savePersona(p)
            AdminApi.ok(call, null, "人格配置已保存")
        }
        // ===== 数据备份/恢复（APP↔线上互传） =====
        // 导出：服务商/模型/配置/密钥/规则/人格/记忆/自定义技能
        get("/api/backup/export") {
            val user = call.requireAuth(database) ?: return@get
            val isAdmin = user.role == "admin"
            val data = buildJsonObject {
                    put("version", JsonPrimitive(com.qitong.gateway.model.AppInfo.version))
                    put("exportedAt", JsonPrimitive(System.currentTimeMillis()))
                put("username", JsonPrimitive(user.username))
                // 服务商（admin全量，用户自己的+公用）
                put("providers", JsonArray(
                    (if (isAdmin) database.getProviders() else database.getVisibleProviders(user.id).filter { it.isPublic || it.ownerId == user.id })
                        .map { p ->
                            buildJsonObject {
                                put("name", JsonPrimitive(p.name)); put("type", JsonPrimitive(p.type))
                                put("baseUrl", JsonPrimitive(p.baseUrl)); put("port", JsonPrimitive(p.port))
                                put("apiKey", JsonPrimitive(p.apiKey ?: "")); put("isEnabled", JsonPrimitive(p.isEnabled))
                                put("chatPath", JsonPrimitive(p.chatPath ?: "")); put("customId", JsonPrimitive(p.customId))
                                put("isPublic", JsonPrimitive(p.isPublic)); put("ownerId", JsonPrimitive(p.ownerId))
                            }
                        }
                ))
                // 模型（admin全量，用户自己的）
                put("models", JsonArray(
                    (if (isAdmin) database.getModels() else database.getModels().filter { it.isPublic || it.ownerId == user.id })
                        .map { m ->
                            buildJsonObject {
                                put("providerId", JsonPrimitive(m.providerId)); put("modelId", JsonPrimitive(m.modelId))
                                put("displayName", JsonPrimitive(m.displayName)); put("isEnabled", JsonPrimitive(m.isEnabled))
                                put("customAlias", JsonPrimitive(m.customAlias)); put("isPublic", JsonPrimitive(m.isPublic))
                                put("price", JsonPrimitive(m.price)); put("ownerId", JsonPrimitive(m.ownerId))
                            }
                        }
                ))
                // 人格 + 记忆
                if (!isAdmin) {
                    database.getPersona(user.id)?.let { p ->
                        put("persona", buildJsonObject {
                            put("name", JsonPrimitive(p.name)); put("age", JsonPrimitive(p.age))
                            put("personality", JsonPrimitive(p.personality)); put("tone", JsonPrimitive(p.tone))
                            put("background", JsonPrimitive(p.background))
                            put("openness", JsonPrimitive(p.openness)); put("conscientiousness", JsonPrimitive(p.conscientiousness))
                            put("extraversion", JsonPrimitive(p.extraversion)); put("agreeableness", JsonPrimitive(p.agreeableness))
                            put("neuroticism", JsonPrimitive(p.neuroticism)); put("memoryEnabled", JsonPrimitive(p.memoryEnabled))
                        })
                    }
                    put("memories", JsonArray(database.getMemories(user.id, 500).map { m ->
                        buildJsonObject {
                            put("title", JsonPrimitive(m["title"] as? String ?: ""))
                            put("content", JsonPrimitive(m["content"] as? String ?: ""))
                            put("type", JsonPrimitive(m["type"] as? String ?: "short"))
                            put("emotion", JsonPrimitive(m["emotion"] as? String ?: "neutral"))
                            put("importance", JsonPrimitive(m["importance"] as? Int ?: 5))
                        }
                    }))
                }
                // 自定义技能（按用户隔离）
                put("customSkills", JsonArray(database.getUserConfig(user.id, "custom_skills", "[]").let { s ->
                    try { kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s) } catch (_: Exception) { JsonArray(emptyList()) }
                }))
                // ★ 系统级全量备份（仅管理员）：QQ机器人/群配置/用户/系统配置/API密钥
                if (isAdmin) {
                    put("qqBots", JsonArray(database.getQqBots().map { b ->
                        buildJsonObject {
                            put("appid", JsonPrimitive(b["appid"] as? String ?: ""))
                            put("name", JsonPrimitive(b["name"] as? String ?: ""))
                            put("appSecret", JsonPrimitive(b["appSecret"] as? String ?: ""))
                            put("useSandbox", JsonPrimitive((b["useSandbox"] as? Boolean) ?: false))
                            put("enabled", JsonPrimitive((b["enabled"] as? Boolean) ?: true))
                            put("aiModel", JsonPrimitive(b["aiModel"] as? String ?: "qtai-sj"))
                            put("systemPrompt", JsonPrimitive(b["systemPrompt"] as? String ?: ""))
                            put("welcome", JsonPrimitive(b["welcome"] as? String ?: ""))
                        }
                    }))
                    put("qqGroups", JsonArray(database.getQqGroups().map { g ->
                        buildJsonObject {
                            put("groupOpenid", JsonPrimitive(g["groupOpenid"] as? String ?: ""))
                            put("aiEnabled", JsonPrimitive(g["aiEnabled"] as? Boolean ?: true))
                            put("welcomeEnabled", JsonPrimitive(g["welcomeEnabled"] as? Boolean ?: true))
                            put("greeting", JsonPrimitive(g["greeting"] as? String ?: ""))
                            put("groupName", JsonPrimitive(g["groupName"] as? String ?: ""))
                            put("groupPrompt", JsonPrimitive(g["groupPrompt"] as? String ?: ""))
                            put("adminMute", JsonPrimitive(g["adminMute"] as? Boolean ?: true))
                            put("adminKick", JsonPrimitive(g["adminKick"] as? Boolean ?: true))
                            put("adminManage", JsonPrimitive(g["adminManage"] as? Boolean ?: true))
                            // ★ v1.318.11 补 cardMode：原来这里漏字段，前端 modal 初始化永远拿不到真实值
                            put("cardMode", JsonPrimitive(g["cardMode"] as? Boolean ?: false))
                        }
                    }))
                    put("qqUsers", JsonArray(database.getQqUsers().map { u ->
                        buildJsonObject {
                            put("openid", JsonPrimitive(u["openid"] as? String ?: ""))
                            put("displayName", JsonPrimitive(u["displayName"] as? String ?: ""))
                            put("permLevel", JsonPrimitive(u["permLevel"] as? Int ?: 1))
                            put("aiEnabled", JsonPrimitive(u["aiEnabled"] as? Boolean ?: true))
                            put("persona", JsonPrimitive(u["persona"] as? String ?: ""))
                        }
                    }))
                    put("systemConfig", JsonArray(database.getAllConfigs().map { c ->
                        buildJsonObject {
                            put("key", JsonPrimitive(c["key"] as? String ?: ""))
                            put("value", JsonPrimitive(c["value"] as? String ?: ""))
                        }
                    }))
                    put("apiKeys", JsonArray(database.getApiKeys().map { k ->
                        buildJsonObject {
                            put("key", JsonPrimitive(k.key))
                            put("label", JsonPrimitive(k.label))
                            put("enabled", JsonPrimitive(k.enabled))
                        }
                    }))
                }
            }
            AdminApi.respondJson(call, buildJsonObject {
                put("code", JsonPrimitive(0)); put("msg", JsonPrimitive("ok"))
                put("data", data)
            }, 200)
        }
        // 导入
        post("/api/backup/import") {
            val user = call.requireAuth(database) ?: return@post
            val isAdmin = user.role == "admin"
            val rawBody = call.receiveJsonObjectLoose()
            // 兼容导出文件整体结构 {code,msg,data:{...}} 与直接 {providers,...}
            val body = rawBody["data"]?.let { if (it is JsonObject) it else rawBody } ?: rawBody
            var imported = 0
            // 导入服务商（已存在同名则跳过）
            body["providers"]?.jsonArray?.forEach { item ->
                val obj = item.jsonObject
                val pName = obj["name"]?.jsonPrimitive?.content ?: return@forEach
                if (database.getProviders().any { it.name == pName }) return@forEach
                val p = com.qitong.gateway.model.Provider(
                    name = pName,
                    type = obj["type"]?.jsonPrimitive?.content ?: "OpenAI Compatible",
                    baseUrl = obj["baseUrl"]?.jsonPrimitive?.content ?: "",
                    port = obj["port"]?.jsonPrimitive?.content ?: "",
                    apiKey = obj["apiKey"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                    chatPath = obj["chatPath"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                    customId = obj["customId"]?.jsonPrimitive?.content ?: "",
                    isPublic = if (isAdmin) (obj["isPublic"]?.jsonPrimitive?.content == "true") else false,
                    ownerId = if (isAdmin) (obj["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) else user.id
                )
                database.addProvider(p); imported++
            }
            // 导入模型（admin全量，用户自己的）
            body["models"]?.jsonArray?.forEach { item ->
                val obj = item.jsonObject
                val providerId = obj["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@forEach
                val modelId = obj["modelId"]?.jsonPrimitive?.content ?: return@forEach
                val display = obj["displayName"]?.jsonPrimitive?.content ?: modelId
                if (database.getModelByKey(providerId, modelId) == null) {
                    database.addModel(com.qitong.gateway.model.AiModel(
                        providerId = providerId, modelId = modelId, displayName = display,
                        isEnabled = obj["isEnabled"]?.jsonPrimitive?.content != "false",
                        customAlias = obj["customAlias"]?.jsonPrimitive?.content ?: "",
                        isPublic = if (isAdmin) (obj["isPublic"]?.jsonPrimitive?.content == "true") else false,
                        price = obj["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
                        ownerId = if (isAdmin) (obj["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) else user.id
                    )); imported++
                }
            }
            // 导入人格
            if (!isAdmin) {
                body["persona"]?.jsonObject?.let { p ->
                    database.savePersona(com.qitong.gateway.model.Persona(
                        userId = user.id,
                        name = p["name"]?.jsonPrimitive?.content ?: "",
                        age = p["age"]?.jsonPrimitive?.content ?: "",
                        personality = p["personality"]?.jsonPrimitive?.content ?: "",
                        tone = p["tone"]?.jsonPrimitive?.content ?: "",
                        background = p["background"]?.jsonPrimitive?.content ?: "",
                        openness = p["openness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        conscientiousness = p["conscientiousness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        extraversion = p["extraversion"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        agreeableness = p["agreeableness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        neuroticism = p["neuroticism"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        memoryEnabled = p["memoryEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
                    )); imported++
                }
                // 导入记忆
                body["memories"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    database.addMemory(
                        user.id,
                        obj["title"]?.jsonPrimitive?.content ?: "",
                        obj["content"]?.jsonPrimitive?.content ?: "",
                        obj["type"]?.jsonPrimitive?.content ?: "short",
                        obj["emotion"]?.jsonPrimitive?.content ?: "neutral",
                        obj["importance"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5,
                        "import", "", ""
                    ); imported++
                }
            }
            // 导入自定义技能（按用户隔离）
            body["customSkills"]?.let { cs ->
                if (cs is JsonArray || cs is JsonObject) {
                    database.setUserConfig(user.id, "custom_skills", cs.toString())
                    imported++
                }
            }
            // ★ 系统级导入（仅管理员）：QQ机器人/群配置/系统配置/API密钥
            if (isAdmin) {
                body["qqBots"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val appid = obj["appid"]?.jsonPrimitive?.content ?: return@forEach
                    database.upsertQqBot(
                        appid,
                        obj["name"]?.jsonPrimitive?.content ?: "",
                        obj["appSecret"]?.jsonPrimitive?.content ?: "",
                        obj["useSandbox"]?.jsonPrimitive?.content == "true",
                        obj["name"]?.jsonPrimitive?.content ?: appid,
                        obj["enabled"]?.jsonPrimitive?.content != "false",
                        obj["aiModel"]?.jsonPrimitive?.content ?: "qtai-sj",
                        obj["systemPrompt"]?.jsonPrimitive?.content ?: "",
                        obj["welcome"]?.jsonPrimitive?.content ?: ""
                    ); imported++
                }
                body["qqGroups"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val gOpenid = obj["groupOpenid"]?.jsonPrimitive?.content ?: return@forEach
                    database.updateQqGroup(
                        gOpenid,
                        obj["aiEnabled"]?.jsonPrimitive?.content != "false",
                        obj["welcomeEnabled"]?.jsonPrimitive?.content != "false",
                        obj["greeting"]?.jsonPrimitive?.content ?: "",
                        obj["adminMute"]?.jsonPrimitive?.content != "false",
                        obj["adminKick"]?.jsonPrimitive?.content != "false",
                        obj["adminManage"]?.jsonPrimitive?.content != "false",
                        obj["groupName"]?.jsonPrimitive?.content ?: "",
                        obj["groupPrompt"]?.jsonPrimitive?.content ?: ""
                    ); imported++
                }
                body["systemConfig"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val k = obj["key"]?.jsonPrimitive?.content ?: return@forEach
                    val v = obj["value"]?.jsonPrimitive?.content ?: ""
                    database.setConfig(k, v); imported++
                }
                body["apiKeys"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val k = obj["key"]?.jsonPrimitive?.content ?: return@forEach
                    database.addApiKey(com.qitong.gateway.model.ApiKeyEntry(
                        key = k,
                        label = obj["label"]?.jsonPrimitive?.content ?: "导入",
                        enabled = obj["enabled"]?.jsonPrimitive?.content != "false"
                    )); imported++
                }
            }
            AdminApi.ok(call, mapOf("imported" to imported), "导入成功 $imported 项")
        }
        // ===== 自定义技能（按用户隔离，无需系统配置权限） =====
        get("/api/skills") {
            val user = call.requireAuth(database) ?: return@get
            val s = database.getUserConfig(user.id, "custom_skills", "[]")
            val arr = try {
                kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s)
            } catch (_: Exception) { JsonArray(emptyList()) }
            AdminApi.ok(call, arr.toList(), "ok")
        }
        post("/api/skills") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val name = body["name"]?.jsonPrimitive?.content?.trim() ?: ""
            val desc = body["description"]?.jsonPrimitive?.content?.trim() ?: ""
            if (name.isBlank() || desc.isBlank()) { AdminApi.fail(call, "请填写技能名称和描述", 400); return@post }
            val triggers = body["triggers"]?.jsonArray?.map { it.jsonPrimitive.content.trim() }?.filter { it.isNotBlank() } ?: emptyList()
            val s = database.getUserConfig(user.id, "custom_skills", "[]")
            val arr = try {
                kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s)
            } catch (_: Exception) { JsonArray(emptyList()) }
            val list = arr.toMutableList()
            list.add(buildJsonObject {
                put("name", JsonPrimitive(name)); put("description", JsonPrimitive(desc))
                put("triggers", JsonArray(triggers.map { JsonPrimitive(it) }))
            })
            database.setUserConfig(user.id, "custom_skills", JsonArray(list).toString())
            AdminApi.ok(call, mapOf("count" to list.size), "技能已添加")
        }
        delete("/api/skills/{idx}") {
            val user = call.requireAuth(database) ?: return@delete
            val idx = call.parameters["idx"]?.toIntOrNull() ?: -1
            val s = database.getUserConfig(user.id, "custom_skills", "[]")
            val arr = try {
                kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s)
            } catch (_: Exception) { JsonArray(emptyList()) }
            if (idx >= 0 && idx < arr.size) {
                val newList = arr.toMutableList().apply { removeAt(idx) }
                database.setUserConfig(user.id, "custom_skills", JsonArray(newList).toString())
                AdminApi.ok(call, mapOf("count" to newList.size), "技能已删除")
            } else AdminApi.fail(call, "技能索引无效", 400)
        }
        // 从 URL/Git raw 导入技能（支持 JSON 数组或对象格式）
        post("/api/skills/import") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val url = body["url"]?.jsonPrimitive?.content ?: ""
            if (url.isBlank()) { AdminApi.fail(call, "请输入技能URL", 400); return@post }
            // ★ v1.290 安全修复 V5（SSRF）：v1.289 之前任意登录用户可让服务器请求任意地址，
            //   可探测内网（192.168.2.105:3000 Gitea / 127.0.0.1 元数据 / 169.254.169.254 云元数据）。
            //   现强制：协议白名单 + 内网/回环/保留地址拒绝 + 单用户频率限制 + 响应体大小上限。
            com.qitong.gateway.security.SecurityGuard.validateOutboundUrl(url)?.let {
                AdminApi.fail(call, "URL 被拒绝：$it", 400); return@post
            }
            val clientIp = call.request.local.remoteHost
            if (!com.qitong.gateway.security.SecurityGuard.allowRate(clientIp, 20, "skills-import")) {
                AdminApi.fail(call, "导入过于频繁（每分钟限 20 次），请稍后再试", 429); return@post
            }
            // 请求远程技能文件
            var imported = 0
            try {
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    // ★ 禁止自动跟随到内网地址的重定向（防 302 绕过 SSRF 检查）
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                val req = okhttp3.Request.Builder().url(url).header("User-Agent", "qitong-gateway").build()
                val resp = client.newCall(req).execute()
                // 响应体上限 2MB，防内存打爆
                val text = resp.body?.let { b ->
                    val src = b.source()
                    src.request(2L * 1024 * 1024)
                    src.buffer.snapshot().utf8()
                } ?: ""
                resp.close()
                if (resp.code in 300..399) { AdminApi.fail(call, "不允许重定向的 URL（安全策略）", 400); return@post }
                if (text.isBlank()) { AdminApi.fail(call, "远程内容为空", 400); return@post }
                // 解析 JSON（数组或对象）
                val parsed = try { kotlinx.serialization.json.Json.parseToJsonElement(text) } catch (_: Exception) { null }
                val items = when (parsed) {
                    is JsonArray -> parsed.toList()
                    is JsonObject -> listOf(parsed)
                    else -> emptyList()
                }
                if (items.isEmpty()) { AdminApi.fail(call, "无法解析技能格式（应为JSON数组）", 400); return@post }
                val s = database.getUserConfig(user.id, "custom_skills", "[]")
                val arr = try { kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s) } catch (_: Exception) { JsonArray(emptyList()) }
                val list = arr.toMutableList()
                items.forEach { item ->
                    if (item is JsonObject) {
                        val name = item["name"]?.jsonPrimitive?.content ?: item["title"]?.jsonPrimitive?.content ?: ""
                        val desc = item["description"]?.jsonPrimitive?.content ?: item["desc"]?.jsonPrimitive?.content ?: ""
                        if (name.isNotBlank() && desc.isNotBlank() && !list.any { it is JsonObject && it["name"]?.jsonPrimitive?.content == name }) {
                            val trigs = mutableListOf<String>()
                            item["triggers"]?.let { t ->
                                if (t is JsonArray) t.forEach { trigs.add(it.jsonPrimitive.content) }
                                else if (t is JsonPrimitive) trigs.add(t.content)
                            }
                            list.add(buildJsonObject {
                                put("name", JsonPrimitive(name)); put("description", JsonPrimitive(desc))
                                put("triggers", JsonArray(trigs.map { JsonPrimitive(it) }))
                            })
                            imported++
                        }
                    }
                }
                if (imported > 0) {
                    database.setUserConfig(user.id, "custom_skills", JsonArray(list).toString())
                    AdminApi.ok(call, mapOf("imported" to imported, "count" to list.size), "成功导入 $imported 个技能")
                } else {
                    AdminApi.ok(call, mapOf("imported" to 0, "count" to list.size), "没有新技能可导入（可能已存在）")
                }
            } catch (e: Exception) {
                AdminApi.fail(call, "导入失败: ${e.message}", 400)
            }
        }
        // ===== 大脑记忆（按用户隔离） =====
        get("/api/memory") {
            val u = call.requireAuth(database) ?: return@get
            // ★ v1.166 记忆隔离升级：管理员默认只显示自己的账号记忆（对齐「页面数据一律只显示当前登录用户自己的」）
            //   管理员传 all=1 看全部来源；传 uid= 查指定账号记忆；传 openid=（可选 botId=）查指定 QQ/微信用户记忆
            if (u.role == "admin") {
                val all = call.queryParameters["all"] == "1"
                val uid = call.queryParameters["uid"]?.toLongOrNull() ?: 0L
                val openid = call.queryParameters["openid"].orEmpty()
                val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
                val data = when {
                    uid > 0 -> database.getAllMemories(500, userId = uid)
                    openid.isNotBlank() -> database.getAllMemories(500, openid = openid, botId = botId)
                    all -> database.getAllMemories(500)
                    else -> database.getAllMemories(500, userId = u.id)  // 默认：管理员自己的账号记忆
                }
                AdminApi.ok(call, data, "ok")
            } else {
                AdminApi.ok(call, database.getMemories(u.id), "ok")
            }
        }
        post("/api/memory") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val type = body["type"]?.jsonPrimitive?.content ?: "short"
            val emotion = body["emotion"]?.jsonPrimitive?.content ?: "neutral"
            val importance = body["importance"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5
            val tags = body["tags"]?.jsonPrimitive?.content ?: ""
            val modelId = body["modelId"]?.jsonPrimitive?.content ?: ""
            val id = database.addMemory(user.id, title, content, type, emotion, importance, "manual", tags, modelId)
            AdminApi.ok(call, mapOf("id" to id), "记忆已保存")
        }
        delete("/api/memory/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val user = call.requireAuth(database) ?: return@delete
            database.deleteMemory(id, user.id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/memory/clear") {
            val user = call.requireAuth(database) ?: return@post
            database.clearMemories(user.id)
            AdminApi.ok(call, null, "记忆已清空")
        }
        // ★ v1.166 批量删除记忆（管理员可删任意来源含QQ/微信/群；普通用户只能删自己的）
        post("/api/memory/batch-delete") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val ids = body["ids"]?.jsonPrimitive?.content?.let { s ->
                runCatching { kotlinx.serialization.json.Json.decodeFromString<List<Long>>(s) }.getOrElse { emptyList() }
            } ?: emptyList()
            if (ids.isEmpty()) { AdminApi.fail(call, "请选择要删除的记忆", 400); return@post }
            var deleted = 0
            for (id in ids) {
                if (user.role == "admin") {
                    // 管理员：删除任意来源记忆
                    val ok = database.deleteMemoryAny(id)
                    if (ok) deleted++
                } else {
                    // 普通用户：只能删自己的账号记忆（来源 tags 为空=账号记忆）
                    database.deleteMemory(id, user.id)
                    deleted++
                }
            }
            AdminApi.ok(call, mapOf("deleted" to deleted), "已删除 $deleted 条记忆")
        }
        // ★ v1.166 管理员清空全部记忆（含QQ/微信/群来源）
        post("/api/memory/clear-all") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val n = database.clearAllMemories()
            AdminApi.ok(call, mapOf("deleted" to n), "已清空全部 $n 条记忆")
        }
                // ===== qtai-sj 大脑绑定（按用户） =====
        get("/api/qtai/brain") {
            val user = call.requireAuth(database) ?: return@get
            val brain = database.getUserConfig(user.id, "qtai_brain", "")
            AdminApi.ok(call, mapOf("brain" to brain), "ok")
        }
        post("/api/qtai/brain") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val brain = body["brain"]?.jsonPrimitive?.content ?: ""
            database.setUserConfig(user.id, "qtai_brain", brain)
            AdminApi.ok(call, null, if (brain.isBlank()) "已解除大脑绑定" else "大脑已绑定: $brain")
        }
        // ★ v1.299 智能调度大脑（qtai-sj 独立决策）：读取/保存
        get("/api/qtai/dispatch") {
            val user = call.requireAuth(database) ?: return@get
            val isAdmin = user.role == "admin"
            val enabled = if (user.id > 0) database.getUserConfig(user.id, "smart_dispatch_enabled", "").ifBlank { database.getConfig("smart_dispatch_enabled", "false") } else database.getConfig("smart_dispatch_enabled", "false")
            val brain = if (user.id > 0) database.getUserConfig(user.id, "smart_dispatch_brain", "").ifBlank { database.getConfig("smart_dispatch_brain", "") } else database.getConfig("smart_dispatch_brain", "")
            AdminApi.ok(call, mapOf("enabled" to (enabled == "true"), "brain" to brain, "isAdmin" to isAdmin), "ok")
        }
        post("/api/qtai/dispatch") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val isAdmin = user.role == "admin"
            val global = body["global"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            if (global && !isAdmin) { AdminApi.fail(call, "仅管理员可设置全局调度", 403); return@post }
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val brain = body["brain"]?.jsonPrimitive?.content
            if (global) {
                enabled?.let { database.setConfig("smart_dispatch_enabled", it.toString()) }
                brain?.let { database.setConfig("smart_dispatch_brain", it) }
            } else {
                enabled?.let { database.setUserConfig(user.id, "smart_dispatch_enabled", it.toString()) }
                brain?.let { database.setUserConfig(user.id, "smart_dispatch_brain", it) }
            }
            SmartDispatcher.invalidate(if (global) 0L else user.id)
            AdminApi.ok(call, null, "调度大脑配置已保存")
        }

        // ===== ★ v1.300 Agent V2 管理接口（机器人 Agent 化） =====
        // 状态总览：装配情况 / 接管开关 / 影子模式 / 沙盒后端 / 工具数
        get("/api/agent-v2/status") {
            val user = call.requireAuth(database) ?: return@get
            val isAdm = user.role == "admin"
            val r = com.qitong.gateway.agent.v2.AgentV2Runtime
            if (!isAdm) {
                AdminApi.ok(call, mapOf(
                    "installed" to r.isInstalled(),
                    "enabled" to (r.isEnabled(database) && r.isInstalled()),
                    "shadow" to r.isShadow(database),
                    "sandbox" to r.sandboxBackendName(),
                ), "ok")
                return@get
            }
            AdminApi.ok(call, mapOf(
                "installed" to r.isInstalled(),
                "enabled" to r.isEnabled(database),
                "shadow" to r.isShadow(database),
                "sandbox" to r.sandboxBackendName(),
                "toolCount" to r.toolCatalog().size,
                "skillCount" to r.skillCatalog().size,
                "pendingReminders" to r.pendingReminders().size,
            ), "ok")
        }
        // 开关与影子模式（管理员）
        post("/api/agent-v2/status") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "仅管理员可操作 Agent V2", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val r = com.qitong.gateway.agent.v2.AgentV2Runtime
            body["enabled"]?.let { database.setConfig("agent.v2.enabled", it.jsonPrimitive.content) }
            body["shadow"]?.let { database.setConfig("agent.v2.shadow", it.jsonPrimitive.content) }
            body["persona"]?.let { database.setConfig("agent.v2.persona", it.jsonPrimitive.content) }
            body["groups"]?.let { database.setConfig("agent.v2.groups", it.jsonPrimitive.content) }
            AdminApi.ok(call, mapOf(
                "enabled" to r.isEnabled(database),
                "shadow" to r.isShadow(database),
            ), "Agent V2 配置已保存")
        }
        // 轨迹回放
        get("/api/agent-v2/traces") {
            val user = call.requireAuth(database) ?: return@get
            if (user.role != "admin") { AdminApi.fail(call, "仅管理员可查看轨迹", 403); return@get }
            val limit = call.parameters["limit"]?.toIntOrNull() ?: 50
            val r = com.qitong.gateway.agent.v2.AgentV2Runtime
            val list = r.recentTraces(limit).map { row ->
                mapOf(
                    "traceId" to (row["trace_id"] as? String),
                    "sessionKey" to (row["session_key"] as? String),
                    "userId" to (row["user_id"] as? String),
                    "status" to (row["status"] as? String),
                    "steps" to ((row["steps"] as? Number)?.toInt() ?: 0),
                    "tokens" to ((row["total_tokens"] as? Number)?.toLong() ?: 0),
                    "cost" to ((row["cost"] as? Number)?.toDouble() ?: 0.0),
                    "startedAt" to ((row["started_at"] as? Number)?.toLong() ?: 0),
                    "endedAt" to ((row["ended_at"] as? Number)?.toLong()),
                )
            }
            AdminApi.ok(call, list, "ok")
        }
        // 某条 trace 的步骤明细
        get("/api/agent-v2/trace/{id}/steps") {
            val user = call.requireAuth(database) ?: return@get
            if (user.role != "admin") { AdminApi.fail(call, "仅管理员可查看轨迹", 403); return@get }
            val id = call.parameters["id"] ?: ""
            val r = com.qitong.gateway.agent.v2.AgentV2Runtime
            val steps = r.traceSteps(id).map { row ->
                mapOf(
                    "role" to (row["role"] as? String),
                    "content" to (row["content"] as? String),
                    "ts" to ((row["ts"] as? Number)?.toLong()),
                )
            }
            AdminApi.ok(call, steps, "ok")
        }
        // 沙盒执行记录
        get("/api/agent-v2/sandbox-jobs") {
            val user = call.requireAuth(database) ?: return@get
            if (user.role != "admin") { AdminApi.fail(call, "仅管理员可查看沙盒记录", 403); return@get }
            val limit = call.parameters["limit"]?.toIntOrNull() ?: 50
            val r = com.qitong.gateway.agent.v2.AgentV2Runtime
            val jobs = r.recentSandboxJobs(limit).map { row ->
                mapOf(
                    "jobId" to (row["job_id"] as? String),
                    "lang" to (row["lang"] as? String),
                    "backend" to (row["backend"] as? String),
                    "exitCode" to ((row["exit_code"] as? Number)?.toInt()),
                    "durationMs" to ((row["duration_ms"] as? Number)?.toLong()),
                    "stdout" to ((row["stdout"] as? String)?.take(2000)),
                    "stderr" to ((row["stderr"] as? String)?.take(1000)),
                    "ts" to ((row["ts"] as? Number)?.toLong()),
                )
            }
            AdminApi.ok(call, jobs, "ok")
        }
        // 工具清单（权限面板数据源）
        get("/api/agent-v2/tools") {
            val user = call.requireAuth(database) ?: return@get
            val r = com.qitong.gateway.agent.v2.AgentV2Runtime
            AdminApi.ok(call, r.toolCatalog(), "ok")
        }
        // 验收试跑：完整走一遍 Agent 循环（不外发消息，直接回 trace）
        post("/api/agent-v2/test-run") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val text = body["text"]?.jsonPrimitive?.content ?: ""
            if (text.isBlank()) { AdminApi.fail(call, "text 不能为空", 400); return@post }
            val permName = when (body["perm"]?.jsonPrimitive?.content?.lowercase()) {
                "member" -> if (user.role == "admin") "MEMBER" else "MEMBER"
                "admin" -> if (user.role == "admin") "ADMIN" else "MEMBER"
                else -> if (user.role == "admin") "OWNER" else "MEMBER"
            }
            val sk = body["sessionKey"]?.jsonPrimitive?.content?.ifBlank { null }
            // 验收试跑可自动确认高危操作（仅后台试跑，不影响线上会话的确认闸门）
            val autoConfirm = body["autoConfirm"]?.jsonPrimitive?.content?.equals("true", true) ?: false
            val maxAutoConfirm = body["maxAutoConfirm"]?.jsonPrimitive?.content?.toIntOrNull() ?: 2
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.qitong.gateway.agent.v2.AgentV2Runtime.testRun(
                    text, permName, sk,
                    autoConfirm = autoConfirm,
                    maxAutoConfirm = maxAutoConfirm.coerceIn(0, 5),
                )
            }
            if (result.containsKey("error")) {
                AdminApi.fail(call, result["error"] as String, 500)
            } else {
                AdminApi.ok(call, result, "试跑完成")
            }
        }

        // 技能清单
        get("/api/agent-v2/skills") {
            val user = call.requireAuth(database) ?: return@get
            val r = com.qitong.gateway.agent.v2.AgentV2Runtime
            AdminApi.ok(call, r.skillCatalog(), "ok")
        }
        // ===== 记忆配置（对齐原APP MemoryConfig：模型独立记忆开关） =====
        get("/api/memory/config") {
            val user = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getMemoryConfig(user.id), "ok")
        }
        post("/api/memory/config") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val config = mutableMapOf<String, Any?>()
            body["enabled"]?.let { config["enabled"] = it.jsonPrimitive.content == "true" }
            body["saveMode"]?.let { config["saveMode"] = it.jsonPrimitive.content }
            body["empathyLevel"]?.let { config["empathyLevel"] = it.jsonPrimitive.content.toIntOrNull() ?: 8 }
            body["thinkingDepth"]?.let { config["thinkingDepth"] = it.jsonPrimitive.content.toIntOrNull() ?: 3 }
            body["catchphrases"]?.let { config["catchphrases"] = it.jsonPrimitive.content }
            body["forbiddenWords"]?.let { config["forbiddenWords"] = it.jsonPrimitive.content }
            body["expertise"]?.let { config["expertise"] = it.jsonPrimitive.content }
            body["communicationStyle"]?.let { config["communicationStyle"] = it.jsonPrimitive.content }
            body["modelIndependent"]?.let { config["modelIndependent"] = it.jsonPrimitive.content == "true" }
            database.saveMemoryConfig(user.id, config)
            AdminApi.ok(call, null, "记忆配置已保存")
        }
        // ===== 公告（首页顶部，任意用户可见） =====
        get("/api/announcements") {
            call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getAnnouncements(), "ok")
        }
        // ===== 公告管理（仅管理员） =====
        post("/api/announcements") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val isPinned = body["isPinned"]?.jsonPrimitive?.content == "true"
            if (title.isBlank() || content.isBlank()) { AdminApi.fail(call, "标题和内容不能为空", 400); return@post }
            database.addAnnouncement(title, content, user.id, isPinned)
            database.addOpLog(user.id, user.username, "新增公告", title, call.request.local.remoteHost)
            AdminApi.ok(call, null, "公告已发布")
        }
        post("/api/announcements/update") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val isPinned = body["isPinned"]?.jsonPrimitive?.content == "true"
            database.updateAnnouncement(id, title, content, isPinned)
            database.addOpLog(user.id, user.username, "更新公告", title, call.request.local.remoteHost)
            AdminApi.ok(call, null, "公告已更新")
        }
        post("/api/announcements/delete") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            database.deleteAnnouncement(id)
            database.addOpLog(user.id, user.username, "删除公告", "id=$id", call.request.local.remoteHost)
            AdminApi.ok(call, null, "公告已删除")
        }
        // ===== 工单（用户提交，管理员可查看/反馈） =====
        get("/api/tickets") {
            val user = call.requireAuth(database) ?: return@get
            val isAdmin = user.role == "admin"
            val tickets = database.getTickets(if (isAdmin) null else user.id, isAdmin)
            // 补充用户昵称
            AdminApi.ok(call, tickets, "ok")
        }
        post("/api/tickets") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            if (title.isBlank()) { AdminApi.fail(call, "请填写标题", 400); return@post }
            val id = database.addTicket(user.id, title)
            database.addOpLog(user.id, user.username, "提交工单", title, call.request.local.remoteHost)
            // 新工单通知管理员
            Thread {
                try { kotlinx.coroutines.runBlocking { com.qitong.gateway.notify.NotificationManager.notify(
                    database, "🎫 新工单",
                    "用户 ${user.username} 提交工单: $title"
                ) } } catch (_: Exception) {}
            }.start()
            AdminApi.ok(call, mapOf("id" to id), "工单已提交")
        }
        get("/api/tickets/{id}/messages") {
            val user = call.requireAuth(database) ?: return@get
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val isAdmin = user.role == "admin"
            if (!isAdmin && !database.isTicketOwner(id, user.id)) { AdminApi.fail(call, "无权限查看该工单", 403); return@get }
            AdminApi.ok(call, database.getTicketMessages(id), "ok")
        }
        post("/api/tickets/{id}/messages") {
            val user = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val isAdmin = user.role == "admin"
            if (!isAdmin && !database.isTicketOwner(id, user.id)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            if (content.isBlank()) { AdminApi.fail(call, "消息不能为空", 400); return@post }
            database.addTicketMessage(id, user.id, if (isAdmin) "admin" else "user", content)
            AdminApi.ok(call, null, "已回复")
        }
        post("/api/tickets/{id}/status") {
            val user = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val isAdmin = user.role == "admin"
            if (!isAdmin) { AdminApi.fail(call, "仅管理员可变更状态", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val status = body["status"]?.jsonPrimitive?.content ?: "open"
            database.updateTicketStatus(id, status)
            AdminApi.ok(call, null, "状态已更新为 $status")
        }
        post("/api/tickets/{id}/delete") {
            val user = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val isAdmin = user.role == "admin"
            if (!isAdmin && !database.isTicketOwner(id, user.id)) { AdminApi.fail(call, "无权限", 403); return@post }
            database.deleteTicket(id)
            AdminApi.ok(call, null, "工单已删除")
        }
        // ===== 操作日志（管理员=全部；普通用户=自己的，独立可见） =====
        get("/api/logs") {
            val user = call.requireAuth(database) ?: return@get
            // 普通用户只看自己的操作日志，管理员看全部
            val logs = if (user.role == "admin") database.getOpLogs()
                else database.getOpLogs(user.id)
            AdminApi.ok(call, logs, "ok")
        }
        // 登录日志（宝塔风格：登录IP/成功失败/时间；管理员=全部，普通用户=自己的）
        get("/api/logs/login") {
            val user = call.requireAuth(database) ?: return@get
            val logs = if (user.role == "admin") database.getLoginLogs()
                else database.getLoginLogs(user.id)
            AdminApi.ok(call, logs, "ok")
        }
        post("/api/logs/clear") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            database.clearOpLogs()
            AdminApi.ok(call, null, "日志已清空")
        }
        post("/api/logs/login/clear") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            database.clearLoginLogs()
            AdminApi.ok(call, null, "登录日志已清空")
        }
        // ===== 通知设置（钉钉Webhook + 邮箱SMTP，仅管理员） =====
        get("/api/notify/config") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.notify.NotificationManager.getConfig(database), "ok")
        }
        post("/api/notify/config") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val cfg = mutableMapOf<String, String>()
            body["dingtalk_webhook"]?.let { cfg["dingtalk_webhook"] = it.jsonPrimitive.content }
            body["email_smtp_host"]?.let { cfg["email_smtp_host"] = it.jsonPrimitive.content }
            body["email_smtp_port"]?.let { cfg["email_smtp_port"] = it.jsonPrimitive.content }
            body["email_username"]?.let { cfg["email_username"] = it.jsonPrimitive.content }
            body["email_password"]?.let { cfg["email_password"] = it.jsonPrimitive.content }
            body["email_to"]?.let { cfg["email_to"] = it.jsonPrimitive.content }
            body["email_tls"]?.let { cfg["email_tls"] = it.jsonPrimitive.content }
            body["enable_dingtalk"]?.let { cfg["enable_dingtalk"] = it.jsonPrimitive.content }
            body["enable_email"]?.let { cfg["enable_email"] = it.jsonPrimitive.content }
            com.qitong.gateway.notify.NotificationManager.saveConfig(database, cfg)
            database.addOpLog(u.id, u.username, "更新通知配置", "钉钉/邮箱", call.request.local.remoteHost)
            AdminApi.ok(call, null, "通知配置已保存")
        }
        post("/api/notify/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val msg = body["message"]?.jsonPrimitive?.content ?: "【綦桐AI网关】测试通知，配置成功！"
            com.qitong.gateway.notify.NotificationManager.notify(database, "綦桐AI网关通知", msg)
            AdminApi.ok(call, null, "通知已发送（钉钉/邮箱）")
        }
        // ===== qtai-sj MCP 控制接口（对齐APP远程控制） =====
        // action: status(状态) / setbrain(设大脑) / setactive(设活跃模型) / speedtest(测速) / toggle(启停) / forced(强制池)
        post("/api/qtai/mcp") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val action = body["action"]?.jsonPrimitive?.content ?: "status"
            when (action) {
                "status" -> {
                    val brain = database.getUserConfig(user.id, "qtai_brain", "")
                    val active = database.getConfig("active_model_key", "").substringAfter("::", "")
                    AdminApi.ok(call, mapOf(
                        "running" to GatewayProxy.running,
                        "brain" to brain,
                        "activeModel" to active,
                        "autoFailover" to database.getConfig("auto_failover", "true"),
                        "balance" to user.balance
                    ), "ok")
                }
                "setbrain" -> {
                    val brain = body["brain"]?.jsonPrimitive?.content ?: ""
                    database.setUserConfig(user.id, "qtai_brain", brain)
                    AdminApi.ok(call, mapOf("brain" to brain), "大脑已绑定")
                }
                "setactive" -> {
                    val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: ""
                    if (modelKey.isNotBlank()) {
                        // ★ v1.311 走统一写入层（管理员操作 → 全站语义）
                        val r = com.qitong.gateway.http.ActiveModelWriter.setActive(database, 0L, modelKey, "后台设置活跃模型")
                        if (!r.ok) AdminApi.fail(call, r.reason, 400)
                        else AdminApi.ok(call, mapOf("activeModel" to r.activeKey.substringAfter("::", r.activeKey), "version" to r.version), "活跃模型已设置")
                    } else AdminApi.fail(call, "modelKey不能为空", 400)
                }
                "speedtest" -> {
                    val results = GatewayScheduler.refreshHealthCache(database, force = true)
                    GatewayScheduler.buildPipelineSortedModels(database)
                    val ok = results.count { it.isHealthy }
                    AdminApi.ok(call, mapOf("total" to results.size, "ok" to ok), "测速完成")
                }
                "toggle" -> {
                    GatewayProxy.running = !GatewayProxy.running
                    AdminApi.ok(call, mapOf("running" to GatewayProxy.running), if (GatewayProxy.running) "网关已启动" else "网关已停止")
                }
                "forced" -> {
                    val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: ""
                    val current = database.getUserConfig(user.id, "forced_pool_keys", "").split(",").filter { it.isNotBlank() }.toMutableList()
                    if (modelKey.isNotBlank()) {
                        // 点灯=强制切换：无论是否已在池中，都移到首位
                        current.remove(modelKey)
                        current.add(0, modelKey)
                        database.setUserConfig(user.id, "forced_pool_keys", current.joinToString(","))
                        database.setUserConfig(user.id, "active_model_key", modelKey)
                        AdminApi.ok(call, mapOf("forcedPool" to current), "已强制切换到 $modelKey")
                    } else {
                        database.setUserConfig(user.id, "forced_pool_keys", "")
                        AdminApi.ok(call, mapOf("forcedPool" to emptyList<String>()), "强制池已清空")
                    }
                }
                else -> AdminApi.fail(call, "未知操作", 400)
            }
        }
        // ===== 语言设置（按用户） =====
        get("/api/me/language") {
            val user = call.requireAuth(database) ?: return@get
            val lang = database.getUserConfig(user.id, "language", "zh")
            AdminApi.ok(call, mapOf("language" to lang), "ok")
        }
        post("/api/me/language") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val lang = body["language"]?.jsonPrimitive?.content ?: "zh"
            database.setUserConfig(user.id, "language", lang)
            AdminApi.ok(call, null, "语言已切换")
        }
        // 密钥编辑（启用/停用/放模型）
        post("/api/keys/update") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val key = body["key"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "密钥无效", 400); return@post }
            val entry = database.getApiKeys().find { it.key == key } ?: run { AdminApi.fail(call, "密钥不存在", 404); return@post }
            if (!AdminApi.canManageResource(u, AdminApi.Perm.K_MANAGE, entry.ownerId)) { AdminApi.fail(call, "无权限编辑该密钥", 403); return@post }
            val updated = entry.copy(
                label = body["label"]?.jsonPrimitive?.content ?: entry.label,
                enabled = body["enabled"]?.let {
                    when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> entry.enabled }
                } ?: entry.enabled,
                allowedModels = body["allowedModels"]?.let {
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { entry.allowedModels }
                } ?: entry.allowedModels,
                qtaiSjAccess = body["qtaiSjAccess"]?.let {
                    when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> entry.qtaiSjAccess }
                } ?: entry.qtaiSjAccess
            )
            database.updateApiKey(updated)
            AdminApi.ok(call, null, "密钥已更新")
        }

        // 聊天（按用户隔离）
        get("/api/conversations") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, if (u.role == "admin") AdminApi.getConversations(database) else AdminApi.getConversationsForUser(database, u.id)) }
        post("/api/conversations") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            AdminApi.ok(call, mapOf("id" to AdminApi.createConversation(database, body["title"]?.jsonPrimitive?.content ?: "新对话", u.id)), "创建成功")
        }
        get("/api/conversations/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val u = call.requireAuth(database) ?: return@get
            // ★ v1.311 P0-1 归属校验：非本人（且非管理员）一律 404，不泄露资源是否存在
            val conv = Ownership.ownedConversationOrNull(database, id, u)
                ?: run { AdminApi.fail(call, "会话不存在", 404); return@get }
            AdminApi.ok(call, AdminApi.getConversation(database, conv.id))
        }
        delete("/api/conversations/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            // ★ v1.311 P0-1：原先连 user 都没取，任意用户可删他人会话
            if (Ownership.ownedConversationOrNull(database, id, u) == null) {
                AdminApi.fail(call, "会话不存在", 404); return@delete
            }
            AdminApi.deleteConversation(database, id)
            database.addOpLog(u.id, u.username, "删除会话", "会话$id", call.request.local.remoteHost)
            AdminApi.ok(call, null, "已删除")
        }
        // 重命名会话（自定义标题）
        post("/api/conversations/{id}/rename") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            // ★ v1.311 P0-1 归属校验
            if (Ownership.ownedConversationOrNull(database, id, u) == null) {
                AdminApi.fail(call, "会话不存在", 404); return@post
            }
            val body = call.receiveJsonObjectLoose()
            val title = body["title"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (title.isBlank()) { AdminApi.fail(call, "标题不能为空", 400); return@post }
            AdminApi.renameConversation(database, id, title.take(40))
            database.addOpLog(u.id, u.username, "重命名会话", "会话$id → $title", call.request.local.remoteHost)
            AdminApi.ok(call, null, "标题已更新")
        }
        // ★ v86 编辑历史消息（树形分支：改了某条历史消息后，其后消息删除，重新生成）
        post("/api/conversations/{id}/messages/{mid}/edit") {
            val u = call.requireAuth(database) ?: return@post
            val convId = call.parameters["id"]?.toLongOrNull() ?: return@post
            val mid = call.parameters["mid"]?.toLongOrNull() ?: return@post
            val body = call.receiveJsonObjectLoose()
            val newContent = body["content"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (newContent.isBlank()) { AdminApi.fail(call, "内容不能为空", 400); return@post }
            // ★ v1.311 P0-1 归属校验：会话必须属于本人（或管理员），消息必须属于该会话
            if (!Ownership.ownedMessageOrNull(database, convId, mid, u)) {
                AdminApi.fail(call, "消息不存在", 404); return@post
            }
            val msgs = database.getMessagesByConversation(convId)
            val target = msgs.firstOrNull { it.id == mid } ?: run { AdminApi.fail(call, "消息不存在", 404); return@post }
            if (target.role != "user") { AdminApi.fail(call, "仅用户消息可编辑", 400); return@post }
            // 改内容 + 截断其后（形成新分支）
            database.updateChatMessageContent(mid, newContent)
            database.truncateMessagesAfter(convId, mid)
            database.addOpLog(u.id, u.username, "编辑消息", "会话$convId 消息$mid 已编辑", call.request.local.remoteHost)
            AdminApi.ok(call, null, "已编辑，可继续发送重新生成")
        }
        // ★ v86 上下文压缩（Context Compact：保留最近 N 条，更早折叠成摘要）
        post("/api/conversations/{id}/compact") {
            val u = call.requireAuth(database) ?: return@post
            val convId = call.parameters["id"]?.toLongOrNull() ?: return@post
            // ★ v1.311 P0-1 归属校验
            if (Ownership.ownedConversationOrNull(database, convId, u) == null) {
                AdminApi.fail(call, "会话不存在", 404); return@post
            }
            val body = call.receiveJsonObjectLoose()
            val keepLast = body["keepLast"]?.jsonPrimitive?.content?.toIntOrNull() ?: 12
            val ok = database.compactContext(convId, keepLast.coerceIn(4, 50))
            if (ok) {
                database.addOpLog(u.id, u.username, "压缩上下文", "会话$convId 保留最近 ${keepLast}条", call.request.local.remoteHost)
                AdminApi.ok(call, null, "上下文已压缩")
            } else {
                AdminApi.ok(call, null, "对话不够长，无需压缩")
            }
        }
        post("/api/chat") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            AdminApi.ok(call, AdminApi.chat(database, body, u), "完成")
        }
        // ★ v1.128b 内置聊天 SSE 流式代理：后台登录鉴权 → 回环转发网关(127.0.0.1:18889) → SSE 字节透传
        // 解决 v1.127 前端用 qt_token 直调 /v1/chat/completions 因网关只认 sk- API Key 而 401 的问题
        // 回环请求(127.0.0.1)命中 isLocalRequest 放行免 key，天然安全
        post("/api/chat/stream") {
            val u = call.requireAuth(database) ?: return@post
            if (u.id <= 0) { AdminApi.fail(call, "未登录", 401); return@post }
            val rawBody = call.receiveText()
            runCatching {
                val gatewayPort = database.getConfig("gateway_port", "18889")
                val upstreamUrl = "http://127.0.0.1:$gatewayPort/v1/chat/completions"
                val client = com.qitong.gateway.network.UpstreamClient.getClient(useProxy = false, stream = true)
                val req = okhttp3.Request.Builder()
                    .url(upstreamUrl)
                    .post(rawBody.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
                    .header("Accept", "text/event-stream")
                    .build()
                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val code = resp.code
                    resp.close()
                    AdminApi.fail(call, "网关转发失败 HTTP $code", 502)
                    return@post
                }
                val source = resp.body?.source()
                if (source == null) { resp.close(); AdminApi.fail(call, "网关无响应", 502); return@post }
                // 流式 SSE 透传
                call.response.headers.append("Content-Type", "text/event-stream; charset=utf-8")
                call.response.headers.append("Cache-Control", "no-cache")
                call.response.headers.append("Connection", "keep-alive")
                try {
                    call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                        val buf = ByteArray(8192)
                        var n: Int
                        source.timeout().timeout(300, java.util.concurrent.TimeUnit.SECONDS)
                        while (true) {
                            n = runCatching { source.read(buf) }.getOrNull() ?: -1
                            if (n < 0) break
                            if (n > 0) { runCatching { writeFully(buf, 0, n); flush() } }
                        }
                    }
                } finally {
                    resp.close()
                }
            }.onFailure { e ->
                AdminApi.fail(call, "流式转发失败: ${e.message}", 500)
            }
        }
        // 上传图片/文件（base64），返回可访问 URL
        post("/api/upload") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val filename = body["filename"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "file" }
            val b64 = body["data"]?.jsonPrimitive?.content.orEmpty()
            val mime = body["mime"]?.jsonPrimitive?.content.orEmpty()
            if (b64.length < 4) { AdminApi.fail(call, "内容为空", 400); return@post }
            val uploadDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong", "uploads")
            uploadDir.mkdirs()
            val safeName = filename.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            val out = java.io.File(uploadDir, "${System.currentTimeMillis()}_$safeName")
            runCatching {
                val clean = b64.replace(Regex("^data:.*;base64,"), "")
                val bytes = java.util.Base64.getDecoder().decode(clean)
                out.writeBytes(bytes)
            }.onFailure { AdminApi.fail(call, "上传失败: ${it.message}", 500); return@post }
            AdminApi.ok(call, mapOf("url" to "/uploads/${out.name}", "name" to safeName, "size" to out.length(), "mime" to mime), "上传成功")
        }
        // 静态访问上传的文件
        staticFiles("/uploads", java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong", "uploads"))

        // 状态
        get("/api/status") {
            val viewer = call.authUser(database)   // 当前登录用户（可能为null=本地/未登录）
            val viewerId = viewer?.id ?: 0L
            val isAdmin = viewer?.role == "admin"
            AdminApi.respondJson(call, buildJsonObject {
                put("code", JsonPrimitive(0)); put("msg", JsonPrimitive("ok"))
                put("data", buildJsonObject {
                    put("status", JsonPrimitive("ok"))
                    put("version", JsonPrimitive(com.qitong.gateway.model.AppInfo.version))
                    put("isAdmin", JsonPrimitive(isAdmin))  // ★ v1.166 前端据此隐藏普通用户的启停按钮
                    // running：管理员=全局网关状态；普通用户=自己的API开关(api_enabled)
                    val userRunning = if (isAdmin) GatewayProxy.running
                    else if (viewerId > 0) database.getUserConfig(viewerId, "api_enabled", "true").toBoolean()
                    else GatewayProxy.running
                    put("running", JsonPrimitive(userRunning))
                    put("uptime", JsonPrimitive((System.currentTimeMillis() - GatewayProxy.startTime) / 1000))
                    put("balance", JsonPrimitive(viewer?.balance ?: 0.0))
                    put("role", JsonPrimitive(viewer?.role ?: ""))
                    put("requireApiKey", JsonPrimitive(database.getConfig("require_api_key", "true").toBoolean()))
                    put("autoFailover", JsonPrimitive(database.getConfig("auto_failover", "true").toBoolean()))
                    // 网关地址（★ v1.187 节点域名优先：首页隐藏 IP，默认显示节点域名）
                    put("gatewayPort", JsonPrimitive(database.getConfig("gateway_port", "18889")))
                    put("serverIp", JsonPrimitive(serverIp()))
                    put("localAddr", JsonPrimitive("http://" + serverIp() + ":" + database.getConfig("gateway_port", "18889") + "/v1"))
                    // 当前访问域名（匹配反代域名，如 ai.jili5.cn；无域名则为空）
                    val reqHost = call.request.headers["Host"] ?: ""
                    val domain = reqHost.substringBefore(":").trim().takeIf { it.isNotBlank() && !it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) && it != "localhost" } ?: ""
                    put("serverDomain", JsonPrimitive(domain))
                    put("domainAddr", JsonPrimitive(if (domain.isNotBlank()) "https://$domain/v1" else ""))
                    // ★ v1.187 节点域名列表（首页接入实例用：默认节点优先，多个可复制）
                    val nodes = database.getEnabledNodeDomains()
                    put("nodes", JsonArray(nodes.map { n ->
                        buildJsonObject {
                            put("id", JsonPrimitive(n["id"] as? Long ?: 0))
                            put("domain", JsonPrimitive(n["domain"] as? String ?: ""))
                            put("port", JsonPrimitive(n["port"] as? Int ?: 80))
                            put("country", JsonPrimitive(n["country"] as? String ?: ""))
                            put("note", JsonPrimitive(n["note"] as? String ?: ""))
                            put("isDefault", JsonPrimitive((n["isDefault"] as? Boolean) == true))
                        }
                    }))
                    // 默认节点（无时为空）
                    val defaultNode = database.getDefaultNodeDomain()
                    put("defaultNode", JsonPrimitive(defaultNode?.get("domain") as? String ?: ""))
                    // 强制故障池：管理员=全局池；用户=自己的池
                    val forcedPoolStr = if (isAdmin) {
                        database.getConfig("forced_pool_keys", "")
                    } else if (viewerId > 0) {
                        database.getUserConfig(viewerId, "forced_pool_keys", "")
                    } else {
                        database.getConfig("forced_pool_keys", "")
                    }
                    // 活跃模型：用户=自己的（点灯后）；管理员=全局
                    val activeStr = if (isAdmin) {
                        database.getConfig("active_model_key", "").substringAfter("::", "")
                    } else if (viewerId > 0) {
                        val userActive = database.getUserConfig(viewerId, "active_model_key", "")
                        if (userActive.isNotBlank()) userActive.substringAfter("::", userActive)
                        else database.getConfig("active_model_key", "").substringAfter("::", "")
                    } else {
                        database.getConfig("active_model_key", "").substringAfter("::", "")
                    }
                    put("activeModel", JsonPrimitive(activeStr))
                    // 当前真实活跃（含强制池首位）
                    val forcedActive = forcedPoolStr.split(",").filter { it.isNotBlank() }.firstOrNull()
                    put("forcedActive", JsonPrimitive(forcedActive?.substringAfter("::", forcedActive) ?: ""))
                    // 最近一次实际成功命中的模型（自动故障转移后灯跟随它）
                    put("runtimeActive", JsonPrimitive(com.qitong.gateway.http.GatewayProxy.lastServedKey.substringAfter("::", "")))
                    put("runtimeActiveKey", JsonPrimitive(com.qitong.gateway.http.GatewayProxy.lastServedKey))
                    put("runtimeActiveAt", JsonPrimitive(com.qitong.gateway.http.GatewayProxy.lastServedAt))
                    put("forcedPool", JsonArray(forcedPoolStr.split(",").filter { it.isNotBlank() }.map { JsonPrimitive(it) }))
                    // ★ v1.315.0 首页「正在调用」：在途请求快照（服务商名 + 模型 + 已跑毫秒）
                    put("inflight", JsonArray(
                        com.qitong.gateway.http.InFlightTracker
                            .snapshot(userId = if (isAdmin) 0L else viewerId)
                            .map { row ->
                                buildJsonObject {
                                    row.forEach { (k, v) ->
                                        when (v) {
                                            null -> put(k, JsonNull)
                                            is Boolean -> put(k, JsonPrimitive(v))
                                            is Int -> put(k, JsonPrimitive(v))
                                            is Long -> put(k, JsonPrimitive(v))
                                            is Double -> put(k, JsonPrimitive(v))
                                            else -> put(k, JsonPrimitive(v.toString()))
                                        }
                                    }
                                }
                            }
                    ))
                    put("inflightCount", JsonPrimitive(com.qitong.gateway.http.InFlightTracker.count(if (isAdmin) 0L else viewerId)))
                    // ★ v1.318.0 切换暂存（20 秒窗口）：null 表示当前没有待决切换
                    put("switchStage", run {
                        val snap = com.qitong.gateway.http.SwitchStaging.snapshotOf(if (isAdmin) 0L else viewerId)
                        if (snap == null) JsonNull else buildJsonObject {
                            snap.forEach { (k, v) ->
                                when (v) {
                                    null -> put(k, JsonNull)
                                    is Boolean -> put(k, JsonPrimitive(v))
                                    is Int -> put(k, JsonPrimitive(v))
                                    is Long -> put(k, JsonPrimitive(v))
                                    is Double -> put(k, JsonPrimitive(v))
                                    else -> put(k, JsonPrimitive(v.toString()))
                                }
                            }
                        }
                    })
                    put("switchStageWindowMs", JsonPrimitive(com.qitong.gateway.http.SwitchStaging.STAGE_TIMEOUT_MS))
                    put("modelFailoverThreshold", JsonPrimitive(database.getConfig("model_failover_threshold", "20").trim().toIntOrNull() ?: 20))
                    // ★ v1.174 Agent 实时运行状态（沙盒可视化；管理员看全部，普通用户看自己的）
                    put("agentRuns", JsonArray(
                        com.qitong.gateway.http.AgentRunTracker.snapshot(if (isAdmin) 0L else viewerId).map { row ->
                            buildJsonObject { row.forEach { (k, v) -> put(k, AdminApi.encodeElementPublic(v)) } }
                        }
                    ))
                    // ★ v1.174 Linux 系统状态（安装清单 + 会话数）
                    put("linux", buildJsonObject {
                        put("distros", JsonArray(
                            com.qitong.gateway.http.LinuxSystemManager.allInstallStates().map { row ->
                                buildJsonObject { row.forEach { (k, v) -> put(k, AdminApi.encodeElementPublic(v)) } }
                            }
                        ))
                        put("sessions", JsonArray(
                            com.qitong.gateway.http.LinuxSystemManager.linuxSessionsJson(if (isAdmin) 0L else viewerId).map { row ->
                                buildJsonObject { row.forEach { (k, v) -> put(k, AdminApi.encodeElementPublic(v)) } }
                            }
                        ))
                    })
                    // ★ v1.172 预测式预热状态（思考阶段已预建连接的目标 + 命中统计；故障转移用连接池，本身无需感知）
                    put("prewarm", buildJsonObject {
                        val pw = com.qitong.gateway.http.PredictivePrewarm.snapshot()
                        put("active", JsonPrimitive(pw["active"] as? Boolean ?: false))
                        put("prewarmedKey", JsonPrimitive(pw["prewarmedKey"] as? String ?: ""))
                        put("prewarmCount", JsonPrimitive(pw["prewarmCount"] as? Int ?: 0))
                        put("prewarmHitCount", JsonPrimitive(pw["prewarmHitCount"] as? Int ?: 0))
                        // ★ v1.318.4 观测：确认预判用的是「本次请求真实候选序」（candidatesCount>1）而不是池首
                        put("candidatesCount", JsonPrimitive(pw["candidatesCount"] as? Int ?: 0))
                        put("contextModel", JsonPrimitive(pw["contextModel"] as? String ?: ""))
                    })
                    // ★ v1.318.5 限额总开关状态（默认 false = 不限制，对齐 APP 版）
                    put("limits", buildJsonObject {
                        put("enforced", JsonPrimitive(com.qitong.gateway.rate.RateLimiter.enforced(database)))
                        put("speedMinIntervalMin", JsonPrimitive(database.getConfig("speed_min_interval_min", "10")))
                        // ★ v1.318.6 上下文限制开关 + 延迟队列规模（超出的 token 排队不删除）
                        put("contextLimitEnabled", JsonPrimitive(database.getConfig("context_limit_enabled", "false").toBoolean()))
                        put("contextQueueKeys", JsonPrimitive(com.qitong.gateway.http.ContextTrimmer.queueKeyCount()))
                    })
                    // 自动测速：管理员=全局；用户=自己的
                    val autoSpeedStr = if (isAdmin) {
                        database.getConfig("auto_speedtest", "false")
                    } else if (viewerId > 0) {
                        database.getUserConfig(viewerId, "auto_speedtest", "false")
                    } else {
                        "false"
                    }
                    put("autoSpeedTest", JsonPrimitive(autoSpeedStr.toBoolean()))
                    put("speedIntervalMin", JsonPrimitive(
                        if (isAdmin) database.getConfig("speed_interval_min", "240")
                        else if (viewerId > 0) database.getUserConfig(viewerId, "speed_interval_min", "240")
                        else "240"
                    ))
                    // 排行榜数据源：用户只看 公用+自己的模型；管理员看全部（★ v1.174 隐藏的模型跟停用同理彻底过滤）
                    val allModels = database.getModels()
                    val hiddenIds = database.getHiddenModelIds(viewerId)
                    val visibleModels = (if (isAdmin) allModels
                    else if (viewerId > 0) allModels.filter { m -> com.qitong.gateway.http.ModelVisibility.canSee(database, m, viewerId, false) }
                    else allModels.filter { it.isPublic }).filter { !hiddenIds.contains(it.id) }
                    val enabledModels = visibleModels.filter { it.isEnabled }
                    // 可见模型 key 集合（过滤全局健康缓存）
                    val visibleKeys = visibleModels.map { GatewayScheduler.routeKey(it.providerId, it.modelId) }.toSet()
                    val pipSorted = GatewayScheduler.buildPipelineSortedModels(database).filter { it in visibleKeys }
                    val sortedAll = pipSorted + enabledModels
                        .filter { GatewayScheduler.routeKey(it.providerId, it.modelId) !in pipSorted }
                        .map { GatewayScheduler.routeKey(it.providerId, it.modelId) }
                    put("pipelineSorted", JsonArray(sortedAll.map { JsonPrimitive(it) }))
                    put("healthCache", JsonArray(synchronized(GatewayScheduler.healthCache) {
                        GatewayScheduler.healthCache.entries.filter { (k, _) -> k in sortedAll }.map { (k, v) ->
                            buildJsonObject {
                                put("key", JsonPrimitive(k))
                                put("modelId", JsonPrimitive(v.modelId))
                                put("providerId", JsonPrimitive(v.providerId))
                                put("latencyMs", JsonPrimitive(if (v.isHealthy) v.totalMs else -1))
                                put("ttftMs", JsonPrimitive(v.ttftMs))
                                put("tps", JsonPrimitive(v.tps))
                                put("totalMs", JsonPrimitive(v.totalMs))
                                put("isHealthy", JsonPrimitive(v.isHealthy))
                                put("successCount", JsonPrimitive(v.successCount))
                                put("channelCount", JsonPrimitive(v.channelCount))
                                put("channelMask", JsonPrimitive(v.channelMask))
                                // ★ v1.276 失败原因（首页排行榜失败时显示地域限制/鉴权失败/超时等具体原因）
                                put("failReason", JsonPrimitive(v.failReason))
                            }
                        }
                    }))
                    // ★ v1.166 系统动态持久化：首页⚡系统动态历史记录（最近10条，刷新页面不丢）
                    put("gatewayLogs", JsonArray(database.getGatewayLogs(10).map { log ->
                        buildJsonObject {
                            put("id", JsonPrimitive(log["id"] as? Long ?: 0L))
                            put("type", JsonPrimitive(log["type"] as? String ?: "info"))
                            put("content", JsonPrimitive(log["content"] as? String ?: ""))
                            put("createdAt", JsonPrimitive(log["createdAt"] as? Long ?: 0L))
                        }
                    }))
                })
            }, 200)
        }

        // ★ v1.187 节点域名管理（自定义接入域名：添加/编辑/删除/停用/设为默认/自动获取当前访问域名）
        get("/api/nodes") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getNodeDomains(), "ok")
        }
        post("/api/nodes/add") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val domain = body["domain"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "域名不能为空", 400); return@post }
            val port = body["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 80
            val country = body["country"]?.jsonPrimitive?.content ?: ""
            val note = body["note"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.let { it.jsonPrimitive?.content?.toBooleanStrictOrNull() } ?: true
            val id = database.addNodeDomain(domain, port, country, note, enabled)
            if (id <= 0) { AdminApi.fail(call, "添加失败（域名可能已存在或为空）", 400); return@post }
            database.addOpLog(u.id, u.username, "节点域名", "添加节点 $domain", call.request.local.remoteHost)
            database.addGatewayLog("node", "🌐 新增节点域名：$domain")
            AdminApi.ok(call, mapOf("id" to id), "节点域名已添加")
        }
        post("/api/nodes/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            val domain = body["domain"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "域名不能为空", 400); return@post }
            val port = body["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 80
            val country = body["country"]?.jsonPrimitive?.content ?: ""
            val note = body["note"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.let { it.jsonPrimitive?.content?.toBooleanStrictOrNull() } ?: true
            database.updateNodeDomain(id, domain, port, country, note, enabled)
            database.addOpLog(u.id, u.username, "节点域名", "编辑节点 $domain", call.request.local.remoteHost)
            AdminApi.ok(call, null, "节点域名已更新")
        }
        post("/api/nodes/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            database.deleteNodeDomain(id)
            database.addGatewayLog("node", "🗑 删除节点域名（ID=$id）")
            AdminApi.ok(call, null, "节点域名已删除")
        }
        post("/api/nodes/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            database.setNodeDomainEnabled(id, enabled)
            AdminApi.ok(call, null, if (enabled) "节点已启用" else "节点已停用")
        }
        post("/api/nodes/default") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receiveJsonObjectLoose()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            database.setNodeDomainDefault(id)
            AdminApi.ok(call, null, "已设为默认节点")
        }
        post("/api/nodes/auto-detect") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            // 自动获取当前访问域名并加入节点（首次安装引导用）
            val reqHost = call.request.headers["Host"] ?: ""
            val autoDomain = reqHost.substringBefore(":").trim()
                .takeIf { it.isNotBlank() && !it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) && it != "localhost" }
            if (autoDomain == null) { AdminApi.fail(call, "当前访问不是域名（IP/本地访问无法自动获取），请手动填写", 400); return@post }
            val id = database.addNodeDomain(autoDomain, 80, "", "自动获取", true)
            if (id <= 0) { AdminApi.fail(call, "该域名已存在", 400); return@post }
            database.addOpLog(u.id, u.username, "节点域名", "自动获取域名 $autoDomain", call.request.local.remoteHost)
            database.addGatewayLog("node", "🌐 自动获取节点域名：$autoDomain")
            AdminApi.ok(call, mapOf("id" to id, "domain" to autoDomain), "已自动获取域名并添加")
        }

        // 网关启停控制：★ v1.166 仅管理员可操作全局开关；普通用户无权限（403），用户级 API 开关走独立接口
        post("/api/gateway/toggle") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val action = body["action"]?.jsonPrimitive?.content ?: "toggle"
            if (u.role != "admin") {
                AdminApi.fail(call, "仅管理员可控制网关启停", 403); return@post
            }
            val newState = GatewayProxy.toggleGateway(action, database)
            AdminApi.ok(call, mapOf("running" to newState), if (newState) "网关已启动" else "网关已停止")
        }
        // ★ v1.166 用户级 API 开关（普通用户只控制自己密钥的转发，不碰全局网关）
        post("/api/gateway/user-toggle") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val action = body["action"]?.jsonPrimitive?.content ?: "toggle"
            val newState = database.getUserConfig(u.id, "api_enabled", "true") == "false"
            database.setUserConfig(u.id, "api_enabled", newState.toString())
            AdminApi.ok(call, mapOf("running" to newState), if (newState) "API 已启用" else "API 已暂停")
        }

        // 设置活跃模型（qtai-sj 解析目标）
        post("/api/gateway/active-model") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val key = body["modelKey"]?.jsonPrimitive?.content ?: ""
            if (key.isNotBlank()) {
                // ★ v1.311 作用域化 + 统一写层：管理员→全站语义，普通用户→只写自己的
                val isAdm = u.role == "admin"
                val scopeUid = if (isAdm) 0L else u.id
                val r = com.qitong.gateway.http.ActiveModelWriter.setActive(database, scopeUid, key, "后台设置活跃模型")
                if (!r.ok) { AdminApi.fail(call, r.reason, 400); return@post }
                database.addOpLog(u.id, u.username, "切换模型", "设置活跃模型: ${r.activeKey.substringAfter("::", r.activeKey)}（${r.scope}）", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("activeModel" to r.activeKey, "scope" to r.scope, "version" to r.version), "已设置活跃模型")
            } else AdminApi.fail(call, "modelKey不能为空", 400)
        }

        // 强制故障池 + 点灯强制切换：管理员=全局池；用户=自己的池（按key属主隔离）
        // ★ v1.310 点灯状态接口：前端轮询校正 + 排障一眼定性（不用翻日志）
        //   返回：池内模型、全局/用户各自生效值、版本号、作用域、大脑缓存是否开启
        get("/api/gateway/forced-pool/status") {
            val u = call.requireAuth(database) ?: return@get
            val isAdmin = u.role == "admin"
            val globalActive = com.qitong.gateway.http.ActiveModelWriter.globalActive(database)
            val userActive = com.qitong.gateway.http.ActiveModelWriter.userActive(database, u.id)
            val globalPool = database.getConfig("forced_pool_keys", "")
                .split(",").map { it.trim() }.filter { it.isNotBlank() }
            val userPool = database.getUserConfig(u.id, "forced_pool_keys", "")
                .split(",").map { it.trim() }.filter { it.isNotBlank() }
            // 实际生效值按 resolveModelId 的优先链推导（避免前端自己算，算错了灯就显示歪）
            val effective = when {
                userActive.isNotBlank() -> userActive
                userPool.isNotEmpty() -> userPool.first()
                globalActive.isNotBlank() -> globalActive
                globalPool.isNotEmpty() -> globalPool.first()
                else -> ""
            }
            AdminApi.ok(
                call,
                mapOf(
                    "pool" to if (userPool.isNotEmpty()) userPool else globalPool,
                    "poolScope" to (if (userPool.isNotEmpty()) "USER" else "GLOBAL"),
                    "globalActive" to globalActive,
                    "userActive" to userActive,
                    "effectiveActive" to effective,
                    "effectiveModel" to effective.substringAfter("::", effective),
                    "globalVersion" to com.qitong.gateway.http.ActiveModelWriter.globalVersion(database),
                    "userVersion" to com.qitong.gateway.http.ActiveModelWriter.userVersion(database, u.id),
                    "isAdmin" to isAdmin,
                    "runtimeServedKey" to com.qitong.gateway.http.GatewayProxy.servedKeyOf(u.id),
                    "runtimeServedAt" to com.qitong.gateway.http.GatewayProxy.servedAtOf(u.id),
                    // ★ v1.317 三态灯需要的判定：是否还在活跃窗口（对齐 APP 版 30 秒内有流量才算 active）
                    "runtimeServedActive" to run {
                        val at = com.qitong.gateway.http.GatewayProxy.servedAtOf(u.id)
                        at > 0 && (System.currentTimeMillis() - at) < 30_000L
                    },
                    "runtimeServedAgeMs" to run {
                        val at = com.qitong.gateway.http.GatewayProxy.servedAtOf(u.id)
                        if (at > 0) System.currentTimeMillis() - at else -1L
                    },
                    // ★ v1.317 在途请求（正在调用中）对应的模型 key，用于「调用中」脉冲灯
                    "inflightKeys" to com.qitong.gateway.http.InFlightTracker
                        .snapshot(userId = if (isAdmin) 0L else u.id)
                        .map { it["key"] as? String ?: "" }
                        .filter { it.isNotBlank() },
                    "inflightActiveCount" to com.qitong.gateway.http.InFlightTracker.count(if (isAdmin) 0L else u.id),
                    "brainEnabled" to com.qitong.gateway.http.SmartDispatcher.isEnabled(database, u.id),
                    // ★ v1.318.0 切换暂存（20 秒窗口）：前端据此显示「切换暂存中，N 秒内没有下一次请求就回滚」
                    "switchStage" to com.qitong.gateway.http.SwitchStaging.snapshotOf(if (isAdmin) 0L else u.id),
                    "switchStageWindowMs" to com.qitong.gateway.http.SwitchStaging.STAGE_TIMEOUT_MS,
                    // ★ v1.318.9【多用户多 key 动态通道】首页要能看到「每个通道各自在跑什么」，
                    //   但**绝不能因为展示就把主用模型切掉** —— 这是纯只读观测数据：
                    //   key=providerId::modelId（在途）或最近命中，channels 列出每个通道的
                    //   在途数 / 最近命中模型 / 密钥池健康（总/冷却/可用），前端只渲染不写配置。
                    "channels" to com.qitong.gateway.http.ChannelRuntime.snapshot(
                        database,
                        userId = if (isAdmin) 0L else u.id,
                        scopeAll = isAdmin,
                    ),
                ),
                "ok",
            )
        }

        post("/api/gateway/forced-pool") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val action = body["action"]?.jsonPrimitive?.content ?: "add"
            val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: ""
            val isAdmin = u.role == "admin"
            // 非管理员走用户级隔离（用户自己的池 + 活跃模型互不串）
            if (!isAdmin) {
                val proxy = GatewayProxy(database)
                // ★ v1.318.6 点灯回滚：一键退回上一次点灯前的状态（对齐 APP 版「可退回」）
                if (body["action"]?.jsonPrimitive?.content == "rollback") {
                    val ok = com.qitong.gateway.http.LightRollback.rollback(database, u.id)
                    val pool = database.getUserConfig(u.id, "forced_pool_keys", "").split(",").filter { it.isNotBlank() }
                    AdminApi.ok(call, mapOf("forcedPool" to pool, "activeModel" to database.getUserConfig(u.id, "active_model_key", "").substringAfter("::", "")), if (ok) "已回滚到上一次点灯前的状态" else "没有可回滚的快照")
                    return@post
                }
                when (action) {
                    "add" -> {
                        // ★ v1.318.8 如实回报：点灯失败必须让前端看到错误，而不是假成功（灯不跟随的根因之一）
                        val ok = proxy.userForceModel(u.id, modelKey) // 点灯=强制切到该模型（置首位+活跃）
                        if (!ok) {
                            AdminApi.fail(call, "点灯失败：该模型可能已停用或不存在（$modelKey）", 400)
                            return@post
                        }
                        val pool = database.getUserConfig(u.id, "forced_pool_keys", "").split(",").filter { it.isNotBlank() }
                        AdminApi.ok(call, mapOf(
                            "forcedPool" to pool,
                            "activeModel" to modelKey.substringAfter("::", modelKey),
                            "activeKey" to modelKey,
                            "scope" to "USER"
                        ), "已强制切换到 $modelKey")
                    }
                    "remove" -> {
                        proxy.userUnforceModel(u.id, modelKey)
                        val pool = database.getUserConfig(u.id, "forced_pool_keys", "").split(",").filter { it.isNotBlank() }
                        AdminApi.ok(call, mapOf("forcedPool" to pool, "activeModel" to database.getUserConfig(u.id, "active_model_key", "").substringAfter("::", "")), "已移出强制池")
                    }
                    "move" -> {
                        val dir = body["dir"]?.jsonPrimitive?.content ?: "down"
                        val pool = proxy.moveForcedModel(u.id, modelKey, dir) // 调池内顺序（up=往前/down=往后，序号=切换优先）
                        AdminApi.ok(call, mapOf("forcedPool" to pool, "activeModel" to database.getUserConfig(u.id, "active_model_key", "").substringAfter("::", "")), "顺序已调整")
                    }
                    "clear" -> {
                        database.setUserConfig(u.id, "forced_pool_keys", "")
                        database.setUserConfig(u.id, "active_model_key", "")
                        AdminApi.ok(call, mapOf("forcedPool" to emptyList<String>(), "activeModel" to ""), "已清空，恢复自动选择")
                    }
                    else -> AdminApi.fail(call, "未知操作", 400)
                }
                // ★ v1.311 用户自己配池 → 挂载该用户的专属管家实例（幂等），并记录手动静默期
                runCatching {
                    com.qitong.gateway.http.ActiveModelWriter.markManual(database, u.id)
                    val nowPool = com.qitong.gateway.http.ActiveModelWriter.pool(database, u.id)
                    if (nowPool.isEmpty()) {
                        com.qitong.gateway.sandbox.QtaiSjSteward.detach(u.id)
                    } else {
                        com.qitong.gateway.sandbox.QtaiSjSteward.attach(database, u.id)
                    }
                }
                return@post
            }
            // 管理员：全局池（不改用户级）
            val key = "forced_pool_keys"
            val current = database.getConfig(key, "").split(",").filter { it.isNotBlank() }.toMutableList()
            // ★ v1.318.6 管理员点灯回滚：一键退回上一次点灯前的状态（对齐 APP 版「可退回」）
            if (action == "rollback") {
                val ok = com.qitong.gateway.http.LightRollback.rollbackGlobal(database)
                val pool2 = database.getConfig(key, "").split(",").filter { it.isNotBlank() }
                AdminApi.ok(call, mapOf("forcedPool" to pool2, "activeModel" to database.getConfig("active_model_key", "").substringAfter("::", "")), if (ok) "已回滚到上一次点灯前的状态" else "没有可回滚的快照")
                return@post
            }
            when (action) {
                "add" -> {
                    // ★ v1.310 本接口的 add 同时承担「加入池」和「点灯」两种语义（前端两个按钮都走它）。
                    //   真正的安全边界不是「必须在池内」（产品语义允许不在池则追加池尾），
                    //   而是「点灯的模型必须是真实存在且已启用的模型」——否则 active 会被写成幽灵模型，
                    //   导致所有请求解析失败并全量故障转移（v1.310 实测过：active 被写成 nonexistent-xyz）。
                    if (modelKey.isBlank()) {
                        AdminApi.fail(call, "modelKey 不能为空", 400)
                        return@post
                    }
                    val pidCheck = modelKey.substringBefore("::").toLongOrNull()
                    val midCheck = modelKey.substringAfter("::", "")
                    val realModel = if (pidCheck != null && midCheck.isNotBlank()) {
                        database.getModelByKey(pidCheck, midCheck)
                    } else {
                        runCatching { database.getModels() }.getOrElse { emptyList() }
                            .firstOrNull { it.modelId == modelKey || it.modelId == midCheck }
                    }
                    if (realModel == null) {
                        AdminApi.fail(call, "模型不存在：$modelKey。点灯前请先在「模型」页添加并同步该模型。", 400)
                        return@post
                    }
                    if (!realModel.isEnabled) {
                        AdminApi.fail(call, "模型已停用：$modelKey。请先启用再点灯。", 400)
                        return@post
                    }
                    if (!current.contains(modelKey)) current.add(modelKey) // 追加尾部，不置顶（v1.299 语义）
                    // ★ v1.318.6 点灯前存回滚快照（全局作用域）
                    runCatching { com.qitong.gateway.http.LightRollback.saveGlobal(database) }
                    database.setConfig(key, current.joinToString(","))
                    val r = com.qitong.gateway.http.ActiveModelWriter
                        .setActive(database, u.id, modelKey, isAdmin = true)
                    if (!r.ok) {
                        AdminApi.fail(call, r.reason, 400)
                        return@post
                    }
                    // ★ v1.310 点灯后清大脑决策缓存，避免 20 秒旧决策把灯盖回去
                    com.qitong.gateway.http.SmartDispatcher.invalidate(u.id, 0L)
                    // ★ v1.318.6 【点灯=强制使用，不允许旧缓存】清响应缓存 + 清命中灯 + 清延迟队列
                    runCatching { database.clearResponseCache() }
                    runCatching { com.qitong.gateway.http.GatewayProxy.clearServed(0L) }
                    runCatching { com.qitong.gateway.http.ContextTrimmer.clearAllQueues() }
                    println("[force-pool] 管理员点灯强制生效 $modelKey：已清响应缓存 + 清命中灯 + 清延迟队列（可回滚）")
                    // ★ v1.311 手动操作留痕：走统一层的作用域键，qtai-sj 管家据此进入静默期
                    com.qitong.gateway.http.ActiveModelWriter.markManual(database, 0L)
                    // ★ v1.311 该用户配了池 → 立即挂载专属管家实例（幂等）
                    runCatching {
                        com.qitong.gateway.sandbox.QtaiSjSteward.attach(database, 0L)
                    }
                    AdminApi.ok(
                        call,
                        mapOf(
                            "forcedPool" to current,
                            "activeModel" to r.activeKey.substringAfter("::", r.activeKey),
                            "activeKey" to r.activeKey,
                            "activeVersion" to r.version,
                            "scope" to r.scope,
                            "note" to r.reason,
                        ),
                        "已切到 ${r.activeKey.substringAfter("::", r.activeKey)}（全站生效，池内顺序不变${if (r.reason.isNotBlank()) "；" + r.reason else ""}）",
                    )
                    return@post
                }
                "remove" -> current.remove(modelKey)
                "move" -> {
                    // ★ v1.166 调池内顺序（序号=切换优先）：up=往前移一位 / down=往后移一位
                    val dir = body["dir"]?.jsonPrimitive?.content ?: "down"
                    val idx = current.indexOf(modelKey)
                    val target = if (dir == "up") idx - 1 else idx + 1
                    if (idx >= 0 && target >= 0 && target < current.size) {
                        val item = current.removeAt(idx)
                        current.add(target, item)
                    }
                }
                "clear" -> current.clear()
            }
            database.setConfig(key, current.joinToString(","))
            if (action == "clear") {
                // ★ v1.310 清空池时一并清掉全局点灯与版本
                com.qitong.gateway.http.ActiveModelWriter.clearGlobalActive(database)
                com.qitong.gateway.http.SmartDispatcher.invalidate(0L, 0L)
            }
            // ★ v1.303 / v1.311 手动操作留痕：走统一层作用域键，qtai-sj 管家据此进入静默期
            if (action in setOf("add", "remove", "move", "clear")) {
                com.qitong.gateway.http.ActiveModelWriter.markManual(database, 0L)
                // 配了池就挂载实例；清空池则卸载，省协程
                runCatching {
                    if (current.isEmpty()) com.qitong.gateway.sandbox.QtaiSjSteward.detach(0L)
                    else com.qitong.gateway.sandbox.QtaiSjSteward.attach(database, 0L)
                }
            }
            AdminApi.ok(call, mapOf("forcedPool" to current, "activeModel" to database.getConfig("active_model_key", "").substringAfter("::", "")), "已更新强制故障池")
}

        // ===== ★ v1.303 qtai-sj 自主线路管家（后台巡检） =====
        // 读配置 + 运行状态 + 上轮摘要
        get("/api/qtai-sj/steward") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val s = com.qitong.gateway.sandbox.QtaiSjSteward
            val wantUid = call.request.queryParameters["userId"]?.toLongOrNull()
            if (wantUid != null && wantUid <= 0L && wantUid != 0L) {
                AdminApi.fail(call, "userId 非法", 400); return@get
            }
            val scopeUid = wantUid ?: 0L
            // ★ v1.311 作用域化：传 userId 时看该用户自己的池与状态
            val lastRunKey = if (scopeUid <= 0L) s.K_LAST_RUN else "user:$scopeUid:${s.K_LAST_RUN}"
            val lastSumKey = if (scopeUid <= 0L) s.K_LAST_SUMMARY else "user:$scopeUid:${s.K_LAST_SUMMARY}"
            val lastSortKey = if (scopeUid <= 0L) s.K_LAST_SORT else "user:$scopeUid:${s.K_LAST_SORT}"
            AdminApi.ok(call, mapOf(
                "enabled" to s.isEnabled(database),
                "intervalMin" to s.intervalMinutes(database),
                "failThreshold" to s.failThreshold(database),
                "autoReadd" to s.autoReadd(database),
                "autoSort" to s.autoSort(database),
                "autoAddFastest" to s.autoAddFastest(database),
                "running" to s.isRunning(),
                "userId" to scopeUid,
                "lastRun" to (database.getConfig(lastRunKey, "0").toLongOrNull() ?: 0L),
                "lastSummary" to database.getConfig(lastSumKey, ""),
                "manualAt" to com.qitong.gateway.http.ActiveModelWriter.manualAt(database, scopeUid),
                "lastSort" to (database.getConfig(lastSortKey, "0").toLongOrNull() ?: 0L),
                "poolSize" to s.readPoolKeys(database, scopeUid).size,
                // ★ v1.311 多实例运维总览
                "instances" to s.runningInstances(),
                "instancesDetail" to s.snapshot(database).map {
                    mapOf(
                        "userId" to it.userId, "running" to it.running,
                        "poolSize" to it.poolSize, "lastRunAt" to it.lastRunAt,
                        "lastSummary" to it.lastSummary,
                    )
                },
                "maxInstances" to (database.getConfig(s.K_MAX_INSTANCES, "200").toIntOrNull() ?: 200),
                "manualGraceSec" to (database.getConfig(s.K_MANUAL_GRACE, "180").toIntOrNull() ?: 180),
                "minIntervalMin" to 3,
                // ★ v1.313.8 能力感知：工具通道实测间隔 + 严格模式开关
                "toolProbeHours" to s.toolProbeHours(database),
                "visionProbeHours" to s.visionProbeHours(database),
                "maskProbeMax" to s.maskProbeMax(database),
                "stickyEnabled" to (database.getConfig("qtai_sj_sticky_enabled", "1") != "0"),
                "switchMargin" to (database.getConfig("qtai_sj_switch_margin", "12").toDoubleOrNull() ?: 12.0),
                "capStrict" to com.qitong.gateway.http.CapabilityRouter.strictTools(database),
                // ★ v1.313.8 池内逐模型「能力 + 真实调用 + 综合分」明细（后台卡片直接渲染）
                "poolDetail" to runCatching {
                    val modelMap = database.getModels().associateBy {
                        com.qitong.gateway.http.GatewayScheduler.routeKey(it.providerId, it.modelId)
                    }
                    s.readPoolKeys(database, scopeUid).mapIndexedNotNull { idx, k ->
                        val m = modelMap[k] ?: return@mapIndexedNotNull null
                        val bd = com.qitong.gateway.http.CapabilityRouter.breakdown(
                            m, com.qitong.gateway.http.ModelUsageStats.statOf(k)
                        )
                        bd + mapOf(
                            "index" to (idx + 1),
                            "key" to k,
                            "modelId" to m.modelId,
                            "displayName" to m.displayName.ifBlank { m.modelId },
                            "healthy" to (com.qitong.gateway.http.GatewayScheduler.healthOf(m.providerId, m.modelId)?.isHealthy ?: false),
                            "ttftMs" to (com.qitong.gateway.http.GatewayScheduler.healthOf(m.providerId, m.modelId)?.ttftMs ?: -1L),
                            "tps" to (com.qitong.gateway.http.GatewayScheduler.healthOf(m.providerId, m.modelId)?.tps ?: 0.0),
                        )
                    }
                }.getOrDefault(emptyList<Map<String, Any?>>()),
            ), "ok")
        }
        // 保存配置（改了立即生效，不需重启）+ action=run 立即巡检一次
        post("/api/qtai-sj/steward") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val s = com.qitong.gateway.sandbox.QtaiSjSteward
            val body = call.receiveJsonObjectLoose()
            val action = body["action"]?.jsonPrimitive?.content ?: "save"

            if (action == "run") {
                val runUid = body["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    s.runOnceNow(database, runUid)
                }
                if (report["ok"] == true) AdminApi.ok(call, report, "巡检完成")
                else AdminApi.fail(call, (report["error"] ?: report["skipped"] ?: "巡检失败").toString(), 500)
                return@post
            }

            // save：逐项写配置（只写传了的字段）
            body["enabled"]?.let {
                val v = it.jsonPrimitive.content.toBooleanStrictOrNull() ?: return@let
                database.setConfig(s.K_ENABLED, if (v) "1" else "0")
            }
            body["intervalMin"]?.let {
                val v = it.jsonPrimitive.content.toIntOrNull() ?: return@let
                database.setConfig(s.K_INTERVAL, v.coerceAtLeast(3).toString())
            }
            body["failThreshold"]?.let {
                val v = it.jsonPrimitive.content.toIntOrNull() ?: return@let
                database.setConfig(s.K_FAIL_THRESHOLD, v.coerceIn(1, 10).toString())
            }
            body["autoReadd"]?.let {
                val v = it.jsonPrimitive.content.toBooleanStrictOrNull() ?: return@let
                database.setConfig(s.K_AUTO_READD, if (v) "1" else "0")
            }
            body["autoSort"]?.let {
                val v = it.jsonPrimitive.content.toBooleanStrictOrNull() ?: return@let
                database.setConfig(s.K_AUTO_SORT, if (v) "1" else "0")
            }
            body["autoAddFastest"]?.let {
                val v = it.jsonPrimitive.content.toBooleanStrictOrNull() ?: return@let
                database.setConfig(s.K_AUTO_ADD_FASTEST, if (v) "1" else "0")
            }
            // ★ v1.313.8 工具通道实测间隔（0=关闭）
            body["toolProbeHours"]?.let {
                val v = it.jsonPrimitive.content.toIntOrNull() ?: return@let
                database.setConfig(s.K_TOOL_PROBE_HOURS, v.coerceIn(0, 168).toString())
            }
            // ★ v1.314 通道补测预算 / 图片复测间隔
            body["visionProbeHours"]?.let {
                val v = it.jsonPrimitive.content.toIntOrNull() ?: return@let
                database.setConfig(s.K_VISION_PROBE_HOURS, v.coerceIn(0, 336).toString())
            }
            body["maskProbeMax"]?.let {
                val v = it.jsonPrimitive.content.toIntOrNull() ?: return@let
                database.setConfig(s.K_MASK_PROBE_MAX, v.coerceIn(1, 30).toString())
            }
            body["stickyEnabled"]?.let {
                val v = it.jsonPrimitive.content.toBooleanStrictOrNull() ?: return@let
                database.setConfig("qtai_sj_sticky_enabled", if (v) "1" else "0")
            }
            body["switchMargin"]?.let {
                val v = it.jsonPrimitive.content.toDoubleOrNull() ?: return@let
                database.setConfig("qtai_sj_switch_margin", v.coerceIn(0.0, 40.0).toString())
            }
            // ★ v1.313.8 能力严格模式（工具请求优先实测通过的模型）
            body["capStrict"]?.let {
                val v = it.jsonPrimitive.content.toBooleanStrictOrNull() ?: return@let
                database.setConfig(com.qitong.gateway.http.CapabilityRouter.K_STRICT, if (v) "1" else "0")
            }
            // 配置改了立刻重启巡检协程（开关关闭会立即停止）
            runCatching { s.reload(database) }
            AdminApi.ok(call, mapOf(
                "enabled" to s.isEnabled(database),
                "intervalMin" to s.intervalMinutes(database),
                "running" to s.isRunning(),
            ), "已保存并生效")
        }
        // 最近 N 条巡检日志
        get("/api/qtai-sj/steward/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 20
            val all = database.getGatewayLogs(200)
            val list = all.filter { (it["type"] as? String) == "qtai_sj_steward" }.take(limit)
            AdminApi.ok(call, list, "ok")
        }

        // 自动测速开关 + 间隔：管理员=全局；用户=自己的
        post("/api/gateway/auto-speedtest") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receiveJsonObjectLoose()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            val interval = body["intervalMin"]?.jsonPrimitive?.content?.toIntOrNull() ?: 240
            val isAdmin = u.role == "admin"
            if (isAdmin) {
                database.setConfig("auto_speedtest", enabled.toString())
                database.setConfig("speed_interval_min", interval.toString())
                GatewayProxy.setAutoSpeedTest(enabled, interval, database)
                AdminApi.ok(call, null, if (enabled) "全局自动测速已开启（每 ${interval} 分钟）" else "全局自动测速已停止")
            } else {
                database.setUserConfig(u.id, "auto_speedtest", enabled.toString())
                database.setUserConfig(u.id, "speed_interval_min", interval.toString())
                AdminApi.ok(call, null, if (enabled) "我的自动测速已开启（每 ${interval} 分钟）" else "我的自动测速已停止")
            }
        }
    }
}

/**
 * ★ v1.318.20 宽松解析 JSON 请求体（修「选了服务商仍报缺少服务商」致命 bug）
 *
 * 背景：前端 `api()` 早期版本对 `body: JSON.stringify(x)`（字符串）不补 Content-Type，
 * Ktor `call.receive<JsonObject>()` 反序列化失败 → 各接口 getOrElse 落到空对象 →
 * 形如 providerId=0 → 后端报「缺少服务商」。多key、agent-v2、记忆批量删除等 9 处全部中招。
 *
 * 策略（先自己读字节，绕开 ContentNegotiation 的类型协商）：
 *  1. 正常 JSON 对象 → 直接返回；
 *  2. 「二次字符串化」的 JSON（body 是带引号的 JSON 字符串）→ 解包再解析；
 *  3. 解析不了 / 空体 → 返回空对象，由下游给出中文原因，绝不抛 500。
 */
suspend fun io.ktor.server.application.ApplicationCall.receiveJsonObjectLoose(): JsonObject {
    val raw = runCatching { String(receive<ByteArray>(), Charsets.UTF_8) }
        .getOrElse { runCatching { receiveText() }.getOrElse { "" } }
        .trim()
    if (raw.isEmpty()) return buildJsonObject { }
    val el = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
    if (el is JsonObject) return el
    if (el is JsonPrimitive) {
        val inner = runCatching { Json.parseToJsonElement(el.content) }.getOrNull()
        if (inner is JsonObject) return inner
    }
    return buildJsonObject { }
}

fun io.ktor.server.application.ApplicationCall.remoteIp(): String {
    return request.headers["X-Forwarded-For"]?.substringBefore(",")?.trim()
        ?: request.headers["X-Real-IP"]
        ?: request.local.remoteHost
        ?: ""
}

/** 获取服务器公网/本机IP（用于首页展示 IP:端口） */
fun serverIp(): String {
    // 1. 尝试环境变量（部署时注入）
    System.getenv("SERVER_IP")?.let { if (it.isNotBlank()) return it }
    // 2. 尝试从网络接口获取本机IP
    try {
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val intf = interfaces.nextElement()
            val addrs = intf.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                }
            }
        }
    } catch (_: Exception) {}
    // 3. 兜底
    return "127.0.0.1"
}

fun cors(call: io.ktor.server.application.ApplicationCall) {
    call.response.headers.append("Access-Control-Allow-Origin", "*")
    call.response.headers.append("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
    call.response.headers.append("Access-Control-Allow-Headers", "Content-Type, Authorization, x-api-key, anthropic-version, x-goog-api-key")
}

fun openAIErrorRaw(status: Int, message: String, type: String = "invalid_request_error", code: Int? = null): String {
    return buildJsonObject {
        put("error", buildJsonObject {
            put("message", JsonPrimitive(message))
            put("type", JsonPrimitive(type))
            put("param", JsonNull)
            put("code", if (code != null) JsonPrimitive(code) else JsonNull)
        })
    }.toString()
}

/**
 * ★ v1.318.13 统一 MCP 身份解析（网关端口 18889 与 Web 端口两处 /mcp 共用）
 *
 * 支持的凭据形态（按优先级）：
 *  1) 6 位账号授权码：`Authorization: Bearer 123456` / 请求头 `X-MCP-Token: 123456` / 查询参数 `?code=123456`
 *     → 以该码归属账号的身份行事（role 是 admin 就有管理员权限），并写 last_used_at
 *  2) 网关 API Key：`Authorization: Bearer sk-xxx`
 *     → 以 Key 归属账号的身份行事（原有行为，保持兼容）
 *  3) 都不带 → 匿名只读：userId=0、anonymous=true，仅允许只读查询工具
 *
 * 返回 McpAuth(userId, isAdmin, anonymous, label)
 */
data class McpAuth(val userId: Long, val isAdmin: Boolean, val anonymous: Boolean = false, val label: String = "")

fun resolveMcpAuth(
    database: com.qitong.gateway.db.Database,
    call: io.ktor.server.application.ApplicationCall
): McpAuth {
    return try {
        val bearer = call.request.headers["Authorization"]?.let { h ->
            if (h.startsWith("Bearer ", true)) h.substring(7).trim() else h.trim()
        }.orEmpty()
        val headerToken = call.request.headers["X-MCP-Token"]?.trim().orEmpty()
        val queryCode = (call.request.queryParameters["code"] ?: call.request.queryParameters["token"])?.trim().orEmpty()
        // ① 6 位授权码（优先级最高：显式传递给 MCP 的账号授权码）
        val code = listOf(headerToken, bearer, queryCode).firstOrNull { it.length == 6 && it.all { c -> c.isDigit() } }.orEmpty()
        if (code.isNotBlank()) {
            val r = database.resolveMcpToken(code)
            if (r != null) return McpAuth(r.first, r.second, anonymous = false, label = r.third)
        }
        // ② 网关 API Key（sk-xxx）
        if (bearer.startsWith("sk-")) {
            val entry = database.getApiKeys().firstOrNull { it.key == bearer && it.enabled }
            if (entry != null) {
                val ownerId = entry.ownerId
                val uid = if (ownerId > 0) ownerId else database.getUserByUsername("admin")?.id ?: 0L
                val admin = database.getUserById(uid)?.role == "admin"
                return McpAuth(uid, admin, anonymous = uid <= 0L, label = "api_key")
            }
        }
        // ③ 匿名只读
        McpAuth(0L, false, anonymous = true, label = "")
    } catch (e: Exception) {
        McpAuth(0L, false, anonymous = true, label = "")
    }
}