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