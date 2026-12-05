/*
 * Agent V2 · 网关服务适配层
 *
 * 把机器人要用的「网关能力」从 Database / GatewayScheduler / AdminApi 里取出来，
 * 收敛成一组稳定接口给工具层用。这样工具层不直接依赖 Database 的 30+ 方法，
 * 后续网关内部变动不会牵动 Agent 代码。
 */
package com.qitong.gateway.agent.v2.tool.tools

import com.qitong.gateway.db.Database
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

/** 模型简明信息（给模型看） */
data class ModelInfo(
    val name: String,
    val provider: String,
    val providerId: Long,
    val enabled: Boolean,
    val ttftMs: Long,
    val tps: Double,
    val totalMs: Long,
    val healthy: Boolean,
    val failReason: String,
    val channelCount: Int,
)

/** 余额与额度 */
data class BalanceInfo(
    val userId: Long,
    val balance: Double,
    val freeLeft: Long,
    val planLeft: Long,
    val packLeft: Long,
) {
    val totalAvailable: Long get() = freeLeft + planLeft + packLeft
}

data class ApiKeyInfo(val id: Long, val label: String, val masked: String, val ownerId: Long)

/**
 * 网关服务接口 —— 由 GatewayServiceAdapter 实现。
 */
interface GatewayService {
    fun listModels(search: String?, onlyHealthy: Boolean = false): List<ModelInfo>
    fun fastestModel(): ModelInfo?
    fun slowestHealthyModel(): ModelInfo?
    fun setModelEnabled(model: String, enabled: Boolean): Boolean
    fun pinActiveModel(model: String): Boolean
    fun forcePool(): List<String>
    fun clearForcePool(): Boolean
    fun balance(userId: Long): BalanceInfo
    fun listApiKeys(ownerId: Long?): List<ApiKeyInfo>
    fun deleteApiKey(keyOrId: String): Boolean
    fun triggerSpeedTest(): Boolean
    /** 系统概览（给「网关状态怎么样」这类问题） */
    fun overview(): Map<String, Any?>
}

/**
 * 基于 Database + GatewayScheduler 的实现。
 *
 * 注意：health 数据在 GatewayScheduler.healthCache（内存），routeKey = "providerId::modelId"。
 */
class GatewayServiceAdapter(private val db: Database) : GatewayService {

    override fun listModels(search: String?, onlyHealthy: Boolean): List<ModelInfo> {
        val models = runCatching { db.getModels() }.getOrElse { emptyList() }
        val providers = runCatching { db.getProviders() }.getOrElse { emptyList() }
            .associateBy { it.id }
        val health = runCatching {
            com.qitong.gateway.http.GatewayScheduler.healthCacheSnapshot()
                .associateBy { it["key"] as? String ?: "" }
        }.getOrElse { emptyMap() }

        val q = search?.trim()?.lowercase().orEmpty()
        return models
            .filter { m ->
                q.isEmpty() || m.modelId.lowercase().contains(q) ||
                    m.displayName.lowercase().contains(q) ||
                    (providers[m.providerId]?.name?.lowercase()?.contains(q) == true)
            }
            .map { m ->
                val key = "${m.providerId}::${m.modelId}"
                val h = health[key]
                val healthy = (h?.get("isHealthy") as? Boolean) ?: false
                ModelInfo(
                    name = m.modelId,
                    provider = providers[m.providerId]?.name ?: "P${m.providerId}",
                    providerId = m.providerId,
                    enabled = m.isEnabled,
                    ttftMs = (h?.get("ttftMs") as? Number)?.toLong() ?: 0L,
                    tps = (h?.get("tps") as? Number)?.toDouble() ?: 0.0,
                    totalMs = (h?.get("totalMs") as? Number)?.toLong() ?: 0L,
                    healthy = healthy,
                    failReason = (h?.get("failReason") as? String).orEmpty(),
                    channelCount = (h?.get("channelCount") as? Number)?.toInt() ?: 0,
                )
            }
            .filter { !onlyHealthy || it.healthy }
            .sortedWith(
                compareByDescending<ModelInfo> { it.healthy }
                    .thenBy { if (it.ttftMs > 0) it.ttftMs else Long.MAX_VALUE }
            )
    }

    override fun fastestModel(): ModelInfo? =
        listModels(null, onlyHealthy = true)
            .filter { it.ttftMs > 0 }
            .minByOrNull { it.ttftMs }

    override fun slowestHealthyModel(): ModelInfo? =
        listModels(null, onlyHealthy = true)
            .filter { it.ttftMs > 0 }
            .maxByOrNull { it.ttftMs }

    override fun setModelEnabled(model: String, enabled: Boolean): Boolean {
        val m = runCatching { db.getModels() }.getOrElse { emptyList() }
            .firstOrNull { it.modelId == model || it.displayName == model } ?: return false
        return runCatching {
            db.updateModel(m.copy(isEnabled = enabled))
            true
        }.getOrDefault(false)
    }

    override fun pinActiveModel(model: String): Boolean {
        // ★ v1.310 改走统一写入层：校验模型在池内 + 校验写库真的生效 + 版本号+1（供乐观锁）
        //   旧实现直接 db.setConfig("active_model_key", hit) 且不校验返回值，写失败也报成功；
        //   且只写全局，对存在用户级 active 的调用方完全不生效。
        //   智能体侧统一按「全站语义」处理（管理员才有 switchRoute 权限，perm=ADMIN）。
        val r = com.qitong.gateway.http.ActiveModelWriter.setActive(db, 0L, model, isAdmin = true)
        if (!r.ok) {
            println("[pinActiveModel] 点灯失败：${r.reason}")
        }
        return r.ok
    }

    override fun forcePool(): List<String> {
        val raw = runCatching { db.getConfig("forced_pool_keys", "") }.getOrDefault("")
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    override fun clearForcePool(): Boolean = runCatching {
        // ★ v1.311 走统一写层：清池 + 清全局活跃（含版本号），不再是裸写
        com.qitong.gateway.http.ActiveModelWriter.setPool(db, 0L, emptyList()) &&
            com.qitong.gateway.http.ActiveModelWriter.clearGlobalActive(db)
    }.getOrDefault(false)

    override fun balance(userId: Long): BalanceInfo {
        val balance = runCatching {
            db.v2Query("SELECT balance FROM users WHERE id=?", userId)
                .firstOrNull()?.get("balance")?.let { (it as? Number)?.toDouble() ?: 0.0 }
        }.getOrNull() ?: 0.0

        // 免费额度（user_config user:{id}:free_quota_limit / free_quota_used）
        val freeLimit = runCatching { db.getUserConfig(userId, "free_quota_limit", "0").toLong() }.getOrDefault(0L)
        val freeUsed = runCatching { db.getUserConfig(userId, "free_quota_used", "0").toLong() }.getOrDefault(0L)
        val freeLeft = (freeLimit - freeUsed).coerceAtLeast(0)

        // 套餐额度（users.quota_limit - quota_used）
        val planRow = runCatching {
            db.v2Query("SELECT quota_limit, quota_used FROM users WHERE id=?", userId).firstOrNull()
        }.getOrNull()
        val planLimit = (planRow?.get("quota_limit") as? Number)?.toLong() ?: 0L
        val planUsed = (planRow?.get("quota_used") as? Number)?.toLong() ?: 0L
        val planLeft = (planLimit - planUsed).coerceAtLeast(0)

        // 额度包（model_subscriptions 未过期剩余）
        val packLeft = runCatching {
            db.v2Query(
                "SELECT COALESCE(SUM(quota_limit - quota_used),0) AS left FROM model_subscriptions " +
                    "WHERE user_id=? AND (expire_at=0 OR expire_at>?)",
                userId, System.currentTimeMillis(),
            ).firstOrNull()?.get("left")?.let { (it as? Number)?.toLong() ?: 0L } ?: 0L
        }.getOrDefault(0L)

        return BalanceInfo(
            userId = userId,
            balance = balance,
            freeLeft = freeLeft,
            planLeft = planLeft,
            packLeft = packLeft.coerceAtLeast(0),
        )
    }

    override fun listApiKeys(ownerId: Long?): List<ApiKeyInfo> =
        runCatching {
            db.getApiKeys()
                .filter { ownerId == null || ownerId <= 0 || it.ownerId == ownerId }
                .mapIndexed { idx, k ->
                    val masked = if (k.key.length > 12)
                        k.key.take(6) + "…" + k.key.takeLast(4) else "***"
                    ApiKeyInfo(id = idx.toLong(), label = k.label, masked = masked, ownerId = k.ownerId)
                }
        }.getOrElse { emptyList() }

    override fun deleteApiKey(keyOrId: String): Boolean {
        val k = keyOrId.trim()
        if (k.isEmpty()) return false
        // 支持「完整 key」或「列表里显示的 #id」两种入参
        val realKey = if (k.startsWith("sk-")) k else {
            val idx = k.removePrefix("#").toIntOrNull()
            if (idx == null) return false
            val keys = runCatching { db.getApiKeys() }.getOrElse { emptyList() }
            keys.getOrNull(idx)?.key ?: keys.firstOrNull { it.key == k }?.key ?: return false
        }
        return runCatching { db.deleteApiKey(realKey); true }.getOrDefault(false)
    }

    override fun triggerSpeedTest(): Boolean = runCatching {
        // 复用 AdminApi 的批量测速（refreshHealthCache 是 suspend，放到后台协程跑）
        val db = this.db
        kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.qitong.gateway.http.GatewayScheduler.refreshHealthCache(db, force = true) }
        }
        true
    }.getOrDefault(false)

    override fun overview(): Map<String, Any?> {
        val models = listModels(null)
        val healthy = models.count { it.healthy }
        val enabled = models.count { it.enabled }
        return mapOf(
            "version" to com.qitong.gateway.model.AppInfo.version,
            "modelsTotal" to models.size,
            "modelsEnabled" to enabled,
            "modelsHealthy" to healthy,
            "fastest" to fastestModel()?.let { "${it.name}(${it.ttftMs}ms)" }.orEmpty(),
            "slowest" to slowestHealthyModel()?.let { "${it.name}(${it.ttftMs}ms)" }.orEmpty(),
            "forcePool" to forcePool(),
            "activeModel" to runCatching { db.getConfig("active_model_key", "") }.getOrDefault(""),
            "sandboxBackend" to com.qitong.gateway.agent.v2.AgentV2Runtime.sandboxBackendName(),
        )
    }
}