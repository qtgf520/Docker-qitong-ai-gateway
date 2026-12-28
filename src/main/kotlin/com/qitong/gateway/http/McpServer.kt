package com.qitong.gateway.http
import com.qitong.gateway.db.Database
import com.qitong.gateway.model.AppInfo
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★ v1.264 綦桐AI网关 MCP 服务端（Model Context Protocol）
 *
 * 目的：把网关全部沙盒能力（模型管理/测速/用户/终端/MCP/插件/工作流…）
 *      以标准 MCP 协议对外暴露，让 Claude Desktop / Cursor / 其他 Agent 远程调用本网关。
 *
 * 协议：JSON-RPC 2.0 over HTTP(POST)，单端点 `/mcp`
 *  - initialize                  → 返回 serverInfo + capabilities
 *  - tools/list                  → 返回全部可用工具（name/description/inputSchema）
 *  - tools/call                  → 执行工具（复用 SandboxEngine.execute）
 *
 * 安全：需携带网关 API Key（Authorization: Bearer sk-xxx）或管理员会话；
 *      写操作按 SandboxEngine 内部权限校验（user/admin/high）兜底。
 */
object McpServer {

    /** MCP 协议版本 */
    private const val PROTOCOL_VERSION = "2024-11-05"
    private const val SERVER_NAME = "qitong-gateway"
    private const val SERVER_VERSION = AppInfo.version

    /**
     * 处理一条 MCP JSON-RPC 请求。
     * @param body 原始 JSON-RPC 请求体
     * @param userId 调用者用户ID（0=未认证/匿名）
     * @param isAdmin 是否管理员
     * @param anonymous 匿名（未携带授权码）= 只读降级模式
     * @param accountLabel 授权码标签（便于日志定位哪个码在调）
     * @return JSON-RPC 响应字符串
     */
    fun handle(
        database: Database,
        body: String,
        userId: Long,
        isAdmin: Boolean,
        anonymous: Boolean = userId <= 0L,
        accountLabel: String = ""
    ): String {
        // ★ v1.264 用 org.json 解析（项目内通用且已验证可靠；kotlinx JsonObject 索引在部分版本有坑）
        val rootObj = try {
            JSONObject(body)
        } catch (e: Exception) {
            return errorJson(null, -32700, "Parse error: ${e.message}")
        }
        // ★ v1.318.13 后台 MCP 管理开关：全局关闭时直接拒绝，避免外部随意对接
        if (runCatching { database.getConfig("mcp_server_enabled", "true").toBoolean() }.getOrDefault(true) == false) {
            return errorJson(null, -32003, "MCP 服务已由管理员关闭：请到后台「MCP 工具 → 管理开关」重新启用后再对接")
        }
        val idStr = if (rootObj.has("id") && !rootObj.isNull("id")) rootObj.opt("id").toString() else null
        val idNum = idStr?.toLongOrNull()
        val id: JsonElement? = when {
            idStr == null -> null
            idNum != null -> JsonPrimitive(idNum)
            else -> JsonPrimitive(idStr)
        }
        val method = rootObj.optString("method", "")
        if (method.isBlank()) return errorJson(id, -32600, "Invalid Request: missing method (body=${body.take(80)})")

        return try {
            when (method) {
                // ★ 握手：返回能力声明
                "initialize" -> resultJson(id, buildJsonObject {
                    put("protocolVersion", JsonPrimitive(PROTOCOL_VERSION))
                    put("capabilities", buildJsonObject {
                        put("tools", buildJsonObject { put("listChanged", JsonPrimitive(false)) })
                    })
                    put("serverInfo", buildJsonObject {
                        put("name", JsonPrimitive(SERVER_NAME))
                        put("version", JsonPrimitive(SERVER_VERSION))
                    })
                    // ★ v1.318.13 账号上下文自动注入：外部 Agent 握手即拿到身份/权限/额度摘要，
                    //   之后每次发话都不必再自己问一遍「我是谁、能干什么」（对齐 APP 端体验）
                    put("instructions", JsonPrimitive(accountContext(database, userId, isAdmin, anonymous, accountLabel)))
                })
                // ★ 通知类（客户端握手后发的 notifications/initialized）：无需响应体
                "notifications/initialized", "initialized" -> ""
                // ★ 工具清单（按身份裁剪：匿名只给只读，普通用户去掉 admin 专属，管理员全量）
                "tools/list" -> resultJson(id, buildJsonObject {
                    put("tools", toolsArray(isAdmin, anonymous))
                    put("_context", JsonPrimitive(accountContext(database, userId, isAdmin, anonymous, accountLabel)))
                })
                // ★ 工具调用
                "tools/call" -> {
                    val params = rootObj.optJSONObject("params")
                    val toolName = params?.optString("name", "").orEmpty()
                    val argsObj = params?.optJSONObject("arguments")
                    if (toolName.isBlank()) {
                        errorJson(id, -32602, "Invalid params: missing tool name")
                    } else {
                        // ★ v1.318.13 匿名（不带 key 的 6 位授权码）只读降级：
                        //   允许只读查询，写/改类工具一律拒绝并给出明确提示
                        val resultText = if (anonymous && !isReadOnlyTool(toolName)) {
                            "⛔ 匿名访问仅支持只读查询：工具 $toolName 属于写/改类操作。\n" +
                                "请先在后台「个人中心 → 账号授权码」生成 6 位授权码，再以 " +
                                "Authorization: Bearer <授权码> 调用即可获得该账号权限。"
                        } else {
                            callTool(database, toolName, argsObj, userId, isAdmin)
                        }
                        resultJson(id, buildJsonObject {
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", JsonPrimitive("text"))
                                    put("text", JsonPrimitive(resultText))
                                })
                            })
                            put("isError", JsonPrimitive(resultText.startsWith("❌") || resultText.startsWith("⛔")))
                            // ★ v1.318.13 每次发话自动带上账号上下文（用户/角色/额度摘要），
                            //   让外部 Agent 不必额外发问就知道当前以谁的身份在操作
                            put("_context", JsonPrimitive(accountContext(database, userId, isAdmin, anonymous, accountLabel)))
                        })
                    }
                }
                // ★ 资源/提示词（暂不支持，返回空列表保证兼容）
                "resources/list" -> resultJson(id, buildJsonObject { put("resources", JsonArray(emptyList())) })
                "prompts/list" -> resultJson(id, buildJsonObject { put("prompts", JsonArray(emptyList())) })
                // ★ ping
                "ping" -> resultJson(id, buildJsonObject { })
                else -> errorJson(id, -32601, "Method not found: $method")
            }
        } catch (e: Exception) {
            errorJson(id, -32603, "Internal error: ${e.message}")
        }
    }

    /** 把 SandboxEngine 的 KNOWLEDGE_JSON 转成 MCP tools 数组（含 inputSchema）
     *  ★ v1.318.13 按身份裁剪：匿名=仅只读；普通用户=去掉 admin 专属；管理员=全量 */
    private fun toolsArray(isAdmin: Boolean = true, anonymous: Boolean = false): JsonArray {
        return try {
            // 复用沙盒能力清单（内置函数 + 插件工具）
            val knowledge = JSONArray(SandboxEngineAccess.knowledgeJson())
            val tools = mutableListOf<JsonElement>()
            for (i in 0 until knowledge.length()) {
                val f = knowledge.optJSONObject(i) ?: continue
                // ★ v1.264 字段名对齐 SandboxEngine.func()：function_name / desc / permission / risk_level / params
                val name = f.optString("function_name", "")
                if (name.isBlank()) continue
                val desc = f.optString("desc", "")
                val risk = f.optString("risk_level", "read")
                val perm = f.optString("permission", "user")
                // ★ v1.318.13 权限裁剪（避免把用不了的工具暴露给外部 Agent，省 token 也不误导）
                if (anonymous && risk != "read") continue
                if (anonymous && perm == "admin") continue
                if (!isAdmin && perm == "admin") continue
                val paramsArr = f.optJSONArray("params") ?: JSONArray()
                // 组装 inputSchema
                val props = buildJsonObject {
                    for (j in 0 until paramsArr.length()) {
                        val p = paramsArr.optJSONObject(j) ?: continue
                        val pn = p.optString("name", "")
                        if (pn.isBlank()) continue
                        put(pn, buildJsonObject {
                            put("type", JsonPrimitive("string"))
                            put("description", JsonPrimitive(p.optString("desc", "")))
                        })
                    }
                }
                val required = buildJsonArray {
                    for (j in 0 until paramsArr.length()) {
                        val p = paramsArr.optJSONObject(j) ?: continue
                        if (p.optBoolean("required", false)) add(JsonPrimitive(p.optString("name", "")))
                    }
                }
                tools.add(buildJsonObject {
                    put("name", JsonPrimitive(name))
                    put("description", JsonPrimitive("$desc（权限：$perm，风险：$risk）"))
                    put("inputSchema", buildJsonObject {
                        put("type", JsonPrimitive("object"))
                        put("properties", props)
                        put("required", required)
                    })
                })
            }
            JsonArray(tools)
        } catch (e: Exception) {
            JsonArray(emptyList())
        }
    }

    /** ★ v1.318.13 匿名只读判定：工具是否属于「只读」类（读能力清单里的 risk_level=read） */
    private fun isReadOnlyTool(toolName: String): Boolean {
        return try {
            val knowledge = JSONArray(SandboxEngineAccess.knowledgeJson())
            for (i in 0 until knowledge.length()) {
                val f = knowledge.optJSONObject(i) ?: continue
                if (f.optString("function_name", "") == toolName) {
                    // 匿名只读 = 风险级 read 且非管理员专属
                    return f.optString("risk_level", "read") == "read" &&
                        f.optString("permission", "user") != "admin"
                }
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * ★ v1.318.13 账号上下文摘要（每次发话自动带上）
     * 外部 Agent 拿到 tools/call 或 tools/list 响应即可知道当前身份、角色、额度，
     * 不必再额外发一轮「我是谁 / 我还剩多少钱」。
     */
    private fun accountContext(database: Database, userId: Long, isAdmin: Boolean, anonymous: Boolean, accountLabel: String): String {
        return try {
            // ★ 注意：这里必须是 if...else 表达式（try 的最后一个表达式即返回值）。
            //   早前写成「if(...){ "..." } 后面接其他语句」会把字符串丢弃，匿名仍输出登录态上下文（v1.318.13 冒烟实测抓到）。
            if (anonymous || userId <= 0L) {
                "当前为匿名只读访问（未携带账号授权码或 API Key）：仅可调用只读查询工具。" +
                    "如需写入/管理能力，请在后台「个人中心 → 账号授权码」生成 6 位码，" +
                    "并以 Authorization: Bearer <6位码> 调用。"
            } else {
                val u = database.getUserById(userId)
                val name = u?.username ?: ("uid$userId")
                val role = u?.role ?: (if (isAdmin) "admin" else "user")
                val bal = "%.2f".format(database.getUserBalance(userId))
                val labelPart = if (accountLabel.isNotBlank()) "（授权码标签：$accountLabel）" else ""
                "账号上下文：用户 $name（uid=$userId，角色=$role，余额 ¥$bal）$labelPart。" +
                    "权限范围：${if (isAdmin) "全部工具（管理员）" else "普通用户可用工具（不含管理员专属）"}。"
            }
        } catch (e: Exception) {
            "账号上下文：uid=$userId（${if (isAdmin) "管理员" else "普通用户"}）"
        }
    }

    /** 执行工具：把 MCP arguments 转成 SandboxEngine 的 Map 参数 */
    private fun callTool(database: Database, toolName: String, args: JSONObject?, userId: Long, isAdmin: Boolean): String {
        val argMap = mutableMapOf<String, String>()
        args?.keys()?.forEach { k ->
            argMap[k] = args.opt(k)?.toString() ?: ""
        }
        return try {
            SandboxEngineAccess.execute(toolName, argMap, isAdmin, userId, database)
        } catch (e: Exception) {
            "❌ 工具执行异常：${e.message}"
        }
    }

    // ============ JSON-RPC 响应构造 ============
    private fun resultJson(id: JsonElement?, result: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            if (id != null) put("id", id)
            put("result", result)
        }.toString()

    private fun errorJson(id: JsonElement?, code: Int, message: String): String =
        buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            if (id != null) put("id", id) else put("id", JsonNull)
            put("error", buildJsonObject {
                put("code", JsonPrimitive(code))
                put("message", JsonPrimitive(message))
            })
        }.toString()
}

/**
 * 沙盒能力访问桥（避免直接暴露 SandboxEngine 内部成员）
 */
internal object SandboxEngineAccess {
    fun knowledgeJson(): String = com.qitong.gateway.sandbox.SandboxEngine.KNOWLEDGE_JSON
    fun execute(fn: String, args: Map<String, String>, isAdmin: Boolean, userId: Long, db: Database): String =
        com.qitong.gateway.sandbox.SandboxEngine.execute(fn, args, isAdmin, userId, db)
}