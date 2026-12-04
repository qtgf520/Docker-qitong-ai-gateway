/*
 * Agent V2 · 工具注册表
 *
 * 全 Agent 唯一的工具真实来源。启动时：
 *   1. registerObject() 扫描带 @Tool 的方法（网关工具 / 沙盒 / 平台）
 *   2. registerExternal() 注册 MCP / 技能包装
 *   3. schemasFor(perm) 按权限过滤后合成 tools.json 喂给模型
 *
 * 关键：按 perm 过滤是第一道安全闸 —— 群友的 schema 里根本不存在
 * gateway.admin.* / host.* 这些条目，模型连看都看不到。
 */
package com.qitong.gateway.agent.v2.tool

import com.qitong.gateway.agent.v2.pipeline.Perm
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberFunctions

class ToolRegistry {

    private val tools = linkedMapOf<String, ToolDef>()
    /** 技能正文（无脚本技能作为提示注入） */
    private val skillPrompts = linkedMapOf<String, String>()

    /** 注册一个对象里所有 @Tool 方法 */
    fun registerObject(instance: Any) {
        val kClass = instance::class
        for (fn in kClass.memberFunctions) {
            val ann = fn.findAnnotation<Tool>() ?: continue
            val params = buildParams(fn)
            tools[ann.name] = ToolDef(
                name = ann.name,
                desc = ann.desc,
                group = ann.group,
                minPerm = ann.perm,
                risk = ann.risk,
                params = params,
                instance = instance,
                function = fn,
            )
        }
    }

    /** 注册一个外部工具（MCP / 技能用），直接给调用 lambda */
    fun registerExternal(def: ExternalToolDef) {
        tools[def.name] = ToolDef(
            name = def.name,
            desc = def.desc,
            group = def.group,
            minPerm = def.minPerm,
            risk = def.risk,
            params = def.params,
            externalHandler = def.handler,
        )
    }

    /** 注册技能正文（作为额外提示注入，不是工具） */
    fun registerSkillPrompt(name: String, body: String) {
        if (body.isNotBlank()) skillPrompts[name] = body
    }

    fun get(name: String): ToolDef? = tools[name]

    fun has(name: String): Boolean = tools.containsKey(name)

    /** 按权限过滤后的 schema 列表，喂给 LLM */
    fun schemasFor(perm: Perm): List<ToolSchema> =
        tools.values
            .filter { perm.atLeast(it.minPerm) }
            .map { it.toSchema() }

    /** 导出全部（后台权限面板用） */
    fun all(): Collection<ToolDef> = tools.values

    /** 全部技能提示（按触发词过滤由调用方做） */
    fun allSkillPrompts(): Map<String, String> = skillPrompts.toMap()

    fun size(): Int = tools.size

    /** 给模型看的工具清单文本（schema 太多时用精简版） */
    fun toPromptCatalog(perm: Perm): String =
        schemasFor(perm).joinToString("\n") { s ->
            val ps = s.params.entries.joinToString(", ") { (k, v) ->
                "$k:${v["type"] ?: "string"}${if (v["required"] == true) "" else "?"}"
            }
            "- ${s.name}($ps) [${s.risk}] ${s.description}"
        }

    private fun buildParams(fn: KFunction<*>): List<ParamDef> {
        val result = mutableListOf<ParamDef>()
        for (p in fn.parameters) {
            if (p.kind == KParameter.Kind.INSTANCE ||
                p.kind == KParameter.Kind.EXTENSION_RECEIVER
            ) continue
            val ann = p.findAnnotation<Param>()
            result.add(
                ParamDef(
                    name = p.name ?: "arg",
                    type = jsonType(p.type.toString()),
                    desc = ann?.desc ?: "",
                    required = ann?.required ?: false,
                    enum = ann?.enum?.toList() ?: emptyList(),
                    default = ann?.default ?: "",
                )
            )
        }
        return result
    }

    private fun jsonType(kotlinType: String): String = when {
        "String" in kotlinType -> "string"
        "Int" in kotlinType || "Long" in kotlinType || "Double" in kotlinType ||
            "Float" in kotlinType || "Number" in kotlinType -> "number"
        "Boolean" in kotlinType -> "boolean"
        "List" in kotlinType || "Array" in kotlinType -> "array"
        else -> "object"
    }
}

data class ParamDef(
    val name: String,
    val type: String,
    val desc: String,
    val required: Boolean,
    val enum: List<String> = emptyList(),
    val default: String = "",
)

data class ToolDef(
    val name: String,
    val desc: String,
    val group: String,
    val minPerm: Perm,
    val risk: Risk,
    val params: List<ParamDef>,
    // 反射调用（@Tool 方法）
    val instance: Any? = null,
    val function: KFunction<*>? = null,
    // 外部调用（MCP / 技能）
    val externalHandler: (suspend (Map<String, Any?>) -> ToolResult)? = null,
) {
    fun toSchema(): ToolSchema = ToolSchema(
        name = name,
        description = desc,
        risk = risk.name.lowercase(),
        params = params.associate { p ->
            p.name to buildMap<String, Any> {
                put("type", p.type)
                put("description", p.desc)
                put("required", p.required)
                if (p.enum.isNotEmpty()) put("enum", p.enum)
                if (p.default.isNotEmpty()) put("default", p.default)
            }
        },
    )
}

/** 喂给 LLM 的精简 schema */
data class ToolSchema(
    val name: String,
    val description: String,
    val risk: String,
    val params: Map<String, Map<String, Any>>,
)

data class ExternalToolDef(
    val name: String,
    val desc: String,
    val group: String = "external",
    val minPerm: Perm = Perm.MEMBER,
    val risk: Risk = Risk.LOW,
    val params: List<ParamDef> = emptyList(),
    val handler: suspend (Map<String, Any?>) -> ToolResult,
)