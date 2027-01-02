# v1.318.23

## 需求（用户报）
OpenAI 兼容对接端口 `/v1/models`（线上 18889）把**全部模型**返回了，预期只返回「公用 + 自己的 + 被授权 + 系统」。

## 线上实测复现（改代码前）
遍历线上 34 把启用 key 打 `http://127.0.0.1:18889/v1/models`：

| key 类型 | 返回条数 | 结论 |
|---|---|---|
| 普通用户 key（owner=13/19/24/49/51/59/60/61/62/63/66/68/917/918/923/31/20/26/32） | 6 | 正常（5 公用/系统 + qtai-sj） |
| 管理员 key（owner=1/16/36） | 16 | 正常（管理员全见） |
| **无属主系统共享 key（owner_id=0：群友接入-user权限 / 画兔子临时key）** | **16** | **全部泄露 —— 这就是用户看到的现象** |

## 根因
`ModelVisibility.canSee` 第 2 条 `if (ownerId <= 0) return true`（v1.318.16 写的）原意只给「本地免 key 回环请求」。
但 `GatewayProxy.validateApiKey` 对「有效但 owner_id=0 的共享 key」也把 ownerId 设为 0 并 return true，
**两种身份撞进同一个分支** → 共享 key 被当成「无属主 = 全部可见」。
转发侧还有两处 `ownerId <= 0 ||` 无脑短路（别名校验、通道前缀校验）同样放行别人的私有模型。

## 修法（根因层，不动数据、不动权限设定）
1. `GatewayProxy.validateApiKey`：命中 key 时打标 `ApiKeyNoOwnerKey = (entry.ownerId <= 0)`，新增 `AttributeKey<Boolean>("apiKeyNoOwner")`，把「带共享 key」与「本地免 key」物理分开。
2. `ModelVisibility`：新增 `canSeeAnon`（公用 + 系统模型 owner_id=0 且 `system_model_visible` 开）与 `systemKeysFullAccess(database)`；`canSee(..., sharedKey: Boolean = false)` 新增参数——`ownerId <= 0 && sharedKey` 时不再全放行，走 `canSeeAnon`，与普通用户同口径。
3. `/v1/models`（Main.kt）与 GatewayProxy 三处（别名反查 770、通道前缀解析 791、转发候选池 807）全部透传 `sharedKey`，删掉两处 `ownerId <= 0 ||` 短路。
4. `/v1/models` 别名条目：系统共享 key / 匿名只看全局映射（owner_id=0），不再列出别人的私有别名。

## 兼容与回退
- 新增 `gateway_config system_key_full_access=true` 可即时恢复老行为（默认 false，实时读配置不用重启）。
- 本地回环（聊天 SSE / 沙盒 / 心跳 / 智能体 / 内置聊天）不带 key → `sharedKey=false`，行为完全不变。
- 管理员 key 仍 16 条、普通用户 key 仍 6 条、authorized_users 单独授权链路不变。

## 影响文件
- `src/main/kotlin/com/qitong/gateway/http/ModelVisibility.kt`
- `src/main/kotlin/com/qitong/gateway/http/GatewayProxy.kt`
- `src/main/kotlin/com/qitong/gateway/Main.kt`
- `src/main/kotlin/com/qitong/gateway/db/Database.kt`（seedUpdateLogs 条目）
- `src/main/kotlin/com/qitong/gateway/model/Models.kt`（version）
- `build.gradle.kts`（version）
- `README.md`（CHANGELOG 条目）
