/*
 * Agent 执行轨迹回放（v1.311 · C 线 Step7-8）
 *
 * ── 关键判断：数据已经有，缺的是「读出来 + 画出来」 ──────────────
 * agent_traces（trace_id/session_key/user_id/status/steps/...）存每次运行的元信息，
 * bot_events 用同一个 trace_id + role='step'/'audit' 存步骤明细：
 *    step  : "#1 call tool_name {args} => observation"
 *    audit : "tool=xxx perm=Y attempt=1 args=... => outcome"
 * sandbox_jobs 用 trace_id 关联。
 *
 * ⚠️ 实库没有 run_id / seq 列（规格书补丁假设有，与实际不符）：
 *    统一用 trace_id 当 runId，用 bot_events.id 自增序当步骤序号。
 * ⚠️ 所有接口必须校验 trace 归属，否则又是一个越权面（走 Ownership）。
 */
package com.qitong.gateway.http

import com.qitong.gateway.db.Database
import com.qitong.gateway.model.User

/** 一步执行（前端契约，字段名不许随意改） */
data class StepVO(
    val seq: Int,
    val kind: String,                 // think / tool / observe / subagent / finish / audit / error
    val toolName: String = "",
    val argsSummary: String = "",
    val resultSummary: String = "",
    val status: String = "ok",        // ok / fail / running
    val durationMs: Long = 0,
    val risk: String = "low",         // low / high（high 前端要内联确认）
    val createdAt: Long = 0,
)

/** 一次运行的回放 */
data class RunReplayVO(
    val runId: String,
    val sessionKey: String = "",
    val status: String = "unknown",
    val totalSteps: Int = 0,
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val elapsedMs: Long = 0,
    val totalTokens: Long = 0,
    val cost: Double = 0.0,
    val steps: List<StepVO> = emptyList(),
    val sandboxJobs: List<Map<String, Any?>> = emptyList(),
)

object AgentReplay {

    /** 高危工具前缀/名单：前端据此渲染内联确认按钮（不在后端阻塞，前端流程控制） */
    private val HIGH_RISK = listOf(
        "gateway_disable_model", "gateway_delete_model", "gateway_forced_pool",
        "gateway_active_model", "failover_switch", "failover_clear",
        "terminal", "shell", "exec", "plugin_import", "user_balance",
    )

    private fun riskOf(tool: String): String {
        if (tool.isBlank()) return "low"
        return if (HIGH_RISK.any { tool.contains(it, ignoreCase = true) }) "high" else "low"
    }

    /** trace 归属校验：返回 owner userId（Long?），不存在返回 null；用于 404 判定 */
    fun traceOwner(db: Database, traceId: String): Long? = runCatching {
        db.v2Query("SELECT user_id FROM agent_traces WHERE trace_id=?", traceId)
            .firstOrNull()?.get("user_id")
            ?.let { if (it is Number) it.toLong() else it.toString().toLongOrNull() }
    }.getOrNull()

    /** 归属判定：trace 必须真实存在；本人 / 管理员可访问，历史无属主仅管理员可读 */
    fun ownsTrace(db: Database, traceId: String, u: User): Boolean {
        val row = runCatching {
            db.v2Query("SELECT user_id FROM agent_traces WHERE trace_id=?", traceId).firstOrNull()
        }.getOrNull() ?: return false      // 不存在 → 一律拒绝（不泄露存在性）
        val owner = row["user_id"]?.let { if (it is Number) it.toLong() else it.toString().toLongOrNull() }
        return if (owner != null) Ownership.canAccess(u, owner) else Ownership.isAdmin(u)
    }

    /** 解析 "#3 call tool args => obs" 这种步骤文本 */
    private fun parseStep(raw: String): List<StepVO> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        // 拿序号
        val seq = Regex("^#(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val rest = text.replaceFirst(Regex("^#\\d+\\s*"), "")
        return when {
            rest.startsWith("call ") -> {
                val payload = rest.removePrefix("call ")
                val name = payload.substringBefore(" ", payload).trim()
                val after = payload.substringAfter(" ", "")
                val args = after.substringBefore(" => ").take(600)
                val obs = after.substringAfter(" => ", "").take(600)
                buildList {
                    add(StepVO(seq, "tool", toolName = name, argsSummary = args,
                        status = "running", risk = riskOf(name)))
                    if (obs.isNotBlank()) {
                        add(StepVO(seq, "observe", toolName = name, resultSummary = obs,
                            status = "ok"))
                    }
                }
            }
            rest.startsWith("subagent ") ->
                listOf(StepVO(seq, "subagent", argsSummary = rest.removePrefix("subagent ").take(600)))
            rest.startsWith("finish") ->
                listOf(StepVO(seq, "finish", status = "ok"))
            rest.startsWith("ask ") ->
                listOf(StepVO(seq, "think", resultSummary = rest.removePrefix("ask ").take(600)))
            else -> listOf(StepVO(seq, "think", resultSummary = text.take(600)))
        }
    }

    /** 组装一次运行的回放（只读）；trace 不存在返回 null（调用方据此 404） */
    fun buildReplayOrNull(db: Database, traceId: String): RunReplayVO? {
        runCatching {
            db.v2Query("SELECT trace_id FROM agent_traces WHERE trace_id=?", traceId).firstOrNull()
        }.getOrNull() ?: return null
        val vo = buildReplay(db, traceId)
        return if (vo.status == "not_found") null else vo
    }

    /** VO 转 Map：AdminApi.encodeElement 只认 Map/List/基础类型，data class 会被 toString */
    fun toMap(vo: RunReplayVO): Map<String, Any?> = mapOf(
        "runId" to vo.runId,
        "sessionKey" to vo.sessionKey,
        "status" to vo.status,
        "totalSteps" to vo.totalSteps,
        "startedAt" to vo.startedAt,
        "endedAt" to vo.endedAt,
        "elapsedMs" to vo.elapsedMs,
        "totalTokens" to vo.totalTokens,
        "cost" to vo.cost,
        "steps" to vo.steps.map { s ->
            mapOf(
                "seq" to s.seq, "kind" to s.kind, "toolName" to s.toolName,
                "argsSummary" to s.argsSummary, "resultSummary" to s.resultSummary,
                "status" to s.status, "durationMs" to s.durationMs,
                "risk" to s.risk, "createdAt" to s.createdAt,
            )
        },
        "sandboxJobs" to vo.sandboxJobs,
    )

    /** 组装一次运行的回放（只读） */
    fun buildReplay(db: Database, traceId: String): RunReplayVO {
        val meta = runCatching {
            db.v2Query(
                """SELECT trace_id, session_key, user_id, status, steps, total_tokens, cost, started_at, ended_at
                   FROM agent_traces WHERE trace_id=?""", traceId
            ).firstOrNull()
        }.getOrNull() ?: return RunReplayVO(traceId, status = "not_found")

        val startedAt = (meta["started_at"] as? Number)?.toLong() ?: 0L
        val endedAt = (meta["ended_at"] as? Number)?.toLong() ?: 0L
        val status = (meta["status"] as? String ?: "unknown")

        // 步骤：role='step' 明细 + role='audit' 审计，按 id 升序即执行序
        val rows = runCatching {
            db.v2Query(
                """SELECT id, role, content, ts FROM bot_events
                   WHERE trace_id=? AND role IN ('step','audit') ORDER BY id""", traceId
            )
        }.getOrDefault(emptyList())

        val steps = mutableListOf<StepVO>()
        rows.forEachIndexed { i, r ->
            val role = r["role"] as? String ?: ""
            val content = r["content"] as? String ?: ""
            val ts = (r["ts"] as? Number)?.toLong() ?: 0L
            if (role == "audit") {
                // tool=xxx perm=Y attempt=n args=... => outcome
                val tool = Regex("tool=([^\\s]+)").find(content)?.groupValues?.get(1) ?: ""
                val outcome = content.substringAfter(" => ", "").take(600)
                steps.add(StepVO(
                    seq = i + 1, kind = "audit", toolName = tool,
                    resultSummary = outcome, status = "ok",
                    risk = riskOf(tool), createdAt = ts,
                ))
            } else {
                val parsed = parseStep(content)
                parsed.forEach { s ->
                    steps.add(s.copy(seq = if (s.seq > 0) s.seq else i + 1, createdAt = ts))
                }
            }
        }

        val jobs = runCatching {
            db.v2Query(
                """SELECT job_id, trace_id, lang, backend, image, SUBSTR(cmd,1,300) AS cmd,
                          SUBSTR(stdout,1,800) AS stdout, SUBSTR(stderr,1,400) AS stderr,
                          exit_code, duration_ms, ts
                   FROM sandbox_jobs WHERE trace_id=? ORDER BY ts""", traceId
            )
        }.getOrDefault(emptyList())

        val elapsed = if (startedAt > 0) {
            (if (endedAt > 0) endedAt else System.currentTimeMillis()) - startedAt
        } else 0L

        return RunReplayVO(
            runId = traceId,
            sessionKey = meta["session_key"] as? String ?: "",
            status = status,
            totalSteps = steps.size,
            startedAt = startedAt,
            endedAt = endedAt,
            elapsedMs = elapsed,
            totalTokens = (meta["total_tokens"] as? Number)?.toLong() ?: 0L,
            cost = (meta["cost"] as? Number)?.toDouble() ?: 0.0,
            steps = steps,
            sandboxJobs = jobs,
        )
    }

    /** 当前用户正在跑的 trace 列表（刷新页面后重连用） */
    fun activeTracesOf(db: Database, u: User): List<Map<String, Any?>> = runCatching {
        val rows = db.v2Query(
            """SELECT trace_id, session_key, user_id, status, steps, started_at, updated_at
               FROM agent_runs WHERE status='running' ORDER BY started_at DESC LIMIT 50"""
        )
        rows.filter { r ->
            val ownerStr = r["user_id"]?.toString()
            val owner = ownerStr?.toLongOrNull()
            if (owner != null) Ownership.canAccess(u, owner) else Ownership.isAdmin(u)
        }
    }.getOrDefault(emptyList())

    /** 近期 trace（管理员/本人可见） */
    fun recentTracesOf(db: Database, u: User, limit: Int = 30): List<Map<String, Any?>> = runCatching {
        db.v2Query(
            """SELECT trace_id, session_key, user_id, status, steps, total_tokens, cost,
                      started_at, ended_at
               FROM agent_traces ORDER BY started_at DESC LIMIT ${limit.coerceIn(1, 200)}"""
        ).filter { r ->
            val owner = (r["user_id"]?.toString())?.toLongOrNull()
            if (owner != null) Ownership.canAccess(u, owner) else Ownership.isAdmin(u)
        }
    }.getOrDefault(emptyList())
}