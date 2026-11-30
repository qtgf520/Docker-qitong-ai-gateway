package com.qitong.gateway.agent

/**
 * ★ v1.283 Agent 桥接层（渠道能力 → AgentRunner lambda 的装配器）
 *
 * 定位与边界：
 *   AgentRunner 要求一切外部能力通过 lambda 注入（调模型 / 执行工具 / 推事件）。
 *   本文件负责把这 8 个 lambda 与「渠道侧已经存在的实现」接起来，
 *   让渠道接入变成「填几个参数」而不是「再写一遍循环」。
 *
 * 关键设计（为什么这么设计，而不是让 AgentRunner 直接 import 渠道）：
 *   1. 依赖方向必须是「渠道 → agent 包」，agent 包不能反向依赖 QQ/微信。
 *      所以桥接层放在 agent 包内，但只接受「函数参数」，不持有 QqBot / WeixinBot 类型。
 *   2. 流式推送（💭 思考话术、✅ 工具结果）是各渠道的既有强需求，
 *      不属于循环本体职责，因此桥接层不接管流式回调，
 *      而是把 onHumanLine 的落地交给渠道自己（见 QqAgentAdapter / WxAgentAdapter 内的接法）。
 *   3. 工具解析：AgentRunner 自带的 ToolTagParser 是纯正则版，
 *      为了与线上 100% 一致，桥接层暴露「可替换解析器」入口，
 *      渠道可注入 SandboxEngine.parseCalls 的委托版本。
 *
 * 线程模型：与现有渠道一致，全部同步阻塞调用。
 */
class AgentBridge private constructor() {

    /**
     * 一次运行所需的渠道能力集合。
     * 所有字段都是函数类型，因此不引入任何 HTTP / DB / 渠道对象的编译期依赖。
     */
    data class ChannelCapability(
        /** 调模型：输入消息列表 + 系统提示词，返回原始输出；失败返回 null */
        val callModel: (List<AgentMessage>, String) -> String?,
        /** 执行工具：输入一个调用，返回结果；内部自行做超时与权限处理 */
        val executeTool: (AgentToolCall) -> AgentToolResult,
        /** 事件消费：渠道在这里把事件翻译成推送 / 看板 / 日志 */
        val onEvent: (AgentEvent) -> Unit
    )

    companion object {

        /**
         * 构造一次 AgentRunner 实例。
         * 调用方（渠道适配器）只需提供 [capability] 与运行参数，不必关心循环细节。
         */
        fun buildRunner(
            config: AgentChannelConfig,
            capability: ChannelCapability,
            systemPrompt: String,
            userKey: String,
            userText: String,
            stopSignal: (() -> Boolean)? = null
        ): AgentRunner = AgentRunner(
            config = config,
            callModel = capability.callModel,
            executeTool = capability.executeTool,
            onEvent = { ev ->
                // 统一在这里做「结束统计」，保证任何渠道只要走 Runner 就自动纳入观测，
                // 不会像 v1.281 那样各渠道各写各的统计（其实是都没写）。
                if (ev is AgentEvent.RunEnd) {
                    AgentStats.recordEnd(config.channel, ev)
                }
                capability.onEvent(ev)
            },
            systemPrompt = systemPrompt,
            userKey = userKey,
            userText = userText,
            stopSignal = stopSignal
        )

        /**
         * 把渠道侧的「(fn, args) -> output」形式执行器，适配成 AgentRunner 需要的
         * 「AgentToolCall -> AgentToolResult」形式。附带给每次执行计时。
         *
         * @param rawExecute 渠道真实执行函数，返回输出文本；抛异常表示失败
         */
        fun adaptExecutor(
            rawExecute: (name: String, args: Map<String, String>) -> String
        ): (AgentToolCall) -> AgentToolResult = { call ->
            val t0 = System.currentTimeMillis()
            try {
                val out = rawExecute(call.name, call.args)
                AgentToolResult(call, out, success = true, elapsedMillis = System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                AgentToolResult(
                    call,
                    "工具执行异常：${e.message ?: e.javaClass.simpleName}",
                    success = false,
                    elapsedMillis = System.currentTimeMillis() - t0
                )
            }
        }

        /**
         * 把渠道侧的「(messagesJson, onHumanLine) -> String?」形式模型调用，
         * 适配成 AgentRunner 需要的「(List<AgentMessage>, systemPrompt) -> String?」。
         *
         * 说明：AgentMessage.system 会被单独提出来作为系统提示词传入 rawCall，
         * 其余 user/assistant/tool/guide 按顺序转成对话消息。
         */
        fun adaptModelCaller(
            rawCall: (systemPrompt: String, dialogue: List<AgentMessage>) -> String?
        ): (List<AgentMessage>, String) -> String? = { messages, sys ->
            val dialogue = messages.filter { it.role != "system" }
            rawCall(sys, dialogue)
        }
    }
}