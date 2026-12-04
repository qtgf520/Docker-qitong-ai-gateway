/*
 * Agent V2 · 工具集（网关 / 沙盒 / 平台 / 宿主终端）
 *
 * 每个 @Tool 方法对应一项网关现有能力，权限与风险等级在注解上声明：
 *   - 查询类 → MEMBER + LOW（群友也能问「现在哪个模型最快」）
 *   - 改状态 → ADMIN + MEDIUM（停用模型 / 切路由 / 触发测速）
 *   - 删数据 / 发群消息 / 执行代码 → HIGH + 二次确认
 *   - 宿主 shell（host.terminal）→ OWNER + CRITICAL，永不开放给群友
 *
 * 注意：「停」「继续」等控制词由 Pipeline 层处理，不开放给非 OWNER。
 */
package com.qitong.gateway.agent.v2.tool.tools

import com.qitong.gateway.agent.v2.pipeline.Perm
import com.qitong.gateway.agent.v2.pipeline.Seg
import com.qitong.gateway.agent.v2.sandbox.SandboxPool
import com.qitong.gateway.agent.v2.scheduler.CronDispatcher
import com.qitong.gateway.agent.v2.scheduler.OutboundSessionLedger
import com.qitong.gateway.agent.v2.adapter.PlatformAdapter
import com.qitong.gateway.agent.v2.adapter.OutboundMessage
import com.qitong.gateway.agent.v2.tool.Param
import com.qitong.gateway.agent.v2.tool.Risk
import com.qitong.gateway.agent.v2.tool.Tool
import com.qitong.gateway.agent.v2.tool.ToolResult

// ============================ 网关工具 ============================

class GatewayTools(private val svc: GatewayService) {

    @Tool(
        name = "gateway.overview",
        desc = "网关总览：版本、模型总数/健康数、最快与最慢模型、强制池、当前生效模型、沙盒后端",
        perm = Perm.MEMBER, risk = Risk.LOW, group = "gateway",
    )
    fun overview(): ToolResult {
        val o = svc.overview()
        val lines = o.entries.map { "• ${it.key} = ${it.value}" }
        return ToolResult.ok(lines.joinToString("\n"), data = o)
    }

    @Tool(
        name = "gateway.listModels",
        desc = "列出网关模型及实测指标（TTFT/TPS/健康状态/失败原因/通道数）",
        perm = Perm.MEMBER, risk = Risk.LOW, group = "gateway",
    )
    fun listModels(
        @Param("按名称/服务商过滤的关键字，可空") search: String?,
        @Param("true=只看健康的") healthyOnly: String?,
    ): ToolResult {
        val list = svc.listModels(search, onlyHealthy = healthyOnly == "true" || healthyOnly == "1")
        if (list.isEmpty()) return ToolResult.ok("没有匹配的模型。")
        val text = list.take(30).joinToString("\n") {
            val mark = if (it.healthy) "✅" else "❌"
            val reason = if (it.failReason.isNotEmpty()) "（${it.failReason}）" else ""
            val enabled = if (it.enabled) "" else "[已停用]"
            "${mark} ${it.name} @${it.provider} TTFT=${if (it.ttftMs > 0) "${it.ttftMs}ms" else "?"} " +
                "TPS=${if (it.tps > 0) it.tps else "?"} $enabled$reason"
        }
        return ToolResult.ok("共 ${list.size} 个模型：\n$text")
    }

    @Tool(
        name = "gateway.fastestModel",
        desc = "当前最快可用模型（按实测 TTFT 排序）",
        perm = Perm.MEMBER, risk = Risk.LOW, group = "gateway",
    )
    fun fastestModel(): ToolResult {
        val m = svc.fastestModel() ?: return ToolResult.fail("当前没有健康且测过速的模型")
        return ToolResult.ok("最快：${m.name}（TTFT=${m.ttftMs}ms）", data = m)
    }

    @Tool(
        name = "gateway.disableModel",
        desc = "停用或启用某个模型（影响所有用户的路由）",
        perm = Perm.ADMIN, risk = Risk.MEDIUM, group = "gateway",
    )
    fun disableModel(
        @Param("模型名（如 deepseek-flash）", required = true) model: String,
        @Param("true=停用, false=启用") disable: String,
    ): ToolResult {
        val doDisable = disable == "true" || disable == "1" || disable == "是"
        val ok = svc.setModelEnabled(model, enabled = !doDisable)
        return if (ok) ToolResult.ok("已${if (doDisable) "停用" else "启用"}模型：$model")
        else ToolResult.fail("操作失败：模型 $model 不存在，先 listModels 看看有哪些")
    }

    @Tool(
        name = "gateway.switchRoute",
        desc = "把智能路由切到指定模型（点灯；池内顺序不变）",
        perm = Perm.ADMIN, risk = Risk.MEDIUM, group = "gateway",
    )
    fun switchRoute(@Param("目标模型名", required = true) model: String): ToolResult {
        val ok = svc.pinActiveModel(model)
        return if (ok) ToolResult.ok("已切到：$model（池内顺序不变）")
        else ToolResult.fail("切换失败：$model 不在强制池内。池内现有：${svc.forcePool()}")
    }

    @Tool(
        name = "gateway.forcePool",
        desc = "查看 / 清空强制故障转移池",
        perm = Perm.ADMIN, risk = Risk.LOW, group = "gateway",
    )
    fun forcePool(@Param("传 clear=清空池") action: String?): ToolResult {
        val a = action?.trim()?.lowercase().orEmpty()
        if (a == "clear" || a == "清空") {
            return if (svc.clearForcePool()) ToolResult.ok("强制池已清空")
            else ToolResult.fail("清空失败")
        }
        val pool = svc.forcePool()
        return ToolResult.ok(
            if (pool.isEmpty()) "强制池为空（走默认路由）"
            else "强制池（顺序=切换优先）：\n" + pool.joinToString("\n") { "• $it" },
            data = pool,
        )
    }

    @Tool(
        name = "gateway.speedtest",
        desc = "立即触发一轮全模型测速（异步执行，几十秒后生效）",
        perm = Perm.ADMIN, risk = Risk.LOW, group = "gateway",
    )
    fun speedtest(): ToolResult =
        if (svc.triggerSpeedTest()) ToolResult.ok("已触发测速，几十秒后 listModels 看结果")
        else ToolResult.fail("测速触发失败，请检查网关状态")

    @Tool(
        name = "gateway.myBalance",
        desc = "查询当前用户的余额与各项额度（免费/套餐/额度包）",
        perm = Perm.MEMBER, risk = Risk.LOW, group = "gateway",
    )
    fun myBalance(
        @Param("目标用户 ID；不传查自己；管理员可查他人") userId: String?,
    ): ToolResult {
        val target = userId?.trim()?.toLongOrNull()
        val b = svc.balance(target ?: 0L)
        return ToolResult.ok(
            "用户#${b.userId}：余额 ¥${"%.4f".format(b.balance)}\n" +
                "免费额度 ${b.freeLeft} / 套餐 ${b.planLeft} / 额度包 ${b.packLeft}\n" +
                "合计可用 ${b.totalAvailable} tokens",
            data = b,
        )
    }

    @Tool(
        name = "gateway.listKeys",
        desc = "列出 API 密钥（脱敏显示，只给管理员）",
        perm = Perm.ADMIN, risk = Risk.MEDIUM, group = "gateway.admin",
    )
    fun listKeys(@Param("只看某个用户 ID 的密钥，可空") userId: String?): ToolResult {
        val uid = userId?.trim()?.toLongOrNull()
        val keys = svc.listApiKeys(uid)
        if (keys.isEmpty()) return ToolResult.ok("没有 API 密钥。")
        val text = keys.map { "• #${it.id} ${it.label.ifBlank { "(无标签)" }} → ${it.masked}（属主#${it.ownerId}）" }.joinToString("\n")
        return ToolResult.ok("共 ${keys.size} 把：\n$text", data = keys)
    }

    @Tool(
        name = "gateway.deleteKey",
        desc = "删除一把 API 密钥（不可逆）",
        perm = Perm.OWNER, risk = Risk.HIGH, group = "gateway.admin",
    )
    fun deleteKey(@Param("密钥 ID 或完整 key 值", required = true) keyId: String): ToolResult {
        val id = keyId.trim()
        if (id.isEmpty()) return ToolResult.fail("缺少参数")
        return if (svc.deleteApiKey(id)) ToolResult.ok("已删除密钥：$id")
        else ToolResult.fail("删除失败：未找到对应密钥（id=$id）")
    }
}

// ============================ 沙盒工具 ============================

class SandboxTools(private val pool: SandboxPool) {

    @Tool(
        name = "sandbox.exec",
        desc = "在隔离沙盒执行 python/bash/node 代码。无网络、受限资源、跑完销毁。" +
            "算数据、跑脚本、处理文件都用它；宿主命令走 host.terminal。",
        perm = Perm.MEMBER, risk = Risk.HIGH, group = "sandbox",
    )
    suspend fun exec(
        @Param("语言：python / bash / node，默认 python",
            enum = ["python", "bash", "node"]) lang: String = "python",
        @Param("要执行的代码", required = true) code: String,
        @Param("超时毫秒，默认 30000 上限 60000") timeoutMs: String? = null,
    ): ToolResult {
        val t = timeoutMs?.trim()?.toLongOrNull()?.coerceIn(1_000L, 60_000L) ?: 30_000L
        val l = lang.trim().lowercase().ifBlank { "python" }
        val job = pool.run(l, code, t)
        if (job.exitCode == -2) {
            // 沙盒后端缺失
            return ToolResult.fail(job.observe())
        }
        return if (job.succeeded) {
            ToolResult.ok(job.observe(), data = job)
        } else {
            ToolResult.fail(job.observe(), retryable = job.timedOut)
        }
    }

    @Tool(
        name = "sandbox.capability",
        desc = "查询当前沙盒后端的隔离能力说明（docker / proot / none）",
        perm = Perm.MEMBER, risk = Risk.LOW, group = "sandbox",
    )
    fun capability(): ToolResult = ToolResult.ok(pool.capabilityHint())

    @Tool(
        name = "host.terminal",
        desc = "在宿主执行 shell 命令（危险！仅网关主人，且需二次确认）。" +
            "只用于诊断类只读命令；写操作请主人亲自操作。",
        perm = Perm.OWNER, risk = Risk.CRITICAL, group = "host",
    )
    fun hostTerminal(@Param("要执行的 shell 命令", required = true) command: String): ToolResult {
        val cmd = command.trim()
        if (cmd.isEmpty()) return ToolResult.fail("缺少参数 command")
        // 只读白名单（主人明确授权执行诊断）；写操作一律拒绝
        val readOnly = Regex("^(ls|cat|ps|df|du|free|uptime|netstat|ss|top|head|tail|grep|find|which|env|date|uname|whoami|systemctl|journalctl|docker)\\b",
            RegexOption.MULTILINE)
        if (!readOnly.containsMatchIn(cmd)) {
            return ToolResult.fail(
                "host.terminal 出于安全只放行只读诊断命令。请改走 sandbox.exec 或让主人亲自执行。"
            )
        }
        return try {
            val pb = ProcessBuilder("/bin/sh", "-c", cmd)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText().take(20_000)
            val ok = p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
            if (!ok) {
                p.destroyForcibly()
                ToolResult.fail("命令超时（30s）：$cmd")
            } else {
                ToolResult.ok(out.ifBlank { "（无输出）"}, data = mapOf("exit" to p.exitValue()))
            }
        } catch (e: Exception) {
            ToolResult.fail("执行失败：${e.message}")
        }
    }
}

// ============================ 平台工具（主动消息 / 定时 / 撤回） ============================

class PlatformTool(
    private val adapters: Map<String, PlatformAdapter>,
    private val ledger: OutboundSessionLedger,
    private val cron: CronDispatcher,
) {

    @Tool(
        name = "platform.sendNow",
        desc = "立刻往某个会话发一条消息（需该会话机器人见过 + 过令牌桶）",
        perm = Perm.ADMIN, risk = Risk.MEDIUM, group = "platform",
    )
    suspend fun sendNow(
        @Param("目标 sessionKey，如 qqofficial:group:xxx / ilink:private:wxid_xxx", required = true)
        sessionKey: String,
        @Param("文本内容", required = true) text: String,
    ): ToolResult {
        val prefix = sessionKey.substringBefore(":")
        val adapter = adapters[prefix]
            ?: return ToolResult.fail("未知平台：$prefix")
        if (!ledger.hasSeen(sessionKey)) {
            return ToolResult.fail("机器人没见过会话 $sessionKey，不能主动打扰。")
        }
        // 平台能力检查：不支持主动发的就不发
        val caps = adapter.caps
        if (!caps.canProactiveSend) {
            return ToolResult.fail("平台 ${adapter.platform.displayName} 不支持主动消息。")
        }
        if (!ledger.tryAcquire(sessionKey, caps.proactiveRatePerMinute.coerceAtLeast(1))) {
            return ToolResult.fail("主动消息频率超限，稍后再试。", retryable = true)
        }
        val res = adapter.send(
            OutboundMessage(sessionKey = sessionKey, segments = listOf(Seg.Text(text))),
        )
        return if (res.ok) ToolResult.ok("已发送：$sessionKey")
        else ToolResult.fail("发送失败：${res.error}", retryable = true)
    }

    @Tool(
        name = "platform.scheduleReminder",
        desc = "定时提醒：到点主动发消息。支持 '30m'/'2h'/'1d'/'每天9点'/'每周一9点'/'2026-12-06T09:00'。",
        perm = Perm.MEMBER, risk = Risk.MEDIUM, group = "platform",
    )
    fun scheduleReminder(
        @Param("触发时间表达式", required = true) at: String,
        @Param("提醒内容", required = true) text: String,
        @Param("目标会话；不传=当前会话") sessionKey: String?,
    ): ToolResult {
        if (at.isBlank()) return ToolResult.fail("缺少时间表达式 at")
        if (text.isBlank()) return ToolResult.fail("缺少提醒内容 text")
        val target = sessionKey?.trim()
        if (target.isNullOrBlank()) {
            return ToolResult.fail("缺少目标会话 sessionKey。请指明要提醒哪个会话（qqofficial:group:xxx / ilink:private:xxx）。")
        }
        val id = cron.schedule(at = at, sessionKey = target, text = text)
        if (id < 0) {
            return ToolResult.fail(
                "时间表达式无法解析：$at。支持格式：'30m'/'2h'/'1d'/'每天9点'/'每周一9点'/'2026-12-06 09:00'。"
            )
        }
        return ToolResult.ok("已设提醒 #$id：$at → $text（会话 $target）")
    }

    @Tool(
        name = "platform.cancelReminder",
        desc = "取消一个定时提醒任务",
        perm = Perm.MEMBER, risk = Risk.MEDIUM, group = "platform",
    )
    fun cancelReminder(@Param("提醒任务 ID", required = true) jobId: String): ToolResult {
        val id = jobId.trim().toLongOrNull() ?: return ToolResult.fail("jobId 必须是数字")
        return if (cron.cancel(id)) ToolResult.ok("已取消提醒 #$id")
        else ToolResult.fail("取消失败：提醒 #$id 不存在或已触发")
    }

    @Tool(
        name = "platform.listReminders",
        desc = "列出当前待触发的定时提醒",
        perm = Perm.MEMBER, risk = Risk.LOW, group = "platform",
    )
    fun listReminders(@Param("只看某会话的提醒，可空") sessionKey: String?): ToolResult {
        val list = cron.pending(sessionKey?.trim()?.ifBlank { null })
        if (list.isEmpty()) return ToolResult.ok("没有待触发的提醒。")
        val now = System.currentTimeMillis()
        val lines = list.map { row ->
            val when_ = (row["run_at"] as? Number)?.toLong() ?: 0
            val delaySec = ((when_ - now) / 1000).coerceAtLeast(0)
            "#${row["id"]} ${row["session_key"]} → ${(row["text"] as? String)?.take(40)}（${delaySec}s 后）"
        }.joinToString("\n")
        return ToolResult.ok(lines, data = list)
    }

    @Tool(
        name = "platform.recall",
        desc = "撤回刚发的消息（平台需支持）",
        perm = Perm.ADMIN, risk = Risk.MEDIUM, group = "platform",
    )
    suspend fun recall(
        @Param("会话", required = true) sessionKey: String,
        @Param("消息 ID", required = true) messageId: String,
    ): ToolResult {
        val adapter = adapters[sessionKey.substringBefore(":")]
            ?: return ToolResult.fail("未知平台：$sessionKey")
        if (!adapter.caps.canRecall) return ToolResult.fail("该平台不支持撤回。")
        val ok = adapter.recall(sessionKey, messageId)
        return if (ok) ToolResult.ok("已撤回")
        else ToolResult.fail("撤回失败（可能已过期或无权限）")
    }
}