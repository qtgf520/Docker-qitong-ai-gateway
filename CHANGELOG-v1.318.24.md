# v1.318.24

## 需求（用户报）
1. 「模型测速 / 实测通道 目前不是很好，全部优化，把代码 60% 优化好」
2. 「NGINX 反向代理 也根据本源码优化好，反代 好像有好多没搞好」

## 线上实测证据（改之前）
- `speed_history`：24437 行 / 713 model_key。最近一轮里 8 个模型「全通道失败（ttft=-1, mask=0）」：
  `27::glm-5v-turbo` / `27::glm-5.3-flashx` / `27::glm-5.4`（智谱）、
  `6::agnes-image-2.5-flash` / `6::agnes-image-2.0-flash` / `6::agnes-2.5-flash` /
  `6::agnes-video-2.5-flash` / `6::agnes-video-3.0-preview`（Agnes）。
  成功模型大多 mask=1（只有文本），少数 17/19/27。
- nginx：网关域名 `ai.jili5.cn` 已有 `/ → 18080`、`/v1 → 18889/v1`，但
  **没有 `proxy_buffering off`（SSE 流式被攒批）、没有上游长连接复用、没有 /api/terminal 专用 SSE location**；
  另外 3 个反代站（dsh/qitong/tool.quanxin365.cn）**缺 X-Forwarded-Proto / 缺 WebSocket Upgrade / 缺超时 / 缺关缓冲**。

## 根因（测速「一直不好」的 6 个真缺陷）
| # | 缺陷 | 后果 |
|---|---|---|
| 1 | **TPS 虚高**：SSE 每个 delta 都调 `estimateTokens`（内部 `coerceAtLeast(1)`），一小片标点也算 1 token | 短回复被算成上百 token，TPS 被凭空放大数倍，排行榜排序失真 |
| 2 | **探针串行 + 60s 读超时**：单模型 4 个模态探针串行，最坏 4 分钟；且复用通用 client（readTimeout 60s） | 「测速一直转圈」，一轮全量几小时跑不完 |
| 3 | **探针无缓存**：每次全量测速给 700+ 模型各打 4 个探针（2800+ 次上游请求） | 配额被打爆 → 后面全 429 → 成绩一塌糊涂 |
| 4 | **`markModelSuccess/Failed` 抹掉实测掩码**：真实请求成功/失败会整条重写 `ModelHealth`，没带上 `channelMask` | 一次真实流量就把「图片/语音/视频/工具」实测位清空，能力感知路由退化成只看声明 |
| 5 | **单模型测速历史不落掩码**：`speedTestOneModel` 的 `addSpeedHistory` 没传 `channelMask`（默认 0） | 重启后 / 单模型历史里通道位全丢，前端显示「未测」 |
| 6 | **批量测速无异常隔离**：整轮一个 try/catch 包住 for 循环 | 任何一个模型抛异常就中断整轮，剩下模型测不到 |

## 修法（根因层）
### A. 测速器（GatewayScheduler.kt）
1. **TPS 改正确**：SSE 先把正文累积到 StringBuilder，循环结束统一 `estimateTokens` 一次。
2. **测速 payload 确定性**：`temperature=0`、`max_tokens=128`（去掉随机带来的成绩漂移，少花 1/3 配额）。
3. **调用级超时**：`measureModel` 的客户端在原「绑定代理 client」上 `newBuilder()` 叠加
   `connectTimeout=8s / readTimeout=30s / callTimeout=33s`（防止上游持续吐心跳永不出正文时卡死）。
4. **失败留因**：异常分支不再吞掉，`netReason()` 映射超时/域名解析失败/连接失败/网络异常，写入 `failReason`。
5. **探针改造**：
   - 新增 `probeClient`（20s 超时 + callTimeout）与 `probeClientFor(provider, model)`（保留绑定代理能力）；
   - `probeModalityEx()` 返回 `ProbeResult(ok, reason, skipped)`：HTTP 200 还要校验「非空壳」
     （空 body / 有 error 字段 / choices 为空 → 不算通）；
   - 失败人话化复用 `classifyFailReason`，429 单列；
   - `probeModality()` 保留原布尔签名（旧调用点零改动）。
6. **探针结果记忆（缓存）**：`probeMemo` + `probeTtlMs()`（配置 `speed_probe_ttl_hours`，默认 24，0=不缓存）。
   全量测速与单模型测速都走 `probeModalityCached`，TTL 内不重复打上游。
7. **限流不抹证据**：全量测速里探针返回 429 时**保留上次实测位**（宁留勿抹）。
8. **`markModelSuccess/Failed` 继承 `channelMask` / `channelCount`**（失败还继承 ttft/tps/tokenCount）。
9. **全量测速结束 `persistMarks(true)`**，掩码异步落 `cap_channel_mask_v1`。

### B. 单模型测速（AdminApi.speedTestOneModel）
1. **4 个模态探针并行**（`coroutineScope` + 4×`async(Dispatchers.IO)`），最坏耗时从 ~240s 降到 ~20s。
2. **补传 `channelMask` 落库**，并 `persistMarks(true)`。
3. **返回新增 `channelFailReasons` / `textFailReason`**，前端可直显「图片通道不通：限流(429)」。

### C. 批量测速（Main.kt /api/speedtest/start）
- 每个模型 `runCatching` 独立包裹，异常写进结果（`failReason=测速异常:…`）后**继续跑下一个**，不再中断整轮。

### D. nginx（服务器实际配置 + 本文档存档模板）
- `ai.jili5.cn.conf`：
  - 新增 `upstream qitong_gw_v1`（18889, keepalive 64）/ `qitong_gw_web`（18080, keepalive 16）；
  - `/v1`：`proxy_buffering off` + `proxy_request_buffering off` + `proxy_cache off` + `gzip off`
    + `chunked_transfer_encoding on`（SSE 真流式四件套）+ 600s 超时 + `client_max_body_size 200m`
    + `Connection ""`（上游长连接复用）；
  - 新增 `/api/terminal` 专用 location（后台终端日志 SSE，同样关缓冲 + 600s）；
  - `/`：关缓存 + 开 gzip（types 白名单）+ 600s + `client_max_body_size 100m`。
- `dsh/qitong/tool.quanxin365.cn.conf`：补 `X-Forwarded-Proto`、WebSocket `Upgrade/Connection`、
  `proxy_http_version 1.1`、`connect 10s / send 600s / read 600s / send_timeout 600s`、`proxy_buffering off`。
- 全部改前 `cp .bak-v131824-时间戳`，改后 `nginx -t` 通过再 `nginx -s reload`。

## 兼容与回退
- 新增配置 `speed_probe_ttl_hours`（默认 24，0=禁用缓存）、`speed_min_interval_min`（沿用 10 分钟）。
- 回退：`backup/备份_20270102_141535_v131824_*.bak`（本地源码）；
  服务器 `ai.jili5.cn.conf.bak-v131824-20270102_225411` 与 3 个站点的 `.bak-v131824-*` + `nginx -s reload`。
- 探针缓存只影响「是否重打上游」，不影响判定逻辑；TTL=0 即回到每次真打。

## 影响文件
- `src/main/kotlin/com/qitong/gateway/http/GatewayScheduler.kt`
- `src/main/kotlin/com/qitong/gateway/http/AdminApi.kt`
- `src/main/kotlin/com/qitong/gateway/Main.kt`
- `src/main/kotlin/com/qitong/gateway/db/Database.kt`（seedUpdateLogs 条目）
- `src/main/kotlin/com/qitong/gateway/model/Models.kt`（version）
- `build.gradle.kts`（version）
- `README.md`（CHANGELOG 条目）
- `docs/nginx-反向代理配置模板.md`（新增，存档源码对齐的 nginx 模板）
