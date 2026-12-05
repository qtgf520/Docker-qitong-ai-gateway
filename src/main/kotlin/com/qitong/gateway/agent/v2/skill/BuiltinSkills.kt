/*
 * Agent V2 · 内置技能播种
 *
 * 背景（v1.308）：技能此前只能靠人工往 skills/ 目录塞文件夹，容器重建即全丢，
 * 导致「系统不自带工具技能绑定」——新装出来技能数永远是 0，Agent 也不会用这些工具。
 *
 * 做法：启动时若 skills/ 不存在或为空，就写入一套自带技能。
 * 每条技能都把「什么时候用 + 该调哪个已注册工具 + 参数怎么给 + 失败怎么兜」写清楚，
 * 这样模型命中触发词后拿到的是一份可执行的作业指导书，而不是一句空描述。
 *
 * 纪律：已存在的同名目录一律跳过，绝不覆盖用户手写或改过的技能。
 */
package com.qitong.gateway.agent.v2.skill

import java.io.File

object BuiltinSkills {

    /** 单个内置技能定义 */
    private data class Builtin(
        val dir: String,
        val md: String,
    )

    private val LIST: List<Builtin> = listOf(
        // ── 1. 模型健康诊断 ───────────────────────────────────────────────
        Builtin(
            "gw-model-health",
            """
            ---
            name: gw-model-health
            desc: 诊断模型是否可用、为什么失败，并给出处置建议（测速/停用/切路由）
            trigger: 模型|可用|挂了|失败|报错|健康|为什么不能用|连不上|超时
            perm: member
            risk: low
            allowed_tools: gateway.listModels, gateway.speedtest, gateway.overview
            ---
            # 模型健康诊断

            用户问「某模型为什么不能用」「哪些模型挂了」「现在什么情况」时按下面顺序做。

            ## 第 1 步：先看现状，不要凭印象
            调 `gateway.listModels`，拿每个模型的：
            - `isHealthy` 是否可用
            - `failReason` 失败原因（地域限制 / 鉴权失败 / 超时 / 400 等）
            - `ttftMs` / `tps` 实测指标
            - `channelMask` 通了几条通道（文本/图片/语音/视频）

            如果是问全局概况，改调 `gateway.overview`，一次拿到版本、模型总数与健康数、最快最慢模型、当前生效模型。

            ## 第 2 步：想复核就真测一次
            数据可能是本轮巡检之前的。需要确认「现在到底通不通」就调 `gateway.speedtest`。
            注意：它是**异步**的，立刻返回、几十秒后才生效，别在同一轮里立刻读结果，要明确告诉用户「测速已发起，约 X 秒后可刷新查看」。

            ## 第 3 步：给结论 + 给方案
            输出要落到可执行的三选一，不要只说「失败了」：
            - **还能救**（偶发超时）→ 建议稍后重测，或调 `gateway.switchRoute` 临时切到更快的模型
            - **真挂了**（鉴权失败、持续 400/404）→ 建议停用，告诉用户可用哪几个替代模型
            - **配额/地域限制** → 说明原因，明确这是上游限制、不是网关问题

            ## 注意
            - 停用模型会影响**所有用户**的路由，属于高危动作，先说明影响再动手，别自作主张。
            - 不要编造指标。拿不到就说拿不到。
            """.trimIndent()
        ),

        // ── 2. 路由切换与故障池 ───────────────────────────────────────────
        Builtin(
            "gw-route-switch",
            """
            ---
            name: gw-route-switch
            desc: 把实时流量切到指定模型、调整或清空强制故障转移池
            trigger: 切换|切到|换成|强制|故障池|调序|优先级|走哪个模型
            perm: member
            risk: medium
            allowed_tools: gateway.switchRoute, gateway.forcePool, gateway.fastestModel
            ---
            # 路由切换与故障池管理

            ## 两个概念先分清（很容易搞混，答错会让用户误解行为）
            - **点灯 / switchRoute**：把实时输出立刻切到某模型，**不改变池内顺序**。池首仍是故障转移第一优先。
            - **强制池顺序**：决定故障转移时**按什么顺序往下切**。改顺序才会影响后续所有请求。

            用户说「切到 X」「让 X 来回答」→ 用 `gateway.switchRoute`。
            用户说「把 X 调前面」「X 优先」→ 那是改池顺序，不是点灯。

            ## 常用动作
            - 不知道切哪个好 → 先调 `gateway.fastestModel` 拿当前实测最快的，再决定
            - 看池里现在有谁 → `gateway.forcePool`
            - 清空池 → `gateway.forcePool` 的清空动作，**这是破坏性操作**，先确认再执行

            ## 边界
            - 切路由是**用户可感知**的行为（回复质量会变），做完要明确告诉用户切到了哪个模型。
            - 只测池内模型，不要为了比较去对全站跑测速，会打爆上游配额。
            """.trimIndent()
        ),

        // ── 3. 配额与余额查询 ─────────────────────────────────────────────
        Builtin(
            "gw-quota-check",
            """
            ---
            name: gw-quota-check
            desc: 查当前用户的余额与各项额度（免费/套餐/额度包），说明扣费顺序
            trigger: 余额|额度|多少钱|还有多少|扣费|用完了|充值|免费额度
            perm: member
            risk: low
            allowed_tools: gateway.myBalance
            ---
            # 配额与余额查询

            调 `gateway.myBalance` 拿到该用户自己的数据。**只查当前用户，绝不查别人**（每个用户只看得到自己的用量与额度）。

            ## 返回字段怎么读
            - `balance` 余额（元）
            - `freeQuota` / `freeQuotaUsed` 免费额度
            - `packQuota` 额度包
            - `planQuotaLeft` 套餐剩余额度

            ## 必须说清的扣费顺序（用户最常搞错的地方）
            实际扣费是**四层逐层抵扣**：
            ```
            ① 免费额度  →  ② 该模型绑定的额度包/订阅额度  →  ③ 套餐额度  →  ④ 余额
            ```
            关键点：**余额扣费需要用户自己在个人中心开启「额度用完扣余额」开关，默认是关闭的。**
            开关关闭时，额度用尽就**直接停止**，绝不会偷偷扣钱。

            ## 回答方式
            把「合计可用额度」先给出来，再分项列。用户问「还能用多久」时，基于当前消耗速度给个粗略估计，并说明这是估算。
            """.trimIndent()
        ),

        // ── 4. 沙盒执行 ───────────────────────────────────────────────────
        Builtin(
            "sandbox-run",
            """
            ---
            name: sandbox-run
            desc: 在隔离沙盒里跑 python/bash/node 代码做计算、解析、验证
            trigger: 算一下|跑个脚本|执行代码|计算|统计一下|写个脚本|验证一下|解析
            perm: member
            risk: medium
            allowed_tools: sandbox.exec, sandbox.capability
            ---
            # 沙盒代码执行

            需要真算一遍而不是靠脑补时用这个（大数运算、日期推算、JSON 解析、正则验证、批量字符串处理）。

            ## 先问自己：沙盒当前是什么后端
            不确定就调 `sandbox.capability` 看一眼：
            - `docker` = 强隔离
            - `proot` = 受限隔离（当前线上是这种）
            - `none` = 不可用，**这种情况下不要硬调 exec**，直接告诉用户沙盒不可用

            ## 执行
            调 `sandbox.exec`，参数：
            - `lang`：`python` / `bash` / `node`
            - `code`：源码

            环境约束（必须提前考虑，否则跑出来一堆报错）：
            - **无网络**，不要写 `requests` / `curl` 这类联网代码
            - 资源受限、有超时，别写死循环和长时间轮询
            - 跑完即销毁，**文件不会保留**，别指望下一次还能读到上次写的文件

            ## 输出纪律
            把 stdout 的关键结果提炼给用户，不要整段贴原始输出。
            退出码非 0 时，读 stderr 找到真正原因再解释，不要只说「执行失败」。
            """.trimIndent()
        ),

        // ── 5. 定时提醒与主动推送 ─────────────────────────────────────────
        Builtin(
            "reminder-proactive",
            """
            ---
            name: reminder-proactive
            desc: 定时提醒、到点主动发消息、查看与取消待触发任务
            trigger: 提醒|定时|到点|明天|待会|分钟后|每天|叫我|通知我
            perm: member
            risk: low
            allowed_tools: platform.scheduleReminder, platform.listReminders, platform.cancelReminder, platform.sendNow
            ---
            # 定时提醒与主动推送

            ## 建提醒
            调 `platform.scheduleReminder`，`when` 支持这些写法：
            - 相对时间：`30m` / `2h` / `1d`
            - 每天定点：`每天9点`
            - 到点消息内容自己组织成一句人话

            建完要把**具体触发时间**复述给用户，别只说「好的设好了」。

            ## 查与取消
            - 用户问「我有哪些提醒」→ `platform.listReminders`
            - 用户说「取消提醒」→ 先 `listReminders` 拿到 id，再 `cancelReminder`。
              如果有多条，**列出来让用户选**，不要靠猜随便删一条。

            ## 立刻发
            `platform.sendNow` 可以立刻往某个会话发消息，但有前提：
            - 该会话的机器人必须**见过**这个用户（没交互过发不出去）
            - 受限流令牌桶约束，短时间大量发送会被拦

            ## 边界
            提醒是用户能真实收到的推送，属于对外行为。设错时间会打扰用户，所以建完必须复述时间让用户确认。
            """.trimIndent()
        ),

        // ── 6. 密钥管理（高危，管理员专属）────────────────────────────────
        Builtin(
            "apikey-admin",
            """
            ---
            name: apikey-admin
            desc: 查看与删除 API 密钥（仅管理员，删除不可逆）
            trigger: 密钥|apikey|api key|sk-|删key|查密钥|泄露
            perm: admin
            risk: high
            allowed_tools: gateway.listKeys, gateway.deleteKey
            ---
            # API 密钥管理（高危）

            ## 查看
            调 `gateway.listKeys`。返回的密钥是**脱敏**的，只有管理员能调用。
            回答时也只展示脱敏后的形态，**绝不要把完整密钥贴到聊天里**。

            ## 删除（不可逆，重点看这段）
            `gateway.deleteKey` 是**永久删除**，删了无法恢复，且会立刻打断正在用这把钥匙的调用方。

            执行前必须按顺序做三件事：
            1. **先列出**现有密钥让用户确认是哪一把（不要靠用户口头描述去猜）
            2. **明确说出影响**：这把钥匙对应哪些调用方，删了它们会立刻 401
            3. **拿到用户明确同意**后才执行

            用户说「密钥泄露了」这种紧急情况：优先建议**先删后建新钥匙**，并提醒把新钥匙更新到客户端。

            ## 红线
            - 没有用户明确指令，绝不删除任何密钥
            - 任何情况下不在对话里输出完整密钥
            """.trimIndent()
        ),
    )

    /**
     * skillsRoot 不存在或为空时，写入内置技能。
     * 已存在的同名技能目录一律跳过，绝不覆盖用户改动。
     *
     * @return 实际写入的技能数量
     */
    fun seedIfEmpty(skillsRoot: File): Int {
        if (!skillsRoot.exists()) {
            if (!skillsRoot.mkdirs()) return 0
        }
        val existing = skillsRoot.listFiles()?.filter { it.isDirectory }?.map { it.name }?.toSet() ?: emptySet()
        // 目录非空（用户已自建过技能）就不播种，尊重既有布局
        if (existing.isNotEmpty()) return 0

        var written = 0
        for (b in LIST) {
            if (existing.contains(b.dir)) continue
            val dir = File(skillsRoot, b.dir)
            if (!dir.exists() && !dir.mkdirs()) continue
            val md = File(dir, "SKILL.md")
            if (md.exists()) continue
            if (runCatching { md.writeText(b.md) }.isSuccess) written++
        }
        return written
    }
}
