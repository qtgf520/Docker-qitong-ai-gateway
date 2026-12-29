## v1.318.17 — 多 key 独立管理 + 积分池（通用/专属）+ 不放弃重试

**发布日期**：2026-12-29
**版本号**：1.318.17

### 一、多 key 独立管理（用户诉求 1、3）
- 新增「多key」独立页面，导航项位于**服务商上方**（模型供给分组内）。
- 先选服务商 → 进入后可独立添加 / 编辑 / 删除 Key。
- 每个 Key 可设：**总额度**（0=不限）、**5h 窗口额度**、**刷新周期**（每日/每周/每月）、**免费额度自动更新**（如日日新这类按周期自动回血的免费额度）。
- **权限隔离**：Key 归属 `provider_keys.owner_id`，列表/编辑/删除只放行属主本人与管理员；其他用户看到 0 条，越权请求一律拒绝（页面返回「无权操作」）。API Key 一律脱敏回显（`sk-smo****3456`），编辑时留空保持原 Key 不变。

### 二、积分池体系（用户诉求 2）
- 新增「积分池」页签：**通用积分池**（所有 Free 模型可用）+ **专属池**（按模型关键字匹配）。
- 每个池四个维度可视化：周期刷新 · 本周余额 / 5h 窗口可用（含百分比进度条与重置时刻）/ 下次重置 / 活动固定积分。
- 扣减顺序（对齐用户截图中的平台积分体系）：
  - **Flash-lite 类模型** = 专属池周期 → 通用池周期 → 通用池活动固定；
  - **其他模型** = 通用池周期 → 活动固定。
- 所有扣减同样受各池 5h 滚动窗口额度约束；某池到上限自动暂停并转下一池。

### 三、多 key 优先 + 额度到顶自动切换（用户诉求 3）
- 转发层候选 Key 顺序改为：**当前用户多 key → 系统多 key → 旧密钥池 → 服务商主 key**（用户明确要求「与默认服务商 Key 重叠时优先匹配多 key 的额度/积分」）。
- 额度已用完（周期额度或 5h 窗口到顶）的 Key 会被自动跳过 → 达到「额度到顶自动切别的线路 / 模型」。
- 新增 `quota_usage_log` 用量表，每次成功调用记录：用户、服务商、Key、模型、tokens、扣减积分、扣减来源（如 `pool2:周期1000.00;`）。页面「用量记录」页签可查。

### 四、重试语义改造（用户诉求 4）
- 同一模型超时重试、限流（429/402）重试默认次数：**2 → 10**（指数退避，上限 15s，`same_model_retry` / `rate_limit_retry` 可调 0~50）。
- 整池（首选池 + 兜底池）一轮全部失败后，不再直接回「所有上游模型均不可用」，而是进入**整池重试轮次**（默认 3 轮，`pool_retry_rounds` 可调 0~20），轮次间隔指数退避（1s→2s→4s，上限 15s）；下一轮会把全量已启用模型（含先前因冷却被过滤的）重新带上再打一轮。
- 只有在多轮重试确实无果后，才返回原有的可读提示（仍带失败原因与状态码）。

### 五、数据表（启动时自动建表 ensureSchema）
| 表 | 用途 | 关键字段 |
|---|---|---|
| `provider_keys` | 多 Key 实体 | provider_id / owner_id / api_key / quota_total / quota_used / window_limit / window_used / window_reset_at / refresh_cycle / auto_free / period_reset_at / last_used_at / last_error |
| `quota_pools` | 积分池 | owner_id / name / pool_type(general·dedicated) / model_pattern / period_quota / period_used / period_reset_at / activity_credits / activity_used / window_limit / window_used / window_reset_at / refresh_cycle / enabled |
| `quota_usage_log` | 用量记录 | owner_id / provider_id / key_id / model_id / tokens / credits / source / created_at |

### 六、新增 API（全部 requireAuth，按归属鉴权）
- `GET  /api/multikey/keys?providerId=` — 列表（按 owner 过滤，Key 脱敏）
- `POST /api/multikey/keys` — 新增/编辑
- `DELETE /api/multikey/keys/{id}` — 删除
- `POST /api/multikey/keys/{id}/reset` — 重置已用额度与 5h 窗口
- `GET  /api/multikey/pools` — 积分池列表
- `POST /api/multikey/pools` — 新增/编辑积分池
- `DELETE /api/multikey/pools/{id}` — 删除积分池
- `GET  /api/multikey/usage?limit=` — 用量记录 + 汇总

### 七、改动文件
- 新增 `src/main/kotlin/com/qitong/gateway/http/MultiKeyManager.kt`（额度/积分引擎，含表结构、CRUD、扣减、候选 Key 解析、用量日志）
- 新增 `src/main/kotlin/com/qitong/gateway/AdminJs12.kt`（多key 页面前端：keys / pools / usage 三个页签）
- `src/main/kotlin/com/qitong/gateway/http/GatewayProxy.kt`（多 key 优先候选 + 重试默认 10 次 + 整池重试轮次 + 消耗扣减挂钩）
- `src/main/kotlin/com/qitong/gateway/Main.kt`（8 个 multikey API + 启动 ensureSchema）
- `src/main/kotlin/com/qitong/gateway/WebUi.kt`（导航项「多key」+ `view-multikey` 容器 + 拼接 AdminJs12）
- `src/main/kotlin/com/qitong/gateway/AdminJs1.kt`（DEV_PAGES 增加 multikey）
- `src/main/kotlin/com/qitong/gateway/db/Database.kt`（update_logs 新增 v1.318.17 条目）
- `src/main/kotlin/com/qitong/gateway/model/Models.kt` + `build.gradle.kts`（版本 1.318.17）

### 八、验证结果
- `python3 scripts/check_adminjs.py`：AdminJs1~12 全部通过（AdminJs12 17575 字符）
- 真实页面拼接校验 `tools/check_admin_js.py`：544515 字符通过
- 本地冒烟：多 key 新增/列表/脱敏正常；普通用户列表 0 条、删除/修改被拒（「无权限删除该 Key」「无权限修改该 Key」）；积分池创建正常；扣减引擎实测 —— `deepseek-flash-lite` 扣专属池 1000，`gpt-4o` 扣通用池 500，`provider_keys.quota_used/window_used` 同步累加，用量日志 source 记录正确；额度耗尽的 Key 被 `keyCandidates` 跳过、恢复后重新进入候选首位。
- 线上：version=1.318.17 healthy，jar sha256 `1f1c86bd…e626` 双端一致，`/admin` 含 multikey 导航与前端函数，未登录 `/api/multikey/keys` 返回 401。
