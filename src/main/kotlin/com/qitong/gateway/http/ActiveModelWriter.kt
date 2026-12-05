/*
 * 强制池「点灯」统一读写层（v1.310）
 *
 * ── 为什么需要它 ───────────────────────────────────────────────
 * 点灯不实时切换的根因不是缓存（实测：改库后下一次请求立刻跟随，链路本来就是实时读库），
 * 而是「写入的键」和「读取的键」不是同一个：
 *   · 管理员点灯 (Main.kt POST /api/gateway/forced-pool) 只写全局 active_model_key
 *   · 智能体点灯 (GatewayService.pinActiveModel) 也只写全局
 *   · 但转发解析 (GatewayProxy.resolveModelId) 优先读 user:{id}:active_model_key
 * 只要调用方有用户级 active，管理员/智能体的点灯就完全不生效。
 *
 * ── 语义（v1.310 明确） ────────────────────────────────────────
 *   管理员点灯 = 全站语义：写全局 active_model_key，并清空所有 user:{id}:active_model_key，
 *                让所有 qtai-sj 调用方都落到这个模型上。
 *   普通用户点灯 = 个人语义：只写自己的 user:{id}:active_model_key，不影响别人。
 *
 * ── 为什么保留实时读库、不加内存缓存 ──────────────────────────
 * SQLite 单机读是微秒级，链路本来就是每请求读库且已验证实时生效。
 * 加内存缓存反而引入新的失效风险（规格书 §1 那套 Resolver 缓存属于过度设计）。
 * 所以这里只做：统一读写入口 + 乐观锁版本号 + 明确的返回结果。
 *
 * ── 版本号（乐观锁） ──────────────────────────────────────────
 *   gateway_config 是 KV 表，不新增列：
 *     全局版本  → active_version
 *     用户版本  → user:{id}:active_version
 * 后台定时任务（自动测速调序 / 自动故障转移 / qtai-sj 管家）在写 active 之前
 * 必须先读版本、写完再比对，版本变了就放弃覆盖，避免把用户刚点的灯改回去。
 */
package com.qitong.gateway.http

import com.qitong.gateway.db.Database

object ActiveModelWriter {

    /** 全局活跃模型键 / 强制池键 / 版本键 */
    private const val K_ACTIVE = "active_model_key"
    private const val K_POOL = "forced_pool_keys"
    private const val K_VERSION = "active_version"

    /** 点灯结果：调用方据此判断成功与否，禁止静默成功 */
    data class Result(
        val ok: Boolean,
        /** 真正生效的 key（providerId::modelId） */
        val activeKey: String = "",
        /** 生效作用域：GLOBAL / USER */
        val scope: String = "",
        /** 写入后该作用域内的版本号 */
        val version: Long = 0L,
        /** 失败原因（ok=false 时非空，直接给前端/工具展示） */
        val reason: String = "",
    )

    // ─────────────── 读 ───────────────

    /** 用户级活跃模型（未设置返回空） */
    fun userActive(db: Database, userId: Long): String =
        runCatching { db.getUserConfig(userId, K_ACTIVE, "") }.getOrDefault("")

    /** 全局活跃模型（未设置返回空） */
    fun globalActive(db: Database): String =
        runCatching { db.getConfig(K_ACTIVE, "") }.getOrDefault("")

    /** 全局版本号 */
    fun globalVersion(db: Database): Long =
        runCatching { db.getConfig(K_VERSION, "0").toLong() }.getOrDefault(0L)

    /** 用户级版本号 */
    fun userVersion(db: Database, userId: Long): Long =
        runCatching { db.getUserConfig(userId, K_VERSION, "0").toLong() }.getOrDefault(0L)

    /** 某用户的强制池 */
    fun pool(db: Database, userId: Long): List<String> {
        val raw = if (userId > 0) {
            val u = runCatching { db.getUserConfig(userId, K_POOL, "") }.getOrDefault("")
            if (u.isNotBlank()) u else runCatching { db.getConfig(K_POOL, "") }.getOrDefault("")
        } else {
            runCatching { db.getConfig(K_POOL, "") }.getOrDefault("")
        }
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * 把用户输入（可能只给模型名，也可能给 providerId::modelId）归一成池内的真实 key。
     * 找不到返回 null —— 调用方必须据此报错，不许静默追加。
     */
    fun normalizeKey(db: Database, userId: Long, input: String): String? {
        val want = input.trim()
        if (want.isEmpty()) return null
        val p = pool(db, userId)
        return p.firstOrNull { it == want }
            ?: p.firstOrNull { it.substringAfter("::", it) == want }
            ?: p.firstOrNull { it.substringAfter("::", it).equals(want, ignoreCase = true) }
    }

    // ─────────────── 写 ───────────────

    /**
     * 点灯。写在正确层级：
     *  - isAdmin=true  → 全站语义：写全局 + 清空所有用户级 active + 全局版本 +1
     *  - isAdmin=false → 个人语义：只写自己的 user:{id}:active_model_key + 用户版本 +1
     *
     * 校验：模型必须在池内（admin 用全局池，用户用自己的池，池空时回退全局池）。
     * setConfig 失败一律返回 ok=false，绝不静默成功。
     */
    fun setActive(db: Database, userId: Long, modelInput: String, isAdmin: Boolean): Result {
        val key = normalizeKey(db, userId, modelInput)
            ?: return Result(
                ok = false,
                reason = "模型不在强制池内：$modelInput。" +
                    "池内现有：" + pool(db, userId).joinToString(",").ifBlank { "（空）" },
            )

        return runCatching {
            if (isAdmin) {
                // ① 全局生效
                db.setConfig(K_ACTIVE, key)
                // ② 全站语义：清空所有用户级 active，否则用户级优先会把全局点灯盖掉
                val cleared = clearAllUserActive(db)
                // ③ 全局版本 +1
                val v = globalVersion(db) + 1
                db.setConfig(K_VERSION, v.toString())
                // ④ 校验真的写进去了
                val verify = db.getConfig(K_ACTIVE, "")
                if (verify != key) {
                    return@runCatching Result(false, reason = "写入校验失败：期望 $key，实际 '$verify'")
                }
                Result(true, key, "GLOBAL", v, if (cleared > 0) "已清空 $cleared 个用户级点灯" else "")
            } else {
                db.setUserConfig(userId, K_ACTIVE, key)
                val v = userVersion(db, userId) + 1
                db.setUserConfig(userId, K_VERSION, v.toString())
                val verify = db.getUserConfig(userId, K_ACTIVE, "")
                if (verify != key) {
                    return@runCatching Result(false, reason = "写入校验失败：期望 $key，实际 '$verify'")
                }
                Result(true, key, "USER", v)
            }
        }.getOrElse { e ->
            Result(false, reason = "写入异常：${e.message}")
        }
    }

    /** 清空所有 user:{id}:active_model_key（管理员点灯时用，保证全站语义生效） */
    fun clearAllUserActive(db: Database): Int {
        var n = 0
        runCatching {
            // gateway_config 是 KV 表，用户级 key 形如 user:{id}:active_model_key
            db.v2Query(
                "SELECT key FROM gateway_config WHERE key LIKE 'user:%:active_model_key'",
            ).forEach { row ->
                val k = row["key"] as? String ?: return@forEach
                if (runCatching { db.setConfig(k, "") }.isSuccess) n++
            }
        }
        return n
    }

    /** 清空当前用户点灯（恢复自动选择） */
    fun clearUserActive(db: Database, userId: Long): Boolean = runCatching {
        db.setUserConfig(userId, K_ACTIVE, "")
        db.setUserConfig(userId, K_VERSION, (userVersion(db, userId) + 1).toString())
        true
    }.getOrDefault(false)

    /** 清空全局点灯（恢复自动选择） */
    fun clearGlobalActive(db: Database): Boolean = runCatching {
        db.setConfig(K_ACTIVE, "")
        db.setConfig(K_VERSION, (globalVersion(db) + 1).toString())
        true
    }.getOrDefault(false)

    // ─────────────── 乐观锁（供后台自动任务使用） ───────────────

    /**
     * 后台自动任务写 active 前的守卫：版本变了说明用户刚点过灯，必须放弃覆盖。
     * 用法：
     *   val before = ActiveModelWriter.globalVersion(db)
     *   ... 计算候选 ...
     *   if (!ActiveModelWriter.canAutoOverride(db, 0L, isAdmin = true, expectVersion = before)) return
     *   db.setConfig("active_model_key", candidate)
     */
    fun canAutoOverride(db: Database, userId: Long, isAdmin: Boolean, expectVersion: Long): Boolean {
        val now = if (isAdmin) globalVersion(db) else userVersion(db, userId)
        return now == expectVersion
    }

    /** 后台自动任务：带乐观锁地写 active（版本不符则放弃，返回 false） */
    fun autoSetActive(
        db: Database,
        userId: Long,
        modelKey: String,
        isAdmin: Boolean,
        expectVersion: Long,
    ): Boolean {
        if (!canAutoOverride(db, userId, isAdmin, expectVersion)) return false
        return runCatching {
            if (isAdmin) {
                db.setConfig(K_ACTIVE, modelKey)
                db.setConfig(K_VERSION, (globalVersion(db) + 1).toString())
            } else {
                db.setUserConfig(userId, K_ACTIVE, modelKey)
                db.setUserConfig(userId, K_VERSION, (userVersion(db, userId) + 1).toString())
            }
            true
        }.getOrDefault(false)
    }
}