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
     * ★ v1.318.23 系统密钥（api_keys.owner_id=0，如「群友接入-user权限」）是否给全量访问。
     * 默认 **false**：系统密钥不再等于「无属主=全部可见」，而是按普通用户视角（公用 + 系统模型）。
     * 需要临时回退老行为时改 gateway_config：system_key_full_access=true（无需重启，实时读配置）。
     */
    fun systemKeysFullAccess(database: Database): Boolean =
        database.getConfig("system_key_full_access", "false").toBoolean()

    /**
     * ★ v1.318.23 匿名/系统密钥视角：只给「公用模型」+「系统模型（owner_id=0）」。
     * 绝不能把别人的私有模型漏出去（v1.318.23 线上实测：owner_id=0 的 key 原来拿到全部 16 个模型）。
     */
    fun canSeeAnon(database: Database, m: AiModel): Boolean {
        if (m.isPublic) return true
        if (m.ownerId == 0L && systemModelsVisible(database)) return true
        return false
    }

    /**
     * 该模型对「这条请求的身份」是否可见。
     * @param ownerId 请求身份的用户 id（<=0 表示无属主/本地请求）
     * @param isAdmin 是否管理员
     * @param sharedKey 本次请求是否携带了「系统共享密钥」（api_keys.owner_id=0，有 key 但无属主）。
     *   ★ v1.318.23 新增：必须与「本地/内部免 key 请求」区分开——
     *     前者在线上是发给群友用的共享 key，绝不能看到别人的私有模型；
     *     后者是网关自身回环调用（聊天 SSE、沙盒、心跳），无身份，沿袭老行为全放行。
     */
    fun canSee(database: Database, m: AiModel, ownerId: Long, isAdmin: Boolean, sharedKey: Boolean = false): Boolean {
        if (isAdmin) return true
        if (ownerId <= 0) {
            if (!sharedKey) return true
            if (systemKeysFullAccess(database)) return true
            return canSeeAnon(database, m)
        }
        if (m.isPublic) return true
        if (m.ownerId == ownerId) return true
        if (m.authorizedUsers.contains(ownerId)) return true
        if (m.ownerId == 0L && systemModelsVisible(database)) return true
        return false
    }
}
