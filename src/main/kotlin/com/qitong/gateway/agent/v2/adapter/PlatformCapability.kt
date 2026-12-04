/*
 * Agent V2 · 平台能力声明
 *
 * 让 AgentLoop 知道「这个平台能不能干这事」，不能干就别承诺。
 * （不能发图就别回「我给你发张图」，这是 Agent 可信度的基础）
 */
package com.qitong.gateway.agent.v2.adapter

/** 支持的平台 */
enum class Platform {
    QQ_OFFICIAL,    // QQ 官方机器人
    ONEBOT,         // OneBot 协议（NapCat / go-cqhttp），预留
    WECHAT_ILINK,   // 微信 ilink Bot
    OFFICIAL_ACCOUNT; // 微信公众号

    val displayName: String
        get() = when (this) {
            QQ_OFFICIAL -> "QQ官方"
            ONEBOT -> "OneBot"
            WECHAT_ILINK -> "微信ilink"
            OFFICIAL_ACCOUNT -> "公众号"
        }

    /** sessionKey 前缀（adapter 注册表按此前缀路由） */
    val keyPrefix: String
        get() = when (this) {
            QQ_OFFICIAL -> "qqofficial"
            ONEBOT -> "onebot"
            WECHAT_ILINK -> "ilink"
            OFFICIAL_ACCOUNT -> "mp"
        }

    companion object {
        fun fromKey(sessionKey: String): Platform? {
            val p = sessionKey.substringBefore(":")
            return entries.firstOrNull { it.keyPrefix == p }
        }
    }
}

/**
 * 平台能力声明。
 */
data class PlatformCapability(
    val canSendImage: Boolean = false,
    val canSendVoice: Boolean = false,
    val canSendFile: Boolean = false,
    val canRecall: Boolean = false,        // 撤回
    val canAt: Boolean = false,            // @ 某人
    val canProactiveSend: Boolean = false, // 主动发消息（不等用户先说）
    val canGroupManage: Boolean = false,   // 群管（踢人 / 禁言）
    val maxMsgLength: Int = 2000,          // 单条最大长度，超了要分段
    /** 主动消息频率限制：每分钟最多几条（微信 ilink 很严） */
    val proactiveRatePerMinute: Int = 0,
) {
    /** 给系统提示词用的人话描述 */
    fun toPromptText(): String = buildString {
        append("单条最多 $maxMsgLength 字")
        if (canSendImage) append("、可发图")
        if (canSendVoice) append("、可发语音")
        if (canSendFile) append("、可发文件")
        if (canRecall) append("、可撤回")
        if (canAt) append("、可@人")
        if (canProactiveSend) append("、可在用户没说话时主动发(${proactiveRatePerMinute}/分上限)")
        if (!canSendImage && !canSendVoice) append("、不能发图/语音（不要承诺）")
    }

    companion object {
        val QQ_OFFICIAL = PlatformCapability(
            canSendImage = true, canSendVoice = true, canSendFile = true,
            canRecall = true, canAt = true, canProactiveSend = true,
            canGroupManage = true, maxMsgLength = 2000, proactiveRatePerMinute = 5,
        )
        val WECHAT_ILINK = PlatformCapability(
            canSendImage = true, canSendVoice = false, canSendFile = false,
            canRecall = false, canAt = false, canProactiveSend = true,
            canGroupManage = false, maxMsgLength = 4000, proactiveRatePerMinute = 2,
        )
        val OFFICIAL_ACCOUNT = PlatformCapability(
            canSendImage = true, canSendVoice = true, canSendFile = false,
            canRecall = false, canAt = false, canProactiveSend = true, // 需 48h 内互动
            canGroupManage = false, maxMsgLength = 2048, proactiveRatePerMinute = 1,
        )
        val ONEBOT = PlatformCapability(
            canSendImage = true, canSendVoice = true, canSendFile = true,
            canRecall = true, canAt = true, canProactiveSend = true,
            canGroupManage = true, maxMsgLength = 3000, proactiveRatePerMinute = 10,
        )

        fun of(p: Platform): PlatformCapability = when (p) {
            Platform.QQ_OFFICIAL -> QQ_OFFICIAL
            Platform.WECHAT_ILINK -> WECHAT_ILINK
            Platform.OFFICIAL_ACCOUNT -> OFFICIAL_ACCOUNT
            Platform.ONEBOT -> ONEBOT
        }
    }
}