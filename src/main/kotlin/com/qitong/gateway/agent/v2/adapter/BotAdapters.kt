/*
 * Agent V2 · QQ 官方适配器
 *
 * 只做协议 ↔ Unified 翻译：
 *  - parseInbound：把 QQ 官方事件 Map 解析成 UnifiedBotEvent
 *  - send：调现有 QqBotManager（sendToUserC2C / sendActiveGreetToGroup）
 *
 * 设计约束：
 *  - sessionKey 规则：qqofficial:group:{groupOpenid} / qqofficial:private:{userOpenid}
 *  - perm 映射：绑定账号 role=admin/agent → ADMIN；主人 openid → OWNER；其余 MEMBER
 *  - 群聊消息若带原文 @ 前缀（"<@!xxx>"）先剥掉，否则模型会把 @ 当正文
 */
package com.qitong.gateway.agent.v2.adapter

import com.qitong.gateway.agent.v2.pipeline.Perm
import com.qitong.gateway.agent.v2.pipeline.Seg
import com.qitong.gateway.agent.v2.pipeline.UnifiedBotEvent
import com.qitong.gateway.db.Database
import java.util.UUID

class QQOfficialAdapter(
    private val db: Database,
    /** 主人 openid 集合（OWNER） */
    private val ownerOpenids: Set<String> = emptySet(),
    /** 允许响应 / 不 @ 也响应的群（空 = 都要求 @） */
    private val allowedGroups: Set<String> = emptySet(),
    /** 发送实现（由 Bootstrap 注入现有 QqBotManager 的调用） */
    private val sender: QQSender,
) : PlatformAdapter {

    override val platform: Platform = Platform.QQ_OFFICIAL
    override val caps: PlatformCapability = PlatformCapability.QQ_OFFICIAL

    /** 发送能力抽象（便于单测替换，也避免直接耦合 QqBotManager 的 3000 行类） */
    interface QQSender {
        fun sendToGroup(groupOpenid: String, text: String, msgId: String? = null): Boolean
        fun sendToUser(userOpenid: String, text: String): Boolean
        fun recallGroup(groupOpenid: String, messageId: String): Boolean
    }

    override fun isReady(): Boolean = runCatching {
        db.getQqBots().any { (it["enabled"] as? Boolean) == true }
    }.getOrDefault(false)

    override fun parseInbound(raw: Any): UnifiedBotEvent? {
        // 直接传项目内部消息对象（QQ 入站回调已解析好，免二次转换）
        when (raw) {
            is com.qitong.gateway.qq.QqGroupMessage -> {
                val text = stripAtTags(raw.content)
                if (text.isBlank()) return null
                return UnifiedBotEvent(
                    platform = platform,
                    sessionKey = "${platform.keyPrefix}:group:${raw.groupOpenid}",
                    userId = raw.memberOpenid,
                    userNick = raw.memberName.ifBlank { null },
                    groupId = raw.groupOpenid,
                    perm = permOf(raw.memberOpenid),
                    segments = buildList {
                        if (raw.isAt) add(Seg.At("me"))
                        add(Seg.Text(text))
                    },
                    caps = caps,
                    traceId = genTraceId(raw.memberOpenid),
                    messageId = raw.msgId,
                )
            }
            is com.qitong.gateway.qq.QqC2cMessage -> {
                if (raw.content.isBlank()) return null
                return UnifiedBotEvent(
                    platform = platform,
                    sessionKey = "${platform.keyPrefix}:private:${raw.userOpenid}",
                    userId = raw.userOpenid,
                    perm = permOf(raw.userOpenid),
                    segments = listOf(Seg.Text(raw.content)),
                    caps = caps,
                    traceId = genTraceId(raw.userOpenid),
                    messageId = raw.msgId,
                )
            }
        }

        @Suppress("UNCHECKED_CAST")
        val m = raw as? Map<String, Any?> ?: return null
        val eventType = (m["eventType"] as? String) ?: (m["t"] as? String) ?: return null

        val ts = (m["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis()
        val msgId = m["id"] as? String

        return when (eventType) {
            "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" -> {
                val groupOpenid = m["groupOpenid"] as? String
                    ?: (m["group_openid"] as? String) ?: return null
                @Suppress("UNCHECKED_CAST")
                val author = m["author"] as? Map<String, Any?>
                val userId = (author?.get("memberOpenid") as? String)
                    ?: (author?.get("member_openid") as? String) ?: return null
                val rawContent = (m["content"] as? String).orEmpty()
                val text = stripAtTags(rawContent)
                if (text.isBlank()) return null

                UnifiedBotEvent(
                    platform = platform,
                    sessionKey = "${platform.keyPrefix}:group:$groupOpenid",
                    userId = userId,
                    groupId = groupOpenid,
                    perm = permOf(userId),
                    segments = buildList {
                        add(Seg.At("me"))
                        add(Seg.Text(text))
                    },
                    caps = caps,
                    traceId = genTraceId(userId),
                    messageId = msgId,
                    timestamp = ts,
                )
            }
            "C2C_MESSAGE_CREATE", "DIRECT_MESSAGE_CREATE" -> {
                @Suppress("UNCHECKED_CAST")
                val author = m["author"] as? Map<String, Any?>
                val userId = (author?.get("userOpenid") as? String)
                    ?: (author?.get("user_openid") as? String) ?: return null
                val content = (m["content"] as? String).orEmpty()
                if (content.isBlank()) return null

                UnifiedBotEvent(
                    platform = platform,
                    sessionKey = "${platform.keyPrefix}:private:$userId",
                    userId = userId,
                    perm = permOf(userId),
                    segments = listOf(Seg.Text(content)),
                    caps = caps,
                    traceId = genTraceId(userId),
                    messageId = msgId,
                    timestamp = ts,
                )
            }
            else -> null // 好友申请、频道事件等暂不接管
        }
    }

    override suspend fun send(msg: OutboundMessage): SendResult {
        val text = msg.text
        if (text.isBlank()) return SendResult(false, error = "空消息")
        val kind = sessionKeyKind(msg.sessionKey)
        val target = msg.sessionKey.substringAfterLast(":")
        return try {
            val ok = when (kind) {
                "group" -> sender.sendToGroup(target, text)
                "private" -> sender.sendToUser(target, text)
                else -> false
            }
            if (ok) SendResult(true) else SendResult(false, error = "QQ 发送返回失败（检查机器人状态/配额）")
        } catch (e: Exception) {
            SendResult(false, error = "QQ 发送异常：${e.message}")
        }
    }

    override suspend fun recall(sessionKey: String, messageId: String): Boolean =
        runCatching {
            val group = sessionKey.substringAfterLast(":")
            sender.recallGroup(group, messageId)
        }.getOrDefault(false)

    // ===== 内部 =====

    private fun sessionKeyKind(sessionKey: String): String =
        if (sessionKey.contains(":group:")) "group" else "private"

    /** perm 映射：主人 → OWNER；绑定账号 admin/agent → ADMIN；其余 MEMBER */
    private fun permOf(openid: String): Perm {
        if (openid in ownerOpenids) return Perm.OWNER
        val bound = runCatching { db.getQqBoundUser(openid) }.getOrNull()
        val role = bound?.role
        return if (role == "admin" || role == "agent") Perm.ADMIN else Perm.MEMBER
    }

    /** 剥掉 QQ 的 @ 标记（<@!12345> 或 @机器人名 前缀） */
    private fun stripAtTags(content: String): String =
        content.replace(Regex("<@!?\\d+>"), "").trimStart()

    private fun genTraceId(openid: String): String =
        "qqo-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(4)}"
}

/**
 * 微信 ilink 适配器
 *
 * 微信用途特殊：主动消息频率极严（caps.proactiveRatePerMinute=2），
 * 发送前务必过 OutboundSessionLedger 令牌桶。
 */
class WeChatIlinkAdapter(
    private val db: Database,
    private val ownerWxids: Set<String> = emptySet(),
    private val sender: WxSender,
) : PlatformAdapter {

    override val platform: Platform = Platform.WECHAT_ILINK
    override val caps: PlatformCapability = PlatformCapability.WECHAT_ILINK

    interface WxSender {
        fun sendToUser(wxid: String, text: String): Boolean
    }

    override fun isReady(): Boolean = runCatching {
        db.getWeixinBots().any { it.enabled }
    }.getOrDefault(false)

    override fun parseInbound(raw: Any): UnifiedBotEvent? {
        if (raw is com.qitong.gateway.weixin.WeixinMessage) {
            if (raw.content.isBlank()) return null
            val groupId = raw.groupOpenid.ifBlank { null }
            return if (raw.isGroup || groupId != null) {
                UnifiedBotEvent(
                    platform = platform,
                    sessionKey = "${platform.keyPrefix}:group:${groupId ?: raw.from}",
                    userId = raw.from,
                    groupId = groupId ?: raw.from,
                    perm = permOf(raw.from),
                    segments = listOf(Seg.Text(stripGroupPrefix(raw.content))),
                    caps = caps,
                    traceId = genTraceId(raw.from),
                    messageId = raw.msgId,
                )
            } else {
                UnifiedBotEvent(
                    platform = platform,
                    sessionKey = "${platform.keyPrefix}:private:${raw.from}",
                    userId = raw.from,
                    perm = permOf(raw.from),
                    segments = listOf(Seg.Text(raw.content)),
                    caps = caps,
                    traceId = genTraceId(raw.from),
                    messageId = raw.msgId,
                )
            }
        }

        @Suppress("UNCHECKED_CAST")
        val m = raw as? Map<String, Any?> ?: return null
        // 兼容 ilink 长轮询返回的字段名
        val fromUser = (m["fromUser"] as? String)
            ?: (m["wxid"] as? String)
            ?: (m["from_user"] as? String) ?: return null
        val content = (m["content"] as? String) ?: (m["text"] as? String) ?: return null
        if (content.isBlank()) return null

        val groupId = (m["groupId"] as? String) ?: (m["room_id"] as? String)
        val isGroup = groupId != null || fromUser.endsWith("@chatroom")

        return if (isGroup) {
            val gid = groupId ?: fromUser
            // 群消息真实发送人常在前缀 "wxid_xxx:\n" 里
            val realSender = (m["realSender"] as? String) ?: fromUser
            val body = stripGroupPrefix(content)
            if (body.isBlank()) return null
            UnifiedBotEvent(
                platform = platform,
                sessionKey = "${platform.keyPrefix}:group:$gid",
                userId = realSender,
                groupId = gid,
                perm = permOf(realSender),
                segments = listOf(Seg.Text(body)),
                caps = caps,
                traceId = genTraceId(realSender),
                messageId = m["messageId"] as? String,
            )
        } else {
            UnifiedBotEvent(
                platform = platform,
                sessionKey = "${platform.keyPrefix}:private:$fromUser",
                userId = fromUser,
                perm = permOf(fromUser),
                segments = listOf(Seg.Text(content)),
                caps = caps,
                traceId = genTraceId(fromUser),
                messageId = m["messageId"] as? String,
            )
        }
    }

    override suspend fun send(msg: OutboundMessage): SendResult {
        val text = msg.text
        if (text.isBlank()) return SendResult(false, error = "空消息")
        // ilink 目前只支持单聊发送；群发退化到「发群 id」（由下层处理）
        val target = msg.sessionKey.substringAfterLast(":")
        return try {
            val ok = sender.sendToUser(target, text)
            if (ok) SendResult(true) else SendResult(false, error = "微信发送失败（机器人离线/额度限制）")
        } catch (e: Exception) {
            SendResult(false, error = "微信发送异常：${e.message}")
        }
    }

    private fun permOf(wxid: String): Perm =
        if (wxid in ownerWxids) Perm.OWNER else Perm.MEMBER

    private fun stripGroupPrefix(content: String): String =
        content.substringAfter(":\n", content).trim()

    private fun genTraceId(wxid: String): String =
        "ilink-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(4)}"
}