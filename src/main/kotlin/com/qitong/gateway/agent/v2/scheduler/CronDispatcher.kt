/*
 * Agent V2 · 定时 / 心跳调度器
 *
 * 「强势」的另一半：机器人能主动找人。
 *  - 用户说「半小时后提醒我交表」→ schedule("30m", session, text)
 *  - 到点经 OutboundSessionLedger 令牌桶后主动发
 *  - 任务持久化到 cron_jobs，重启不丢
 *
 * 时间表达式支持：
 *   "30m" / "30min" / "2h" / "1d"      相对时间
 *   "2026-12-06T09:00" / "2026-12-06 09:00"  绝对时间
 *   "每天9点" / "每天 09:00"            每日重复（repeat_cron="daily:09:00"）
 *   "每周一9点"                         每周重复（repeat_cron="weekly:1:09:00"）
 */
package com.qitong.gateway.agent.v2.scheduler

import com.qitong.gateway.agent.v2.db.AgentV2Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val log = LoggerFactory.getLogger("AgentV2Cron")

class CronDispatcher(
    private val store: AgentV2Store? = null,
    /** 到点回调：sessionKey + 文本 */
    private val onFire: suspend (sessionKey: String, text: String) -> Unit,
    /** 扫描间隔（默认 15 秒，够准又不费） */
    private val tickMs: Long = 15_000,
) {
    private var scope: CoroutineScope? = null

    data class CronJob(
        val id: Long,
        val sessionKey: String,
        val text: String,
        val runAt: Long,
        val repeatCron: String? = null,
    )

    /** 启动轮询（幂等） */
    fun start() {
        if (scope != null) return
        val s = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = s
        s.launch {
            log.info("[AgentV2Cron] 定时任务轮询已启动（${tickMs}ms 一次）")
            while (isActive) {
                runCatching { tick() }
                delay(tickMs)
            }
        }
    }

    fun stop() {
        scope = null
    }

    /** 一次扫描：捞出到期任务执行，重复任务按规则排下一次 */
    private suspend fun tick() {
        val st = store ?: return
        val now = System.currentTimeMillis()
        val jobs = st.dueCrons(now, 20)
        for (row in jobs) {
            val id = (row["id"] as? Number)?.toLong() ?: continue
            val sessionKey = row["session_key"] as? String ?: continue
            val text = row["text"] as? String ?: continue
            val repeat = row["repeat_cron"] as? String
            runCatching {
                onFire(sessionKey, text)
            }.onFailure { log.warn("[AgentV2Cron] #$id 触发失败: {}", it.message) }

            if (repeat.isNullOrBlank()) {
                st.markCronFired(id)
            } else {
                // 重复任务：算下一次触发时间并原地更新
                val next = nextRunAt(repeat, now)
                if (next != null) {
                    st.markCronFired(id)
                    st.insertCron(sessionKey, text, next, repeat, "repeat")
                } else {
                    st.markCronFired(id)
                }
            }
        }
    }

    /** 排一个定时任务，返回 id；解析失败返回 -1 */
    fun schedule(at: String, sessionKey: String, text: String, createdBy: String = ""): Long {
        val (runAt, repeat) = parseTime(at) ?: return -1
        val st = store
        if (st != null) {
            return st.insertCron(sessionKey, text, runAt, repeat, createdBy)
        }
        return -1
    }

    fun cancel(id: Long): Boolean = store?.cancelCron(id) ?: false

    fun pending(sessionKey: String? = null): List<Map<String, Any?>> =
        store?.pendingCrons(sessionKey) ?: emptyList()

    /**
     * 解析时间表达式。
     * @return Pair(首次触发毫秒时间戳, 重复规则或 null)；无法解析返回 null
     */
    internal fun parseTime(expr: String): Pair<Long, String?>? {
        val e = expr.trim()
        if (e.isEmpty()) return null
        val now = LocalDateTime.now()

        // 1. 相对：30m / 2h / 1d / 45min / 30分钟 / 2小时
        Regex("^(\\d+)\\s*(m|min|分钟|分)$").find(e)?.let {
            return now.plusMinutes(it.groupValues[1].toLong())
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to null
        }
        Regex("^(\\d+)\\s*(h|小时|时)$").find(e)?.let {
            return now.plusHours(it.groupValues[1].toLong())
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to null
        }
        Regex("^(\\d+)\\s*(d|天)$").find(e)?.let {
            return now.plusDays(it.groupValues[1].toLong())
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to null
        }

        // 2. 每天 HH:mm / 每天X点
        Regex("每天\\s*(\\d{1,2})[:：点](\\d{0,2})").find(e)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: 0
            if (h > 23 || min > 59) return null
            var target = LocalDateTime.of(LocalDate.now(), LocalTime.of(h, min))
            if (target.isBefore(now)) target = target.plusDays(1)
            val rule = "daily:%02d:%02d".format(h, min)
            return target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to rule
        }

        // 3. 每周X HH:mm
        val weekMap = mapOf(
            "一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5, "六" to 6, "日" to 7, "天" to 7,
        )
        Regex("每周([一二三四五六日天])\\s*(\\d{1,2})[:：点](\\d{0,2})").find(e)?.let { m ->
            val dow = weekMap[m.groupValues[1]] ?: return null
            val h = m.groupValues[2].toIntOrNull() ?: return null
            val min = m.groupValues[3].toIntOrNull() ?: 0
            if (h > 23 || min > 59) return null
            var targetDate = LocalDate.now()
            while (targetDate.dayOfWeek.value != dow) targetDate = targetDate.plusDays(1)
            var target = LocalDateTime.of(targetDate, LocalTime.of(h, min))
            if (target.isBefore(now)) {
                targetDate = targetDate.plusWeeks(1)
                target = LocalDateTime.of(targetDate, LocalTime.of(h, min))
            }
            val rule = "weekly:$dow:%02d:%02d".format(h, min)
            return target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to rule
        }

        // 4. 绝对时间
        val absoluteFormats = listOf(
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
        )
        for (fmt in absoluteFormats) {
            val parsed = runCatching { LocalDateTime.parse(e, fmt) }.getOrNull()
            if (parsed != null) {
                return parsed.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to null
            }
        }
        // 只给日期：默认当天 09:00
        runCatching { LocalDate.parse(e, DateTimeFormatter.ofPattern("yyyy-MM-dd")) }
            .getOrNull()?.let { d ->
                return LocalDateTime.of(d, LocalTime.of(9, 0))
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to null
            }
        // 5. 纯 HH:mm（今天或明天）
        Regex("^(\\d{1,2})[:：](\\d{2})$").find(e)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: 0
            if (h > 23 || min > 59) return null
            var target = LocalDateTime.of(LocalDate.now(), LocalTime.of(h, min))
            if (target.isBefore(now)) target = target.plusDays(1)
            return target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to null
        }

        return null
    }

    /** 算重复任务的下一次触发时间 */
    internal fun nextRunAt(rule: String, fromMs: Long): Long? {
        val from = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(fromMs), ZoneId.systemDefault())
        return when {
            rule.startsWith("daily:") -> {
                val parts = rule.removePrefix("daily:").split(":")
                val h = parts.getOrNull(0)?.toIntOrNull() ?: return null
                val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                var next = LocalDateTime.of(from.toLocalDate(), LocalTime.of(h, m))
                if (!next.isAfter(from)) next = next.plusDays(1)
                next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }
            rule.startsWith("weekly:") -> {
                val parts = rule.removePrefix("weekly:").split(":")
                val dow = parts.getOrNull(0)?.toIntOrNull() ?: return null
                val h = parts.getOrNull(1)?.toIntOrNull() ?: 9
                val m = parts.getOrNull(2)?.toIntOrNull() ?: 0
                var date = from.toLocalDate()
                while (true) {
                    val candidate = LocalDateTime.of(date, LocalTime.of(h, m))
                    if (date.dayOfWeek.value == dow && candidate.isAfter(from)) {
                        return candidate.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }
                    date = date.plusDays(1)
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
            else -> null
        }
    }
}