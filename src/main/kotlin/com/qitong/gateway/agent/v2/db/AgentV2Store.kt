/*
 * Agent V2 · SQLite 记忆存储实现
 *
 * 通过 Database 的 public 包装方法（v2Query / v2Exec / v2Batch）读写，
 * 不直接碰 private 的 stmt/query（见 DEV_GUIDE 踩坑 47）。
 */
package com.qitong.gateway.agent.v2.db

import com.qitong.gateway.agent.v2.memory.MemoryStore
import com.qitong.gateway.agent.v2.memory.UserProfile
import com.qitong.gateway.agent.v2.runtime.AgentTrace
import com.qitong.gateway.agent.v2.sandbox.SandboxJob
import com.qitong.gateway.agent.v2.tool.AuditEntry
import com.qitong.gateway.db.Database

class AgentV2Store(private val db: Database) : MemoryStore {

    // ============ 画像 ============

    override suspend fun loadProfile(userId: String): UserProfile {
        val rows = db.v2Query(
            "SELECT key, value, confidence, updated_at FROM user_facts WHERE user_id=?",
            userId,
        )
        val facts = rows.mapNotNull { r ->
            val k = r["key"] as? String ?: return@mapNotNull null
            val v = r["value"] as? String ?: return@mapNotNull null
            k to UserProfile.Fact(
                key = k,
                value = v,
                confidence = (r["confidence"] as? Number)?.toDouble() ?: 1.0,
                updatedAt = (r["updated_at"] as? Number)?.toLong() ?: 0L,
            )
        }.toMap()
        return UserProfile(userId, facts)
    }

    override suspend fun upsertFacts(userId: String, facts: List<UserProfile.Fact>) {
        if (facts.isEmpty()) return
        val now = System.currentTimeMillis()
        db.v2Batch(
            "INSERT INTO user_facts (user_id, key, value, confidence, updated_at) VALUES (?,?,?,?,?) " +
                "ON CONFLICT(user_id, key) DO UPDATE SET value=excluded.value, confidence=excluded.confidence, updated_at=excluded.updated_at",
            facts.map { listOf(userId, it.key, it.value, it.confidence, now) },
        )
    }

    // ============ 会话摘要 ============

    override suspend fun getLatestSummary(sessionKey: String): String? {
        val rows = db.v2Query(
            "SELECT summary FROM session_summaries WHERE session_key=? ORDER BY ts DESC LIMIT 1",
            sessionKey,
        )
        return rows.firstOrNull()?.get("summary") as? String
    }

    override suspend fun saveSummary(sessionKey: String, summary: String, tokenBefore: Int) {
        db.v2Exec(
            "INSERT INTO session_summaries (session_key, summary, token_before, ts) VALUES (?,?,?,?)",
            sessionKey, summary, tokenBefore, System.currentTimeMillis(),
        )
        // 只保留最近 5 条摘要，防无限增长
        runCatching {
            db.v2Exec(
                "DELETE FROM session_summaries WHERE session_key=? AND id NOT IN " +
                    "(SELECT id FROM session_summaries WHERE session_key=? ORDER BY ts DESC LIMIT 5)",
                sessionKey, sessionKey,
            )
        }
    }

    // ============ 最近对话（bot_events 表承担） ============

    override suspend fun estimateSessionTokens(sessionKey: String): Int {
        val chars = db.v2QueryLong(
            "SELECT COALESCE(SUM(LENGTH(content)),0) FROM bot_events WHERE session_key=?",
            sessionKey,
        )
        // 粗算：1 token ≈ 4 字符（英文）/ 1.5 字符（中文），取 2.5 折中
        return (chars / 2.5).toInt()
    }

    override suspend fun recentTurns(sessionKey: String, n: Int): List<String> {
        val rows = db.v2Query(
            "SELECT role, content FROM bot_events WHERE session_key=? ORDER BY ts DESC, id DESC LIMIT ?",
            sessionKey, n,
        )
        return rows.reversed().mapNotNull { r ->
            val role = r["role"] as? String ?: return@mapNotNull null
            val content = r["content"] as? String ?: return@mapNotNull null
            val who = when (role) {
                "user" -> "用户"
                "agent" -> "助手"
                "tool" -> "工具"
                else -> role
            }
            "$who: ${content.take(200)}"
        }
    }

    override suspend fun appendTurn(sessionKey: String, role: String, content: String) {
        appendEvent(
            traceId = "",
            platform = sessionKey.substringBefore(":"),
            sessionKey = sessionKey,
            role = role,
            content = content,
        )
    }

    // ============ 事件流水 / trace / 沙盒 / 审批 ============

    fun appendEvent(traceId: String, platform: String, sessionKey: String, role: String, content: String) {
        runCatching {
            db.v2Exec(
                "INSERT INTO bot_events (trace_id, platform, session_key, role, content, ts) VALUES (?,?,?,?,?,?)",
                traceId, platform, sessionKey, role, content.take(8000), System.currentTimeMillis(),
            )
            // 单会话事件保留最近 500 条，防库膨胀
            db.v2Exec(
                "DELETE FROM bot_events WHERE session_key=? AND id NOT IN " +
                    "(SELECT id FROM bot_events WHERE session_key=? ORDER BY ts DESC, id DESC LIMIT 500)",
                sessionKey, sessionKey,
            )
        }
    }

    /** trace 结束落库 */
    fun saveTrace(trace: AgentTrace) {
        runCatching {
            db.v2Exec(
                "INSERT INTO agent_traces (trace_id, session_key, user_id, status, steps, total_tokens, cost, started_at, ended_at) " +
                    "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(trace_id) DO UPDATE SET " +
                    "status=excluded.status, steps=excluded.steps, total_tokens=excluded.total_tokens, cost=excluded.cost, ended_at=excluded.ended_at",
                trace.traceId, trace.sessionKey, trace.userId, trace.status.name,
                trace.steps.size, trace.totalTokens, trace.cost, trace.startedAt,
                trace.endedAt ?: System.currentTimeMillis(),
            )
            // steps 明细落 bot_events（role=step），供后台轨迹回放
            trace.steps.forEach { sr ->
                val plan = sr.plan
                val desc = when (plan) {
                    is com.qitong.gateway.agent.v2.runtime.Plan.ToolCall ->
                        "call ${plan.name} ${plan.args}"
                    is com.qitong.gateway.agent.v2.runtime.Plan.SubAgent -> "subagent ${plan.goal}"
                    is com.qitong.gateway.agent.v2.runtime.Plan.Finish -> "finish"
                    is com.qitong.gateway.agent.v2.runtime.Plan.AskUser -> "ask ${plan.question}"
                }
                val obs = sr.result?.observation?.take(500) ?: ""
                appendEvent(trace.traceId, trace.sessionKey.substringBefore(":"), trace.sessionKey,
                    "step", "#${sr.index} $desc => $obs")
            }
        }
    }

    /** 沙盒 job 落库 */
    fun saveSandboxJob(job: SandboxJob, code: String) {
        runCatching {
            db.v2Exec(
                "INSERT INTO sandbox_jobs (job_id, trace_id, lang, backend, image, cmd, stdout, stderr, exit_code, duration_ms, ts) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                job.jobId, job.traceId, job.lang, job.backend, null, code.take(4000),
                job.stdout.take(60000), job.stderr.take(20000), job.exitCode, job.durationMs,
                System.currentTimeMillis(),
            )
            // 保留最近 300 条，防膨胀
            db.v2Exec(
                "DELETE FROM sandbox_jobs WHERE job_id NOT IN (SELECT job_id FROM sandbox_jobs ORDER BY ts DESC LIMIT 300)",
            )
        }
    }

    /** 工具审计落库（复用 bot_events role=audit） */
    fun saveAudit(e: AuditEntry) {
        runCatching {
            db.v2Exec(
                "INSERT INTO bot_events (trace_id, platform, session_key, role, content, ts) VALUES (?,?,?,?,?,?)",
                e.traceId, "", "", "audit",
                "tool=${e.tool} perm=${e.perm.name} attempt=${e.attempt} args=${e.argsPreview} => ${e.outcome}",
                e.ts,
            )
        }
    }

    // ============ 主动消息会话账本 ============

    fun markOutboundSeen(sessionKey: String, platform: String, capsJson: String = "") {
        runCatching {
            db.v2Exec(
                "INSERT INTO outbound_sessions (session_key, platform, last_seen, caps_json) VALUES (?,?,?,?) " +
                    "ON CONFLICT(session_key) DO UPDATE SET last_seen=excluded.last_seen, caps_json=excluded.caps_json",
                sessionKey, platform, System.currentTimeMillis(), capsJson,
            )
        }
    }

    fun hasOutboundSession(sessionKey: String): Boolean =
        db.v2QueryLong("SELECT COUNT(*) FROM outbound_sessions WHERE session_key=?", sessionKey) > 0

    // ============ 定时任务持久化 ============

    fun insertCron(sessionKey: String, text: String, runAt: Long, repeatCron: String?, createdBy: String): Long {
        db.v2Exec(
            "INSERT INTO cron_jobs (session_key, text, run_at, repeat_cron, created_by, fired) VALUES (?,?,?,?,?,0)",
            sessionKey, text, runAt, repeatCron, createdBy,
        )
        return db.v2QueryLong("SELECT COALESCE(MAX(id),0) FROM cron_jobs")
    }

    fun dueCrons(now: Long, limit: Int = 20): List<Map<String, Any?>> =
        db.v2Query(
            "SELECT id, session_key, text, run_at, repeat_cron FROM cron_jobs WHERE fired=0 AND run_at<=? ORDER BY run_at LIMIT ?",
            now, limit,
        )

    fun markCronFired(id: Long) {
        db.v2Exec("UPDATE cron_jobs SET fired=1 WHERE id=?", id)
    }

    fun cancelCron(id: Long): Boolean =
        db.v2Exec("DELETE FROM cron_jobs WHERE id=? AND fired=0", id)

    fun pendingCrons(sessionKey: String? = null): List<Map<String, Any?>> =
        if (sessionKey == null) {
            db.v2Query("SELECT id, session_key, text, run_at, repeat_cron FROM cron_jobs WHERE fired=0 ORDER BY run_at")
        } else {
            db.v2Query(
                "SELECT id, session_key, text, run_at, repeat_cron FROM cron_jobs WHERE fired=0 AND session_key=? ORDER BY run_at",
                sessionKey,
            )
        }

    // ============ 后台查询（轨迹回放） ============

    fun recentTraces(limit: Int = 50): List<Map<String, Any?>> =
        db.v2Query(
            "SELECT trace_id, session_key, user_id, status, steps, total_tokens, cost, started_at, ended_at " +
                "FROM agent_traces ORDER BY started_at DESC LIMIT ?",
            limit,
        )

    fun traceSteps(traceId: String): List<Map<String, Any?>> =
        db.v2Query(
            "SELECT role, content, ts FROM bot_events WHERE trace_id=? ORDER BY ts, id",
            traceId,
        )

    fun recentSandboxJobs(limit: Int = 50): List<Map<String, Any?>> =
        db.v2Query(
            "SELECT job_id, trace_id, lang, backend, exit_code, duration_ms, ts, stdout, stderr " +
                "FROM sandbox_jobs ORDER BY ts DESC LIMIT ?",
            limit,
        )

    fun listFacts(userId: String): List<Map<String, Any?>> =
        db.v2Query(
            "SELECT key, value, confidence, updated_at FROM user_facts WHERE user_id=? ORDER BY confidence DESC",
            userId,
        )

    fun deleteFact(userId: String, key: String): Boolean =
        db.v2Exec("DELETE FROM user_facts WHERE user_id=? AND key=?", userId, key)
}