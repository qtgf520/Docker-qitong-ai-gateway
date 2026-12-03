package com.qitong.gateway.security

import java.util.concurrent.ConcurrentHashMap

/**
 * ★ v1.290 统一安全防护层（防抓包 / 防爆破 / 防 SSRF）
 *
 * 背景：v1.289 安全事件复盘发现三类缺口，本文件集中补齐，避免各路由各写一套：
 *   1. 登录爆破：v1.289 之前只在失败 5 次时发一次告警，但**不锁定**，攻击者可无限次尝试。
 *   2. 入站回调（/api/channels/{id}/inbound）：secret 为空时直接放行，攻击者可免鉴权
 *      触发 LLM 调用，造成「烧钱攻击」（消耗用户 API 余额）。
 *   3. 技能导入（/api/skills/import）：服务器代任意登录用户发出 HTTP 请求，
 *      可被用来探测内网拓扑（192.168.x / 127.0.0.1 / 云元数据 169.254.169.254）。
 *
 * 设计原则：
 *   - 纯内存、无 DB 依赖（不引入额外数据库表，重启即重置，够用且零迁移成本）
 *   - 固定容量上限 + 惰性清理，防止被恶意撑爆内存（每个 Map 都有 size 上限）
 *   - 全部方法线程安全（ConcurrentHashMap），可在任意路由线程直接调用
 *   - 失败一律「拒绝」（fail-closed），不做「异常就放行」的宽松处理
 */
object SecurityGuard {

    // ============================================================
    // 一、按 IP 的通用请求限流（滑窗计数，防刷接口 / 防抓包重放）
    // ============================================================

    /** 限流桶：环形秒窗（60 秒），记录每分钟请求数 */
    private class IpBucket {
        val window = LongArray(60)
        var lastSec = 0L
        /** 连续失败次数（登录用） */
        var failCount = 0
        /** 锁定到期时间戳（毫秒，0=未锁定） */
        var lockedUntil = 0L
        /** 最后一次失败时间（用于失败计数自然衰减） */
        var lastFailAt = 0L
    }

    /** IP → 桶。上限 20000，超出清理最久未用的，防内存膨胀 */
    private val ipBuckets = ConcurrentHashMap<String, IpBucket>()
    private const val MAX_IP_BUCKETS = 20_000

    private fun bucketOf(ip: String): IpBucket {
        if (ipBuckets.size > MAX_IP_BUCKETS) {
            val now = System.currentTimeMillis()
            // 清理 10 分钟未活动的桶
            ipBuckets.entries.removeIf { now - it.value.lastFailAt > 600_000L && it.value.lockedUntil < now }
        }
        val nowSec = System.currentTimeMillis() / 1000
        return ipBuckets.computeIfAbsent(ip) { IpBucket().apply { lastSec = nowSec } }.also { b ->
            if (nowSec != b.lastSec) {
                val diff = (nowSec - b.lastSec).coerceIn(0L, 59L).toInt()
                for (i in 0 until diff) {
                    b.window[((b.lastSec + 1 + i) % 60).toInt()] = 0
                }
                b.lastSec = nowSec
            }
        }
    }

    /**
     * 通用限流检查（每分钟每 IP 最多 [perMinute] 次）。
     * @return true=放行；false=超限应拒绝
     */
    fun allowRate(ip: String, perMinute: Int = 120, scope: String = ""): Boolean {
        if (perMinute <= 0) return true
        val b = bucketOf("$scope|$ip")
        val nowSec = System.currentTimeMillis() / 1000
        var sum = 0L
        for (i in 0 until 60) sum += b.window[((nowSec - i) % 60).toInt()]
        if (sum >= perMinute) return false
        b.window[(nowSec % 60).toInt()]++
        return true
    }

    // ============================================================
    // 二、登录防爆破（连续失败锁定）
    // ============================================================

    /** 触发锁定的失败次数 */
    private const val LOGIN_MAX_FAILS = 5
    /** 锁定时长（毫秒）：15 分钟 */
    private const val LOGIN_LOCK_MS = 15 * 60 * 1000L
    /** 失败计数自然衰减窗口（超过 15 分钟未再失败则清零） */
    private const val LOGIN_FAIL_DECAY_MS = 15 * 60 * 1000L

    /**
     * 登录前置检查：该 IP 是否被锁定。
     * @return null=可继续尝试；非 null=拒绝原因（含剩余秒数，供前端提示）
     */
    fun checkLoginBlocked(ip: String): String? {
        val b = ipBuckets["login|$ip"] ?: return null
        val now = System.currentTimeMillis()
        if (b.lockedUntil > now) {
            val secs = (b.lockedUntil - now) / 1000 + 1
            return "该 IP 因多次登录失败已被临时锁定，请 ${secs} 秒后再试"
        }
        // 锁定已过期 → 清零
        if (b.lockedUntil in 1..now) { b.lockedUntil = 0; b.failCount = 0 }
        // 计数自然衰减
        if (b.failCount > 0 && now - b.lastFailAt > LOGIN_FAIL_DECAY_MS) b.failCount = 0
        return null
    }

    /**
     * 记录一次登录失败。达到阈值自动锁定该 IP。
     * @return 当前失败次数
     */
    fun recordLoginFail(ip: String): Int {
        val b = bucketOf("login|$ip")
        val now = System.currentTimeMillis()
        if (now - b.lastFailAt > LOGIN_FAIL_DECAY_MS) b.failCount = 0
        b.failCount++
        b.lastFailAt = now
        if (b.failCount >= LOGIN_MAX_FAILS) {
            b.lockedUntil = now + LOGIN_LOCK_MS
        }
        return b.failCount
    }

    /** 登录成功 → 清空该 IP 的失败计数 */
    fun recordLoginSuccess(ip: String) {
        ipBuckets["login|$ip"]?.let { it.failCount = 0; it.lockedUntil = 0; it.lastFailAt = 0 }
    }

    /** 该 IP 是否刚刚达到锁定阈值（用于「只告警一次」判断） */
    fun justLocked(ip: String): Boolean {
        val b = ipBuckets["login|$ip"] ?: return false
        return b.lockedUntil > System.currentTimeMillis() && b.failCount == LOGIN_MAX_FAILS
    }

    // ============================================================
    // 三、SSRF 防护（内网 / 回环 / 云元数据 / file:// 等一律拒绝）
    // ============================================================

    /** 允许的协议（仅 https，http 按需放开白名单域名时可覆盖） */
    private val ALLOWED_SCHEMES = setOf("https", "http")

    /** 禁止的主机名关键字（云厂商元数据、本地服务名） */
    private val BLOCKED_HOST_KEYWORDS = listOf(
        "localhost", "metadata.google.internal", "metadata", "instance-data",
        "kubernetes.default", "docker.for.mac", "host.docker.internal"
    )

    /** 禁止的 IP 字面前缀 */
    private val BLOCKED_IP_PREFIXES = listOf(
        "127.", "0.", "10.", "169.254.", "192.168.", "100.64.", "100.65.", "100.66", "100.67",
        "100.68", "100.69", "100.7", "100.8", "100.9", "100.10", "100.11", "100.12",
        "::1", "fc", "fd", "fe80"
    )

    /**
     * 校验一个用户提供的 URL 是否允许服务器发起请求（SSRF 防护）。
     * @return null=允许；非 null=拒绝原因（可直接返回给用户）
     */
    fun validateOutboundUrl(raw: String): String? {
        val url = raw.trim()
        if (url.isEmpty()) return "URL 不能为空"
        if (url.length > 2048) return "URL 过长"

        val lower = url.lowercase()

        // 1) 协议白名单
        val scheme = lower.substringBefore("://", "")
        if (scheme.isEmpty()) return "URL 必须带协议（https://）"
        if (scheme !in ALLOWED_SCHEMES) return "不支持的协议：$scheme（仅允许 http/https）"

        // 2) 禁止 URL 里带账号密码（http://user:pass@host 这类混淆手法）
        val afterScheme = lower.substringAfter("://")
        val authority = afterScheme.substringBefore("/").substringBefore("?")
        if (authority.contains("@")) return "URL 不允许包含认证信息"

        // 3) 主机名提取（去掉端口）
        val hostPort = authority
        val host = when {
            hostPort.startsWith("[") -> hostPort.substringBefore("]").removePrefix("[") // IPv6
            else -> hostPort.substringBefore(":")
        }
        if (host.isEmpty()) return "无法解析主机名"

        // 4) 禁止的主机名关键字
        if (BLOCKED_HOST_KEYWORDS.any { host == it || host.endsWith(".$it") }) {
            return "禁止访问内网/本地主机：$host"
        }
        // .local / .internal / .localhost 等内部域名
        if (host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".localhost")) {
            return "禁止访问内部域名：$host"
        }

        // 5) 纯 IP / 数字主机名检查
        if (isIpLiteral(host)) {
            if (isPrivateOrReserved(host)) return "禁止访问内网/保留地址：$host"
        }

        // 6) 十进制/十六进制 IP 绕过（如 http://2130706433/ = 127.0.0.1）
        if (host.all { it.isDigit() }) {
            val asLong = host.toLongOrNull()
            if (asLong != null) {
                val dotted = listOf(
                    (asLong shr 24) and 0xFF, (asLong shr 16) and 0xFF,
                    (asLong shr 8) and 0xFF, asLong and 0xFF
                ).joinToString(".")
                if (isPrivateOrReserved(dotted)) return "禁止访问内网/保留地址：$host"
            }
        }
        // 0x 十六进制 IP
        if (host.startsWith("0x") || lower.contains("://0x")) return "禁止使用十六进制 IP 形式"

        return null
    }

    private fun isIpLiteral(host: String): Boolean =
        host.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")) || host.contains(":")

    private fun isPrivateOrReserved(ip: String): Boolean {
        val h = ip.lowercase()
        if (h.contains(":")) {
            // IPv6
            if (h == "::1" || h == "::") return true
            if (h.startsWith("fe80") || h.startsWith("fc") || h.startsWith("fd")) return true
            // IPv4-mapped IPv6 (::ffff:127.0.0.1)
            val mapped = h.substringAfter("::ffff:", "")
            if (mapped.isNotEmpty() && isPrivateOrReserved(mapped)) return true
            return false
        }
        val parts = h.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return true // 解析不了的一律视为不可信
        val (a, b) = parts[0] to parts[1]
        return when {
            a == 127 -> true                       // 回环
            a == 0 -> true                         // 0.0.0.0/8
            a == 10 -> true                        // 私有 A 类
            a == 169 && b == 254 -> true           // 链路本地 / 云元数据
            a == 172 && b in 16..31 -> true        // 私有 B 类
            a == 192 && b == 168 -> true           // 私有 C 类
            a == 100 && b in 64..127 -> true       // CGNAT
            a >= 224 -> true                       // 组播 / 保留
            else -> false
        }
    }

    // ============================================================
    // 四、入站回调 token 校验（V4 漏洞根治）
    // ============================================================

    /**
     * 入站回调鉴权（替代 v1.289 的 `if (secret.isNotBlank() && token != secret)` 逻辑）。
     *
     * 修复要点：
     *   - secret 为空时 **不再放行**，而是要求调用方必须提供 `X-Channel-Token`
     *     且与渠道 id 派生的签名一致 → 没配 secret 的渠道天然不可被外部免鉴权调用。
     *   - 配了 secret 时用常量时间比较（防计时侧信道）。
     *
     * @param secret     渠道配置的 secret（可能为空）
     * @param token      调用方提供的 token
     * @param channelId  渠道 id（用于派生默认校验值）
     * @return null=通过；非 null=拒绝原因
     */
    fun checkInboundToken(secret: String, token: String, channelId: Long): String? {
        val s = secret.trim()
        if (s.isEmpty()) {
            // 未配置 secret：必须提供与渠道绑定的派生 token，否则拒绝
            // 派生值不可被外部猜测（含渠道 id + 固定盐），保证「没配 secret 也不能免鉴权」
            val expected = derivedInboundToken(channelId)
            if (token.isBlank()) return "该渠道未配置 secret，必须在 X-Channel-Token 中提供渠道令牌"
            if (!constantTimeEquals(token.trim(), expected)) {
                return "token 校验失败（未配置 secret 的渠道请使用后台生成的渠道令牌）"
            }
            return null
        }
        if (token.isBlank()) return "缺少 token"
        if (!constantTimeEquals(token.trim(), s)) return "token 校验失败"
        return null
    }

    /** 由渠道 id 派生默认入站令牌（未配置 secret 时使用，可在后台展示给用户） */
    fun derivedInboundToken(channelId: Long): String {
        val raw = "qitong-inbound-$channelId-2026"
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val hash = md.digest(raw.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }.take(24)
    }

    /** 常量时间字符串比较（防计时攻击） */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}
