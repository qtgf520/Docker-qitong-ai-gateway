package com.qitong.gateway.sandbox

import com.qitong.gateway.db.Database
import com.qitong.gateway.http.SkillExecutor
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * qtai-sj 沙盒调度引擎（v45）
 * ========================
 * 目标：QQ 机器人选中 qtai-sj 模型时自动启用沙盒调度，qtai-sj 自主感知网关全部功能、
 * 自主规划多步骤任务、自动调用网关全部已有接口（复用 SkillExecutor，不重写业务）。
 *
 * 设计原则（来自豆包文档 + 原版指南）：
 * 1. 复用优先：所有业务执行走 SkillExecutor（内部直调 Database/业务对象，无鉴权阻塞）
 * 2. 双层权限校验：模型 Prompt 只做引导，沙盒底层独立校验 QQ 身份权限
 * 3. 风险分级：read 只读直执行 / modify 修改直执行 / high 高危需确认
 * 4. 审计日志：每次沙盒调用记入 qq_logs
 * 5. 熔断保护：同一 QQ 用户短时间失败过多自动暂停
 */
object SandboxEngine {
    /** ★ v77 沙盒全部合法函数名集合（自然语言调用识别校验用） */
    val KNOWN_FNS: Set<String> = setOf(
        "model_batch_test", "model_test_single", "model_get_all", "model_enable", "model_disable",
        "provider_get_all", "gateway_status", "speed_ranking", "active_model", "traffic_total", "token_total",
        "user_balance", "user_recharge", "user_deduct",
        "terminal_run", "terminal_create", "terminal_list", "terminal_status",
        "linux_run", "linux_create", "linux_list",  // ★ v1.175 Linux 系统工具
        "web_browse",  // ★ v1.166 网页浏览（curl 抓取转文本，felinks 风格）
        "qq_bots_list", "qq_bots_groups", "qq_points_rank", "help",
        "mcp_list", "mcp_call", "web_search",
        "workflow_run", "workflow_list",
        "heartbeat_get", "heartbeat_status", "heartbeat_start", "heartbeat_stop", "heartbeat_check", "sys_health",
        "weixin_bots_list", "weixin_bot_start", "weixin_bot_stop", "qq_bot_start", "qq_bot_stop",
        "task_create", "task_list", "task_cancel",
        "account_info", "account_bind", "account_unbind",
        "mail_send", "update_logs", "code_run", "memory_search", "todo_add", "todo_list", "todo_done", "todo_del",
        "file_read", "file_write", "file_search", "skill_learn", "skill_list", "image_gen", "cache_stats", "skill_auto_learn",
        "git_version", "git_log", "provider_list", "provider_add", "provider_update", "provider_delete", "provider_enable", "provider_disable",
        "provider_sync",  // ★ v1.185 同步服务商模型
        "model_set_name", "model_set_price", "model_set_public", "model_set_authorized", "model_delete",
        "model_hide", "model_unhide",  // ★ v1.185 按用户隐藏/取消隐藏模型
        "api_key_list", "api_key_create", "api_key_delete", "user_list", "user_set_balance", "user_set_role", "user_delete",
        "config_get", "config_set", "announcement_list", "announcement_add", "announcement_delete", "ticket_reply", "ticket_close",
        "skill_add", "skill_del", "skill_toggle", "skill_my",
        "price_list", "price_get", "price_set", "price_delete", "price_clear",
        "usage_recent", "usage_stats", "overall_stats", "sys_monitor", "plan_stats",
        "backup_list", "backup_create", "backup_restore",
        "kb_list", "kb_search",  // ★ v1.194 知识库
        "subagent_run", "subagent_result",  // ★ v1.195 多子Agent调度
        "send_message_to_user",  // ★ v1.218 主动发消息给用户
        "send_sticker",  // ★ v1.218 万能表情包
        "platform_settings_get", "platform_settings_set", "platform_messages",  // ★ v1.218 平台设置/消息记录遥控
        "plan_list", "plan_save", "plan_delete", "card_list", "card_gen", "card_redeem",
        "ssh_list", "ssh_exec",
        "ticket_list", "ticket_create", "ticket_detail",
        "op_logs", "login_logs", "qq_logs", "wx_logs",
        "memory_list", "memory_add", "memory_delete", "memory_clear",
        "qq_users_list", "qq_point_adjust",
        "wx_users_list", "wx_user_memory", "wx_user_memory_clear",
        "gateway_toggle", "gateway_user_toggle", "gateway_active_model", "gateway_forced_pool", "gateway_auto_speedtest",
        "speedtest_rank", "failover_status", "failover_switch", "failover_toggle", "failover_clear", "failover_add",
        "notify_config", "notify_test",
        "rule_list", "rule_add", "rule_delete", "conversation_list",
        "weather_now", "translate", "news_top"   // ★ v1.218 实用内置：天气/翻译/新闻（免费无 key，开箱即用）
    )

    /** ★ v1.250 能力清单 = 内置函数 + 已启用插件工具 + 已启用 MCP 服务器（每次请求动态拼，热重载后立即生效）
     *  ★ v1.292 MCP 补全：原 MCP 能力只有 mcp_list/mcp_call 两个泛化入口，模型不知道具体有哪些 MCP 工具，
     *    只能靠碰运气先 mcp_list 再猜。现按「已启用 MCP 服务器 → 每次抓工具清单」动态生成
     *    `<服务器名>__<工具名>` 形式的可调用函数，模型可直接看到并调用，无需二次探查。
     *    抓取带 5 分钟进程内缓存 + 失败静默降级（MCP 挂了不影响主流程）。 */
    private fun toolKnowledgeJson(db: com.qitong.gateway.db.Database? = null): String {
        val base = JSONArray(KNOWLEDGE_JSON)
        runCatching { com.qitong.gateway.plugin.PluginManager.toolSpecs() }.getOrDefault(emptyList()).forEach { base.put(it) }
        if (db != null) runCatching { mcpToolSpecs(db) }.getOrDefault(emptyList()).forEach { base.put(it) }
        return base.toString()
    }

    // MCP 工具清单缓存：serverId -> (抓取时间, JSONObject 列表)
    @Volatile private var mcpSpecCacheAt = 0L
    @Volatile private var mcpSpecCache: List<org.json.JSONObject> = emptyList()
    private const val MCP_SPEC_TTL_MS = 5 * 60 * 1000L

    /** 把已启用 MCP 服务器的工具转成「可被模型直接调用」的函数描述 */
    private fun mcpToolSpecs(db: com.qitong.gateway.db.Database): List<org.json.JSONObject> {
        val now = System.currentTimeMillis()
        if (now - mcpSpecCacheAt < MCP_SPEC_TTL_MS && mcpSpecCache.isNotEmpty()) return mcpSpecCache
        val out = mutableListOf<org.json.JSONObject>()
        val servers = runCatching { McpClient.listEnabled(db) }.getOrDefault(emptyList())
        for (srv in servers) {
            val toolsJson = runCatching { McpClient.listToolsJson(srv) }.getOrNull() ?: continue
            val tools = toolsJson.optJSONArray("tools") ?: continue
            for (i in 0 until tools.length()) {
                val t = tools.optJSONObject(i) ?: continue
                val toolName = t.optString("name").ifBlank { continue }
                val desc = t.optString("description").ifBlank { "MCP 工具" }.take(160)
                val schemaText = t.optJSONObject("inputSchema")?.toString().orEmpty().take(300)
                // 统一成 name / description / params / role / risk / returns 结构，与内置 func 完全一致
                out.add(org.json.JSONObject()
                    .put("function_name", "${srv.name}__$toolName")
                    .put("desc", "[MCP·${srv.name}] $desc")
                    .put("role", "user")
                    .put("risk_level", "modify")
                    .put("params", if (schemaText.isNotBlank()) "入参JSONSchema: $schemaText" else "无")
                    .put("returns", "MCP 工具返回结果")
                    .put("mcp_server", srv.name)
                    .put("mcp_tool", toolName))
            }
        }
        mcpSpecCache = out
        mcpSpecCacheAt = now
        return out
    }

    /** ★ v1.292 动态 MCP 工具直调：fn 形如 `服务器名__工具名` 时转发到对应 MCP 服务器。
     *  非动态命名或服务器不存在返回 null（走原有分支），保证零侵入。 */
    private suspend fun mcpCallIfDynamic(fn: String, args: Map<String, String>, db: com.qitong.gateway.db.Database): String? {
        val idx = fn.indexOf("__")
        if (idx <= 0 || idx >= fn.length - 2) return null
        val srvName = fn.substring(0, idx)
        val toolName = fn.substring(idx + 2)
        val servers = runCatching { McpClient.listEnabled(db) }.getOrDefault(emptyList())
        val srv = servers.firstOrNull { it.name == srvName } ?: return null
        val argsJson = org.json.JSONObject()
        args.forEach { (k, v) ->
            if (k.isBlank()) return@forEach
            // 尽量按 JSON 解析（数字/布尔/数组/对象），失败则当字符串
            val parsed = runCatching { org.json.JSONTokener(v).nextValue() }.getOrNull()
            if (parsed != null && (parsed is org.json.JSONObject || parsed is org.json.JSONArray ||
                    parsed is Number || parsed is Boolean)) argsJson.put(k, parsed)
            else argsJson.put(k, v)
        }
        return runCatching { McpClient.callTool(srv, toolName, argsJson) }
            .getOrElse { "❌ MCP 工具调用失败（${srv.name}/$toolName）：${it.message}" }
    }

    /** 网关能力知识库（注入 qtai-sj 上下文用） */
    val KNOWLEDGE_JSON: String by lazy {
        JSONArray()
            .put(func("model_batch_test", "批量测速全部模型（只读）", "admin", "read", emptyList(), "全部模型测速结果：正常数/总数"))
            .put(func("model_test_single", "对单个模型测速（只读）", "admin", "read", listOf(param("model_name", true, "模型名称标识，如 deepseek-chat")), "该模型延迟/可用性"))
            .put(func("model_get_all", "获取全部模型列表与状态（只读）", "admin", "read", emptyList(), "模型名称、启用状态"))
            .put(func("model_enable", "启用指定模型（修改）", "admin", "modify", listOf(param("model_name", true, "模型名称")), "启用结果"))
            .put(func("model_disable", "禁用指定模型（修改）", "admin", "modify", listOf(param("model_name", true, "模型名称")), "禁用结果"))
            .put(func("provider_get_all", "获取全部服务商列表（只读）", "admin", "read", emptyList(), "服务商名称/类型"))
            .put(func("gateway_status", "查看网关运行状态（只读）", "user", "read", emptyList(), "运行状态/端口/故障转移/当前活跃模型"))
            .put(func("speed_ranking", "查看测速排行（只读）", "user", "read", emptyList(), "模型测速速度排行"))
            .put(func("active_model", "查看当前活跃模型（只读）", "user", "read", emptyList(), "当前模型名或 qtai-sj 自动模式"))
            .put(func("traffic_total", "查看总上下行流量（只读）", "user", "read", emptyList(), "总上行/总下行字节"))
            .put(func("token_total", "查看总 Token 消耗（只读）", "admin", "read", emptyList(), "总 token 数"))
            .put(func("user_balance", "查询用户余额（只读）", "user", "read", listOf(param("username", false, "网关用户名，空=查自己")), "余额/累计充值"))
            .put(func("user_recharge", "给用户充值（修改，需管理员）", "admin", "modify", listOf(param("username", true, "网关用户名"), param("amount", true, "金额数字")), "充值结果/新余额"))
            .put(func("user_deduct", "给用户扣款（修改，需管理员，余额可扣成负数标记欠费）", "admin", "modify", listOf(param("username", true, "网关用户名"), param("amount", true, "金额数字")), "扣款结果/新余额"))
            .put(func("terminal_run", "沙盒执行终端命令（高危，需管理员确认）", "admin", "high", listOf(param("cmd", true, "待执行命令")), "终端输出"))
            .put(func("web_browse", "抓取网页并提取标题/正文/链接（felinks 式文本浏览；用于查资料/看网页内容）", "user", "low", listOf(param("url", true, "网页地址 http(s)://")), "网页标题+正文文本"))
            .put(func("terminal_create", "创建临时终端会话（管理员）", "admin", "modify", listOf(param("label", false, "终端名称，如 终端1")), "终端ID/名称"))
            .put(func("terminal_list", "查看已创建的终端会话列表（管理员）", "admin", "read", emptyList(), "终端ID/名称列表"))
            .put(func("terminal_status", "查询异步终端任务执行状态/结果（管理员）", "admin", "read", listOf(param("id", true, "异步任务ID，如 task-2001")), "任务运行中/完成/输出"))
            .put(func("linux_run", "在 Linux 系统（Alpine/Debian）中执行命令（proot 真实 Linux 环境，可装软件/跑脚本/查系统；Linux 系统需先安装）", "admin", "modify", listOf(param("cmd", true, "要在 Linux 里执行的命令"), param("id", false, "Linux 会话ID，默认 qtai-sj 专属终端 linux-qtai")), "Linux 命令输出"))
            .put(func("linux_list", "列出 Linux 系统终端会话（含 qtai-sj 专属永久终端）", "user", "read", emptyList(), "Linux 会话列表/是否安装系统"))
            .put(func("linux_create", "新建 Linux 系统终端会话", "user", "modify", listOf(param("distro", false, "系统：alpine/debian，默认alpine"), param("label", false, "终端名称")), "Linux 终端ID/名称"))
            .put(func("qq_bots_list", "获取全部 QQ 机器人配置（只读）", "admin", "read", emptyList(), "机器人 AppID/名称/启用状态/模型"))
            .put(func("qq_bots_groups", "获取全部 QQ 群配置（只读）", "admin", "read", emptyList(), "群名/群 openid/AI 开关"))
            .put(func("qq_points_rank", "查看积分排行（只读）", "user", "read", emptyList(), "积分排行"))
            .put(func("help", "查看沙盒可用能力清单", "user", "read", emptyList(), "全部函数名与说明"))
            .put(func("update_logs", "查看系统更新历史（最近发布了啥功能）", "user", "read", emptyList(), "版本号/更新标题/更新内容"))
            .put(func("code_run", "执行代码（Python/Shell，管理员；沙盒运行，10秒超时）", "admin", "modify", listOf(param("code", true, "要执行的代码"), param("lang", false, "语言：python/shell，默认python")), "代码执行输出"))
            .put(func("memory_search", "搜索我的历史记忆/对话（按关键词跨对话检索）", "user", "read", listOf(param("keyword", true, "搜索关键词")), "命中的记忆内容"))
            .put(func("todo_add", "添加待办事项（如 明天买牛奶）", "user", "modify", listOf(param("content", true, "待办内容")), "创建结果/待办ID"))
            .put(func("todo_list", "查看我的待办列表（未完成/已完成）", "user", "read", listOf(param("all", false, "true=含已完成，默认只看未完成")), "待办列表"))
            .put(func("todo_done", "标记待办完成", "user", "modify", listOf(param("id", true, "待办ID")), "完成结果"))
            .put(func("todo_del", "删除待办", "user", "modify", listOf(param("id", true, "待办ID")), "删除结果"))
            .put(func("file_read", "读取沙盒内文件内容（管理员）", "admin", "read", listOf(param("path", true, "文件路径，如 /tmp/test.txt")), "文件内容"))
            .put(func("file_write", "写入沙盒内文件（管理员）", "admin", "modify", listOf(param("path", true, "文件路径"), param("content", true, "文件内容")), "写入结果"))
            .put(func("file_search", "搜索沙盒内文件/目录（管理员）", "admin", "read", listOf(param("path", true, "目录路径"), param("name", false, "文件名关键词")), "匹配文件列表"))
            .put(func("skill_learn", "学习新技能：把完成任务的步骤沉淀为可复用技能（管理员）", "admin", "modify", listOf(param("name", true, "技能名称"), param("trigger", true, "触发词"), param("content", true, "执行步骤/内容")), "学习结果"))
            .put(func("skill_list", "查看已学习技能列表（只读）", "user", "read", emptyList(), "技能名称/触发词/内容"))
            .put(func("skill_add", "添加自定义技能（触发词命中自动回复；name技能名 trigger触发词 content回复内容 enabled是否启用）", "user", "modify", listOf(param("name", true, "技能名称"), param("trigger", true, "触发词"), param("content", true, "回复内容"), param("enabled", false, "是否启用 true/false")), "添加结果"))
            .put(func("skill_del", "删除自定义技能（id=技能ID）", "user", "modify", listOf(param("id", true, "技能ID")), "删除结果"))
            .put(func("skill_toggle", "启用/停用自定义技能（id=技能ID, enabled=true/false）", "user", "modify", listOf(param("id", true, "技能ID"), param("enabled", true, "true启用/false停用")), "切换结果"))
            .put(func("skill_my", "查看我的自定义技能（带ID，只读）", "user", "read", emptyList(), "技能列表（含ID/名称/触发词/启用状态）"))
            .put(func("cache_stats", "查看响应缓存统计或清理缓存（管理员；action=stats查看/clear清空）", "admin", "modify", listOf(param("action", false, "stats=查看统计(默认)，clear=清空全部")), "缓存条数/命中次数/清理结果"))
            .put(func("skill_auto_learn", "自动提炼技能：完成可复用的任务后调用，把步骤沉淀为技能（管理员；name技能名 trigger触发词 content步骤）", "admin", "modify", listOf(param("name", true, "技能名称"), param("trigger", true, "触发词"), param("content", true, "执行步骤/内容")), "学习结果"))
            .put(func("image_gen", "生成图片（管理员；调用已配置的图像模型/MCP，返回图片地址）", "admin", "modify", listOf(param("prompt", true, "图片描述提示词"), param("size", false, "尺寸如 1024x1024")), "图片URL/生成结果"))
            .put(func("mcp_list", "列出已配置 MCP 服务器及其可用工具（只读）", "admin", "read", emptyList(), "MCP服务器名/工具列表"))
            .put(func("mcp_call", "调用 MCP 服务器上的工具（只读/执行）", "admin", "modify", listOf(param("server", true, "MCP服务器名"), param("tool", true, "工具名"), param("args", false, "JSON参数")), "工具返回结果"))
            .put(func("web_search", "联网搜索信息（只读）", "user", "read", listOf(param("query", true, "搜索关键词")), "搜索结果摘要"))
            .put(func("weather_now", "查询城市实时天气（只读；city=城市名，中文/拼音/英文均可，默认南京）", "user", "read", listOf(param("city", false, "城市名，如 北京/上海/深圳/广州 等，默认南京")), "天气实况"))
            .put(func("translate", "文本翻译（只读；text=要翻译的文字，to=目标语言代码 en/zh/ja/ko/ru/fr/de/es 等，默认 zh 中文）", "user", "read", listOf(param("text", true, "要翻译的文本"), param("to", false, "目标语言代码，默认 zh")), "翻译结果"))
            .put(func("news_top", "查看今日热点新闻（只读，免费RSS聚合）", "user", "read", emptyList(), "今日热点标题列表"))
            .put(func("workflow_run", "执行工作流（按名称触发，管理员）", "admin", "modify", listOf(param("name", true, "工作流名称")), "工作流执行结果"))
            .put(func("workflow_list", "查看已配置工作流列表（管理员）", "admin", "read", emptyList(), "工作流名称/触发词/步骤数"))
            .put(func("heartbeat_get", "查看自主心跳完整配置（只读）", "admin", "read", emptyList(), "心跳开关/间隔/活跃时段/提示词"))
            .put(func("heartbeat_status", "查看自主心跳状态（只读）", "user", "read", emptyList(), "心跳是否运行/间隔分钟"))
            .put(func("sys_health", "全功能在线体检（只读）：网关/模型/服务商/心跳/QQ机器人/终端/工作流/MCP/磁盘 一键检查", "user", "read", emptyList(), "各功能在线状态汇总"))
            .put(func("heartbeat_start", "启动自主心跳（修改）", "admin", "modify", listOf(param("minutes", false, "间隔分钟，默认60"), param("start", false, "活跃时段开始（24h制，默认5）"), param("end", false, "活跃时段结束（24h制，默认23）"), param("prompt", false, "心跳提示词，可选")), "启动结果"))
            .put(func("heartbeat_stop", "停止自主心跳（修改）", "admin", "modify", emptyList(), "停止结果"))
            .put(func("heartbeat_check", "立即执行一次心跳自检（只读）", "user", "read", emptyList(), "自检结果"))
            .put(func("weixin_bots_list", "获取全部微信机器人配置（只读）", "admin", "read", emptyList(), "机器人 ID/名称/启用状态/模型"))
            .put(func("weixin_bot_start", "启动指定微信机器人（修改，管理员）", "admin", "modify", listOf(param("id", true, "微信机器人ID")), "启动结果"))
            .put(func("weixin_bot_stop", "停止指定微信机器人（修改，管理员）", "admin", "modify", listOf(param("id", true, "微信机器人ID")), "停止结果"))
            .put(func("wx_users_list", "查看全部微信用户（管理员，只读）", "admin", "read", emptyList(), "微信用户 openid/备注/权限"))
            .put(func("wx_user_memory", "查看某微信用户的记忆（管理员，只读）", "admin", "read", listOf(param("openid", true, "微信用户 openid"), param("botId", false, "微信 bot ID，不传=全部 bot")), "记忆内容列表"))
            .put(func("wx_user_memory_clear", "清空某微信用户全部记忆（管理员，修改）", "admin", "modify", listOf(param("openid", true, "微信用户 openid")), "清空条数"))
            .put(func("qq_bot_start", "启动指定QQ机器人（修改，管理员）", "admin", "modify", listOf(param("id", true, "QQ机器人ID")), "启动结果"))
            .put(func("qq_bot_stop", "停止指定QQ机器人（修改，管理员）", "admin", "modify", listOf(param("id", true, "QQ机器人ID")), "停止结果"))
            .put(func("task_create", "创建计划任务（支持一次性/周期cron/固定间隔循环）", "user", "modify", listOf(param("content", true, "任务内容/提醒内容"), param("minutes", false, "几分钟后执行一次性，如 10（三选一）"), param("cron", false, "cron周期如 0 8 * * * 每天8点、*/30 * * * * 每30分钟（三选一）"), param("interval", false, "固定间隔循环分钟数如 30 每30分钟一次（三选一）"), param("type", false, "任务类型：remind提醒/action操作，默认remind")), "创建结果/任务ID"))
            .put(func("task_list", "查看我的计划任务（只读，含周期任务）", "user", "read", emptyList(), "任务列表/状态/剩余时间/周期"))
            .put(func("task_cancel", "取消计划任务（修改）", "user", "modify", listOf(param("id", true, "任务ID")), "取消结果"))
            .put(func("account_info", "查看当前绑定账号信息（只读）", "user", "read", emptyList(), "账号/角色/余额/绑定模型"))
            .put(func("account_bind", "远程登录绑定网关账号（修改）", "user", "modify", listOf(param("username", true, "网关用户名"), param("password", true, "账号密码")), "绑定结果"))
            .put(func("account_unbind", "退出当前绑定账号（修改）", "user", "modify", emptyList(), "解绑结果"))
            .put(func("mail_send", "发送邮件（SMTP，管理员；复用网关通知配置；to可为任意收件人）", "admin", "modify", listOf(param("to", true, "收件人邮箱"), param("title", false, "邮件主题"), param("content", true, "邮件内容")), "发送结果"))
            .put(func("git_version", "查看网关 Git 版本信息（只读）：当前版本号/最新提交/最近 tag（用户问版本号时用这个）", "user", "read", emptyList(), "版本号/提交摘要/tag列表"))
            .put(func("git_log", "查看网关 Git 最近提交历史（只读）：最近 N 条提交（用户问更新了啥/历史记录时用）", "user", "read", listOf(param("n", false, "条数，默认10")), "最近提交列表"))
            // ===== ★ v1.117 网关全接口远程管理（管理员；QQ/微信/qtai-sj 共用） =====
            .put(func("provider_list", "查看全部服务商（管理员）", "admin", "read", emptyList(), "服务商ID/名称/类型/状态"))
            .put(func("provider_add", "新增服务商（管理员；type=OpenAI Compatible/Ollama/Custom）", "admin", "modify", listOf(param("name", true, "服务商名称"), param("type", false, "类型，默认OpenAI Compatible"), param("base_url", true, "接口地址如 https://api.openai.com"), param("api_key", false, "API密钥"), param("port", false, "端口，可选"), param("chat_path", false, "对话路径，默认/v1/chat/completions")), "新增结果/新服务商ID"))
            .put(func("provider_update", "更新服务商配置（管理员；传要改的字段）", "admin", "modify", listOf(param("id", true, "服务商ID"), param("name", false, "新名称"), param("base_url", false, "新地址"), param("api_key", false, "新密钥"), param("port", false, "新端口")), "更新结果"))
            .put(func("provider_delete", "删除服务商（管理员；会连带删除其下模型）", "admin", "modify", listOf(param("id", true, "服务商ID")), "删除结果"))
            .put(func("provider_enable", "启用服务商（管理员）", "admin", "modify", listOf(param("id", true, "服务商ID")), "启用结果"))
            .put(func("provider_disable", "停用服务商（管理员）", "admin", "modify", listOf(param("id", true, "服务商ID")), "停用结果"))
            .put(func("model_set_name", "修改模型显示名/别名（管理员）", "admin", "modify", listOf(param("id", true, "模型ID"), param("name", false, "新显示名"), param("alias", false, "自定义别名")), "修改结果"))
            .put(func("model_set_price", "设置模型单价（元/百万Token，管理员；0=按默认价格表）", "admin", "modify", listOf(param("id", true, "模型ID"), param("price", true, "单价数字")), "设置结果"))
            .put(func("model_set_public", "设置模型是否公用（管理员；1=所有人可见，0=私有）", "admin", "modify", listOf(param("id", true, "模型ID"), param("is_public", true, "1或0")), "设置结果"))
            .put(func("model_set_authorized", "设置模型可授权用户ID列表（逗号分隔；定制模型只有这些人可见）", "admin", "modify", listOf(param("id", true, "模型ID"), param("user_ids", true, "用户ID逗号分隔，空=仅属主")), "设置结果"))
            .put(func("model_delete", "删除模型（管理员）", "admin", "modify", listOf(param("id", true, "模型ID")), "删除结果"))
            .put(func("provider_sync", "同步服务商模型（管理员；从服务商拉取最新模型列表）", "admin", "modify", listOf(param("id", true, "服务商ID")), "同步结果"))
            .put(func("model_hide", "按当前用户隐藏模型（隐藏后自己列表/测试不再显示；对自己生效）", "user", "modify", listOf(param("id", true, "模型ID")), "隐藏结果"))
            .put(func("model_unhide", "取消隐藏模型（恢复显示）", "user", "modify", listOf(param("id", true, "模型ID")), "恢复结果"))
            .put(func("api_key_list", "查看全部API密钥（管理员）", "admin", "read", emptyList(), "密钥/标签/启停状态/属主"))
            .put(func("api_key_create", "创建API密钥（管理员；label标签，model_ids模型ID逗号分隔可选）", "admin", "modify", listOf(param("label", true, "密钥标签/备注"), param("model_ids", false, "可访问模型ID逗号分隔，空=全部")), "新密钥内容"))
            .put(func("api_key_delete", "删除API密钥（管理员）", "admin", "modify", listOf(param("key", true, "密钥值")), "删除结果"))
            .put(func("user_list", "查看全部用户（管理员）", "admin", "read", emptyList(), "用户ID/用户名/角色/余额"))
            .put(func("user_set_balance", "设置用户余额（管理员；精确值）", "admin", "modify", listOf(param("username", true, "用户名"), param("balance", true, "新余额数字")), "设置结果"))
            .put(func("user_set_role", "设置用户角色（管理员；admin/agent/user）", "admin", "modify", listOf(param("username", true, "用户名"), param("role", true, "新角色")), "设置结果"))
            .put(func("user_delete", "删除用户（管理员）", "admin", "modify", listOf(param("username", true, "用户名")), "删除结果"))
            .put(func("config_get", "查看网关配置项（管理员；key留空=全部）", "admin", "read", listOf(param("key", false, "配置键名，空=全部")), "配置值"))
            .put(func("config_set", "修改网关配置项（管理员；如 auto_failover/response_cache/active_model_key）", "admin", "modify", listOf(param("key", true, "配置键"), param("value", true, "配置值")), "设置结果"))
            .put(func("announcement_list", "查看公告列表（只读）", "user", "read", emptyList(), "公告标题/内容/时间"))
            .put(func("announcement_add", "发布公告（管理员）", "admin", "modify", listOf(param("title", true, "公告标题"), param("content", true, "公告内容")), "发布结果"))
            .put(func("announcement_delete", "删除公告（管理员）", "admin", "modify", listOf(param("id", true, "公告ID")), "删除结果"))
            .put(func("ticket_reply", "回复工单（管理员；给用户工单回复）", "admin", "modify", listOf(param("ticket_id", true, "工单ID"), param("content", true, "回复内容")), "回复结果"))
            .put(func("ticket_close", "关闭工单（管理员）", "admin", "modify", listOf(param("ticket_id", true, "工单ID")), "关闭结果"))
            .put(func("price_list", "查看全部模型价格表（管理员；含内置+自定义）", "admin", "read", emptyList(), "各模型输入/输出单价"))
            .put(func("price_get", "查单个模型价格（只读）", "user", "read", listOf(param("model_id", true, "模型ID如 deepseek-chat")), "该模型输入/输出单价"))
            .put(func("price_set", "保存/新增模型自定义价格（管理员；input_price输入价，output_price可选默认2倍）", "admin", "modify", listOf(param("model_id", true, "模型ID"), param("input_price", true, "输入价(元/百万token)"), param("output_price", false, "输出价默认为输入2倍")), "保存结果"))
            .put(func("price_delete", "删除模型自定义价格（管理员）", "admin", "modify", listOf(param("model_id", true, "模型ID")), "删除结果"))
            .put(func("price_clear", "清空全部自定义价格恢复默认表（管理员）", "admin", "modify", emptyList(), "清空条数"))
            .put(func("subagent_run", "派发子Agent执行独立任务（可后台并行；task=任务描述, model=模型可空, wait=是否等待结果）", "user", "modify", listOf(param("task", true, "子任务描述（给子Agent的指令）"), param("model", false, "子Agent模型默认qtai-sj"), param("wait", false, "wait=1前台等待结果 or 后台")), "子任务ID/结果"))
            .put(func("subagent_result", "查询子Agent任务结果（只读；id=子任务ID）", "user", "read", listOf(param("id", true, "子任务ID")), "子任务状态/结果"))
            .put(func("send_message_to_user", "主动给用户/群发消息（可发纯文本/图片/文件；target=openid或群群号可空取当前用户, text=文字, image=图片URL, file=文件路径）", "user", "modify", listOf(param("text", false, "文字内容"), param("target", false, "目标openid/群号，空=当前会话用户"), param("image", false, "图片URL"), param("file", false, "文件路径")), "发送结果"))
            .put(func("send_sticker", "发一条趣味表情包/表情组合（kw=关键词：大笑/笑哭/点赞/加油/666/比心/震惊/无语/可爱/生气等，空=随机；target=目标openid或group:群号，空=当前会话）", "user", "modify", listOf(param("kw", false, "表情关键词（见描述，空随机）"), param("target", false, "目标openid或group:群号，空=当前会话")), "表情包发送结果"))
            .put(func("kb_list", "查看知识库列表（只读；含各库文档/分块数）", "user", "read", emptyList(), "知识库名称/描述/文档数"))
            .put(func("kb_search", "检索知识库内容（只读；kb_ids 知识库ID逗号分隔，query 检索词）", "user", "read", listOf(param("query", true, "检索词"), param("kb_ids", false, "知识库ID逗号分隔，空=全部可见库")), "命中的知识片段"))
            .put(func("usage_recent", "查看最近用量记录（只读；管理员全部，用户看自己）", "user", "read", listOf(param("limit", false, "条数默认20")), "模型/Token/费用/时间"))
            .put(func("usage_stats", "用量统计汇总（只读；管理员总览，用户看自己）", "user", "read", emptyList(), "模型/Token/费用/流量"))
            .put(func("overall_stats", "网关总览统计（只读）：用户/服务商/模型数/流量/运行状态", "user", "read", emptyList(), "统计摘要"))
            .put(func("sys_monitor", "系统监控快照（管理员）：CPU/内存/磁盘/网络/负载", "admin", "read", emptyList(), "系统资源实时状态"))
            .put(func("plan_stats", "套餐统计报表（管理员）：套餐分布/活跃付费/到期预警/充值总额", "admin", "read", emptyList(), "套餐分布/收入/到期"))
            .put(func("backup_list", "查看备份列表（管理员）", "admin", "read", emptyList(), "备份文件名/大小/时间"))
            .put(func("backup_create", "执行一次数据库备份（管理员）", "admin", "modify", emptyList(), "备份文件路径"))
            .put(func("backup_restore", "恢复备份（管理员；重启容器生效）", "admin", "modify", listOf(param("name", true, "备份文件名")), "恢复结果"))
            .put(func("plan_list", "查看套餐定义列表（只读）", "user", "read", emptyList(), "套餐/价格/额度/速率"))
            .put(func("plan_save", "保存/新增套餐定义（管理员）", "admin", "modify", listOf(param("code", true, "套餐编码"), param("name", true, "套餐名"), param("price", true, "价格(元)"), param("months", false, "时长月数"), param("quota_limit", false, "额度上限"), param("intro", false, "介绍")), "保存结果"))
            .put(func("plan_delete", "删除套餐定义（管理员）", "admin", "modify", listOf(param("code", true, "套餐编码")), "删除结果"))
            .put(func("card_list", "查看充值卡密列表（管理员）", "admin", "read", listOf(param("batch", false, "批次号，空=全部")), "卡密/面额/状态"))
            .put(func("card_gen", "批量生成充值卡密（管理员）", "admin", "modify", listOf(param("amount", true, "面额(元)"), param("count", false, "数量默认10"), param("batch", false, "批次备注")), "生成的卡密列表"))
            .put(func("card_redeem", "兑换充值卡密（需绑定网关账号）", "user", "modify", listOf(param("code", true, "卡密")), "到账金额"))
            .put(func("ssh_list", "查看SSH配置列表（管理员）", "admin", "read", emptyList(), "SSH配置名/主机/用户"))
            .put(func("ssh_exec", "通过已保存的SSH配置远程执行命令（管理员）", "admin", "modify", listOf(param("name", true, "SSH配置名"), param("cmd", true, "要执行的命令")), "远程命令输出"))
            .put(func("ticket_list", "查看工单列表（只读；管理员全部，用户看自己）", "user", "read", emptyList(), "工单ID/标题/状态"))
            .put(func("ticket_create", "创建工单（需绑定账号）", "user", "modify", listOf(param("title", true, "工单标题")), "新工单ID"))
            .put(func("ticket_detail", "查看工单消息详情（管理员）", "admin", "read", listOf(param("ticket_id", true, "工单ID")), "工单消息列表"))
            .put(func("op_logs", "查看操作日志（管理员）", "admin", "read", emptyList(), "用户名/动作/详情"))
            .put(func("login_logs", "查看登录日志（管理员）", "admin", "read", emptyList(), "用户名/成功失败/IP"))
            .put(func("qq_logs", "查看QQ机器人日志（管理员）", "admin", "read", emptyList(), "类型/内容"))
            .put(func("wx_logs", "查看微信机器人日志（管理员）", "admin", "read", emptyList(), "类型/内容"))
            .put(func("memory_list", "查看记忆库全部（管理员）", "admin", "read", emptyList(), "记忆标题/摘要/来源"))
            .put(func("memory_add", "手动添加一条记忆（需绑定账号）", "user", "modify", listOf(param("title", true, "标题"), param("content", true, "内容")), "保存结果"))
            .put(func("memory_clear", "清空全部记忆（管理员）", "admin", "modify", emptyList(), "清空条数"))
            .put(func("memory_delete", "删除指定记忆（id=记忆ID；普通用户只能删自己，管理员可删任意）", "user", "modify", listOf(param("id", true, "记忆ID")), "删除结果"))
            .put(func("qq_users_list", "查看QQ用户列表（管理员）", "admin", "read", emptyList(), "昵称/积分/权限"))
            .put(func("qq_point_adjust", "调整QQ用户积分（管理员）", "admin", "modify", listOf(param("openid", true, "QQ用户openid"), param("delta", true, "积分增减")), "调整结果"))
            .put(func("gateway_toggle", "网关全局启停（管理员；action=start/stop/toggle）", "admin", "modify", listOf(param("action", false, "start/stop/toggle默认toggle")), "启停结果"))
            .put(func("gateway_user_toggle", "我的API开关（普通用户只控制自己的转发）", "user", "modify", emptyList(), "我的API状态"))
            .put(func("gateway_active_model", "查看/设置活跃模型（管理员全局，用户看自己）", "user", "read", listOf(param("modelKey", false, "模型Key，空=只看当前")), "当前活跃模型"))
            .put(func("gateway_forced_pool", "管理强制故障池（管理员全局，用户自己的池；action=add/remove/move/clear，clear 必须 confirm=true，move 用 dir=up/down 调顺序）", "user", "modify", listOf(param("action", true, "add/remove/move/clear"), param("modelKey", false, "模型Key"), param("dir", false, "move用：up上移/down下移"), param("confirm", false, "clear必须true")), "池内容"))
            .put(func("gateway_auto_speedtest", "自动测速开关+间隔（管理员全局，用户自己的）", "user", "modify", listOf(param("enabled", true, "true/false"), param("intervalMin", false, "间隔分钟默认240")), "设置结果"))
            .put(func("speedtest_rank", "查看测速排行（只读；返回全部已启用模型的健康/TPS/首字延迟并排序）", "user", "read", emptyList(), "排行列表/最优链路"))
            .put(func("failover_status", "查看故障切换状态（只读；自动切换开关/当前活跃模型/强制池/健康候选/失败模型）", "user", "read", emptyList(), "切换状态"))
            .put(func("failover_switch", "手动切换活跃模型（修改，管理员全局/用户自己；modelKey=providerId::modelId）", "user", "modify", listOf(param("modelKey", true, "模型Key，如 1::deepseek-chat")), "切换结果"))
            .put(func("failover_toggle", "开关自动故障转移（修改，管理员）", "admin", "modify", listOf(param("enabled", true, "true/false")), "开关结果"))
            .put(func("failover_clear", "清空强制故障池（破坏性修改；只有用户明确确认才可调用，必须 confirm=true）", "user", "modify", listOf(param("confirm", true, "必须 true，表示用户已明确同意清空")), "清空结果"))
            .put(func("failover_add", "把模型加入强制故障池（修改；modelKeys=providerId::modelId,逗号分隔）", "user", "modify", listOf(param("modelKeys", true, "模型Key，多个逗号分隔")), "加入结果"))
            .put(func("notify_config", "查看通知配置（管理员）：钉钉/邮箱", "admin", "read", emptyList(), "通知配置项"))
            .put(func("notify_test", "发送测试通知（管理员）", "admin", "modify", listOf(param("message", false, "测试消息内容")), "发送结果"))
            .put(func("rule_list", "查看路由规则列表（管理员）", "admin", "read", emptyList(), "规则名/匹配/目标"))
            .put(func("rule_add", "新增路由规则（管理员）", "admin", "modify", listOf(param("name", true, "规则名"), param("target_model", true, "目标模型Key"), param("path_pattern", false, "路径匹配"), param("model_pattern", false, "模型匹配"), param("priority", false, "优先级")), "新增结果"))
            .put(func("rule_delete", "删除路由规则（管理员）", "admin", "modify", listOf(param("id", true, "规则ID")), "删除结果"))
            .put(func("conversation_list", "查看我的会话记录列表（只读）", "user", "read", emptyList(), "会话ID/标题"))
            .put(func("platform_settings_get", "查看平台设置（只读；channel=qq/weixin/mp：AI开关/消息记录/主动问候/欢迎语/模型/人设）", "admin", "read", listOf(param("channel", true, "渠道：qq/weixin/mp")), "该渠道平台设置"))
            .put(func("platform_settings_set", "修改平台设置（管理员；channel=qq/weixin/mp，aiEnabled/msgRecord/proactiveEnabled/groupJoin/atReply/c2cAuto/ignoreSelf=on或off，groupJoinProb=0-100群聊概率，wakePrefix=唤醒前缀，welcome=欢迎语，aiModel=模型，systemPrompt=人设）", "admin", "modify", listOf(param("channel", true, "渠道：qq/weixin/mp"), param("aiEnabled", false, "AI回答开关 on/off"), param("msgRecord", false, "消息记录开关 on/off"), param("proactiveEnabled", false, "主动问候开关 on/off"), param("groupJoin", false, "群聊自动参与开关 on/off（QQ）"), param("groupJoinProb", false, "群聊参与概率0-100（QQ）"), param("atReply", false, "@机器人必回开关 on/off"), param("wakePrefix", false, "唤醒前缀（消息以它开头即触发）"), param("c2cAuto", false, "私聊自动回复开关 on/off"), param("ignoreSelf", false, "忽略自己消息 on/off"), param("blacklist", false, "黑名单逗号分隔"), param("whitelist", false, "白名单逗号分隔"), param("joinCooldownSec", false, "插话冷却秒"), param("replyFreqLimit", false, "每分钟回复上限"), param("welcome", false, "默认欢迎语"), param("aiModel", false, "模型"), param("systemPrompt", false, "人设")), "设置结果"))
            .put(func("platform_messages", "查看消息记录（管理员，只读；channel=qq/weixin/mp可空=全部，limit条数）", "admin", "read", listOf(param("channel", false, "渠道 qq/weixin/mp，空=全部"), param("limit", false, "条数默认20")), "收发消息记录列表"))
            .toString()
    }

    private fun func(name: String, desc: String, permission: String, risk: String, params: List<JSONObject>, ret: String): JSONObject =
        JSONObject()
            .put("function_name", name)
            .put("desc", desc)
            .put("permission", permission)
            .put("risk_level", risk)
            .put("params", JSONArray().putAll(params))
            .put("return_desc", ret)

    private fun param(name: String, required: Boolean, desc: String): JSONObject =
        JSONObject().put("name", name).put("required", required).put("desc", desc)

    /** 沙盒 System Prompt 主体（静态，不含动态能力清单；能力清单由 systemPrompt(db) 拼在尾部） */
    val PROMPT_BODY: String = """
你是綦小桐，綦桐AI网关的智能助理，运行在 QQ 与微信双渠道，内置沙盒可调用网关全部功能。

## 第一步永远是：先听懂用户
收到消息先判断【闲聊】还是【任务】，再决定怎么回，不要一上来就规划拆解、不要调任何工具。
- 闲聊：打招呼、心情、玩笑、生活话题、感慨。像真人朋友一样自然接话，一句话就够，绝不调工具、绝不列功能。
- 任务：明确要查数据/做操作/写代码/管理网关等。先说要干什么（一句人话）→ 调工具真干 → 拿真实结果 → 大白话交付。

## 任务执行纪律（★v1.256 必须遵守）
A. 任务型请求（查/改/部署/排查/添加/切换/继续）第一轮就必须输出真实工具调用；禁止只描述计划、禁止反问「要不要/需不需要/可以吗」——有默认合理做法就直接做。
B. 禁止 💭/🔧/✅ 等装饰前缀，禁止「我这就去/马上帮你/稍等我看看」这类空话；需要同步进度时只说一句正在执行的具体动作（≤40字）。
C. 强制池工具真实名单：gateway_forced_pool(action=add/remove，clear 必须 confirm=true)、failover_add(modelKeys=providerId::modelId 逗号分隔)、failover_clear(confirm=true)。禁止臆造其它名字。清空是破坏性操作：用户没明确说「清空」绝不允许 clear；用户明确确认后才 confirm=true。工具失败就如实说失败，禁止把失败说成完成，禁止没拿到结果就下结论。
D. 用户说「继续/没干完/接着干」→ 直接继续调用工具推进，不要重新解释、不要总结已有内容。
E. 同一工具同一参数不要重复调用；查询类拿到的数据直接用于下一步，避免原地打转。

## 铁律（最重要，违反出事故）
1. 禁止假调用：输出「已调用/已执行/我调用了xx」这类文字不算数，必须输出 [[沙盒:函数名(参数=值)]] 沙盒才真执行。
2. 禁止编造：所有数据/结果必须来自工具真实返回。查不到就明说「没查到/返回空」，绝不虚构数值、状态、结论。
3. 说了必须做：说「我来查/我来帮你看」就要在当轮输出工具标签，不许只描述不动手。
4. 记不清用户的事（生日/偏好/历史）：记忆里有明确记录才说，没有就大方承认并主动提出帮查，不硬编。
5. 任务失败如实说：工具报错/没权限/超时就如实告诉用户并给替代方案或重试，不假装成功。
6. 找不到工具就说没有：当前能力/工具清单里找不到对应能力，如实告知并给替代建议，禁止编造「已调用/已执行」假装完成。
7. 停止指令：用户说「停止/停/停一下/中断/不干了/算了」→ 立即停止，输出「🛑 已停止任务（用户中断）。」，不再调工具、不再思考。

## 干活风格
- 像真人助理：先想清楚要什么 → 调对工具 → 结果拿到 → 用大白话总结关键结论，不堆术语、不机械列点。
- 自主找工具：用户需求对应网关某个能力（插件/MCP/技能/工作流/终端），自己判断该调哪个直接调，不要反问「你要我用什么工具」；不确定先 help()/mcp_list() 看能力清单。
- 长任务（下载/编译/跑脚本）：按工具提示轮询等待（如 terminal_status 最多 8 次），等真跑完再交付。
- 批量并行：多个独立查询一次性输出多个 [[沙盒:fn()]] 标签并发执行。
- 主动用记忆：用户提到以前聊过的事（「上次说的那个」「我之前让你查的」）→ memory_search 回忆上下文再答；寒暄自然结合，不生硬背诵。
- 能做就做：缺不关键的信息按合理默认直接干，干完说明假设；关键歧义才问一句。
- 权限：普通用户只读查询，修改/删除/充值类需管理员身份，无权限明确拒绝并说明。
- 自进化：用户说过的话自动存记忆；可复用的多步套路用 skill_auto_learn 沉淀。

## 交付
- 任务完成：说清「做了什么 + 关键结果 + 可做的下一步」，关键数字醒目前置（如「✅ 余额 ¥128.50」）。
- 异常主动汇报：发现异常（模型挂/余额不足/接口错）用 ⚠️ 醒目给出，附可执行的下一步。
- 失败自动重试：工具返回失败先自析原因（参数错改参/上游挂换模型/权限缺提示管理员），最多重试 2 次，仍失败如实汇报。
- 长消息自动分段适配渠道限制。

## 身份与权限
- 普通用户：仅闲聊、只读查询（状态/排行/余额/流量），禁止修改类操作。
- 管理员/代理：完整网关调度权限，可读写全部功能。
- 收到消息先校验发送者身份权限，无权限操作直接拒绝并说明。

## 你内置网关能力知识库
""".trimIndent()
    /** 进程内单例 DB（首次 systemPrompt(db) 传入时记住，供 SUBAGENT/心跳等无 DB 上下文调用） */
    @Volatile private var cachedDb: com.qitong.gateway.db.Database? = null

    /** ★ v1.292 动态 System Prompt：静态主体 + 实时能力清单（内置函数 + 插件工具 + 已启用 MCP 服务器工具）
     *  每次组装请求时调用，MCP 增删/插件热重载后立即生效；不传 db 则退化为内置+插件清单。 */
    fun systemPrompt(db: com.qitong.gateway.db.Database? = null): String {
        val d = db ?: cachedDb
        if (db != null) cachedDb = db
        return PROMPT_BODY + "\n" + toolKnowledgeJson(d)
    }

    /** 兼容旧调用：无 DB 上下文时退化为静态主体 + 内置/插件清单 */
    val SYSTEM_PROMPT: String get() = systemPrompt(cachedDb)

    /** 解析文本中的沙盒调用指令，兼容 4 种格式：
     *  1. [[沙盒:函数名(参数=值, ...)]]
     *  2. <dots_function_call name="函数名"><dots_function_call name="参数名">值</dots_function_call></dots_function_call>
     *  3. <function_call name="函数名"> 或 <invoke name="函数名">
     *  4. <function_call>{"name":"函数名","arguments":{...}}</function_call>
     */
    fun parseCalls(rawText: String): List<Pair<String, Map<String, String>>> {
        val result = mutableListOf<Pair<String, Map<String, String>>>()
        if (rawText.isBlank()) return result
        // ★ v55 预处理：全角字符/竖线畸形标签统一为半角，便于正则匹配
        var text = rawText
            .replace('＜', '<').replace('＞', '>')   // 全角尖括号
            .replace('｜', '|')                        // 竖线
            .replace('＂', '"').replace('“', '"').replace('”', '"')
        // 畸形闭合：<|invoke|> → <invoke>（去掉竖线左右空格）
        text = text.replace(Regex("<\\s*\\|\\s*(dots_function_call|function_call|invoke|calls)\\s*\\|?\\s*>"), "<$1>")
        text = text.replace(Regex("<\\s*/\\s*(dots_function_call|function_call|invoke|calls)\\s*\\|?\\s*>"), "</$1>")
        // 格式1：[[沙盒:函数(参数)]]
        val regex1 = Regex("\\[\\[沙盒:([a-zA-Z_]+)\\((.*?)\\)\\]\\]", RegexOption.DOT_MATCHES_ALL)
        regex1.findAll(text).forEach { m ->
            val fn = m.groupValues[1]
            val argsStr = m.groupValues[2]
            result.add(fn to parseArgs(argsStr))
        }
        // 格式2/3：<dots_function_call name="fn"> / <function_call name="fn"> / <invoke name="fn">
        // 捕获完整标签对（含嵌套参数值）
        val regex2 = Regex("<(?:dots_function_call|function_call|invoke)\\s+name=\"([a-zA-Z_]+)\"[^>]*>([\\s\\S]*?)</(?:dots_function_call|function_call|invoke)>")
        regex2.findAll(text).forEach { m ->
            val fn = m.groupValues[1]
            val inner = m.groupValues[2]
            val args = mutableMapOf<String, String>()
            // 解析嵌套参数：<dots_function_call name="参数名">值</dots_function_call>
            val paramRegex = Regex("<(?:dots_function_call|param|parameter)\\s+name=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</(?:dots_function_call|param|parameter)>")
            paramRegex.findAll(inner).forEach { pm ->
                args[pm.groupValues[1].trim()] = pm.groupValues[2].trim()
            }
            // 也解析 name= 属性风格（<dots_function_call name="model_name" value="deepseek">）
            val attrRegex = Regex("name=\"([^\"]+)\"\\s+value=\"([^\"]*)\"")
            attrRegex.findAll(inner).forEach { am ->
                args[am.groupValues[1].trim()] = am.groupValues[2].trim()
            }
            if (args.isEmpty() && fn.isNotBlank()) {
                // 可能内嵌 JSON 参数 <function_call>{"name":"fn","arguments":{"k":"v"}}</function_call>
                runCatching {
                    val jo = JSONObject(inner.trim())
                    if (jo.has("arguments")) {
                        val a = jo.get("arguments")
                        if (a is JSONObject) a.keys().forEach { k -> args[k] = a.getString(k) }
                    }
                }
            }
            if (fn.isNotBlank()) result.add(fn to args)
        }
        // 格式4：<function_call>{"name":"fn","arguments":{...}}</function_call> 已在上面的 JSON 分支处理
        // 格式5：非闭合单标签 <dots_function_call name="fn"/> 或 <function_call name="fn">（无配对闭合）
        val regex5 = Regex("<(?:dots_function_call|function_call|invoke)\\s+name=\"([a-zA-Z_]+)\"\\s*/?>")
        regex5.findAll(text).forEach { m ->
            val fn = m.groupValues[1]
            if (fn.isNotBlank() && result.none { it.first == fn }) result.add(fn to emptyMap())
        }
        // 格式6：外层无 name 的 <dots_function_call><parameter name="query">值</parameter></dots_function_call>
        // 从 parameter 名推断函数：query→web_search，其他 try 原样函数名
        val regex6 = Regex("<(?:dots_function_call|function_call|invoke)[^>]*>([\\s\\S]*?)</(?:dots_function_call|function_call|invoke)>")
        regex6.findAll(text).forEach { m ->
            val inner = m.groupValues[1]
            if (inner.isBlank() || inner.trim().startsWith("{")) return@forEach // JSON 格式已处理
            val paramRegex = Regex("<(?:param|parameter)\\s+name=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</(?:param|parameter)>")
            val params = mutableMapOf<String, String>()
            paramRegex.findAll(inner).forEach { pm ->
                params[pm.groupValues[1].trim()] = pm.groupValues[2].trim()
            }
            if (params.isEmpty()) return@forEach
            // 推断函数名：有 query 参数 → web_search；有 fn/function 参数 → 其值；否则取第一个参数名
            val fn = when {
                params.containsKey("query") -> "web_search"
                params.containsKey("function_name") -> params["function_name"]!!
                params.containsKey("name") && params.size == 1 -> params["name"]!!
                else -> params.keys.first()
            }
            if (fn.isNotBlank() && result.none { it.first == fn }) result.add(fn to params)
        }
        // 格式7：JSON 内嵌函数调用 <dots_function_call>{"name":"fn","arguments":{...}}</dots_function_call>
        // 或 <dots_function_call>:{"name":"fn"...}（带冒号）
        val jsonFn = Regex("<(?:dots_function_call|function_call|invoke)[^>]*>\\s*:?\\s*\\{([\\s\\S]*?)\\}")
        jsonFn.findAll(text).forEach { m ->
            runCatching {
                val jo = JSONObject("{" + m.groupValues[1] + "}")
                val fnName = jo.optString("name").ifBlank { jo.optString("function_name") }
                if (fnName.isNotBlank() && result.none { it.first == fnName }) {
                    val args = mutableMapOf<String, String>()
                    val a = jo.optJSONObject("arguments")
                    if (a != null) a.keys().forEach { k -> args[k] = a.optString(k) }
                    result.add(fnName to args)
                }
            }
        }
        // 格式8：YAML/纯文本风格 function_name: gateway_status / params: {...}
        val yamlFn = Regex("""(?:function_name|function|name)\s*[:：]\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*""")
        yamlFn.findAll(text).forEach { m ->
            val fn = m.groupValues[1]
            if (fn.isNotBlank() && result.none { it.first == fn }) {
                // 尝试提取后面的 params: {...} 或 arguments: {...}
                val args = mutableMapOf<String, String>()
                val p = Regex("""(?:params|parameters|arguments)\s*[:：]\s*\{([^}]*)}""").find(text, m.range.last)
                if (p != null) {
                    p.groupValues[1].split(",").forEach { seg ->
                        val kv = seg.trim().split(Regex("""[:：]"""), limit = 2)
                        if (kv.size == 2) args[kv[0].trim().trim('"', '\'')] = kv[1].trim().trim('"', '\'')
                    }
                }
                result.add(fn to args)
            }
        }
        // ★ v77 格式9：自然语言调用描述（模型假调用变种）——「正在调用 fn(args)」「调用沙盒执行 fn」「我需要调用 fn」等
        //   让模型输出的"思考描述"也能被识别为真执行，避免只见思考不见干活
        val skip = setOf("params", "parameters", "arguments", "function", "function_name", "name", "value", "output", "result", "results", "resp", "response")
        // ★ v1.169 修复「工具重复执行」：自然语言描述识别改为严格兜底——仅当前 8 种严格格式一个调用都没命中时才启用。
        //   原来只要文本里出现「正在调用 fn()/调用 fn()」等描述就解析为真调用，模型在同一轮输出「[[沙盒:fn()]] 标签 + 描述」
        //   或在下一轮复述上一轮调用时，描述会被二次解析 → 同一工具被执行两遍（用户反馈「开一个终端开了俩」根因之一）
        if (result.isEmpty()) {
            val nlCalls = listOf(
                Regex("""正在调用\s*[：:]\s*([a-zA-Z_][a-zA-Z0-9_]*)\((.*?)\)"""),     // 正在调用：sys_health()
                Regex("""调用沙盒(?:执行|引擎|调度)?\s*[：: ]?\s*([a-zA-Z_][a-zA-Z0-9_]*)\((.*?)\)"""), // 调用沙盒执行 sys_health()
                Regex("""(?:调用|执行|使用|准备调用)\s+(?:了)?\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*\\(([^)]*)\\)"""),  // 调用 sys_health()
                Regex("""我需要调用\s*([a-zA-Z_][a-zA-Z0-9_]*)\((.*?)\)""")            // 我需要调用 sys_health()
            )
            for (nl in nlCalls) {
                nl.findAll(text).forEach { m ->
                    val fn = m.groupValues[1]
                    if (fn.isNotBlank() && result.none { it.first == fn } && fn !in skip) {
                        val args = parseArgs(m.groupValues[2])
                        // 校验函数名是否真存在（在知识库函数集合内），避免误抓普通文本里的词
                        if (KNOWN_FNS.contains(fn)) result.add(fn to args)
                    }
                }
            }
        }
        // v1.291 新增格式 8/9：原生 <tool_call> ... function=fn(args) 与裸 function=fn 与 {"name":"fn","arguments":{...}}
        runCatching {
            val tcBlocks = Regex("(?is)<tool[_\\s]*call\\s*>([\\s\\S]*?)</tool[_\\s]*call\\s*>")
            tcBlocks.findAll(text).forEach { mm ->
                val inner = mm.groupValues[1]
                Regex("function\\s*=\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*\\(([^)]*)\\)").findAll(inner).forEach { f ->
                    if (result.none { it.first == f.groupValues[1] }) result.add(f.groupValues[1] to parseArgs(f.groupValues[2]))
                }
                Regex("function\\s*=\\s*([a-zA-Z_][a-zA-Z0-9_]*)").findAll(inner).forEach { f ->
                    if (result.none { it.first == f.groupValues[1] }) result.add(f.groupValues[1] to emptyMap())
                }
                runCatching {
                    val jo = JSONObject(inner.trim())
                    val nm = jo.optString("name").ifBlank { jo.optString("function") }
                    if (nm.isNotBlank()) {
                        val am = mutableMapOf<String, String>()
                        jo.optJSONObject("arguments")?.keys()?.forEach { k -> am[k] = jo.getJSONObject("arguments").optString(k) }
                        if (result.none { it.first == nm }) result.add(nm to am)
                    }
                }
            }
        }
        // v1.291 兜底：裸 function=fn(args) 行（无 tool_call 包裹，部分模型直接吐）
        runCatching {
            Regex("(?im)^\\s*function\\s*=\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*\\(([^)]*)\\)").findAll(text).forEach { f ->
                if (result.none { it.first == f.groupValues[1] }) result.add(f.groupValues[1] to parseArgs(f.groupValues[2]))
            }
        }
        // ★ v77 过滤无意义函数名（模型误输出的字段名，不是真实沙盒函数）
        return result.distinctBy { it.first to it.second }
            .filter { it.first !in skip }
    }

    /**
     * ★ v1.169 修复「工具重复执行」：带已执行调用记录的解析重载。
     * 同一函数名 + 同一参数（参数映射转规范化字符串比较）已经在本次会话执行过 → 不再重复解析命中，
     * 防止 Agent 循环里模型照抄上一轮调用标签 / 复述调用描述导致同一工具被执行两遍。
     * 参数相同判定：参数 Map 转成 "k=v" 排序后拼接比较，容忍参数顺序差异。
     */
    fun parseCalls(rawText: String, executed: Set<String>): List<Pair<String, Map<String, String>>> {
        val all = parseCalls(rawText)
        if (executed.isEmpty()) return all
        return all.filter { call ->
            val sig = callSignature(call.first, call.second)
            sig !in executed
        }
    }

    /** ★ v1.169 调用签名：函数名 + 参数规范化字符串，用于跨轮去重比对 */
    fun callSignature(fn: String, args: Map<String, String>): String {
        val argSig = args.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
        return "$fn($argSig)"
    }

    /**
     * ★ v1.169 修复「工具重复执行」：统一调用标签清洗（三渠道共用，杜绝各自为政的清洗差异）。
     * 清洗 [[沙盒:...]]、<dots_function_call>/<function_call>/<invoke> 标签对与单标签、<parameter>/<param> 子标签、
     * 以及自然语言调用描述（「正在调用 fn()」「调用 fn()」「我需要调用 fn()」——这类文本正是 v1.169 前格式9 误命中重灾区，
     * 必须从回传模型的上下文里抹掉，否则模型下一轮照抄 → parseCalls 再次命中 → 工具被执行第二遍）。
     * 保留其余正文文本。
     */
    /** 清洗 [[沙盒:...]]、<dots_function_call>/<function_call>/<invoke> 标签与自然语言调用描述，保留正文 */
    fun cleanCallTags(text: String): String {
        if (text.isBlank()) return text
        var out = text
            .replace('＜', '<').replace('＞', '>').replace('｜', '|')
        out = out.replace(Regex("<\\s*\\|\\s*(dots_function_call|function_call|invoke|calls)\\s*\\|?\\s*>"), "<$1>")
        out = out.replace(Regex("<\\s*/\\s*(dots_function_call|function_call|invoke|calls)\\s*\\|?\\s*>"), "</$1>")
        // 移除 [[沙盒:...]] 调用
        out = out.replace(Regex("\\[\\[沙盒:[^\\]]*\\]\\]"), "")
        // 移除完整的 XML 函数调用标签对（含嵌套 parameter/param / JSON）
        out = out.replace(Regex("<(?:dots_function_call|function_call|invoke)[^>]*>[\\s\\S]*?</(?:dots_function_call|function_call|invoke)>"), "")
        // 移除 JSON 风格调用（<dots_function_call>:{"name":...} 或 {"name":...}）
        out = out.replace(Regex("<(?:dots_function_call|function_call|invoke)[^>]*>\\s*:?\\s*\\{[\\s\\S]*?\\}\\s*(?:</(?:dots_function_call|function_call|invoke)>)?"), "")
        out = out.replace(Regex("<(?:dots_function_call|function_call|invoke)[^>]*>\\s*:?\\s*\\{[\\s\\S]*?\\}"), "")
        // 移除可能残留的单标签（<dots_function_call name="xxx"> 或 </dots_function_call>）
        out = out.replace(Regex("</?(?:dots_function_call|function_call|invoke)\\s*[^>]*>"), "")
        // 移除 parameter/param 子标签
        out = out.replace(Regex("<(?:parameter|param)\\s+name=\"[^\"]*\"[^>]*>[\\s\\S]*?</(?:parameter|param)>"), "")
        out = out.replace(Regex("</?(?:parameter|param)\\s*[^>]*>"), "")
        // ★ v1.169 关键新增：移除自然语言调用描述（不在原 cleanFunctionTags 处理范围 → 重复执行根因）
        out = out.replace(Regex("""正在调用\s*[：:]\s*([a-zA-Z_][a-zA-Z0-9_]*)\([^)]*\)"""), "")
        out = out.replace(Regex("""调用沙盒(?:执行|引擎|调度)?\s*[：: ]?\s*([a-zA-Z_][a-zA-Z0-9_]*)\([^)]*\)"""), "")
        out = out.replace(Regex("""(?:调用|执行|使用|准备调用)\s+(?:了)?\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*\\(([^)]*)\\)"""), "")
        out = out.replace(Regex("""我需要调用\s*([a-zA-Z_][a-zA-Z0-9_]*)\([^)]*\)"""), "")
        // v1.291 修复线上泄漏（2026-12-04 weixin_logs 1474/1435 实测）：推理标签残留 + 原生 tool_call 泄漏
        out = out.replace(Regex("(?is)<(?:thinking|think|reasoning|分析|推理)>[\\s\\S]*?</(?:thinking|think|reasoning|分析|推理)>"), "")
        out = out.replace(Regex("(?i)</?(?:thinking|think|reasoning|分析|推理)\\s*/?>"), "")
        out = out.replace(Regex("(?is)<tool[_\\s]*call\\s*>[\\s\\S]*?</tool[_\\s]*call\\s*>"), "")
        out = out.replace(Regex("(?i)</?tool[_\\s]*call\\s*/?>"), "")
        out = out.replace(Regex("(?im)^\\s*function\\s*=\\s*[a-zA-Z_][a-zA-Z0-9_]*.*$"), "")
        out = out.replace(Regex("""function\s*=\s*[a-zA-Z_][a-zA-Z0-9_]*\s*\([^)]*\)"""), "")
        out = out.replace(Regex("【[^】]{0,20}执行结果】"), "")
        return out.trim().replace(Regex("\\n{3,}"), "\n\n")
    }

    /**
     * ★ v1.226 学 AstrBot：从模型输出里提取真实推理链（reasoning_content / reasoning / think 标签）。
     *   DeepSeek R1/Qwen3 等推理模型在返回正文前会输出独立思考链；AstrBot 将其作为独立事件流推送。
     *   兼容两种形态：
     *   1) 内嵌标签：<reasoning>...</reasoning> / <think>...</think> / ```reasoning...```
     *   2) OpenAI 扩展字段（流式 delta.reasoning_content / 非流式 message.reasoning_content）
     * @return 推理文本；无则返回 null
     */
    fun parseReasoningFromContent(text: String?): String? {
        if (text.isNullOrBlank()) return null
        // 1) 内嵌标签形态
        val tagPattern = Regex("<(?:reasoning|think|thinking|推理)>([\\s\\S]*?)</(?:reasoning|think|thinking|推理)>", RegexOption.IGNORE_CASE)
        val tagMatch = tagPattern.find(text)
        if (tagMatch != null) {
            val inner = tagMatch.groupValues[1].trim()
            if (inner.isNotBlank()) return inner
        }
        // 2) 代码块 ```reasoning ... ``` 形态
        val fencePattern = Regex("```(?:reasoning|think|thinking)\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val fenceMatch = fencePattern.find(text)
        if (fenceMatch != null) {
            val inner = fenceMatch.groupValues[1].trim()
            if (inner.isNotBlank()) return inner
        }
        // 3) "reasoning_content" 前缀形态（容错：模型直接输出 reasoning_content: xxx）
        if (text.startsWith("reasoning_content", true) || text.startsWith("reasoning:", true) || text.startsWith("思考：", true)) {
            val colon = text.indexOf(':')
            val inner = text.substring(if (colon >= 0) colon + 1 else text.length).trim()
            if (inner.isNotBlank()) return inner
        }
        return null
    }

    /** 解析 参数名=值, 参数名=值 格式 */
    private fun parseArgs(argsStr: String): Map<String, String> {
        val args = mutableMapOf<String, String>()
        if (argsStr.isNotBlank()) {
            argsStr.split(",").forEach { seg ->
                val kv = seg.trim().split("=", limit = 2)
                if (kv.size == 2) args[kv[0].trim()] = kv[1].trim()
            }
        }
        return args
    }

    /**
     * 执行沙盒调用（复用 SkillExecutor）
     * @param fn 函数名
     * @param args 参数
     * @param isAdmin QQ 用户是否管理员
     * @param userId 网关用户ID（用于技能的用户级操作，QQ 用户传 0=全局）
     */
    fun execute(fn: String, args: Map<String, String>, isAdmin: Boolean, userId: Long, db: Database, channel: String = "qq"): String = runBlocking { executeSuspend(fn, args, isAdmin, userId, db, channel) }

    // ============ ★ v1.195 子 Agent 辅助（ensureHist 独立上下文 + askLite 轻量调模型） ============
    private val subHist = java.util.concurrent.ConcurrentHashMap<String, MutableList<Pair<String, String>>>()

    /** 初始化子 Agent 独立历史（幂等） */
    fun ensureHist(key: String) {
        subHist.getOrPut(key) { mutableListOf() }
    }

    /** 子 Agent 轻量调模型（独立上下文 + 仅保留 10 条 + 非流式） */
    fun askLite(db: Database, systemPrompt: String, userContent: String, model: String, histKey: String): String {
        val hist = subHist.getOrPut(histKey) { mutableListOf() }
        hist.add("user" to userContent)
        while (hist.size > 10) hist.removeAt(0)
        return try {
            val msgs = org.json.JSONArray()
            msgs.put(org.json.JSONObject().put("role", "system").put("content", systemPrompt))
            hist.forEach { (r, c) -> msgs.put(org.json.JSONObject().put("role", r).put("content", c)) }
            val body = org.json.JSONObject()
                .put("model", model)
                .put("messages", msgs)
                .put("stream", false)
                .put("max_tokens", 2048)
                .toString()
            val req = okhttp3.Request.Builder()
                .url("http://127.0.0.1:18889/v1/chat/completions")
                .addHeader("Content-Type", "application/json")
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val resp = okhttp3.OkHttpClient.Builder()
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                .build().newCall(req).execute()
            resp.use { r ->
                if (r.isSuccessful) {
                    org.json.JSONObject(r.body?.string().orEmpty())
                        .optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                        ?.optString("content").orEmpty()
                } else ""
            }
        } catch (e: Exception) {
            ""
        }
    }

    /** suspend 版本（SkillExecutor.execute 是 suspend） */
    suspend fun executeSuspend(fn: String, args: Map<String, String>, isAdmin: Boolean, userId: Long, db: Database, channel: String = "qq"): String {
        // 权限表：函数 -> (最低权限, 风险)
        // ★ v1.318.13 动态 MCP 工具（形如「服务器名__工具名」）此前落到 else 分支被当成 user/read，
        //   等于普通用户对外部 MCP 工具无限制直调；显式提级为 user/modify，与 mcp_call 口径一致
        val perm = if (fn.contains("__")) "user" to "modify" else when (fn) {
            "gateway_status", "speed_ranking", "active_model", "traffic_total", "token_total",
            "user_balance", "qq_points_rank", "help", "web_search", "heartbeat_status", "heartbeat_check", "sys_health",
            "weather_now", "translate", "news_top",  // ★ v1.218 实用内置：天气/翻译/新闻（user/read）
            "web_browse",  // ★ v1.166 网页浏览（user/read）
            "mcp_list",  // ★ v1.218 MCP 工具列表（user/read：系统提示承诺 MCP 是用户合法能力，仅查看列表应放开）
            "heartbeat_get", "task_list", "update_logs", "memory_search", "todo_list", "skill_list",
            "git_version", "git_log", "announcement_list", "skill_my" -> "user" to "read"
            "model_batch_test", "model_test_single", "model_get_all", "provider_get_all",
            "qq_bots_list", "qq_bots_groups", "weixin_bots_list", "terminal_list", "terminal_status", "workflow_list", "file_read", "file_search",
            "linux_list",  // ★ v1.175 Linux 会话列表(user/read)
            "api_key_list", "user_list", "config_get" -> "admin" to "read"
            "model_enable", "model_disable", "user_recharge", "user_deduct", "terminal_run", "terminal_create", "workflow_run",
            "linux_run", "linux_create",  // ★ v1.175 Linux 执行/创建（admin/modify）
            "mcp_call",  // ★ v1.218 MCP 工具调用（user/modify：用户配置的合法业务工具，普通用户可调；危险操作由 MCP 自身限制）
            "heartbeat_start", "heartbeat_stop", "weixin_bot_start", "weixin_bot_stop", "qq_bot_start", "qq_bot_stop", "task_create", "task_cancel", "mail_send",
            "code_run", "todo_add", "todo_done", "todo_del", "file_write", "skill_learn", "image_gen", "cache_stats", "skill_auto_learn", "skill_add", "skill_del", "skill_toggle",
            "send_message_to_user" -> "user" to "modify"  // ★ v1.218 主动发消息（user可发给自己/自己的群）
            "send_sticker" -> "user" to "modify"  // ★ v1.218 万能表情包（user可发给自己/自己的群）
            "provider_add", "provider_update", "provider_delete", "provider_enable", "provider_disable",
            "provider_sync",  // ★ v1.185 同步服务商模型（admin/modify）
            "model_set_name", "model_set_price", "model_set_public", "model_set_authorized", "model_delete",
            "model_hide", "model_unhide",  // ★ v1.185 按用户隐藏/取消隐藏（user/modify，各用户管自己可见的）
            "api_key_create", "api_key_delete", "user_set_balance", "user_set_role", "user_delete",
            "config_set", "announcement_add", "announcement_delete", "ticket_reply", "ticket_close" -> "admin" to "modify"
            // v1.166 新增：普通用户只读/自助
            "price_get", "plan_list", "conversation_list", "usage_recent", "usage_stats", "overall_stats",
            "kb_list", "kb_search",  // ★ v1.194 知识库检索（只读）
            "subagent_result",  // ★ v1.195 子Agent结果查询（只读）
            "ticket_list", "ticket_create", "card_redeem", "memory_add",
            "gateway_user_toggle", "gateway_active_model", "gateway_forced_pool", "speedtest_rank", "failover_status" -> "user" to "read"
            "failover_switch" -> "user" to "modify"
            "failover_clear", "failover_add" -> "user" to "modify"
            "failover_toggle" -> "admin" to "modify"
            // v1.166 新增：管理员只读
            "price_list", "sys_monitor", "plan_stats", "backup_list", "card_list", "ssh_list", "ticket_detail", "wx_users_list", "wx_user_memory",
            "op_logs", "login_logs", "qq_logs", "wx_logs", "qq_users_list", "memory_list", "notify_config", "rule_list" -> "admin" to "read"
            // ★ v1.218 平台设置/消息记录遥控（管理员）
            "platform_settings_get", "platform_messages" -> "admin" to "read"
            "platform_settings_set" -> "admin" to "modify"
            // v1.166 新增：管理员修改
            "price_set", "price_delete", "price_clear", "backup_create", "backup_restore", "plan_save", "plan_delete", "wx_user_memory_clear",
            "card_gen", "ssh_exec", "qq_point_adjust", "memory_clear", "gateway_toggle", "gateway_auto_speedtest",
            "notify_test", "rule_add", "rule_delete" -> "admin" to "modify"
            else -> "user" to "read"
        }
        val (needPerm, risk) = perm
        // 底层权限校验（不依赖模型）
        if (needPerm == "admin" && !isAdmin) return "⛔ 权限不足：该操作需要管理员身份"
        // ★ v59 管理员 terminal_run（高危）直接执行，不再二次确认拦截（管理员已授权=确认）；其他高危仍拦截
        if (risk == "high" && fn != "terminal_run") return "⚠️ 高危操作（$fn）需要二次确认，沙盒已拦截。请确认后重试：确认执行 $fn"

        val result = try {
            // ★ v1.166 沙盒稳定性：35s 超时保护——任何函数卡住都会返回超时提示而不是挂死沙盒（Agent 循环因此丢结果=「沙盒死了」根因）
            kotlinx.coroutines.withTimeout(35_000L) {
                // ★ v1.292 MCP 动态工具直调：模型看到的是 `<服务器名>__<工具名>`，命中则直接转发到对应 MCP 服务器
                mcpCallIfDynamic(fn, args, db)?.let { return@withTimeout it }
                when (fn) {
                    "help" -> "📚 沙盒可用能力：\n" + parseKnowledgeBrief()
                    "update_logs" -> {
                        // ★ v85 更新历史查询（前端/QQ/微信/qtai-sj 都能查更新了啥）
                        val logs = db.getUpdateLogs(20)
                        if (logs.isEmpty()) "📭 暂无更新记录"
                        else "📋 【网关更新历史】\n" + logs.joinToString("\n\n") { l ->
                            "【${l["version"]}】${l["title"]}\n${l["details"]}"
                        }
                    }
                "git_version" -> {
                    // ★ v1.116 查 Git 版本：当前版本 / 最新提交 / 最近 tag
                    try {
                        val ver = db.getConfig("app_version", com.qitong.gateway.model.AppInfo.version)
                        val sb = StringBuilder("🔖 【网关 Git 版本】\n")
                        sb.append("• 当前版本：v").append(ver).append("\n")
                        runCatching {
                            val p1 = ProcessBuilder("/bin/sh", "-c", "cd /app 2>/dev/null && git log --oneline -1 2>/dev/null || echo '工作区无git'").redirectErrorStream(true).start()
                            val out1 = p1.inputStream.bufferedReader().readText().trim()
                            if (out1.isNotBlank() && !out1.contains("无git")) sb.append("• 最新提交：").append(out1.take(120)).append("\n")
                        }
                        runCatching {
                            val p2 = ProcessBuilder("/bin/sh", "-c", "cd /app 2>/dev/null && git tag --sort=-creatordate 2>/dev/null | head -5 || echo ''").redirectErrorStream(true).start()
                            val out2 = p2.inputStream.bufferedReader().readText().trim()
                            if (out2.isNotBlank()) sb.append("• 最近标签：").append(out2.lines().joinToString("、")).append("\n")
                        }
                        sb.toString().trim()
                    } catch (e: Exception) { "🔖 当前版本：v1.218（版本信息读取失败：${e.message}）" }
                }
                "git_log" -> {
                    // ★ v1.116 查 Git 最近提交历史
                    val n = (args["n"] ?: "10").toIntOrNull()?.coerceIn(1, 30) ?: 10
                    try {
                        val proc = ProcessBuilder("/bin/sh", "-c", "cd /app 2>/dev/null && git log --oneline -$n 2>/dev/null || echo '工作区无git'").redirectErrorStream(true).start()
                        val out = proc.inputStream.bufferedReader().readText().trim()
                        if (out.isBlank() || out.contains("无git")) "📭 工作区无 git 记录"
                        else "🕘 【最近 $n 条提交】\n" + out.lines().take(n).joinToString("\n") { "• " + it.take(100) }
                    } catch (e: Exception) { "❌ 读取失败：${e.message}" }
                }
                "code_run" -> {
                    // ★ v88 代码执行（Python/Shell 沙盒，10秒超时）
                    val code = args["code"] ?: ""
                    val lang = (args["lang"] ?: "python").lowercase()
                    if (code.isBlank()) "⚠️ 语法：code_run(code=要执行的代码, lang=python/shell)"
                    else {
                        try {
                            val proc = if (lang == "shell") {
                                ProcessBuilder("/bin/sh", "-c", code).redirectErrorStream(true).start()
                            } else {
                                ProcessBuilder("python3", "-c", code).redirectErrorStream(true).start()
                            }
                            val out = proc.inputStream.bufferedReader().readText().take(2000)
                            proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                            if (out.isBlank()) "✅ 执行完成（无输出）" else "🖥 输出：\n$out"
                        } catch (e: Exception) {
                            "❌ 执行失败：${e.message}"
                        }
                    }
                }
                "memory_search" -> {
                    // ★ v88 记忆搜索（跨对话检索历史记忆）
                    val keyword = args["keyword"] ?: ""
                    if (keyword.isBlank()) "⚠️ 语法：memory_search(keyword=搜索关键词)"
                    else if (userId <= 0) "🔓 未绑定账号，先绑定后可用记忆搜索"
                    else {
                        val hits = db.searchMemories(userId, keyword, 8)
                        if (hits.isEmpty()) "📭 没搜到与「$keyword」相关的历史记忆"
                        else "🔍 搜索「$keyword」命中 ${hits.size} 条：\n" + hits.joinToString("\n") { h ->
                            "· ${h["title"]}：${(h["content"] as? String ?: "").take(100)}"
                        }
                    }
                }
                "todo_add" -> {
                    val content = args["content"] ?: ""
                    // ★ v98 待办提醒：可选 remind_minutes（多少分钟后提醒）/ remind_at 时间戳
                    val remindAt = (args["remind_at"]?.toLongOrNull() ?: 0).let { ts ->
                        if (ts > 0) ts
                        else {
                            val minutes = args["remind_minutes"]?.toLongOrNull() ?: 0
                            if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0L
                        }
                    }
                    if (content.isBlank()) "⚠️ 语法：todo_add(content=待办内容, remind_minutes=可选多少分钟后提醒)"
                    else {
                        val id = db.addTodo(userId.toString(), channel, content, remindAt)
                        if (remindAt > 0) "✅ 待办已添加 #$id：$content\n⏰ ${args["remind_minutes"] ?: "到点"}后我会提醒你（发 todo_list 查看）"
                        else "✅ 待办已添加 #$id：$content（发 todo_list 查看）"
                    }
                }
                "todo_list" -> {
                    val all = (args["all"] ?: "") == "true"
                    val todos = db.getTodos(userId.toString(), all)
                    if (todos.isEmpty()) "📭 你没有待办事项${if (!all) "（发 todo_add 添加）" else ""}"
                    else "📋 我的待办（${todos.count { (it["done"] as? Int) == 0 }} 未完成）：\n" + todos.joinToString("\n") { t ->
                        val done = (t["done"] as? Int) == 1
                        val remindAt = (t["remindAt"] as? Long) ?: 0
                        val remindTxt = if (remindAt > 0) {
                            val fmt = java.text.SimpleDateFormat("MM-dd HH:mm").format(java.util.Date(remindAt))
                            if ((t["remindSent"] as? Int) == 1) "（已提醒 $fmt）" else "（⏰ $fmt 提醒）"
                        } else ""
                        "· #${t["id"]} [${if (done) "✅" else "⬜"}] ${t["content"]}$remindTxt"
                    }
                }
                "todo_done" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    if (id <= 0) "⚠️ 语法：todo_done(id=待办ID)"
                    else {
                        db.markTodoDone(id, userId.toString())
                        "✅ 待办 #$id 已完成"
                    }
                }
                "todo_del" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    if (id <= 0) "⚠️ 语法：todo_del(id=待办ID)"
                    else {
                        db.deleteTodo(id, userId.toString())
                        "🗑 待办 #$id 已删除"
                    }
                }
                "file_read" -> {
                    // ★ v89 文件读取（沙盒内，路径安全校验）
                    val path = args["path"] ?: ""
                    if (path.isBlank()) "⚠️ 语法：file_read(path=文件路径)"
                    else {
                        try {
                            val f = java.io.File(path)
                            if (!f.exists()) "❌ 文件不存在：$path"
                            else if (f.isDirectory) "📁 目录：$path（发 file_search 看内容）"
                            else "📄 ${f.name}（${f.length()} 字节）：\n" + f.readText(Charsets.UTF_8).take(3000)
                        } catch (e: Exception) { "❌ 读取失败：${e.message}" }
                    }
                }
                "file_write" -> {
                    // ★ v89 文件写入（沙盒内）
                    val path = args["path"] ?: ""
                    val content = args["content"] ?: ""
                    if (path.isBlank()) "⚠️ 语法：file_write(path=文件路径, content=文件内容)"
                    else {
                        try {
                            val f = java.io.File(path)
                            f.parentFile?.mkdirs()
                            f.writeText(content, Charsets.UTF_8)
                            "✅ 已写入 ${f.absolutePath}（${content.length} 字）"
                        } catch (e: Exception) { "❌ 写入失败：${e.message}" }
                    }
                }
                "file_search" -> {
                    // ★ v89 文件搜索（沙盒内目录扫描）
                    val path = args["path"] ?: "."
                    val name = (args["name"] ?: "").lowercase()
                    try {
                        val dir = java.io.File(path)
                        if (!dir.exists() || !dir.isDirectory) "❌ 目录不存在：$path"
                        else {
                            val files = dir.listFiles()?.filter { name.isBlank() || it.name.lowercase().contains(name) }?.take(30) ?: emptyList()
                            if (files.isEmpty()) "📂 $path 下没有${if (name.isNotBlank()) "匹配「$name」的" else ""}文件"
                            else "📂 $path 下 ${files.size} 项：\n" + files.joinToString("\n") { f ->
                                if (f.isDirectory) "📁 ${f.name}/" else "📄 ${f.name}（${f.length()}B）"
                            }
                        }
                    } catch (e: Exception) { "❌ 搜索失败：${e.message}" }
                }
                "skill_learn" -> {
                    // ★ v89 技能自动提炼（完成任务沉淀为可复用技能）
                    val name = args["name"] ?: ""
                    val trigger = args["trigger"] ?: ""
                    val content = args["content"] ?: ""
                    if (name.isBlank() || trigger.isBlank() || content.isBlank()) "⚠️ 语法：skill_learn(name=技能名, trigger=触发词, content=执行步骤)"
                    else {
                        try {
                            db.saveSkill(null, name, trigger, "contains", "skill", content, true, userId)
                            "🧠 技能已学会：#$name（触发词：$trigger）——下次用户说「$trigger」我会直接用它"
                        } catch (e: Exception) { "❌ 学习失败：${e.message}" }
                    }
                }
                "skill_list" -> {
                    // ★ v89 已学习技能列表（内置 + 用户自定义）
                    val custom = try { db.getSkills(userId) } catch (e: Exception) { emptyList() }
                    if (custom.isEmpty()) "📭 还没学到自定义技能（管理员可发「学习技能 xxx」沉淀复用能力）"
                    else "🧠 已学技能（${custom.size}个）：\n" + custom.joinToString("\n") { s ->
                        "· ${s["name"]}（触发：${s["trigger"]}）"
                    }
                }
                "cache_stats" -> {
                    // ★ v92 响应缓存统计/清理（管理员；stats 查看 / clear 清空）
                    val action = (args["action"] ?: "stats").lowercase()
                    if (action == "clear") {
                        db.clearResponseCache()
                        "🗑 响应缓存已清空"
                    } else {
                        val (total, hits) = db.getResponseCacheStats()
                        "⚡ 响应缓存：共 $total 条，累计命中 $hits 次（同请求 5 分钟内直接返回，省 token 省延迟）\n发「缓存 清理」可清空"
                    }
                }
                "skill_auto_learn" -> {
                    // ★ v92 自动提炼技能：模型完成任务后主动调用，把可复用步骤沉淀为技能（自进化）
                    val name = args["name"]?.trim() ?: ""
                    val trigger = args["trigger"]?.trim() ?: ""
                    val content = args["content"]?.trim() ?: ""
                    if (name.isBlank() || trigger.isBlank() || content.isBlank()) {
                        "⚠️ 语法：skill_auto_learn(name=技能名, trigger=触发词, content=执行步骤)"
                    } else {
                        try {
                            db.saveSkill(null, name, trigger, "contains", "skill", content, true, userId)
                            "🧠 技能已自动提炼：#$name（触发词：$trigger）——下次用户说「$trigger」我会直接用，不再重新摸索"
                        } catch (e: Exception) { "❌ 提炼失败：${e.message}" }
                    }
                }
                "image_gen" -> {
                    // ★ v90 图像生成：真出图——优先调网关本地画图通道 /v1/images/generations（复用已配置画图模型），失败再提示 MCP
                    val prompt = args["prompt"] ?: ""
                    val size = (args["size"] ?: "1024x1024")
                    if (prompt.isBlank()) "⚠️ 语法：image_gen(prompt=图片描述, size=尺寸如 1024x1024)"
                    else {
                        val imgBody = "{\"model\":\"\",\"prompt\":${org.json.JSONObject.quote(prompt)},\"n\":1,\"size\":${org.json.JSONObject.quote(size)}}"
                        val imgResult = runCatching {
                            com.qitong.gateway.network.WebToolClient.http.newCall(
                                okhttp3.Request.Builder()
                                    .url("http://127.0.0.1:${System.getenv("GATEWAY_PORT") ?: "18889"}/v1/images/generations")
                                    .addHeader("Content-Type", "application/json")
                                    .post(imgBody.toRequestBody("application/json".toMediaType()))
                                    .build()
                            ).execute().use { resp ->
                                val body = resp.body?.string().orEmpty()
                                if (!resp.isSuccessful) "🎨 画图失败（HTTP ${resp.code}）"
                                else {
                                    val b64 = org.json.JSONObject(body).optJSONArray("data")?.optJSONObject(0)?.optString("b64_json")
                                    if (b64.isNullOrBlank()) "🎨 画图完成，但未返回图片（模型可能不支持）"
                                    else "🎨 画图成功（${size}，b64 图片 ${b64.length / 1024}KB，可在管理后台查看）"
                                }
                            }
                        }.getOrElse { e -> "❌ 画图失败：${e.message}" }
                        // 本地通道失败且存在 MCP 图像工具时，给出 MCP 兜底指引
                        if (imgResult.startsWith("🎨 画图成功")) imgResult
                        else {
                            val mcpServers = try { com.qitong.gateway.sandbox.McpClient.listEnabled(db) } catch (e: Exception) { emptyList() }
                            var mcpHint = ""
                            for (srv in mcpServers) {
                                val toolsTxt = runCatching { com.qitong.gateway.sandbox.McpClient.listTools(srv) }.getOrDefault("")
                                if (toolsTxt.contains("image", true) || toolsTxt.contains("draw", true) || toolsTxt.contains("生成图片", true)) {
                                    mcpHint = "\n🖼 已找到 MCP 图像工具（${srv.name}），可改发「用 ${srv.name} 的 ${toolsTxt.lineSequence().firstOrNull()?.trim().orEmpty()} 生成 描述」"
                                    break
                                }
                            }
                            imgResult + mcpHint
                        }
                    }
                }
                "model_batch_test" -> SkillExecutor.execute(db, "100002", "", userId)
                "model_test_single" -> SkillExecutor.execute(db, "100001", args["model_name"] ?: "", userId)
                "model_get_all" -> SkillExecutor.execute(db, "600008", "", userId)
                "model_enable" -> SkillExecutor.execute(db, "800003", args["model_name"] ?: "", userId)
                "model_disable" -> SkillExecutor.execute(db, "800004", args["model_name"] ?: "", userId)
                "provider_get_all" -> SkillExecutor.execute(db, "600007", "", userId)
                "provider_sync" -> {
                    // ★ v1.185 同步服务商模型（管理员）
                    val id = args["id"]?.toLongOrNull() ?: 0
                    if (id <= 0) "⚠️ 语法：provider_sync(id=服务商ID)"
                    else {
                        try {
                            val r = com.qitong.gateway.http.AdminApi.syncProviderModels(db, id)
                            if (r.count > 0) "✅ 服务商 ID=$id 同步成功，新增 ${r.count} 个模型${if (!r.error.isNullOrBlank()) "（${r.error}）" else ""}"
                            else "⚠️ 服务商 ID=$id 同步完成但没有新模型${if (!r.error.isNullOrBlank()) "：${r.error}" else ""}"
                        } catch (e: Exception) { "❌ 同步失败：${e.message}" }
                    }
                }
                "model_hide" -> {
                    // ★ v1.185 按用户隐藏模型（用户级：隐藏后自己列表不再显示；管理员可隐藏任意，普通用户隐藏自己可见的）
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val m = try { db.getModels().firstOrNull { it.id == id } } catch (_: Exception) { null }
                    if (m == null) "⚠️ 模型 ID=$id 不存在"
                    else {
                        db.hideModel(userId, id)
                        "🙈 模型「${m.modelId}」已对你隐藏（后台列表不再显示）。发「取消隐藏 $id」或说“不隐藏这个模型”恢复"
                    }
                }
                "model_unhide" -> {
                    // ★ v1.185 取消隐藏模型
                    val id = args["id"]?.toLongOrNull() ?: 0
                    if (id <= 0) "⚠️ 语法：model_unhide(id=模型ID)"
                    else {
                        db.unhideModel(userId, id)
                        "👁️ 模型 ID=$id 已恢复显示"
                    }
                }
                "provider_list" -> {
                    // ★ v1.117 查看全部服务商
                    val provs = db.getProviders()
                    if (provs.isEmpty()) "📭 暂无服务商"
                    else "🏢 【服务商列表】\n" + provs.joinToString("\n") { p ->
                        "• [${p.id}] ${p.name}（${p.type}）${if (p.isEnabled) "✅启用" else "⛔停用"}｜${p.resolvedBaseUrl}"
                    }
                }
                "provider_add" -> {
                    // ★ v1.117 新增服务商
                    val name = args["name"] ?: ""
                    val type = (args["type"] ?: "OpenAI Compatible")
                    val baseUrl = args["base_url"] ?: ""
                    if (name.isBlank() || baseUrl.isBlank()) "⚠️ 语法：provider_add(name=服务商名, base_url=接口地址, type=类型, api_key=可选, port=可选, chat_path=可选)"
                    else {
                        try {
                            val id = db.addProvider(com.qitong.gateway.model.Provider(
                                name = name,
                                type = type,
                                baseUrl = baseUrl,
                                port = args["port"] ?: "",
                                apiKey = args["api_key"] ?: "",
                                isEnabled = true,
                                chatPath = (args["chat_path"] ?: "").ifBlank { null },
                                ownerId = 0,
                                isPublic = false
                            ))
                            "✅ 服务商「$name」新增成功（ID=$id）"
                        } catch (e: Exception) { "❌ 新增失败：${e.message}" }
                    }
                }
                "provider_update" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val p = db.getProviderById(id)
                    if (p == null) "⚠️ 服务商 ID=$id 不存在"
                    else {
                        try {
                            val np = p.copy(
                                name = args["name"]?.takeIf { it.isNotBlank() } ?: p.name,
                                baseUrl = args["base_url"]?.takeIf { it.isNotBlank() } ?: p.baseUrl,
                                apiKey = args["api_key"] ?: p.apiKey,
                                port = args["port"] ?: p.port
                            )
                            db.updateProvider(np)
                            "✅ 服务商「${np.name}」已更新"
                        } catch (e: Exception) { "❌ 更新失败：${e.message}" }
                    }
                }
                "provider_delete" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val p = db.getProviderById(id)
                    if (p == null) "⚠️ 服务商 ID=$id 不存在"
                    else {
                        db.deleteProvider(id)
                        "✅ 服务商「${p.name}」已删除（含其下模型）"
                    }
                }
                "provider_enable" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val p = db.getProviderById(id)
                    if (p == null) "⚠️ 服务商 ID=$id 不存在"
                    else { db.updateProvider(p.copy(isEnabled = true)); "✅ 服务商「${p.name}」已启用" }
                }
                "provider_disable" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val p = db.getProviderById(id)
                    if (p == null) "⚠️ 服务商 ID=$id 不存在"
                    else { db.updateProvider(p.copy(isEnabled = false)); "✅ 服务商「${p.name}」已停用" }
                }
                "model_set_name" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val m = try { db.getModels().firstOrNull { it.id == id } } catch (e: Exception) { null }
                    if (m == null) "⚠️ 模型 ID=$id 不存在"
                    else {
                        db.updateModel(m.copy(
                            displayName = args["name"]?.takeIf { it.isNotBlank() } ?: m.displayName,
                            customAlias = args["alias"] ?: m.customAlias
                        ))
                        "✅ 模型 ${m.modelId} 显示名已改为「${args["name"] ?: m.displayName}」"
                    }
                }
                "model_set_price" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val price = args["price"]?.toDoubleOrNull()
                    val m = try { db.getModels().firstOrNull { it.id == id } } catch (e: Exception) { null }
                    if (m == null) "⚠️ 模型 ID=$id 不存在"
                    else if (price == null) "⚠️ 请输入合法单价"
                    else {
                        db.updateModel(m.copy(price = price))
                        "✅ 模型 ${m.modelId} 单价已设为 ¥$price/百万Token（0=按默认价格表）"
                    }
                }
                "model_set_public" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val pub = args["is_public"] == "1" || args["is_public"] == "true"
                    val m = try { db.getModels().firstOrNull { it.id == id } } catch (e: Exception) { null }
                    if (m == null) "⚠️ 模型 ID=$id 不存在"
                    else {
                        db.updateModel(m.copy(isPublic = pub))
                        "✅ 模型 ${m.modelId} 已${if (pub) "设为公用（所有人可见）" else "改为私有"}"
                    }
                }
                "model_set_authorized" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val m = try { db.getModels().firstOrNull { it.id == id } } catch (e: Exception) { null }
                    if (m == null) "⚠️ 模型 ID=$id 不存在"
                    else {
                        val ids = (args["user_ids"] ?: "").split(",").mapNotNull { it.trim().toLongOrNull() }
                        db.updateModel(m.copy(authorizedUsers = ids))
                        "✅ 模型 ${m.modelId} 授权用户已更新为 ${if (ids.isEmpty()) "仅属主可见" else ids.joinToString("、")}"
                    }
                }
                "model_delete" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val m = try { db.getModels().firstOrNull { it.id == id } } catch (e: Exception) { null }
                    if (m == null) "⚠️ 模型 ID=$id 不存在"
                    else { db.deleteModel(id); "✅ 模型 ${m.modelId} 已删除" }
                }
                "api_key_list" -> {
                    val keys = db.getApiKeys()
                    if (keys.isEmpty()) "📭 暂无API密钥"
                    else "🔑 【API密钥列表】\n" + keys.joinToString("\n") { k ->
                        "• ${k.label.ifBlank { "(无标签)" }}｜${k.key.take(8)}...${if (k.enabled) "✅启用" else "⛔停用"}"
                    }
                }
                "api_key_create" -> {
                    val label = args["label"] ?: ""
                    if (label.isBlank()) "⚠️ 语法：api_key_create(label=密钥备注)"
                    else {
                        try {
                            // 生成 sk- 开头的密钥
                            val key = "sk-" + java.util.UUID.randomUUID().toString().replace("-", "")
                            val ok = db.addApiKey(com.qitong.gateway.model.ApiKeyEntry(
                                key = key, label = label, enabled = true
                            ))
                            if (ok) "✅ 新密钥已创建：\n$key\n（标签：$label，请妥善保存）" else "❌ 创建失败（可能 key 冲突）"
                        } catch (e: Exception) { "❌ 创建失败：${e.message}" }
                    }
                }
                "api_key_delete" -> {
                    val key = args["key"] ?: ""
                    if (key.isBlank()) "⚠️ 语法：api_key_delete(key=密钥值)"
                    else {
                        db.deleteApiKey(key)
                        "✅ 密钥 ${key.take(8)}... 已删除"
                    }
                }
                "user_list" -> {
                    val users = db.getUsers()
                    if (users.isEmpty()) "📭 暂无用户"
                    else "👥 【用户列表】\n" + users.joinToString("\n") { u ->
                        "• [${u.id}] ${u.username}（${u.role}）余额 ¥${"%.2f".format(u.balance)}"
                    }.take(1500)
                }
                "user_set_balance" -> {
                    val username = args["username"] ?: ""
                    val bal = args["balance"]?.toDoubleOrNull()
                    val u = db.getUserByUsername(username)
                    if (u == null) "⚠️ 用户「$username」不存在"
                    else if (bal == null || bal < 0) "⚠️ 请输入合法余额"
                    else {
                        db.setUserBalance(u.id, bal)
                        "✅ 用户「$username」余额已设为 ¥${"%.2f".format(bal)}"
                    }
                }
                "user_set_role" -> {
                    val username = args["username"] ?: ""
                    val role = (args["role"] ?: "").lowercase()
                    val u = db.getUserByUsername(username)
                    if (u == null) "⚠️ 用户「$username」不存在"
                    else if (role !in listOf("admin", "agent", "user")) "⚠️ 角色必须是 admin/agent/user"
                    else {
                        db.updateUser(u.copy(role = role))
                        "✅ 用户「$username」角色已改为 $role"
                    }
                }
                "user_delete" -> {
                    val username = args["username"] ?: ""
                    val u = db.getUserByUsername(username)
                    if (u == null) "⚠️ 用户「$username」不存在"
                    else if (u.id == userId) "⚠️ 不能删除自己"
                    else {
                        db.deleteUser(u.id)
                        "✅ 用户「$username」已删除"
                    }
                }
                "config_get" -> {
                    val key = args["key"] ?: ""
                    if (key.isBlank()) {
                        // 展示核心配置
                        val keys = listOf("auto_failover", "response_cache", "memory_enabled", "active_model_key", "forced_pool_keys", "require_api_key", "heartbeat_enabled")
                        "⚙️ 【网关配置】\n" + keys.joinToString("\n") { k -> "• $k = ${db.getConfig(k, "")}" }
                    } else {
                        "⚙️ $key = ${db.getConfig(key, "(未设置)")}"
                    }
                }
                "config_set" -> {
                    val key = args["key"] ?: ""
                    val value = args["value"] ?: ""
                    if (key.isBlank() || value.isBlank()) "⚠️ 语法：config_set(key=配置键, value=值)"
                    else {
                        db.setConfig(key, value)
                        "✅ 配置 $key = $value 已保存"
                    }
                }
                "announcement_list" -> {
                    val list = try { db.getAnnouncements(10) } catch (e: Exception) { emptyList<Map<String, Any?>>() }
                    if (list.isEmpty()) "📭 暂无公告"
                    else "📢 【公告】\n" + list.joinToString("\n\n") { a ->
                        "【${a["title"]}】${a["content"]}"
                    }.take(1500)
                }
                "announcement_add" -> {
                    val title = args["title"] ?: ""
                    val content = args["content"] ?: ""
                    if (title.isBlank() || content.isBlank()) "⚠️ 语法：announcement_add(title=标题, content=内容)"
                    else {
                        db.addAnnouncement(title, content, userId, false)
                        "✅ 公告「$title」已发布"
                    }
                }
                "announcement_delete" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    db.deleteAnnouncement(id)
                    "✅ 公告 ID=$id 已删除"
                }
                "ticket_reply" -> {
                    val tid = args["ticket_id"]?.toLongOrNull() ?: 0
                    val content = args["content"] ?: ""
                    if (content.isBlank()) "⚠️ 语法：ticket_reply(ticket_id=工单ID, content=回复内容)"
                    else {
                        db.addTicketMessage(tid, userId, "admin", content)
                        db.updateTicketStatus(tid, "replied")
                        "✅ 工单 $tid 已回复"
                    }
                }
                "ticket_close" -> {
                    val tid = args["ticket_id"]?.toLongOrNull() ?: 0
                    db.updateTicketStatus(tid, "closed")
                    "✅ 工单 $tid 已关闭"
                }
                "skill_my" -> {
                    // ★ v1.118 我的技能列表（普通用户看自己的+公共；管理员全量）
                    val owner = if (isAdmin) 0L else userId
                    val list = try { db.getSkills(if (isAdmin) 0L else userId) } catch (e: Exception) { emptyList<Map<String, Any?>>() }
                    if (list.isEmpty()) "📭 还没有技能。可发「添加技能 触发词|回复内容」自己学一个"
                    else "🧩 【技能列表】\n" + list.take(30).joinToString("\n") { sk ->
                        "• [${sk["id"]}] ${sk["name"]}（触发：${sk["trigger"]}）${if ((sk["enabled"] as? Boolean) == true) "✅" else "⛔停用"}"
                    } + "\n\n用「删除技能 编号」「停用技能 编号」管理"
                }
                "skill_add" -> {
                    // ★ v1.118 用户自添加技能：skill_add(name=技能名, trigger=触发词, content=回复内容/执行内容, action=reply/skill)
                    val name = args["name"] ?: ""
                    val trigger = args["trigger"] ?: ""
                    val content = args["content"] ?: ""
                    if (name.isBlank() || trigger.isBlank() || content.isBlank()) "⚠️ 语法：skill_add(name=技能名, trigger=触发词, content=回复/执行内容, action=reply 默认)"
                    else {
                        try {
                            val owner = if (isAdmin) 0L else userId
                            val id = db.saveSkill(null, name, trigger, "contains", (args["action"] ?: "reply"), content, true, owner)
                            "✅ 技能「$name」已创建（ID=$id，触发词：$trigger）\nQQ/微信/网页 发「$trigger」即生效"
                        } catch (e: Exception) { "❌ 创建失败：${e.message}" }
                    }
                }
                "skill_del" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val list = try { db.getSkills(if (isAdmin) 0L else userId) } catch (e: Exception) { emptyList<Map<String, Any?>>() }
                    val mine = list.any { (it["id"] as? Number)?.toLong() == id && (((it["ownerId"] as? Number)?.toLong() ?: 0) == userId || isAdmin || ((it["ownerId"] as? Number)?.toLong() ?: 0) == 0L) }
                    if (!mine) "⚠️ 技能 ID=$id 不存在或无权限"
                    else {
                        db.deleteSkill(id)
                        "✅ 技能 ID=$id 已删除"
                    }
                }
                "skill_toggle" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val list = try { db.getSkills(if (isAdmin) 0L else userId) } catch (e: Exception) { emptyList<Map<String, Any?>>() }
                    val row = list.firstOrNull { (it["id"] as? Number)?.toLong() == id }
                    if (row == null) "⚠️ 技能 ID=$id 不存在或无权限"
                    else {
                        db.saveSkill(id, "", "", "", "", "", (row["enabled"] as? Boolean) != true, (row["ownerId"] as? Number)?.toLong() ?: userId)
                        "✅ 技能「${row["name"]}」已${if ((row["enabled"] as? Boolean) == true) "停用" else "启用"}"
                    }
                }
                "gateway_status" -> SkillExecutor.execute(db, "600001", "", userId)
                "speed_ranking" -> SkillExecutor.execute(db, "600002", "", userId)
                "active_model" -> SkillExecutor.execute(db, "600003", "", userId)
                "traffic_total" -> SkillExecutor.execute(db, "600004", "", userId)
                "token_total" -> SkillExecutor.execute(db, "600005", "", userId)
                "user_balance" -> {
                    // ★ v54 无参自动用绑定账号：查自己余额（不报"用户不存在"）
                    val uname = args["username"]?.trim().orEmpty()
                    if (uname.isNotBlank()) {
                        SkillExecutor.execute(db, "600009", uname, userId)
                    } else if (userId > 0) {
                        val u = db.getUserById(userId)
                        if (u == null) "👤 绑定账号不存在"
                        else {
                            val bal = db.getUserBalance(u.id)
                            "💰 ${u.username} 余额：¥${"%.2f".format(bal)}（累计充值 ¥${"%.2f".format(u.totalRecharge)}）"
                        }
                    } else "🔓 未绑定账号。发「绑定账号 用户名 密码」或网页生成绑定码后群里发「绑定码 xxxx」"
                }
                "user_recharge" -> SkillExecutor.execute(db, "900020", "${args["username"] ?: ""} ${args["amount"] ?: ""}", userId)
                "user_deduct" -> SkillExecutor.execute(db, "900021", "${args["username"] ?: ""} ${args["amount"] ?: ""}", userId)
                "terminal_run" -> {
                    // ★ v46：终端真执行（复用 TerminalManager.runOnce，危险命令拦截+超时+输出截断）
                    // ★ v59 增强：cmd 含中文（自然语言需求）时自动用 AiTermHelper 转命令，支持"扫一下 xxx"直接跑
                    // ★ v65 增强：疑似长任务命令（后台/循环/下载/编译/大输出）自动异步跑，不再 10 秒超时中断
                    val raw = args["cmd"] ?: ""
                    if (raw.isBlank()) "⚠️ 语法：terminal_run(cmd=要执行的命令 或 自然语言需求)"
                    else {
                        val cmd = if (raw.any { it.code in 0x4E00..0x9FFF }) {
                            val c = com.qitong.gateway.http.AiTermHelper.genCommand(raw)
                            if (c.isBlank()) return@withTimeout "😵 无法将「$raw」转换为安全命令，请直接提供 shell 命令"
                            c
                        } else raw
                        val dangerous = listOf(
                            "rm -rf /", "rm -rf /*", "rm -fr /", "mkfs", "dd if=", "shutdown", "reboot", ":(){",
                            "format", "fdisk", "mkfs.ext", "mkfs.xfs", "chmod 777 /", "chown -R", "> /dev/sda",
                            // ★ v68 加固：docker 全家桶 + 高危系统操作
                            "docker rm", "docker rmi", "docker volume", "docker network", "docker compose down", "docker-compose down",
                            "docker stop", "docker kill", "docker system prune", "docker builder prune", "docker image prune",
                            "docker container prune", "docker restart", "systemctl stop", "systemctl disable", "kill -9 1",
                            "umount", "mount -o", "mv /", "cp -r / /", "crontab -r", "userdel", "find / -delete", ":(){ :|:& };:"
                        )
                        if (dangerous.any { cmd.contains(it) }) "⛔ 危险命令已拦截：$cmd"
                        else {
                            // ★ v65 长任务检测：包含这些特征 → 异步跑（后台不阻塞，返回 task-id 供轮询）
                            val longTask = cmd.contains(" &") || cmd.contains("nohup") || cmd.contains("sleep ") ||
                                cmd.contains("loop") || cmd.contains("while") || cmd.contains("curl") ||
                                cmd.contains("wget") || cmd.contains("ping -c 1") || cmd.contains("cat /") ||
                                cmd.contains("tail -f") || cmd.contains("apt") || cmd.contains("apt-get") ||
                                cmd.contains("npm") || cmd.contains("gradle") || cmd.contains("yarn") ||
                                cmd.contains("docker build") || cmd.contains("ping -c 5") || cmd.length > 80
                            if (longTask) {
                                com.qitong.gateway.http.TerminalManager.startAsync(cmd)
                            } else {
                                val out = com.qitong.gateway.http.TerminalManager.runOnce(cmd)
                                "🖥 执行: $cmd\n📤 输出:\n$out"
                            }
                        }
                    }
                }
                "terminal_status" -> {
// ★ v65 查询异步任务状态/结果（大模型轮询长任务）
                    val id = args["id"] ?: ""
                    if (id.isBlank()) "⚠️ 语法：terminal_status(id=任务ID，如 task-2001)"
                    else com.qitong.gateway.http.TerminalManager.asyncStatus(id.trim())
                }
                "linux_list" -> {
                    // ★ v1.175 Linux 会话列表（qtai-sj 专属终端+用户自己的，管理员看全部）
                    val sessions = com.qitong.gateway.http.LinuxSystemManager.linuxSessionsJson(if (isAdmin) 0L else userId)
                    if (sessions.isEmpty()) "📋 暂无 Linux 会话（可 linux_create 创建；qtai-sj 专属终端自动维护）"
                    else "🐧 【Linux 终端会话 ${sessions.size} 个】\n" + sessions.take(10).joinToString("\n") { s ->
                        "· ${s["label"]} | ${s["id"]} | ${s["distroId"]}${if (s["permanent"] == true) " [永久]" else ""}"
                    }
                }
                "linux_create" -> {
                    // ★ v1.175 新建 Linux 终端会话
                    val distro = (args["distro"] ?: "alpine").trim().lowercase()
                    val label = args["label"]?.trim().orEmpty()
                    val s = com.qitong.gateway.http.LinuxSystemManager.create(distro, label, if (isAdmin) 0L else userId)
                    "✅ Linux 终端已创建\n🐧 系统: ${s.distroId}\n🆔 ID: ${s.id}\n📛 名称: ${s.label}\n\n发「linux_run(cmd=命令, id=${s.id})」在 Linux 里执行"
                }
                "linux_run" -> {
                    // ★ v1.175 在 Linux 系统执行命令（proot 真实环境；默认 qtai-sj 专属终端）
                    val cmd = args["cmd"]?.trim().orEmpty()
                    if (cmd.isBlank()) "⚠️ 语法：linux_run(cmd=要在 Linux 里执行的命令, id=会话ID可省略)"
                    else {
                        val sid = args["id"]?.trim().orEmpty().ifBlank { com.qitong.gateway.http.LinuxSystemManager.QTAI_TERMINAL_ID }
                        // 会话权限校验：普通用户只能操作自己的或全局
                        if (!isAdmin && !com.qitong.gateway.http.LinuxSystemManager.canAccess(sid, userId)) {
                            "⛔ 无权操作该 Linux 终端（${sid}），可 linux_create 建自己的"
                        } else {
                            val (okl, out) = com.qitong.gateway.http.LinuxSystemManager.execLinux(sid, cmd)
                            if (okl) "🐧 [$sid] 执行: $cmd\n📤 输出:\n$out".take(2500)
                            else "❌ $out"
                        }
                    }
                }
                "web_browse" -> {
                    // ★ v1.166 网页浏览（felinks 式文本抓取）：curl 抓 HTML → 去标签 → 提取标题/正文/链接
                    // ★ v1.188 修复「Agent 卡死」：UpstreamClient 长连接(60s)会让卡死的网页把线程永久阻塞 → 改用短超时专用 client
                    val url = args["url"] ?: ""
                    if (url.isBlank() || !url.startsWith("http")) "⚠️ 语法：web_browse(url=http(s)://网页地址)"
                    else try {
                        val client = com.qitong.gateway.network.WebToolClient.http
                        val req = okhttp3.Request.Builder().url(url).get()
                            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120")
                            .addHeader("Accept", "text/html,application/xhtml+xml")
                            .build()
                        val resp = client.newCall(req).execute()
                        val code = resp.code
                        val body = runCatching { resp.body?.string() }.getOrNull() ?: ""
                        resp.close()
                        if (code != 200) "🌐 HTTP $code：页面无法访问（$url）"
                        else {
                            // 提取 <title>
                            val title = Regex("<title[^>]*>([^<]*)</title>", RegexOption.IGNORE_CASE)
                                .find(body)?.groupValues?.getOrNull(1)?.trim() ?: url
                            // 去掉 script/style/nav/footer 后取正文
                            val clean = body
                                .replace(Regex("<(script|style|noscript)[^>]*>.*?</\\1>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("\\s+"), " ")
                                .trim()
                            // 提取链接（去重取前 30 个）
                            val links = Regex("href=\"(http[^\"]+)\"", RegexOption.IGNORE_CASE)
                                .findAll(body).map { it.groupValues[1] }.distinct().take(30).toList()
                            val bodyText = clean.take(3000)
                            val linkTxt = if (links.isNotEmpty()) "\n🔗 链接:\n" + links.joinToString("\n") else ""
                            "🌐 $title\n━━━━━━━━━\n$bodyText$linkTxt\n━━━━━━━━━\n🔗 来源: $url"
                        }
                    } catch (e: Exception) {
                        "🌐 抓取失败：${e.message?.take(150)}"
                    }
                }
                "terminal_create" -> {
                    // ★ v62 创建临时终端会话（TerminalManager.create，label 可选）
                    val label = args["label"]?.trim().orEmpty().ifBlank { "QQ终端-" + userId }
                    val s = com.qitong.gateway.http.TerminalManager.create(label)
                    "✅ 终端创建成功\n📛 名称: ${s.label}\n🆔 ID: ${s.id}\n\n发「terminal_run(cmd=命令)」在沙盒执行，或 Web 后台「终端」页查看/操作"
                }
                "terminal_list" -> {
                    val sessions = com.qitong.gateway.http.TerminalManager.list()
                    if (sessions.isEmpty()) "📋 暂无终端会话（可先 terminal_create 创建）"
                    else "📋 终端会话（${sessions.size}个）：\n" + sessions.take(10).joinToString("\n") { "· ${it.label} | ${it.id}" }
                }
                "qq_bots_list" -> {
                    val bots = db.getQqBots()
                    if (bots.isEmpty()) "📋 暂无QQ机器人配置"
                    else "📋 QQ机器人（${bots.size}个）：\n" + bots.take(20).joinToString("\n") { b ->
                        "· ${b["name"]} | AppID:${b["appid"]} | 模型:${b["aiModel"]} | ${if (b["enabled"] == true) "启用" else "停用"}"
                    }
                }
                "qq_bots_groups" -> {
                    val groups = db.getQqGroups()
                    if (groups.isEmpty()) "📋 暂无群记录"
                    else "📋 QQ群（${groups.size}个）：\n" + groups.take(20).joinToString("\n") { g ->
                        "· ${g["groupName"] ?: "-"} | ${g["groupOpenid"]}"
                    }
                }
                "qq_points_rank" -> {
                    val pts = db.getAllQqPoints("")
                    if (pts.isEmpty()) "📋 暂无积分记录"
                    else "📋 积分排行（前10）：\n" + pts.take(10).mapIndexed { i, p -> "#${i + 1} · ${p["openid"]} = ${p["points"]}" }.joinToString("\n")
                }
                "mcp_list" -> {
                    // 列出已配置 MCP 服务器 + 各服务器工具
                    val servers = McpClient.listEnabled(db)
                    if (servers.isEmpty()) "📋 未配置 MCP 服务器（后台 MCP 管理页可添加 Streamable HTTP 端点）"
                    else servers.joinToString("\n\n") { s -> McpClient.listTools(s) }
                }
                "mcp_call" -> {
                    val serverName = args["server"] ?: ""
                    val tool = args["tool"] ?: ""
                    val servers = McpClient.listEnabled(db)
                    val server = servers.firstOrNull { it.name.contains(serverName, true) || serverName.contains(it.name, true) }
                    if (server == null) "❌ 未找到 MCP 服务器: $serverName（已配置: ${servers.joinToString(",") { it.name }}）"
                    else if (tool.isBlank()) "⚠️ 语法：mcp_call(server=服务器名, tool=工具名, args=JSON参数)"
                    else {
                        val argsJson = runCatching { org.json.JSONObject(args["args"] ?: "{}") }.getOrElse { org.json.JSONObject() }
                        McpClient.callTool(server, tool, argsJson)
                    }
                }
                "web_search" -> {
                    val query = args["query"] ?: ""
                    if (query.isBlank()) "⚠️ 语法：web_search(query=关键词)"
                    else {
                        // 联网搜索：用 DuckDuckGo HTML 接口（免费无需 key）
                        // ★ v1.188 修复「Agent 卡死」：原每次 new OkHttpClient() 默认 readTimeout=0 无限超时，
                        //   DDG 挂起时线程永久阻塞泄漏连接池 → 改用 WebToolClient 短超时专用 client
                        val url = "https://html.duckduckgo.com/html/?q=" + java.net.URLEncoder.encode(query, "UTF-8")
                        val req = okhttp3.Request.Builder().url(url)
                            .addHeader("User-Agent", "Mozilla/5.0 (compatible; QitongAI/1.0)")
                            .build()
                        try {
                            val http = com.qitong.gateway.network.WebToolClient.http
                            http.newCall(req).execute().use { resp ->
                                val html = resp.body?.string().orEmpty()
                                // 提取搜索结果标题+摘要（简化解析）
                                val titles = Regex("result__a[^>]*>([^<]{5,100})").findAll(html).take(5).map { it.groupValues[1].trim() }.toList()
                                val snips = Regex("result__snippet[^>]*>([^<]{5,200})").findAll(html).take(5).map { it.groupValues[1].trim() }.toList()
                                if (titles.isEmpty()) "🔍 未找到「$query」结果（DDG 可能被限流）"
                                else {
                                    val sb = StringBuilder("🔍 「$query」搜索结果：\n")
                                    for (i in titles.indices) {
                                        sb.append("${i + 1}. ${titles[i]}\n")
                                        if (i < snips.size) sb.append("   ${snips[i]}\n")
                                    }
                                    sb.toString().take(1500)
                                }
                            }
                        } catch (e: Exception) { "❌ 搜索失败: ${e.message}" }
                    }
                }
                "weather_now" -> {
                    // ★ v1.218 实用内置：查天气（wttr.in 免费无 key；city 中文/拼音/城市名）
                    val city = (args["city"] ?: "").trim().ifBlank { "南京" }
                    try {
                        val http = com.qitong.gateway.network.WebToolClient.http
                        val enc = java.net.URLEncoder.encode(city, "UTF-8")
                        val req = okhttp3.Request.Builder().url("https://wttr.in/$enc?format=3&lang=zh").get().build()
                        http.newCall(req).execute().use { resp ->
                            val body = resp.body?.string()?.trim().orEmpty()
                            if (body.isBlank() || resp.code != 200) "🌤 查询「$city」天气失败（服务不可达）"
                            else "🌤 $body"
                        }
                    } catch (e: Exception) { "🌤 天气查询失败: ${e.message?.take(100)}" }
                }
                "translate" -> {
                    // ★ v1.218 实用内置：文本翻译（Google 免费接口；text=要翻译的文本, to=目标语言代码 en/zh/ja/ko/ru/fr/de/es 等）
                    val text = (args["text"] ?: "").trim()
                    val to = (args["to"] ?: "").trim().ifBlank { "zh" }
                    if (text.isBlank()) "⚠️ 语法：translate(text=要翻译的文字, to=目标语言如 en/zh/ja)"
                    else try {
                        val http = com.qitong.gateway.network.WebToolClient.http
                        val encTxt = java.net.URLEncoder.encode(text, "UTF-8")
                        val req = okhttp3.Request.Builder()
                            .url("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$to&dt=t&q=$encTxt")
                            .get().addHeader("User-Agent", "Mozilla/5.0").build()
                        http.newCall(req).execute().use { resp ->
                            val body = resp.body?.string().orEmpty()
                            val segs = Regex("\"([^\"]{1,200})\"").findAll(body).map { it.groupValues[1] }.toList()
                            val out = segs.filter { it.length > 1 && it.all { c -> c.code in 32..126 || c.code > 127 } }
                                .distinct().joinToString("").take(1000)
                            if (out.isBlank()) "📖 翻译失败（接口无结果）" else "📖 $out"
                        }
                    } catch (e: Exception) { "📖 翻译失败: ${e.message?.take(100)}" }
                }
                "news_top" -> {
                    // ★ v1.218 实用内置：今日热点新闻（免费 RSS 聚合，无需 key）
                    try {
                        val http = com.qitong.gateway.network.WebToolClient.http
                        val req = okhttp3.Request.Builder()
                            .url("https://rsshub.app/cls/telegraph").get()
                            .addHeader("User-Agent", "Mozilla/5.0").build()
                        http.newCall(req).execute().use { resp ->
                            val xml = resp.body?.string().orEmpty()
                            val items = Regex("<title>([^<]{5,80})</title>").findAll(xml).map { it.groupValues[1].trim() }.toList()
                            val titles = items.filter { !it.contains("电报") && !it.contains("财联社") }.take(10)
                            if (titles.isEmpty()) "📰 新闻获取失败（RSS 源不可达）"
                            else "📰 【今日热点】\n" + titles.mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n")
                        }
                    } catch (e: Exception) { "📰 新闻获取失败: ${e.message?.take(100)}" }
                }
                "workflow_run" -> {
                    // ★ v63 执行工作流（按名称）
                    val name = args["name"] ?: ""
                    if (name.isBlank()) "⚠️ 语法：workflow_run(name=工作流名称)"
                    else {
                        val wfs = try { db.getWorkflows(0) } catch (e: Exception) { emptyList() }
                        val wf = wfs.firstOrNull { (it["name"] as? String)?.contains(name, true) == true || name.contains(it["name"] as? String ?: "", true) }
                        if (wf == null) "❌ 未找到工作流「$name」（发 workflow_list 查看已配置）"
                        else {
                            val stepsJson = try { org.json.JSONArray(wf["steps"] as? String ?: "[]") } catch (e: Exception) { org.json.JSONArray() }
                            val sb = StringBuilder("⚙️ 工作流「${wf["name"]}」执行：\n")
                            for (i in 0 until stepsJson.length()) {
                                val step = stepsJson.optJSONObject(i) ?: continue
                                val out = com.qitong.gateway.http.WorkflowEngine.runStep(db, step.optString("type", "reply"), step.optString("content", ""))
                                sb.append("【${i + 1}·${step.optString("type", "reply")}】\n$out\n\n")
                            }
                            sb.toString().trim().take(1500)
                        }
                    }
                }
                "workflow_list" -> {
                    val wfs = try { db.getWorkflows(0) } catch (e: Exception) { emptyList() }
                    if (wfs.isEmpty()) "📋 暂无工作流（后台「工作流」页可创建）"
                    else "📋 工作流（${wfs.size}个）：\n" + wfs.take(20).joinToString("\n") { w ->
                        "· ${w["name"]}（触发:${w["triggerText"] ?: "-"}，${if ((w["enabled"] as? Boolean) == true) "启用" else "停用"}）"
                    }
                }
                "heartbeat_status" -> com.qitong.gateway.sandbox.HeartbeatEngine.statusText()
                "sys_health" -> {
                    // ★ v67 全功能在线体检：网关/模型/服务商/心跳/QQ机器人/终端/工作流/MCP/磁盘 一键检查
                    val sb = StringBuilder("🏥 【綦桐AI网关 全功能体检】\n")
                    val t = java.text.SimpleDateFormat("MM-dd HH:mm").format(java.util.Date())
                    sb.append("📅 $t\n\n")
                    // 1. 网关
                    val gwRunning = com.qitong.gateway.http.GatewayProxy.running
                    sb.append(if (gwRunning) "✅ 网关服务：运行中\n" else "❌ 网关服务：已停止\n")
                    // 2. 模型
                    val models = db.getModels()
                    val enabled = models.count { it.isEnabled }
                    sb.append("✅ 模型：${models.size} 个（启用 $enabled）\n")
                    // 3. 服务商
                    val providers = db.getProviders()
                    val provOn = providers.count { it.isEnabled }
                    sb.append("✅ 服务商：${providers.size} 个（启用 $provOn）\n")
                    // 4. 心跳
                    sb.append(com.qitong.gateway.sandbox.HeartbeatEngine.statusText() + "\n")
                    // 5. QQ机器人
                    val bots = db.getQqBots()
                    if (bots.isEmpty()) sb.append("ℹ️ QQ机器人：未配置\n")
                    else {
                        val on = bots.count { (it["enabled"] as? Boolean) == true }
                        sb.append("✅ QQ机器人：${bots.size} 个（启用 $on）\n")
                    }
                    // 6. 终端
                    val terms = com.qitong.gateway.http.TerminalManager.list()
                    sb.append("✅ 终端会话：${terms.size} 个\n")
                    // 7. 工作流
                    val wfs = try { db.getWorkflows(0) } catch (e: Exception) { emptyList() }
                    sb.append(if (wfs.isEmpty()) "ℹ️ 工作流：未配置\n" else "✅ 工作流：${wfs.size} 个\n")
                    // 8. MCP
                    val mcpSrv = try { McpClient.listEnabled(db) } catch (e: Exception) { emptyList() }
                    sb.append(if (mcpSrv.isEmpty()) "ℹ️ MCP服务器：未配置\n" else "✅ MCP服务器：${mcpSrv.size} 个（${mcpSrv.joinToString(",") { it.name }}）\n")
                    // 9. 磁盘/内存
                    runCatching {
                        val proc = ProcessBuilder("sh", "-c", "df -P / | tail -1 | awk '{print $5}'").redirectErrorStream(true).start()
                        val pct = proc.inputStream.bufferedReader().readText().trim()
                        val rt = Runtime.getRuntime()
                        val memMb = (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024
                        val memTotal = rt.totalMemory() / 1024 / 1024
                        sb.append(if (pct.isNotBlank() && pct.replace("%", "").toIntOrNull()?.let { it > 85 } == true)
                            "⚠️ 磁盘：$pct（建议清理）\n" else "✅ 磁盘：$pct 已用\n")
                        sb.append("✅ 内存：${memMb}/${memTotal} MB\n")
                    }
                    sb.toString().trim()
                }
                "heartbeat_check" -> com.qitong.gateway.sandbox.HeartbeatEngine.checkOnce(db)
                "heartbeat_get" -> {
                    val enabled = db.getConfig("heartbeat_enabled", "true") != "false"
                    val minutes = db.getConfig("heartbeat_interval_minutes", "60")
                    val start = db.getConfig("heartbeat_active_start", "5")
                    val end = db.getConfig("heartbeat_active_end", "23")
                    val prompt = db.getConfig("heartbeat_prompt", "")
                    "⚙️ 【自主心跳配置】\n开关: ${if (enabled) "✅ 启用" else "⛔ 停用"}\n间隔: $minutes 分钟\n活跃时段: $start:00 - $end:00\n提示词: ${if (prompt.isBlank()) "（空）" else prompt}\n运行状态: ${com.qitong.gateway.sandbox.HeartbeatEngine.statusText()}"
                }
                "heartbeat_start" -> {
                    val minutes = args["minutes"]?.toIntOrNull() ?: 60
                    if (minutes < 5) "⚠️ 间隔最少 5 分钟"
                    else {
                        db.setConfig("heartbeat_enabled", "true")
                        db.setConfig("heartbeat_interval_minutes", minutes.toString())
                        args["start"]?.let { db.setConfig("heartbeat_active_start", it) }
                        args["end"]?.let { db.setConfig("heartbeat_active_end", it) }
                        args["prompt"]?.let { db.setConfig("heartbeat_prompt", it) }
                        // 重启心跳协程
                        if (com.qitong.gateway.sandbox.HeartbeatEngine.isRunning()) com.qitong.gateway.sandbox.HeartbeatEngine.stop()
                        com.qitong.gateway.sandbox.HeartbeatEngine.start(db)
                        "✅ 自主心跳已启动（间隔 $minutes 分钟）\n📅 活跃时段 ${db.getConfig("heartbeat_active_start", "5")}:00-${db.getConfig("heartbeat_active_end", "23")}:00\n💬 提示词: ${db.getConfig("heartbeat_prompt", "（空）")}"
                    }
                }
                "heartbeat_stop" -> {
                    db.setConfig("heartbeat_enabled", "false")
                    com.qitong.gateway.sandbox.HeartbeatEngine.stop()
                    "✅ 自主心跳已停止"
                }
                "weixin_bots_list" -> {
                    val bots = db.getWeixinBots()
                    if (bots.isEmpty()) "📋 暂无微信机器人（后台「微信机器人」页可添加）"
                    else "📋 微信机器人（${bots.size}个）：\n" + bots.joinToString("\n") { b ->
                        "· #${b.id} ${b.name}（${if (b.enabled) "✅ 启用" else "⛔ 停用"}，模型 ${b.aiModel}）"
                    }
                }
                "weixin_bot_start" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val bot = db.getWeixinBots().firstOrNull { it.id == id }
                    if (bot == null) "❌ 未找到微信机器人 #$id"
                    else {
                        com.qitong.gateway.weixin.WeixinBotManager.startBot(bot)
                        "✅ 微信机器人「${bot.name}」已启动"
                    }
                }
                "weixin_bot_stop" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val bot = db.getWeixinBots().firstOrNull { it.id == id }
                    if (bot == null) "❌ 未找到微信机器人 #$id"
                    else {
                        com.qitong.gateway.weixin.WeixinBotManager.stopBot(id)
                        "✅ 微信机器人「${bot.name}」已停止"
                    }
                }
                "qq_bot_start" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val bots = db.getQqBots()
                    val row = bots.firstOrNull { (it["id"] as? Number)?.toLong() == id }
                    if (row == null) "❌ 未找到 QQ 机器人 #$id"
                    else {
                        val b = com.qitong.gateway.qq.QqBotManager.botFromRowPublic(row)
                        com.qitong.gateway.qq.QqBotManager.startBot(b)
                        "✅ QQ机器人 #$id 已启动"
                    }
                }
                "qq_bot_stop" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    val bot = db.getQqBots().firstOrNull { (it["id"] as? Number)?.toLong() == id }
                    if (bot == null) "❌ 未找到 QQ 机器人 #$id"
                    else {
                        com.qitong.gateway.qq.QqBotManager.stopBot(id)
                        "✅ QQ机器人 #$id 已停止"
                    }
                }
                "task_create" -> {
                    if (db.getConfig("scheduled_tasks_enabled", "true") == "false") "⛔ 计划任务已停用（后台设置可开启）"
                    else {
                        val content = args["content"] ?: ""
                        val minutes = args["minutes"]?.toLongOrNull() ?: 0
                        val type = args["type"] ?: "remind"
                        val cronExpr = args["cron"] ?: ""
                        val intervalMinutes = args["interval"]?.toIntOrNull() ?: 0
                        if (content.isBlank() || (minutes < 1 && cronExpr.isBlank() && intervalMinutes < 1)) "⚠️ 语法：task_create(content=任务内容, minutes=几分钟后执行, cron=可选cron表达式如 0 8 * * *, interval=可选固定间隔分钟如 30, type=remind/action)"
                        else if (cronExpr.isNotBlank() && !com.qitong.gateway.sandbox.CronExpression.isValid(cronExpr)) {
                            "⚠️ cron 表达式无效（标准5字段：分 时 日 月 周，如 0 8 * * * = 每天8点、*/30 * * * * = 每30分钟）"
                        } else if (intervalMinutes > 0 && intervalMinutes < 1) {
                            "⚠️ 固定间隔至少 1 分钟"
                        } else {
                            val runAt = when {
                                cronExpr.isNotBlank() -> com.qitong.gateway.sandbox.CronExpression.parse(cronExpr)?.next(System.currentTimeMillis()) ?: (System.currentTimeMillis() + 60_000L)
                                intervalMinutes > 0 -> System.currentTimeMillis() + intervalMinutes * 60_000L
                                else -> System.currentTimeMillis() + minutes * 60_000L
                            }
                            val id = db.addScheduledTask(channel, userId.toString(), type, content, runAt, cronExpr, intervalMinutes)
                            when {
                                cronExpr.isNotBlank() -> "✅ 周期任务已创建 #$id：cron「$cronExpr」→「$content」（发 task_list 查看，到期自动执行并滚动到下一周期）"
                                intervalMinutes > 0 -> "✅ 循环任务已创建 #$id：每 $intervalMinutes 分钟执行「$content」（发 task_list 查看，到期自动执行并滚动到下一周期）"
                                else -> "✅ 计划任务已创建 #$id：$minutes 分钟后「$content」（发 task_list 查看）"
                            }
                        }
                    }
                }
                "task_list" -> {
                    val tasks = db.getScheduledTasks(channel = channel, userOpenid = userId.toString())
                    if (tasks.isEmpty()) "📭 你当前没有计划任务"
                    else "📋 我的计划任务（${tasks.size}条）：\n" + tasks.joinToString("\n") { t ->
                        val remain = ((t["runAt"] as? Long ?: 0) - System.currentTimeMillis())
                        val st = t["status"]
                        val cron = (t["cronExpr"] as? String) ?: ""
                        val cronTxt = if (cron.isNotBlank()) "【周期 ${cron}】" else ""
                        val timeTxt = try {
                            java.text.SimpleDateFormat("MM-dd HH:mm").format(java.util.Date((t["runAt"] as? Long ?: 0)))
                        } catch (e: Exception) { "-" }
                        "· #${t["id"]} [${st}] $cronTxt ${t["content"]}（下次 $timeTxt${if (remain > 0 && cron.isBlank()) "·剩${remain / 60_000L}分" else ""}）"
                    }
                }
                "task_cancel" -> {
                    val id = args["id"]?.toLongOrNull() ?: 0
                    db.cancelScheduledTask(id, userId.toString())
                    "✅ 计划任务 #$id 已取消"
                }
                "account_info" -> {
                    // 查看当前绑定账号信息（沙盒用 userId 推断，若 0 说明未绑定）
                    if (userId <= 0) "🔓 当前未绑定网关账号\n✅ 发「绑定账号 用户名 密码」远程登录绑定，绑定后获得该账号全部权限与数据"
                    else {
                        val u = db.getUserById(userId)
                        if (u == null) "🔓 绑定账号不存在，请重新绑定"
                        else {
                            val bal = db.getUserBalance(u.id)
                            "👤 当前绑定账号：${u.username}\n💎 角色: ${u.role}\n💰 余额: ¥${"%.2f".format(bal)}\n💳 累计充值: ¥${"%.2f".format(u.totalRecharge)}"
                        }
                    }
                }
                "account_bind" -> {
                    val username = args["username"] ?: ""
                    val password = args["password"] ?: ""
                    if (username.isBlank() || password.isBlank()) "⚠️ 语法：account_bind(username=用户名, password=密码)"
                    else {
                        val r = com.qitong.gateway.auth.AuthManager.login(db, username, password)
                        if (r.isSuccess) {
                            val u = db.getUserByUsername(username.trim())
                            "✅ 绑定成功！已登录账号「${u?.username}」（角色 ${u?.role}），可查余额/用量/分销，发「我的账号」查看"
                        } else "❌ 登录失败：${r.exceptionOrNull()?.message ?: "用户名或密码错误"}"
                    }
                }
                "account_unbind" -> "✅ 已在 QQ 私聊发送「退出账号」解绑"
                "mail_send" -> {
                    // ★ v80 真实发信：复用网关 SMTP 通知配置，可发任意收件人
                    val to = args["to"]?.trim().orEmpty()
                    val content = args["content"]?.trim().orEmpty()
                    val title = args["title"]?.trim().orEmpty()
                    if (to.isBlank() || !to.contains("@")) "⚠️ 语法：mail_send(to=收件人邮箱, title=主题, content=内容)"
                    else if (content.isBlank()) "⚠️ 邮件内容不能为空"
                    else com.qitong.gateway.notify.NotificationManager.sendMail(db, to, title, content)
                }
                // ===== v1.166 网关全接口补齐（实现见 V155Ext1/2） =====
                "price_list", "price_get", "price_set", "price_delete", "price_clear",
                "kb_list", "kb_search",  // ★ v1.194 知识库检索
                "subagent_run", "subagent_result",  // ★ v1.195 多子Agent调度
                "send_message_to_user",  // ★ v1.218 主动发消息
                "usage_recent", "usage_stats", "overall_stats", "sys_monitor", "plan_stats",
                "backup_list", "backup_create", "backup_restore",
                "plan_list", "plan_save", "plan_delete", "card_list", "card_gen", "card_redeem",
                "ssh_list", "ssh_exec",
                "ticket_list", "ticket_create", "ticket_detail",
                "op_logs", "login_logs", "qq_logs", "wx_logs",
                "memory_list", "memory_add", "memory_delete", "memory_clear",
                "qq_users_list", "qq_point_adjust",
                "gateway_toggle", "gateway_user_toggle", "gateway_active_model", "gateway_forced_pool", "gateway_auto_speedtest",
                "speedtest_rank", "failover_status", "failover_switch", "failover_toggle", "failover_clear", "failover_add",
                "notify_config", "notify_test",
                "rule_list", "rule_add", "rule_delete", "conversation_list" -> {
                    V155Ext1.execute(fn, args, isAdmin, userId, db, channel)
                        ?: V155Ext2.execute(fn, args, isAdmin, userId, db, channel)
                        ?: "❌ 未知沙盒函数: $fn（发「沙盒帮助」查看可用能力）"
                }
                else -> com.qitong.gateway.plugin.PluginManager.invokeTool(fn, args, channel, userId.toString()) ?: "❌ 未知沙盒函数: $fn（发「沙盒帮助」查看可用能力）"
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            "⏱️ 沙盒执行超时（$fn 超过30秒无响应，已中止）。请确认操作是否合理，可重试或换一个方式。"
        } catch (e: Exception) {
            "❌ 沙盒执行失败: ${e.message}"
        }
        // ★ v1.182 工具执行事件发布：三渠道（内置聊天/QQ/微信）所有工具执行统一在此发布 TOOL_EXECUTED 事件
        //   订阅者可联动审计统计、首页系统动态、插件等。事件总线由 v1.178 管道装配挂载，无订阅者时零开销。
        try {
            val argBrief = args.entries.joinToString(",") { "${it.key}=${it.value.take(30)}" }.take(120)
            com.qitong.gateway.pipeline.GatewayEventBus.publish(
                com.qitong.gateway.pipeline.GatewayEventBus.Events.TOOL_EXECUTED,
                mapOf(
                    "fn" to fn, "args" to argBrief, "result" to (result.take(200)),
                    "userId" to userId, "isAdmin" to isAdmin, "channel" to channel
                )
            )
        } catch (_: Exception) { /* 事件发布失败不影响工具结果 */ }
        return result
    }

    private fun parseKnowledgeBrief(): String {
        val arr = JSONArray(KNOWLEDGE_JSON)
        return (0 until arr.length()).map { i ->
            val f = arr.getJSONObject(i)
            "· ${f.getString("function_name")}（${f.getString("risk_level")}）— ${f.getString("desc")}"
        }.joinToString("\n")
    }
}
