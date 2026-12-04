/*
 * Agent V2 · 工具注解与返回结构
 *
 * 风险等级决定 ToolExecutor 的处理方式，这是安全关键语义，别随手改：
 *  LOW      只读查询（查模型、查余额）
 *  MEDIUM   有副作用但可回滚（改备注、建待办、切路由）
 *  HIGH     破坏性 / 对外动作（删数据、发群消息、扣余额、跑沙盒代码）→ 二次确认
 *  CRITICAL 等于 RCE 的（host.terminal 宿主 shell）→ 仅 OWNER + 显式确认
 */
package com.qitong.gateway.agent.v2.tool

import com.qitong.gateway.agent.v2.pipeline.Perm

enum class Risk {
    LOW, MEDIUM, HIGH, CRITICAL;

    fun requiresConfirm(): Boolean = this == Risk.HIGH || this == Risk.CRITICAL
    fun requiresSandbox(): Boolean = this == Risk.HIGH || this == Risk.CRITICAL
}

/**
 * 标注一个工具方法。ToolRegistry 启动扫描带此注解的方法，自动生成 JSON Schema。
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class Tool(
    val name: String,
    val desc: String,
    val perm: Perm = Perm.MEMBER,
    val risk: Risk = Risk.LOW,
    /** 工具分组，后台权限面板归类用 */
    val group: String = "general",
)

/** 标注工具参数，生成 schema 用 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.VALUE_PARAMETER)
annotation class Param(
    val desc: String,
    val required: Boolean = false,
    val enum: Array<String> = [],
    val default: String = "",
)

/** 工具统一返回结构 */
data class ToolResult(
    val ok: Boolean,
    /** 给模型看的观察结果（进 observation） */
    val output: String,
    /** 结构化数据，可选 */
    val data: Any? = null,
    val error: String? = null,
    /** 是否可重试（网络抖动等） */
    val retryable: Boolean = false,
) {
    fun observe(): String = if (ok) output else "ERROR: ${error ?: output}"

    companion object {
        fun ok(output: String, data: Any? = null) = ToolResult(true, output, data)
        fun fail(error: String, retryable: Boolean = false) =
            ToolResult(false, "", null, error, retryable)
        /** 高危待确认（ToolExecutor 会转成 NeedConfirm） */
        fun needConfirm(prompt: String) =
            ToolResult(false, "", null, "⚠️ $prompt", retryable = false)
    }
}