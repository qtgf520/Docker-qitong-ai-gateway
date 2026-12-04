/*
 * Agent V2 · 工具执行器
 *
 * 每次工具调用都过这几道闸（顺序不可调换）：
 *   ① 工具存在性 → ② 权限校验 → ③ 执行
 *   ④ 高危二次确认（未确认直接返回 NEED_CONFIRM，不执行）
 *   ⑤ 重试（仅 retryable） → ⑥ 审计落库
 *
 * 这是安全关键路径，别绕过它直接调 ToolDef。
 */
package com.qitong.gateway.agent.v2.tool

import com.qitong.gateway.agent.v2.pipeline.Perm
import com.qitong.gateway.agent.v2.pipeline.UnifiedBotEvent
import com.qitong.gateway.agent.v2.sandbox.SandboxPool
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.reflect.KParameter
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.callSuspendBy
import kotlin.reflect.jvm.isAccessible

class ToolExecutor(
    private val registry: ToolRegistry,
    /** 审计回调：落库 / 日志 */
    private val audit: (AuditEntry) -> Unit = {},
    /** 单工具硬超时（防止某个工具卡死整条 trace） */
    private val toolTimeoutMs: Long = 90_000,
) {

    /**
     * 执行一次工具调用。
     * @param confirmed 用户是否已确认高危操作
     */
    suspend fun call(
        name: String,
        args: Map<String, Any?>,
        perm: Perm,
        event: UnifiedBotEvent?,
        traceId: String,
        confirmed: Boolean = false,
    ): ToolResult {
        val def = registry.get(name)
            ?: return ToolResult.fail("工具不存在: $name，可用工具见清单。请改用清单内的工具。")

        // ① 权限闸（第二道，schema 过滤是第一道）
        if (!perm.atLeast(def.minPerm)) {
            audit(AuditEntry(traceId, name, perm, "DENIED_PERM", args.toString().take(200)))
            return ToolResult.fail("权限不足：当前是 ${perm.name}，$name 需要 ${def.minPerm.name}。请如实告知用户你没有这个权限。")
        }

        // ② 高危二次确认（CRITICAL 只允许 OWNER，且必须确认）
        if (def.risk.requiresConfirm() && !confirmed) {
            audit(AuditEntry(traceId, name, perm, "NEED_CONFIRM", args.toString().take(200)))
            return ToolResult.needConfirm(
                "高危操作（${def.risk.name}）：$name\n参数：${args.entries.joinToString(", ") { "${it.key}=${it.value}" }}\n" +
                    "确认执行请回复「确认」。"
            )
        }
        if (def.risk == Risk.CRITICAL && perm != Perm.OWNER) {
            audit(AuditEntry(traceId, name, perm, "DENIED_CRITICAL", ""))
            return ToolResult.fail("${def.name} 属于危险能力，仅网关主人可用。")
        }

        // ③ 执行（带超时 + 重试）
        var last: ToolResult = ToolResult.fail("未执行")
        var attempt = 0
        while (attempt < MAX_ATTEMPT) {
            attempt++
            val r = withTimeoutOrNull(toolTimeoutMs) {
                runCatching { invoke(def, args, event) }
                    .getOrElse { e -> ToolResult.fail("执行异常: ${e.message}", retryable = false) }
            } ?: ToolResult.fail("工具执行超时（${toolTimeoutMs}ms）", retryable = true)

            last = r
            if (r.ok || !r.retryable) break
        }

        // ④ 审计
        audit(
            AuditEntry(
                traceId = traceId,
                tool = name,
                perm = perm,
                outcome = if (last.ok) "OK" else "FAIL: ${(last.error ?: "").take(120)}",
                argsPreview = args.toString().take(200),
                attempt = attempt,
            )
        )
        return last
    }

    private suspend fun invoke(
        def: ToolDef,
        args: Map<String, Any?>,
        event: UnifiedBotEvent?,
    ): ToolResult {
        // 外部工具（MCP / 技能）
        def.externalHandler?.let { return it(args) }

        val fn = def.function ?: return ToolResult.fail("工具无实现: ${def.name}")
        val instance = def.instance ?: return ToolResult.fail("工具无宿主对象: ${def.name}")

        // 按参数名映射 + 类型转换；未提供的参数不传（走 Kotlin 默认值）
        val callArgs = mutableMapOf<KParameter, Any?>()
        for (p in fn.parameters) {
            when (p.kind) {
                KParameter.Kind.INSTANCE -> callArgs[p] = instance
                KParameter.Kind.EXTENSION_RECEIVER -> callArgs[p] = instance
                else -> {
                    val key = p.name
                    val provided = key != null && args.containsKey(key) && args[key] != null
                    if (provided) {
                        callArgs[p] = coerce(args[key], p.type.toString())
                    } else if (p.isOptional) {
                        // 有 Kotlin 默认值 → 不传，交给默认值
                    } else if (p.type.isMarkedNullable) {
                        // ★ 可空但没写默认值（如 `timeoutMs: String?`）→ 传 null
                        //   修复：此前会把这类参数误判为「必填」，模型首轮就被拦下重试，白烧一轮
                        callArgs[p] = null
                    } else {
                        // 真·必填但没给 → 返回结构化错误让模型自己修正
                        return ToolResult.fail(
                            "缺少必填参数 ${key ?: "?"}（${p.type}）。请补齐后重试。"
                        )
                    }
                }
            }
        }
        fn.isAccessible = true
        // ★ v1.301 关键修复：必须按 KParameter 传参，不能用 callArgs.values 顺序
        //   之前用 values.toTypedArray()：Map 迭代顺序不可控、且可选参数缺失时位置会错位，
        //   表现为「Callable expects 5 arguments, but 4 were provided」或把实参塞给错的形参。
        val result = if (fn.isSuspend) {
            // KCallable 扩展：接收者语法 fn.callSuspendBy(map)
            fn.callSuspendBy(callArgs)
        } else {
            fn.callBy(callArgs)
        }
        return when (result) {
            is ToolResult -> result
            null -> ToolResult.ok("（工具无返回内容）")
            else -> ToolResult.ok(result.toString())
        }
    }

    /** JSON 反序列化后的 Any 转成目标 Kotlin 类型 */
    private fun coerce(raw: Any?, targetType: String): Any? {
        if (raw == null) return null
        return try {
            when {
                "String" in targetType -> raw.toString()
                "Int" in targetType -> (raw as? Number)?.toInt() ?: raw.toString().trim().toInt()
                "Long" in targetType -> (raw as? Number)?.toLong() ?: raw.toString().trim().toLong()
                "Double" in targetType -> (raw as? Number)?.toDouble() ?: raw.toString().trim().toDouble()
                "Float" in targetType -> (raw as? Number)?.toFloat() ?: raw.toString().trim().toFloat()
                "Boolean" in targetType -> raw as? Boolean
                    ?: raw.toString().trim().lowercase() in setOf("true", "1", "yes", "是")
                "List" in targetType -> raw as? List<*>
                else -> raw
            }
        } catch (_: Exception) {
            raw
        }
    }

    /** 沙盒池引用（供需要的工具内部使用；也可不注入） */
    var sandboxPool: SandboxPool? = null

    companion object {
        const val MAX_ATTEMPT = 3
    }
}

data class AuditEntry(
    val traceId: String,
    val tool: String,
    val perm: Perm,
    val outcome: String,
    val argsPreview: String = "",
    val attempt: Int = 1,
    val ts: Long = System.currentTimeMillis(),
)