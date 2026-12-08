package com.qitong.gateway.http

import com.qitong.gateway.db.Database

/**
 * ★ v1.318.6 点灯回滚快照 —— 对齐 APP 版「点灯可一键退回」
 *
 * 綦桐原话：「点击了灯就是强制使用这个模型，不允许原来缓存，点击强制切换并使用清理缓存，并缓存好回滚用」
 *
 * 做法：
 *   · 点灯前把「当前生效的 active_model_key + forced_pool_keys」各存一份到 user:{id}:light_rollback_*，
 *     只覆盖同名键（不追加），所以同一个用户反复点灯也只会保留最新一份快照。
 *   · 回滚时把这两份快照原样写回，灯就回到上一次的状态。
 *   · 快照只在 gateway_config 里存，重启不丢（比纯内存更稳，且不膨胀：每个用户只有 2 个键）。
 */
object LightRollback {

    private const val K_ACTIVE = "active_model_key"
    private const val K_POOL = "forced_pool_keys"
    private const val K_ROLLBACK_ACTIVE = "user:%d:light_rollback_active"
    private const val K_ROLLBACK_POOL = "user:%d:light_rollback_pool"

    /** 点灯前保存回滚快照（同名键覆盖，不追加） */
    fun save(db: Database, userId: Long) {
        if (userId <= 0L) return
        val curActive = db.getUserConfig(userId, K_ACTIVE, "")
        val curPool = db.getUserConfig(userId, K_POOL, "")
        db.setUserConfig(userId, K_ROLLBACK_ACTIVE.format(userId), curActive)
        db.setUserConfig(userId, K_ROLLBACK_POOL.format(userId), curPool)
    }

    /** ★ v1.318.6 全局作用域的点灯回滚快照（管理员点灯用） */
    fun saveGlobal(db: Database) {
        val curActive = db.getConfig(K_ACTIVE, "")
        val curPool = db.getConfig(K_POOL, "")
        db.setConfig(K_ROLLBACK_ACTIVE.format(0L), curActive)
        db.setConfig(K_ROLLBACK_POOL.format(0L), curPool)
    }

    /** 回滚全局点灯 */
    fun rollbackGlobal(db: Database): Boolean {
        val ra = db.getConfig(K_ROLLBACK_ACTIVE.format(0L), "")
        val rp = db.getConfig(K_ROLLBACK_POOL.format(0L), "")
        if (ra.isBlank() && rp.isBlank()) return false
        db.setConfig(K_ACTIVE, ra)
        db.setConfig(K_POOL, rp)
        db.setConfig(K_ROLLBACK_ACTIVE.format(0L), "")
        db.setConfig(K_ROLLBACK_POOL.format(0L), "")
        return true
    }

    /** 回滚到上一次点灯前的状态（成功=true，失败=false） */
    fun rollback(db: Database, userId: Long): Boolean {
        if (userId <= 0L) return false
        val ra = db.getUserConfig(userId, K_ROLLBACK_ACTIVE.format(userId), "")
        val rp = db.getUserConfig(userId, K_ROLLBACK_POOL.format(userId), "")
        if (ra.isBlank() && rp.isBlank()) return false
        db.setUserConfig(userId, K_ACTIVE, ra)
        db.setUserConfig(userId, K_POOL, rp)
        // 清掉快照，避免重复回滚
        db.setUserConfig(userId, K_ROLLBACK_ACTIVE.format(userId), "")
        db.setUserConfig(userId, K_ROLLBACK_POOL.format(userId), "")
        return true
    }
}