/*
 * 通道前缀解析器（v1.318.9）
 *
 * ── 为什么要单独一层 ────────────────────────────────────────────
 * 綦桐要求「对外默认显示 p1-模型名，自定义名不加前缀」。可一旦对外 id 变成 p1-deepseek-flash，
 * 请求侧必须能把它还原成 "哪个服务商的哪个模型"，否则就退化成按 modelId 模糊匹配 ——
 * 一个模型名可能在多家服务商都有，模糊匹配会打到别家去。
 *
 * 所以这里统一做一件事：把 "{通道标识}-{模型名}" 精确还原成 (providerId, modelId)。
 *
 * 关键安全约束：只有当「剥掉前缀后，剩下的部分确实是该服务商下的一个已启用模型」时才解析。
 * 常用模型名天生带连字符（gpt-4o-mini、deepseek-v3-0324、qwen-max-latest…），
 * 若不加这条约束，外部直接请求这些裸模型名就会被错误截断。
 */
package com.qitong.gateway.http

data class ChannelHit(val providerId: Long, val modelId: String)

object ChannelResolver {

    /** 服务商对外通道标识：配了 custom_id 就用它，否则 P{id} */
    fun labelOf(providerId: Long, customId: String): String =
        if (customId.isNotBlank()) customId else "P$providerId"

    /**
     * 解析可能带通道前缀的模型名。
     *
     * @param input         请求里的原始模型名（如 "p1-deepseek-flash" / "gpt-4o-mini"）
     * @param labelToId     通道标识（小写）→ providerId
     * @param lookup        给定 (providerId, modelId) 是否确实存在且已启用
     * @return 命中返回 ChannelHit，否则 null（调用方继续走原有解析链）
     */
    fun resolve(
        input: String,
        labelToId: Map<String, Long>,
        lookup: (Long, String) -> Boolean
    ): ChannelHit? {
        if (input.isBlank()) return null
        val dash = input.indexOf('-')
        if (dash <= 0 || dash >= input.length - 1) return null
        val prefix = input.substring(0, dash).lowercase()
        val rest = input.substring(dash + 1)
        if (rest.isBlank()) return null
        val pid = labelToId[prefix] ?: return null
        // 强约束：必须真的是该服务商下的已启用模型，才认为这是通道前缀
        return if (lookup(pid, rest)) ChannelHit(pid, rest) else null
    }

    /** 由服务商列表构建 通道标识 → providerId 映射 */
    fun buildLabelMap(providers: List<com.qitong.gateway.model.Provider>): Map<String, Long> =
        providers.associate { labelOf(it.id, it.customId).lowercase() to it.id }
}
