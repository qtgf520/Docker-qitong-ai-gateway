package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import com.qitong.gateway.model.AiModel

/**
 * ★ v1.318.16 模型可见性统一判定（根因修复）
 *
 * 背景（线上实测）：
 *   /v1/models 与转发侧原来各自写死一套过滤条件 `isPublic || ownerId==自己 || authorized`，
 *   而「服务商同步模型」(syncProviderModels) 入库时没有写归属 → 线上 39 个已启用模型
 *   成了 owner_id=0 且 is_public=0 的「无主私密」状态：管理员看得到，普通用户的 API Key 一条都看不到
 *   （同一个库，管理员 57 条 / 普通 key 18 条）。
 *
 * 语义收敛为五条（一处判定，全局复用，避免又多一处各写各的）：
 *   1. 管理员：全部可见；
 *   2. 无属主请求（ownerId<=0，本地/免 key/无属主 key）：沿袭老行为全部可见；
 *   3. 公用模型（is_public=1）：所有人可见；
 *   4. 私有模型：仅属主本人 + 被授权用户可见；
 *   5. **系统模型（owner_id=0）默认对所有用户可见**——它没有归属任何用户，是站点公共资源。
 *      可用 gateway_config 的 system_model_visible=false 关掉（回退到老的严格口径）。
 */
object ModelVisibility {

    /** 系统模型（owner_id=0）是否对全体用户开放，默认开放 */
    fun systemModelsVisible(database: Database): Boolean =
        database.getConfig("system_model_visible", "true").toBoolean()

    /**
     * 该模型对「这条请求的身份」是否可见。
     * @param ownerId 请求身份的用户 id（<=0 表示无属主/本地请求）
     * @param isAdmin 是否管理员
     */
    fun canSee(database: Database, m: AiModel, ownerId: Long, isAdmin: Boolean): Boolean {
        if (isAdmin) return true
        if (ownerId <= 0) return true
        if (m.isPublic) return true
        if (m.ownerId == ownerId) return true
        if (m.authorizedUsers.contains(ownerId)) return true
        if (m.ownerId == 0L && systemModelsVisible(database)) return true
        return false
    }
}
