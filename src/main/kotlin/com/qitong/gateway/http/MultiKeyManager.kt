/*
 * ★ v1.318.17 多 Key 独立管理 + 额度/积分池引擎
 *
 * ── 为什么需要它 ────────────────────────────────────────────────
 * 旧实现：服务商表里只有一个 `key_pool` 字符串（逗号/换行分隔），
 *   ① 没有独立实体、没有归属（谁都能看到整段字符串）、没有额度、没有已用记录；
 *   ② 服务商主 key 与池内 key 无优先级可言；
 *   ③ 余额/积分/窗口额度这些「扣减语义」完全不存在。
 *
 * 现在拆成三层独立数据：
 *   · provider_keys  每个服务商可挂多个 key，**归属 owner_id，只有本人（+管理员）能看**；
 *                    每个 key 可设额度 quota_total、5h 窗口额度 window_limit、刷新周期 refresh_cycle、
 *                    免费额度自动更新 auto_free（如日日新这类每周期回血的免费额度）。
 *   · quota_pools    积分池（通用池 / 专属池）：周期额度 period_quota + 活动固定积分 activity_credits
 *                    + 5h 滚动窗口 window_limit，各自带重置时间；按模型分档扣减：
 *                    「flash-lite 类模型：专属池周期 → 通用池周期 → 通用池活动固定；其它模型：通用池周期 → 活动固定」。
 *   · quota_usage_log 每次真实消耗记一条（谁、哪个 key、哪个模型、多少积分、扣自哪个池）。
 *
 * 扣减优先级（用户明确要求）：多 key 里的额度/积分 优先于 服务商默认 key 的额度。
 *   keyCandidates() 返回顺序 = 多key(有剩余额度) → 服务商主 key → 旧 keyPool 字符串（兼容）。
 *
 * 所有写操作先 refresh 过期周期/窗口（惰性重置），避免"时间到了但余额没回血"。
 */
package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import com.qitong.gateway.model.User
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.Calendar
import java.util.TimeZone

object MultiKeyManager {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 传给代理层的候选 key（id=0 表示不是多key实体，例如服务商主 key） */
    data class KeyCand(val id: Long, val key: String, val label: String, val ownerId: Long)

    /**
     * ★ v1.318.18 「可挂多 Key 的服务商」清单（给多 key 页新增/编辑弹窗用）。
     *
     * 为什么单独开接口，而不是复用 /api/providers：
     *   /api/providers 返回的是「服务商管理权限」可见集（非 admin 只放 isPublic/自己/owner=0 且有 provider.manage），
     *   线上 13 个服务商全是某管理员私有 → 普通用户拿到空数组 → 多 key 弹窗里没有可选项，直接点添加就提示「无服务商」。
     *   多 key 语义是「用户拿自己的 key 挂到他能用的服务商上」，因此这里按「该用户能用这个服务商的模型」判定，
     *   并且只回最小字段（id/名称/类型/我的 key 数），绝不回 apiKey / baseUrl / ownerId 等敏感信息。
     */
    fun usableProviders(db: Database, user: User): List<Map<String, Any?>> {
        val isAdmin = user.role == "admin"
        val provs = if (isAdmin) db.getProviders() else db.getVisibleProviders(user.id)
        // 该用户可见的模型 → 覆盖到的服务商集合（含授权可见的私有服务商）
        val visibleProviderIds: Set<Long> = runCatching {
            val models = if (isAdmin) db.getModels() else db.getVisibleModels(user.id)
            models.filter { com.qitong.gateway.http.ModelVisibility.canSee(db, it, user.id, isAdmin) }
                .map { it.providerId }.toSet()
        }.getOrElse { emptySet() }
        val myKeyCount = HashMap<Long, Int>()
        runCatching {
            val ownerCond = if (isAdmin) "" else "WHERE owner_id=${user.id} OR owner_id=0 "
            db.v2Query("SELECT provider_id, COUNT(*) AS c FROM provider_keys ${ownerCond}GROUP BY provider_id").forEach { r ->
                myKeyCount[lng(r["provider_id"])] = lng(r["c"]).toInt()
            }
        }
        return provs.filter { p ->
            isAdmin || p.isPublic || p.ownerId == user.id || p.ownerId == 0L ||
                visibleProviderIds.contains(p.id) || myKeyCount.containsKey(p.id)
        }.map { p ->
            linkedMapOf(
                "id" to p.id,
                "name" to p.name,
                "customId" to p.customId,
                "type" to p.type,
                "isEnabled" to p.isEnabled,
                "mine" to (p.ownerId == user.id && p.ownerId > 0),
                "keyCount" to (myKeyCount[p.id] ?: 0)
            )
        }
    }

    /** 该用户能否给这个服务商挂多 Key（saveKey 兜底校验，防止任意 providerId 灌数据） */
    fun canAttachTo(db: Database, user: User, providerId: Long): Boolean =
        usableProviders(db, user).any { lng(it["id"]) == providerId }

    private fun num(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        else -> v?.toString()?.toDoubleOrNull() ?: 0.0
    }

    private fun lng(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        else -> v?.toString()?.toLongOrNull() ?: 0L
    }

    private fun str(v: Any?): String = v?.toString() ?: ""

    private fun flag(v: Any?): Boolean = lng(v) == 1L || str(v) == "true"

    // ============ 建表（惰性，启动时也调一次） ============

    fun ensureSchema(db: Database) {
        runCatching {
            db.v2Exec(
                """CREATE TABLE IF NOT EXISTS provider_keys (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider_id INTEGER NOT NULL,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    label TEXT NOT NULL DEFAULT '',
                    api_key TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    quota_total REAL NOT NULL DEFAULT 0,
                    quota_used REAL NOT NULL DEFAULT 0,
                    window_limit REAL NOT NULL DEFAULT 0,
                    window_used REAL NOT NULL DEFAULT 0,
                    window_reset_at INTEGER NOT NULL DEFAULT 0,
                    refresh_cycle TEXT NOT NULL DEFAULT '',
                    auto_free INTEGER NOT NULL DEFAULT 0,
                    period_reset_at INTEGER NOT NULL DEFAULT 0,
                    last_used_at INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
        }
        runCatching {
            db.v2Exec(
                """CREATE TABLE IF NOT EXISTS quota_pools (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    name TEXT NOT NULL DEFAULT '',
                    pool_type TEXT NOT NULL DEFAULT 'general',
                    model_pattern TEXT NOT NULL DEFAULT '',
                    period_quota REAL NOT NULL DEFAULT 0,
                    period_used REAL NOT NULL DEFAULT 0,
                    period_reset_at INTEGER NOT NULL DEFAULT 0,
                    activity_credits REAL NOT NULL DEFAULT 0,
                    activity_used REAL NOT NULL DEFAULT 0,
                    window_limit REAL NOT NULL DEFAULT 0,
                    window_used REAL NOT NULL DEFAULT 0,
                    window_reset_at INTEGER NOT NULL DEFAULT 0,
                    refresh_cycle TEXT NOT NULL DEFAULT 'weekly',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
        }
        runCatching {
            db.v2Exec(
                """CREATE TABLE IF NOT EXISTS quota_usage_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    provider_id INTEGER NOT NULL DEFAULT 0,
                    key_id INTEGER NOT NULL DEFAULT 0,
                    model_id TEXT NOT NULL DEFAULT '',
                    api_key_label TEXT NOT NULL DEFAULT '',
                    tokens INTEGER NOT NULL DEFAULT 0,
                    credits REAL NOT NULL DEFAULT 0,
                    source TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
        }
    }

    // ============ 时间/周期工具 ============

    /** 下一个周期边界（UTC 对齐，跟「1月5日 10:45」这类展示无关，仅用于重置计算） */
    fun nextPeriodAt(cycle: String, from: Long): Long {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.timeInMillis = from
        when (cycle.lowercase()) {
            "daily" -> {
                c.add(Calendar.DAY_OF_YEAR, 1)
                c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0)
                c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            }
            "monthly" -> {
                c.set(Calendar.DAY_OF_MONTH, 1)
                c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0)
                c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
                c.add(Calendar.MONTH, 1)
            }
            else -> { // weekly（默认）
                c.add(Calendar.DAY_OF_YEAR, 7)
                c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0)
                c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            }
        }
        return c.timeInMillis
    }

    private const val WINDOW_MS = 5L * 3600L * 1000L // 5h 滚动窗口

    // ============ 多 Key CRUD ============

    private fun canSee(user: User, ownerId: Long): Boolean =
        user.role == "admin" || ownerId == user.id

    private fun mask(k: String): String =
        if (k.length <= 10) "****" else k.take(6) + "****" + k.takeLast(4)

    /** 惰性刷新某个 key 的周期额度/窗口（写库） */
    private fun refreshKey(db: Database, row: Map<String, Any?>) {
        val id = lng(row["id"])
        val now = System.currentTimeMillis()
        val cycle = str(row["refresh_cycle"])
        val autoFree = flag(row["auto_free"])
        var used = num(row["quota_used"])
        var pr = lng(row["period_reset_at"])
        var changed = false
        if ((cycle.isNotBlank() || autoFree) && pr > 0 && now >= pr) {
            used = 0.0
            pr = nextPeriodAt(cycle.ifBlank { "weekly" }, now)
            changed = true
        } else if ((cycle.isNotBlank() || autoFree) && pr == 0L) {
            pr = nextPeriodAt(cycle.ifBlank { "weekly" }, now)
            changed = true
        }
        var wUsed = num(row["window_used"])
        var wAt = lng(row["window_reset_at"])
        if (wAt > 0 && now >= wAt) {
            wUsed = 0.0
            wAt = 0L
            changed = true
        }
        if (changed) {
            db.v2Exec(
                "UPDATE provider_keys SET quota_used=?, period_reset_at=?, window_used=?, window_reset_at=? WHERE id=?",
                used, pr, wUsed, wAt, id
            )
        }
    }

    /** 列出多 key（掩码显示；owner 本人 + 管理员可见） */
    fun listKeys(db: Database, providerId: Long?, user: User): List<Map<String, Any?>> {
        val rows = if (providerId != null && providerId > 0)
            db.v2Query("SELECT * FROM provider_keys WHERE provider_id=? ORDER BY id DESC", providerId)
        else
            db.v2Query("SELECT * FROM provider_keys ORDER BY provider_id, id DESC")
        return rows.filter { canSee(user, lng(it["owner_id"])) }.map { r ->
            refreshKey(db, r)
            val r2 = db.v2Query("SELECT * FROM provider_keys WHERE id=?", lng(r["id"])).firstOrNull() ?: r
            keyToMap(r2, user)
        }
    }

    private fun keyToMap(r: Map<String, Any?>, user: User): Map<String, Any?> {
        val k = str(r["api_key"])
        val qTotal = num(r["quota_total"])
        val qUsed = num(r["quota_used"])
        val wLimit = num(r["window_limit"])
        val wUsed = num(r["window_used"])
        val ownerId = lng(r["owner_id"])
        return linkedMapOf(
            "id" to lng(r["id"]),
            "providerId" to lng(r["provider_id"]),
            "ownerId" to ownerId,
            "ownerName" to (ownerId.toString()),
            "label" to str(r["label"]),
            "apiKey" to mask(k),
            "keyMask" to mask(k),
            "enabled" to flag(r["enabled"]),
            "quotaTotal" to qTotal,
            "quotaUsed" to qUsed,
            "quotaRemain" to if (qTotal > 0) (qTotal - qUsed).coerceAtLeast(0.0) else -1.0,
            "quotaUnlimited" to (qTotal <= 0),
            "windowLimit" to wLimit,
            "windowUsed" to wUsed,
            "windowRemain" to if (wLimit > 0) (wLimit - wUsed).coerceAtLeast(0.0) else -1.0,
            "windowResetAt" to lng(r["window_reset_at"]),
            "refreshCycle" to str(r["refresh_cycle"]),
            "autoFree" to flag(r["auto_free"]),
            "periodResetAt" to lng(r["period_reset_at"]),
            "lastUsedAt" to lng(r["last_used_at"]),
            "lastError" to str(r["last_error"]),
            "createdAt" to lng(r["created_at"]),
            "canEdit" to (ownerId == user.id || user.role == "admin")
        )
    }

    /** 新增/编辑多 key。返回 (id, 错误消息)；id<0 表示失败 */
    fun saveKey(db: Database, body: JsonObject, user: User): Pair<Long, String> {
        val id = body["id"]?.toString()?.trim('"')?.toLongOrNull() ?: 0L
        val providerId = body["providerId"]?.toString()?.trim('"')?.toLongOrNull() ?: 0L
        if (providerId <= 0) return -1L to "缺少服务商（请先在弹窗里选择所属服务商）"
        // ★ v1.318.18 服务商存在性 + 可挂权限校验：避免往任意 providerId 灌 key（也避免给已删除服务商挂孤儿 key）
        val pvRow = runCatching { db.getProviderById(providerId) }.getOrNull()
            ?: return -1L to "服务商不存在（可能已被删除），请重新选择"
        if (user.role != "admin" && !canAttachTo(db, user, providerId))
            return -1L to "无权给该服务商添加 Key（${pvRow.name} 对你不可用）"
        val existing = if (id > 0) db.v2Query("SELECT * FROM provider_keys WHERE id=?", id).firstOrNull() else null
        if (existing != null && !canSee(user, lng(existing["owner_id"]))) return -1L to "无权限修改该 Key"
        val ownerId = if (existing != null) lng(existing["owner_id"])
        else if (user.role == "admin" && body["ownerId"]?.toString()?.trim('"')?.toLongOrNull() == 0L) 0L
        else user.id
        val rawKeyIn = body["apiKey"]?.toString()?.trim('"') ?: ""
        // 掩码（含 ****）视为未修改，保留原 key
        val apiKey = if (rawKeyIn.isBlank() || rawKeyIn.contains("****")) (existing?.let { str(it["api_key"]) } ?: "")
        else rawKeyIn
        if (apiKey.isBlank()) return -1L to "请输入 API Key"
        val label = body["label"]?.toString()?.trim('"') ?: ""
        val enabled = body["enabled"]?.toString()?.trim('"') != "false"
        val qTotal = body["quotaTotal"]?.toString()?.trim('"')?.toDoubleOrNull() ?: 0.0
        val wLimit = body["windowLimit"]?.toString()?.trim('"')?.toDoubleOrNull() ?: 0.0
        val cycle = body["refreshCycle"]?.toString()?.trim('"') ?: ""
        val autoFree = body["autoFree"]?.toString()?.trim('"') == "true"
        val now = System.currentTimeMillis()
        if (existing == null) {
            db.v2Exec(
                "INSERT INTO provider_keys (provider_id,owner_id,label,api_key,enabled,quota_total,quota_used,window_limit,window_used,window_reset_at,refresh_cycle,auto_free,period_reset_at,last_used_at,last_error,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                providerId, ownerId, label, apiKey, if (enabled) 1 else 0, qTotal, 0.0, wLimit, 0.0, 0L,
                cycle, if (autoFree) 1 else 0,
                if (cycle.isNotBlank() || autoFree) nextPeriodAt(cycle.ifBlank { "weekly" }, now) else 0L,
                0L, "", now
            )
            val newId = db.v2QueryLong("SELECT MAX(id) FROM provider_keys")
            return newId to "已添加"
        }
        db.v2Exec(
            "UPDATE provider_keys SET label=?, api_key=?, enabled=?, quota_total=?, window_limit=?, refresh_cycle=?, auto_free=?, period_reset_at=? WHERE id=?",
            label, apiKey, if (enabled) 1 else 0, qTotal, wLimit, cycle, if (autoFree) 1 else 0,
            if (cycle.isNotBlank() || autoFree) {
                val prev = lng(existing["period_reset_at"])
                if (prev > 0 && prev > now) prev else nextPeriodAt(cycle.ifBlank { "weekly" }, now)
            } else 0L,
            id
        )
        return id to "已保存"
    }

    fun deleteKey(db: Database, id: Long, user: User): Pair<Boolean, String> {
        val row = db.v2Query("SELECT * FROM provider_keys WHERE id=?", id).firstOrNull()
            ?: return false to "Key 不存在"
        if (!canSee(user, lng(row["owner_id"]))) return false to "无权限删除该 Key"
        db.v2Exec("DELETE FROM provider_keys WHERE id=?", id)
        KeyPoolManager.reset(lng(row["provider_id"]))
        return true to "已删除"
    }

    /** 重置某 key 的已用额度（手动回血） */
    fun resetKeyUsage(db: Database, id: Long, user: User): Boolean {
        val row = db.v2Query("SELECT * FROM provider_keys WHERE id=?", id).firstOrNull() ?: return false
        if (!canSee(user, lng(row["owner_id"]))) return false
        db.v2Exec("UPDATE provider_keys SET quota_used=0, window_used=0, window_reset_at=0, last_error='' WHERE id=?", id)
        return true
    }

    // ============ 候选 key 解析（供代理层调用） ============

    /**
     * 返回本次请求可用的 key 候选（按优先级）：
     *   1. 该用户自己的多 key（有剩余额度、已启用）
     *   2. 系统多 key（owner_id=0）
     *   3. 服务商主 key（provider.apiKey）
     *   4. 旧 keyPool 字符串（兼容老配置）
     * 额度耗尽的 key 直接跳过 → 对应「额度到顶自动切别的线路/模型」。
     */
    fun keyCandidates(db: Database, providerId: Long, ownerId: Long, providerApiKey: String?, poolEnabled: Boolean, rawPool: String): List<KeyCand> {
        val out = mutableListOf<KeyCand>()
        val rows = db.v2Query("SELECT * FROM provider_keys WHERE provider_id=? AND enabled=1 ORDER BY CASE WHEN owner_id=? THEN 0 ELSE 1 END, id", providerId, ownerId)
        for (r in rows) {
            val o = lng(r["owner_id"])
            if (o != ownerId && o != 0L) continue
            refreshKey(db, r)
            val r2 = db.v2Query("SELECT * FROM provider_keys WHERE id=?", lng(r["id"])).firstOrNull() ?: r
            val key = str(r2["api_key"]).trim()
            if (key.isBlank()) continue
            val qTotal = num(r2["quota_total"]); val qUsed = num(r2["quota_used"])
            if (qTotal > 0 && qUsed >= qTotal) continue // 额度到顶：跳过，自动换下一个
            val wLimit = num(r2["window_limit"]); val wUsed = num(r2["window_used"])
            if (wLimit > 0 && wUsed >= wLimit) continue
            out.add(KeyCand(lng(r2["id"]), key, str(r2["label"]), o))
        }
        // 旧密钥池（轮转 + 冷却）—— 排在多 key 后面，避免同 key 重复计费
        val legacy = if (poolEnabled) KeyPoolManager.parseKeys(rawPool) else emptyList()
        for (k in legacy) out.add(KeyCand(0L, k, "pool", 0L))
        // 服务商主 key 兜底放最后（多 key 优先匹配额度/积分）
        val main = providerApiKey?.trim().orEmpty()
        if (main.isNotBlank() && out.none { it.key == main }) out.add(KeyCand(0L, main, "main", 0L))
        // 去重保序
        val seen = HashSet<String>()
        return out.filter { seen.add(it.key) }
    }

    // ============ 积分池 CRUD ============

    private fun refreshPool(db: Database, r: Map<String, Any?>) {
        val id = lng(r["id"])
        val now = System.currentTimeMillis()
        var used = num(r["period_used"]); var pr = lng(r["period_reset_at"])
        var wUsed = num(r["window_used"]); var wr = lng(r["window_reset_at"])
        var changed = false
        if (pr > 0 && now >= pr) {
            used = 0.0
            pr = nextPeriodAt(str(r["refresh_cycle"]).ifBlank { "weekly" }, now)
            changed = true
        }
        if (wr > 0 && now >= wr) {
            wUsed = 0.0
            wr = 0L
            changed = true
        }
        if (changed) {
            db.v2Exec("UPDATE quota_pools SET period_used=?, period_reset_at=?, window_used=?, window_reset_at=? WHERE id=?", used, pr, wUsed, wr, id)
        }
    }

    fun listPools(db: Database, user: User): List<Map<String, Any?>> {
        val rows = db.v2Query("SELECT * FROM quota_pools ORDER BY CASE WHEN pool_type='general' THEN 0 ELSE 1 END, id")
        return rows.filter { canSee(user, lng(it["owner_id"])) }.map { r ->
            refreshPool(db, r)
            val r2 = db.v2Query("SELECT * FROM quota_pools WHERE id=?", lng(r["id"])).firstOrNull() ?: r
            poolToMap(r2)
        }
    }

    private fun poolToMap(r: Map<String, Any?>): Map<String, Any?> {
        val pQ = num(r["period_quota"]); val pU = num(r["period_used"])
        val aC = num(r["activity_credits"]); val aU = num(r["activity_used"])
        val wL = num(r["window_limit"]); val wU = num(r["window_used"])
        val wRemain = if (wL > 0) (wL - wU).coerceAtLeast(0.0) else -1.0
        val pct = if (wL > 0) ((wRemain / wL) * 100.0) else 100.0
        return linkedMapOf(
            "id" to lng(r["id"]),
            "ownerId" to lng(r["owner_id"]),
            "name" to str(r["name"]),
            "poolType" to str(r["pool_type"]).ifBlank { "general" },
            "modelPattern" to str(r["model_pattern"]),
            "periodQuota" to pQ,
            "periodUsed" to pU,
            "periodRemain" to (pQ - pU).coerceAtLeast(0.0),
            "periodResetAt" to lng(r["period_reset_at"]),
            "activityCredits" to aC,
            "activityUsed" to aU,
            "activityRemain" to (aC - aU).coerceAtLeast(0.0),
            "windowLimit" to wL,
            "windowUsed" to wU,
            "windowRemain" to wRemain,
            "windowPct" to pct,
            "windowResetAt" to lng(r["window_reset_at"]),
            "refreshCycle" to str(r["refresh_cycle"]).ifBlank { "weekly" },
            "enabled" to flag(r["enabled"]),
            "createdAt" to lng(r["created_at"])
        )
    }

    fun savePool(db: Database, body: JsonObject, user: User): Pair<Long, String> {
        val id = body["id"]?.toString()?.trim('"')?.toLongOrNull() ?: 0L
        val existing = if (id > 0) db.v2Query("SELECT * FROM quota_pools WHERE id=?", id).firstOrNull() else null
        if (existing != null && !canSee(user, lng(existing["owner_id"]))) return -1L to "无权限修改该积分池"
        val ownerId = if (existing != null) lng(existing["owner_id"]) else user.id
        val name = body["name"]?.toString()?.trim('"') ?: "积分池"
        val type = body["poolType"]?.toString()?.trim('"') ?: "general"
        val pattern = body["modelPattern"]?.toString()?.trim('"') ?: ""
        val periodQuota = body["periodQuota"]?.toString()?.trim('"')?.toDoubleOrNull() ?: 0.0
        val activity = body["activityCredits"]?.toString()?.trim('"')?.toDoubleOrNull() ?: 0.0
        val wLimit = body["windowLimit"]?.toString()?.trim('"')?.toDoubleOrNull() ?: 0.0
        val cycle = body["refreshCycle"]?.toString()?.trim('"')?.ifBlank { "weekly" } ?: "weekly"
        val enabled = body["enabled"]?.toString()?.trim('"') != "false"
        val now = System.currentTimeMillis()
        if (existing == null) {
            db.v2Exec(
                "INSERT INTO quota_pools (owner_id,name,pool_type,model_pattern,period_quota,period_used,period_reset_at,activity_credits,activity_used,window_limit,window_used,window_reset_at,refresh_cycle,enabled,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                ownerId, name, type, pattern, periodQuota, 0.0, nextPeriodAt(cycle, now),
                activity, 0.0, wLimit, 0.0, 0L, cycle, if (enabled) 1 else 0, now
            )
            val newId = db.v2QueryLong("SELECT MAX(id) FROM quota_pools")
            return newId to "已创建积分池"
        }
        db.v2Exec(
            "UPDATE quota_pools SET name=?, pool_type=?, model_pattern=?, period_quota=?, activity_credits=?, window_limit=?, refresh_cycle=?, enabled=? WHERE id=?",
            name, type, pattern, periodQuota, activity, wLimit, cycle, if (enabled) 1 else 0, id
        )
        return id to "已保存"
    }

    fun deletePool(db: Database, id: Long, user: User): Pair<Boolean, String> {
        val r = db.v2Query("SELECT * FROM quota_pools WHERE id=?", id).firstOrNull() ?: return false to "积分池不存在"
        if (!canSee(user, lng(r["owner_id"]))) return false to "无权限删除该积分池"
        db.v2Exec("DELETE FROM quota_pools WHERE id=?", id)
        return true to "已删除"
    }

    // ============ 扣减引擎 ============

    private fun isLiteModel(modelId: String): Boolean {
        val m = modelId.lowercase()
        return m.contains("flash-lite") || m.contains("flashlite") || m.contains("lite") ||
            m.contains("mini") || m.contains("haiku") || m.contains("nano")
    }

    private fun patternMatches(pattern: String, modelId: String): Boolean {
        if (pattern.isBlank()) return false
        val m = modelId.lowercase()
        return pattern.split(",", "\n", " ").map { it.trim().lowercase() }.filter { it.isNotBlank() }
            .any { p -> m.contains(p) || (p.contains("*") && Regex(p.replace(".", "\\.").replace("*", ".*")).containsMatchIn(m)) }
    }

    /** 按模型挑选扣减顺序：专属池 → 通用池；每个池内部再按「周期 → 活动固定」 */
    private fun pickDeductionChain(db: Database, ownerId: Long, modelId: String): List<Map<String, Any?>> {
        val pools = db.v2Query("SELECT * FROM quota_pools WHERE enabled=1").filter {
            val o = lng(it["owner_id"])
            o == ownerId || o == 0L
        }.map { r -> refreshPool(db, r); db.v2Query("SELECT * FROM quota_pools WHERE id=?", lng(r["id"])).firstOrNull() ?: r }
        val general = pools.filter { str(it["pool_type"]) == "general" || str(it["pool_type"]).isBlank() }
        val dedicated = pools.filter { str(it["pool_type"]) == "dedicated" && patternMatches(str(it["model_pattern"]), modelId) }
        // 只有「light/lite 类」模型才吃专属池（对齐用户描述：Flash-lite 模型=专属池→通用池；其他=仅通用池）
        val chain = mutableListOf<Map<String, Any?>>()
        if (isLiteModel(modelId)) chain.addAll(dedicated)
        chain.addAll(general)
        return chain
    }

    /**
     * 请求成功后记录消耗（key 额度 + 积分池扣减 + 用量日志）。
     * @param tokens 真实 token（无 usage 时由调用方按字节估算后传入）
     */
    fun chargeAfterUse(
        db: Database, providerId: Long, ownerId: Long, keyId: Long, modelId: String,
        apiKeyLabel: String, tokens: Long
    ): Double {
        if (tokens <= 0) return 0.0
        val rate = runCatching { db.getConfig("credits_per_token", "1").trim().toDoubleOrNull() ?: 1.0 }.getOrDefault(1.0)
            .coerceAtLeast(0.0)
        var credits = tokens * rate
        if (credits <= 0.0) return 0.0
        val now = System.currentTimeMillis()
        val total = credits
        // ① key 额度
        if (keyId > 0) {
            val r = db.v2Query("SELECT * FROM provider_keys WHERE id=?", keyId).firstOrNull()
            if (r != null) {
                refreshKey(db, r)
                val r2 = db.v2Query("SELECT * FROM provider_keys WHERE id=?", keyId).firstOrNull() ?: r
                val newUsed = num(r2["quota_used"]) + credits
                val wLimit = num(r2["window_limit"])
                var wUsed = num(r2["window_used"])
                if (wLimit > 0) wUsed += credits
                val wr = if (wLimit > 0 && (lng(r2["window_reset_at"]) == 0L)) now + WINDOW_MS else lng(r2["window_reset_at"])
                db.v2Exec(
                    "UPDATE provider_keys SET quota_used=?, window_used=?, window_reset_at=?, last_used_at=? WHERE id=?",
                    newUsed, wUsed, wr, now, keyId
                )
            }
        }
        // ② 积分池扣减（周期 → 活动固定），受各自 5h 窗口额度约束
        val chain = pickDeductionChain(db, ownerId, modelId)
        val sources = StringBuilder()
        var left = credits
        for (p in chain) {
            if (left <= 0.0) break
            val pId = lng(p["id"])
            var pRemain = num(p["period_quota"]) - num(p["period_used"])
            val wLimit = num(p["window_limit"])
            var wRemain = if (wLimit > 0) (wLimit - num(p["window_used"])).coerceAtLeast(0.0) else Double.MAX_VALUE
            // 先吃周期额度
            var take = minOf(left, pRemain.coerceAtLeast(0.0), wRemain)
            if (take > 0.0) {
                var wU = num(p["window_used"])
                var wr = lng(p["window_reset_at"])
                if (wLimit > 0) {
                    wU += take
                    if (wr == 0L || wr <= now) wr = now + WINDOW_MS
                }
                db.v2Exec(
                    "UPDATE quota_pools SET period_used=?, window_used=?, window_reset_at=? WHERE id=?",
                    num(p["period_used"]) + take, wU, wr, pId
                )
                left -= take
                pRemain -= take
                wRemain -= take
                sources.append("pool${pId}:周期${"%.2f".format(take)}; ")
            }
            // 再吃活动固定积分
            if (left > 0.0) {
                val aRemain = num(p["activity_credits"]) - num(p["activity_used"])
                val take2 = minOf(left, aRemain.coerceAtLeast(0.0), wRemain)
                if (take2 > 0.0) {
                    db.v2Exec("UPDATE quota_pools SET activity_used=? WHERE id=?", num(p["activity_used"]) + take2, pId)
                    left -= take2
                    sources.append("pool${pId}:活动固定${"%.2f".format(take2)}; ")
                }
            }
        }
        if (sources.isEmpty()) sources.append("无池可扣（仅记 key 用量）")
        // ③ 用量日志
        db.v2Exec(
            "INSERT INTO quota_usage_log (owner_id,provider_id,key_id,model_id,api_key_label,tokens,credits,source,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
            ownerId, providerId, keyId, modelId, apiKeyLabel, tokens, total, sources.toString().trim(), now
        )
        return total
    }

    fun usageLogs(db: Database, user: User, limit: Int = 100): List<Map<String, Any?>> {
        val n = limit.coerceIn(1, 500)
        val rows = db.v2Query("SELECT * FROM quota_usage_log ORDER BY id DESC LIMIT $n")
        return rows.filter { canSee(user, lng(it["owner_id"])) }.map {
            linkedMapOf(
                "id" to lng(it["id"]),
                "ownerId" to lng(it["owner_id"]),
                "providerId" to lng(it["provider_id"]),
                "keyId" to lng(it["key_id"]),
                "modelId" to str(it["model_id"]),
                "apiKeyLabel" to str(it["api_key_label"]),
                "tokens" to lng(it["tokens"]),
                "credits" to num(it["credits"]),
                "source" to str(it["source"]),
                "createdAt" to lng(it["created_at"])
            )
        }
    }

    /** 汇总：某用户当前「总额度」概览（给前端首页/卡片展示用） */
    fun summary(db: Database, user: User): Map<String, Any?> {
        val keys = listKeys(db, null, user)
        val pools = listPools(db, user)
        return linkedMapOf(
            "keyCount" to keys.size,
            "keyEnabled" to keys.count { it["enabled"] == true },
            "poolCount" to pools.size,
            "pools" to pools,
            "keys" to keys
        )
    }
}
