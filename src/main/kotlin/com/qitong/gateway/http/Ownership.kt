/*
 * 归属校验统一层（v1.311 · P0-1 / P0-2 修复）
 *
 * ── 为什么需要它 ────────────────────────────────────────────────
 * 内置聊天 5 个接口（Main.kt 的 /api/conversations/…）只调 requireAuth，
 * 从不校验会话归属。conversations 表有 user_id，但路由层一次都没查。
 * 结果：任意登录用户拿到会话 ID 即可读/删/改名/改消息/压缩他人会话。
 *
 * ── 语义（全仓统一，不许各写各的）────────────────────────────────
 *   user_id IS NULL  → 历史遗留的公共会话，任何人都可访问（向后兼容）
 *   user_id = 自己   → 允许
 *   user_id = 别人   → 拒绝，且返回 404 而非 403（不泄露资源是否存在）
 *   管理员(admin)    → 全站可访问（保持后台管理能力）
 *   dev 角色         → 预留只读运维角色，与 admin 同等可见（当前无实例）
 *
 * ── 用法 ────────────────────────────────────────────────────────
 *   val conv = Ownership.ownedConversationOrNull(db, id, u)
 *       ?: run { AdminApi.fail(call, "会话不存在", 404); return@get }
 */
package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import com.qitong.gateway.model.Conversation
import com.qitong.gateway.model.User

object Ownership {

    /** 会话归属校验：通过返回会话，否则 null（调用方一律回 404） */
    fun ownedConversationOrNull(db: Database, convId: Long, u: User): Conversation? {
        val conv = db.getConversationById(convId) ?: return null
        return if (canAccess(u, conv.userId)) conv else null
    }

    /** 会话 + 消息双重校验：消息必须属于该会话，且会话属于该用户 */
    fun ownedMessageOrNull(db: Database, convId: Long, msgId: Long, u: User): Boolean {
        val conv = ownedConversationOrNull(db, convId, u) ?: return false
        if (!canAccess(u, conv.userId)) return false
        val msg = db.getMessageById(msgId) ?: return false
        return msg.conversationId == convId
    }

    /**
     * 通用资源归属校验（概览/读取语义，用于 providers / api_keys / qq_bots 等补了属主列的表）
     * @param ownerId 资源属主，0 表示全局资源（管理员所有）
     */
    fun canAccessResource(u: User, ownerId: Long): Boolean = when {
        ownerId == u.id             -> true      // 自己的
        ownerId == 0L               -> true      // 全局资源：所有人可读
        isAdmin(u)                  -> true      // 管理员全站可读
        else                        -> false
    }

    /** 写操作：全局资源普通用户不得改（这是凭证劫持的入口） */
    fun canWriteResource(u: User, ownerId: Long): Boolean = when {
        ownerId == u.id             -> true      // 自己的
        ownerId == 0L && isAdmin(u) -> true      // 全局资源只有管理员能改
        isAdmin(u)                  -> true      // 管理员可改任何人的
        else                        -> false
    }

    /** 可空属主版本（conversations.user_id 可为 NULL） */
    fun canAccess(u: User, resourceOwnerId: Long?): Boolean = when {
        resourceOwnerId == null     -> true      // NULL = 历史公共会话
        resourceOwnerId == u.id     -> true
        isAdmin(u)                  -> true
        else                        -> false
    }

    fun isAdmin(u: User): Boolean = u.role == "admin" || u.role == "dev"

    /** 该用户可见的 SQL 作用域：自己的 + 全局的；管理员不受限（返回 null 表示不加过滤） */
    fun readScope(u: User): String? = if (isAdmin(u)) null else "(user_id = ${u.id} OR user_id = 0)"
}
