/*
 * 通道运行态快照（v1.318.9）
 *
 * ── 解决什么 ────────────────────────────────────────────────────
 * 綦桐要求：「多用户多 key 调用时，首页也要有动态显示；但不要直接把主用模型切换
 *              —— 通道是通道，强制切换是强制切换。」
 *
 * 旧实现首页只显示「正在使用模型 = 点灯模型 / 强制模型」一个值。可实际线上是多路并发：
 * 张三的 key 在 P1 跑 deepseek-flash，李四在 P2 跑 glm-5.3，同时还有 qtai-sj 在挑。
 * 只有一个「正在使用」根本描述不了现状，用户一看到显示变了就以为「我的主用模型被换了」。
 *
 * 现在把「观测」和「决策」彻底分开：
 *   · 本对象只**读**：在途请求 → 按服务商分组，附该服务商密钥池健康度；
 *   · 绝不写 active_model_key / forced_pool_keys（那是点灯与强制切换的语义）；
 *   · 前端拿这份数据画「通道动态」，主用模型那一行仍然只认点灯值。
 */
package com.qitong.gateway.http

import com.qitong.gateway.db.Database

object ChannelRuntime {

    /**
     * @param database 读服务商与密钥池配置
     * @param userId   普通用户只看自己名下的在途；0 = 全部（管理员）
     * @param scopeAll 是否全站视角（管理员）
     */
    fun snapshot(database: Database, userId: Long, scopeAll: Boolean): List<Map<String, Any?>> {
        val providers = runCatching { database.getProviders() }.getOrDefault(emptyList())
        val inflight = runCatching {
            InFlightTracker.snapshot(userId = if (scopeAll) 0L else userId)
        }.getOrDefault(emptyList())

        // 按 providerId 聚合在途
        val byProvider = LinkedHashMap<Long, MutableList<Map<String, Any?>>>()
        for (e in inflight) {
            val pid = (e["providerId"] as? Number)?.toLong() ?: continue
            byProvider.computeIfAbsent(pid) { mutableListOf() }.add(e)
        }

        val out = mutableListOf<Map<String, Any?>>()
        for (p in providers) {
            if (!p.isEnabled) continue
            val list = byProvider[p.id] ?: mutableListOf()
            val pool = runCatching { KeyPoolManager.parseKeys(p.keyPool) }.getOrDefault(emptyList())
            val poolEnabled = p.keyPoolEnabled && pool.isNotEmpty()
            val poolStat = if (poolEnabled) {
                runCatching { KeyPoolManager.snapshot(p.id, p.keyPool) }.getOrDefault(emptyMap())
            } else emptyMap()
            val models = list.mapNotNull { it["modelId"] as? String }.distinct()
            val inflightCount = list.size
            out.add(
                mapOf(
                    "providerId" to p.id,
                    "providerName" to p.name,
                    "providerLabel" to ChannelResolver.labelOf(p.id, p.customId),
                    "enabled" to p.isEnabled,
                    // 通道实时动态（只读）
                    "inflightCount" to inflightCount,
                    "activeModels" to models,
                    "activeKeys" to list.mapNotNull { it["key"] as? String }.distinct(),
                    // 密钥池健康（没启用 key 池就是 1/1 可用，代表单 key 硬扛）
                    "keyPoolEnabled" to poolEnabled,
                    "keyPoolTotal" to (poolStat["total"] ?: if (pool.isNotEmpty()) pool.size else 1),
                    "keyPoolCooling" to (poolStat["cooling"] ?: 0),
                    "keyPoolAvailable" to (poolStat["available"] ?: if (pool.isNotEmpty()) pool.size else 1),
                )
            )
        }
        // 在途优先、再按 providerId 排，最活跃的通道浮到前面（首页一眼看到谁在跑）
        return out.sortedWith(
            compareByDescending<Map<String, Any?>> { (it["inflightCount"] as? Int) ?: 0 }
                .thenBy { (it["providerId"] as? Long) ?: 0L }
        )
    }
}