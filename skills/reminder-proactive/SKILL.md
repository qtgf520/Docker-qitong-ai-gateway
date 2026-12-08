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