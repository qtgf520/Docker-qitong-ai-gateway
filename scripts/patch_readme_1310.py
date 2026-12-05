#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""v1.310 README 更新日志"""
import io, sys

p = 'README.md'
s = io.open(p, encoding='utf-8').read()
if '### v1.310' in s:
    print('ALREADY'); sys.exit(0)

anchor = '## \U0001f4dd \u66f4\u65b0\u65e5\u5fd7\uff08CHANGELOG\uff09\n\n### v1.309'
if anchor not in s:
    print('ANCHOR_NOT_FOUND'); sys.exit(1)

new = """## 📝 更新日志（CHANGELOG）

### v1.310（强制池「点灯」实时切换彻底修复 · 真根因：qtai-sj 池序忽略点灯值）
**一、🔍 排查结论：不是缓存问题**
直改 DB 后下一条请求立刻跟随 → 转发链路本来就是实时读库、无内存缓存。
真正的问题是「写入的键」与「使用的值」对不上。

**二、🔴 真根因（3 层叠加）**
1. **写入层分裂**：管理员点灯（Main.kt）与智能体点灯（GatewayService.pinActiveModel）**只写全局** active_model_key，
   而 resolveModelId **优先读用户级** user:{id}:active_model_key —— 只要调用方有用户级值，点灯完全不生效。
2. **pinActiveModel 不校验返回值**：runCatching{...}.getOrDefault(false) 吞掉一切异常，写失败也报成功。
3. **🔴 最关键**：buildAttemptModels 的 qtai-sj 分支**直接 return 强制池顺序，完全不看 modelId**。
   点灯写入的值只影响了 modelId，但 qtai-sj 分支忽略它 → qtai-sj 永远走池首，点灯对它 100% 无效。

**三、✅ 修复**
1. 新增 http/ActiveModelWriter.kt 作为**统一读写层**：
   - 管理员点灯 = 全站语义（写全局 + **清空所有用户级 active** + 版本号+1）
   - 普通用户点灯 = 个人语义（只写自己）
   - 全部校验写库结果，失败明确报错，不再静默成功
2. buildAttemptModels：**点灯模型置首**，其后才是池内其余按序（核心修复）
3. SmartDispatcher 新增 invalidate()，点灯时清 20 秒大脑决策缓存
4. 新增 GET /api/gateway/forced-pool/status：返回 effectiveActive / globalVersion / runtimeServedKey / brainEnabled，排障一眼定性
5. 前端乐观点灯：点击立即标亮（呼吸动画）+ 防重复点击 + 失败回滚 + 3 秒轮询校正
6. 点灯校验：模型必须**真实存在且已启用**，否则 400（防止 active 被写成幽灵模型导致全量故障转移）

**四、📋 验收实测（10 条）**

| # | 用例 | 结果 |
|---|---|---|
| 1 | 点灯后第 1 条请求就命中 | ✅ self-dploy/MiniCPM-V-4.7-1B |
| 2 | 点灯后 20 并发 | ✅ 20/20 全同一模型，无混流 |
| 3 | 不存在的模型 | ✅ HTTP 400 + 明确提示 |
| 4 | 跨 30 秒大脑缓存周期 | ✅ 仍是被点的模型 |
| 5 | 跑完自动测速后 | ✅ active 不变、请求不变 |
| 6/7 | 流式上游失败 | ✅ 自动切池内下一个（MiniCPM 挂 → 切 agnes） |
| 8 | 多端一致 | ✅ status 两次调用结果一致 |
| 10 | 错误模型 | ✅ 20ms 快速失败，不卡死 |

---
### v1.309"""

s = s.replace(anchor, new, 1)
io.open(p, 'w', encoding='utf-8').write(s)
print('DONE')