# ⚡ 綦桐AI网关 · Docker 服务器版

> **QiTong AI Gateway · Docker Server**
> 把「綦桐AI网关」安卓版完整功能搬到服务器，一键 Docker 部署！

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Docker](https://img.shields.io/badge/Docker-✅%20Compose-2496ED)](compose.yaml)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.3.10-purple)](build.gradle.kts)
[![Ktor](https://img.shields.io/badge/Ktor-3.1.0-orange)](build.gradle.kts)

---

## 🚀 简介

**綦桐AI网关 Docker版** 是安卓版綦桐AI网关的服务器版实现，把手机上的本地 AI API 网关完整移植为可在任意服务器/VPS 上运行的 Docker 服务。

- 统一管理多个 AI 服务商（OpenAI / DeepSeek / Claude / Ollama / 中转）和模型
- 对外提供 **OpenAI / Claude / Gemini 三大格式** 的兼容 API（16+ 接口）
- 内置 **Web 管理后台**：服务商、模型、测速排行、强制故障池、API密钥、路由规则、用量统计、用户管理、个人人格配置
- **智能故障转移**：模型失败自动切换池内下一个可用模型
- **qtai-sj 虚拟模型**：自动选最快可用模型，全网关可用
- 深色科技风 UI，一比一对齐安卓版主题（靛蓝 #4F46E5 / 青 #06B6D4 / 深底 #0F172A）
- 手机/电脑全自适应：移动端汉堡菜单 + 底部导航，桌面端侧边导航

## ✨ 功能特性

| 功能 | 说明 |
|:-----|:------|
| 🔑 **API密钥管理** | 独立密钥管理，每把钥匙可控制模型权限、qtai-sj 访问、启停、编辑 |
| 📡 **完整API适配** | OpenAI / Claude / Gemini 三大格式，16 个接口全兼容 |
| 🚀 **qtai-sj 测速** | 虚拟模型自动选最快，带健康缓存 |
| 🧠 **人格系统** | 自定义名字/年龄/性格/语气/背景 + 大五人格维度滑块 + 记忆开关 |
| 🎯 **强制故障池** | 多模型绑定，故障自动切换，池灯显示当前活跃模型 |
| 🔄 **智能故障转移** | 自动测速（5分钟~4小时间隔）+ 失败切换 |
| 🔌 **多服务商管理** | OpenAI / DeepSeek / Claude / Ollama / Custom，CRUD 齐全 |
| 🌐 **代理支持** | HTTP/HTTPS/SOCKS5 代理配置（UpstreamClient） |
| 💬 **内置聊天** | 完整会话管理，对话气泡，调真实模型 |
| 📊 **用量统计** | 按模型统计 tokens/流量/调用次数 |
| 📋 **地址显示** | 首页展示网关地址（IP:端口），一键复制 |
| 👥 **用户管理** | 用户增删改、角色、额度限制、绑定模型、重置密码 |
| 🌐 **Web后台** | 深色科技风，桌面+移动全自适应 |

## 🐳 快速部署

### 方式一：Docker Compose（推荐）

```bash
# 1. 克隆
git clone https://github.com/qtgf520/Docker-qitong-ai-gateway.git
cd Docker-qitong-ai-gateway

# 2. 构建镜像（本地已编译 jar 则跳过）
docker compose build --no-cache

# 3. 启动
docker compose up -d

# 4. 查看状态
docker compose ps
```

启动后：
- 🌐 **Web后台**: `http://服务器IP:18080`
- ⚡ **网关API**: `http://服务器IP:18889/v1`

默认管理员：首次启动自动创建（登录后请在「设置 → 修改密码」中修改）

### 方式二：直接运行 jar

```bash
# 需要 JDK 17+
java -jar qitong-gateway.jar
# 环境变量：WEB_PORT=18080 GATEWAY_PORT=18889 DB_PATH=/data/qitong/gateway.db
```

### start.sh 一键管理

```bash
./start.sh up      # 构建并启动
./start.sh down    # 停止
./start.sh logs    # 查看日志
./start.sh status  # 查看状态
```

## 🔌 API 接口

### 网关接口（OpenAI 兼容，`http://IP:18889/v1`）

| 接口 | 方法 | 说明 |
|:-----|:-----|:-----|
| `/v1/models` | GET | 模型列表（含 qtai-sj） |
| `/v1/chat/completions` | POST | 对话补全（流式 SSE） |
| `/v1/completions` | POST | 文本补全 |
| `/v1/messages` | POST | Claude 消息格式 |
| `/v1/embeddings` | POST | 嵌入向量 |
| `/v1/rerank` | POST | 重排序 |
| `/v1/moderations` | POST | 内容审核 |
| `/v1/audio/speech` | POST | 文本转语音 |
| `/v1/images/generations` | POST | 图像生成 |
| `/v1/videos` | POST | 视频生成（同步） |
| `/v1/video/generations` | POST | 视频任务（异步） |
| `/v1beta/models/{model}:generateContent` | POST | Gemini 格式 |
| `/v1/realtime` | WS | 实时语音 |
| `/health` | GET | 健康检查 |

> 所有接口支持 `model: "qtai-sj"` 自动解析为当前活跃模型；支持密钥验证（Authorization: Bearer xxxx）。

### 后台接口（`http://IP:18080/api`）

服务商、模型、测速、密钥、路由规则、用量、用户、人格、聊天、配置、网关启停... 共 30+ 接口，详见源码 `Main.kt`。

## 🏗️ 技术栈

- **语言**：Kotlin 100% (JVM)
- **服务端**：Ktor Server 3.1.0 (Netty)
- **HTTP**：OkHttp 4.12.0
- **数据库**：SQLite (JDBC)
- **序列化**：Kotlinx Serialization
- **密码**：BCrypt
- **构建**：Gradle 9.1.0 / JDK 17
- **部署**：Docker + Docker Compose

## 📁 项目结构

```
├── src/main/kotlin/com/qitong/gateway/
│   ├── Main.kt              # 入口 + 全部路由
│   ├── WebUi.kt             # Web UI（深色科技风）
│   ├── AdminJs1.kt          # 后台JS：框架+首页+服务商
│   ├── AdminJs2.kt          # 后台JS：模型+测速+聊天
│   ├── AdminJs3.kt          # 后台JS：密钥+规则+用量+设置+用户
│   ├── auth/AuthManager.kt  # 注册/登录/改密
│   ├── db/Database.kt       # SQLite 数据层
│   ├── http/                # 网关代理+调度+规则
│   ├── model/Models.kt      # 数据模型
│   └── network/             # 上游客户端+SOCKS5
├── build.gradle.kts
├── compose.yaml
├── Dockerfile
└── start.sh
```

## 🔀 域名反向代理配置（Nginx）

> 通过域名访问綦桐AI网关（含 HTTPS），推荐用 Nginx 反代。配置后将自动在首页显示当前访问域名地址。

### 配置要点
- **Web 后台** → `http://127.0.0.1:18080`（管理页面）
- **网关 API** → `http://127.0.0.1:18889`（OpenAI 兼容接口，/v1/* 开头）

### Nginx 配置示例（宝塔面板 / 通用）

```nginx
server {
    listen 80;
    server_name ai.yourdomain.com;   # 换成你的域名

    # 网关 API（/v1 等 OpenAI/Claude/Gemini 接口）→ 18889
    location ^~ /v1 {
        proxy_pass http://127.0.0.1:18889;
        proxy_set_header Host $http_host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_buffering off;              # 流式 SSE 必须关闭缓冲
        proxy_read_timeout 300s;
    }

    # 健康检查 → 18889
    location = /health {
        proxy_pass http://127.0.0.1:18889;
        proxy_set_header Host $http_host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    }

    # 其余（Web 后台/登录/静态资源）→ 18080
    location / {
        proxy_pass http://127.0.0.1:18080;
        proxy_set_header Host $http_host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    }
}

# HTTPS 配置（certbot 或宝塔 SSL 申请证书后自动生成）
server {
    listen 443 ssl http2;
    server_name ai.yourdomain.com;
    # ... ssl_certificate 等由证书工具自动配置
    # 转发规则同上（/v1 → 18889，/ → 18080）
}
```

### ⚠️ 关键提醒
1. **`proxy_buffering off` 必须开**：网关的流式 SSE（打字机效果）依赖实时传输，关闭缓冲才能正常推送
2. **`X-Forwarded-For` 必须传递**：网关用它识别真实客户端 IP（限流/登录日志/暴力破解告警依赖）
3. **HTTPS 建议开启**：公网运营建议用 `https://` 访问，否则 API Key 明文传输有风险
4. **配置后刷新首页**：首页"网关地址"卡片会自动显示 `https://ai.yourdomain.com/v1`（匹配当前访问域名）
5. 宝塔面板：在"网站 → 添加站点"填域名，然后修改 Nginx 配置加入上面的 `location` 块
6. **★ v1.150 官网首页**：`/` 根路径现在是官网首页（未登录显示官网，已登录自动进控制台）。反代时根路径照常转发到 18080 即可；如需强制跳转控制台可加 `location = / { return 302 /admin; }`（可选）

## 🛡️ 安全注意

- 首次登录后**立即修改默认管理员密码**
- 如需对外提供 API，请在后台开启「API密钥校验」并生成密钥
- 生产环境建议通过 nginx 反向代理 + HTTPS 对外暴露

## 📄 License

[Apache License 2.0](LICENSE)

```
Copyright 2026 綦桐 (qtgf520)
```

> 此项目为安卓版「綦桐AI网关」的服务器版移植，开源仅供学习交流。

## 📮 联系方式

- 官方QQ群：1007488535 💬
- GitHub: [qtgf520/Docker-qitong-ai-gateway](https://github.com/qtgf520/Docker-qitong-ai-gateway)

---

## 📝 更新日志（CHANGELOG）
### v1.318.20（修「选了服务商仍报缺少服务商」：前端 api() 字符串 body 未带 Content-Type）
- **用户反馈**：弹窗里服务商已选、Key 已填，点保存仍弹「缺少服务商（请先在弹窗里选择所属服务商）」
- **根因（前端，不是服务商）**：`api()` 只在 `body` 是对象时才序列化并加 `Content-Type: application/json`；而 `mkEditKey` 等 9 处调用传的是 `body: JSON.stringify(body)`（字符串）→ 请求没有 JSON 头 → 后端 Ktor `receive<JsonObject>()` 反序列化失败 → `getOrElse` 落到空对象 → `providerId=0` → 报「缺少服务商」。为何之前快速验证通过：脚本用 curl 且带了 Content-Type
- **修法一（前端）**：`api()` 增加分支，`body` 是字符串时也补 `Content-Type: application/json`
- **修法二（后端兜底，共 172 处）**：新增 `ApplicationCall.receiveJsonObjectLoose()`，自己读原始字节再 `Json.parseToJsonElement`，兼容「二次字符串化」的 JSON（带引号的 JSON 字符串自动解包），解析不了才回空对象不抱 500；`Main.kt` 全部 `call.receive<JsonObject>()` 统一替换
- **连带修好**：多key 添加/编辑 Key、积分池保存、agent-v2 状态与试跑、记忆批量删除 等 9 处此前静默失败

### v1.318.19（彻底修：多key 添加 403「缺少服务商」）
- **用户反馈**：v1.318.18 后仍提示「缺少服务商」、就是添加不了
- 线上取证：`docker logs` 21:25~21:27 连续 **9 次 `POST /api/multikey/keys` → HTTP 403**（请求确实发出，被 v1.318.18 新加的校验拦住）
- 根因：v1.318.18 的「可用服务商」按「该用户有可见模型」收紧，而线上 13 个服务商 owner 分别是 1/16/36，普通用户模型可见性极窄 → 下拉近乎空 → providerId=0 或选了不可用服务商 → 403
- 修法：`usableProviders` 改为 **管理员=全部服务商，普通用户=全部「已启用」服务商**（删掉模型可见性过滤）；`saveKey` 删掉 `canAttachTo` 权限校验（不再报 403），仅保留「服务商必须真实存在」硬校验
- 前端 `mkEditKey`：服务商列表为空时自动先拉一次 `/api/multikey/providers` 再开弹窗；空态文案改为「当前没有任何「已启用」的服务商…」+ 刷新按钮
- 烟测实测（user18 普通用户）：下拉 11 个服务商、添加 Key 成功（id=3 已入库）、缺 providerId → 「缺少服务商（请先在弹窗里选择所属服务商）」、9999 → 「服务商不存在（可能已被删除），请重新选择」

### v1.318.18（修「多key 添加提示无服务商」+ 多key 对普通用户开放）
- **修用户反馈的坑**：多key 页点「+ 添加 Key」直接弹「请先在上方选择服务商」、弹窗都打不开
- 根因一：弹窗里本来就有「所属服务商」下拉，前端却多加了一道「必须先选」的硬拦 —— 已去掉，弹窗内直接选、默认选中第一个/当前值
- 根因二：下拉读的是 `/api/providers`（服务商**管理权限**可见集），线上 13 个服务商全是某管理员私有 → 普通用户拿到空数组
- 新增 `GET /api/multikey/providers`：按「该用户可用的服务商」返回最小字段（id/名称/类型/是否启用/我的 key 数），**不回 apiKey、baseUrl、ownerId**
- 没有可用服务商时页面给出明确引导卡片（找管理员开服务商 / 自己添加）+ 一键刷新，不再闷着报错
- 安全兜底：`saveKey` 增服务商存在性与可挂权限校验（不存在/不可用 → 明确中文原因，HTTP 403）
- 多key 页对普通用户开放：用户壳导航加「多key」入口，`multikey` 从 DEV_PAGES 移出（数据安全仍靠后端 owner 隔离 + API 层）

### v1.318.17（多key 独立管理 + 积分池（通用/专属）+ 不放弃重试）
- **① 多key 独立页面**：导航「多key」位于**服务商上方**。先选服务商 → 独立添加/编辑/删除 Key，可设总额度、5h 窗口额度、刷新周期与**免费额度自动更新**（如日日新每周自动回血）。
- **② 权限隔离**：Key 归属 `owner_id`，只有属主本人（与管理员）可见可改，其他用户列表为空、越权请求被拒；API Key 一律脱敏显示，编辑留空保持原 Key。
- **③ 积分池**：通用积分池（所有 Free 模型可用）+ 专属池（按模型关键字）。每池可视：周期刷新·本周余额 / 5h 窗口可用（百分比进度条 + 重置时刻）/ 下次重置 / 活动固定积分。
- **④ 扣减顺序**：Flash-lite 类模型 = 专属池周期 → 通用池周期 → 通用池活动固定；其他模型 = 通用池周期 → 活动固定；均受各池 5h 滚动窗口约束，某池到上限自动转下一池。
- **⑤ 多 key 优先 + 自动切换**：候选 Key 顺序 = 用户多 key → 系统多 key → 旧密钥池 → 服务商主 Key；额度耗尽的 Key 自动跳过（额度到顶自动换线路/模型）。
- **⑥ 用量记录**：新增 `quota_usage_log`，每次调用记 tokens、扣减积分与来源。
- **⑦ 重试不放弃**：同模型超时/限流重试默认 2 → **10 次**（退避上限 15s）；整池一轮全败后自动进入整池重试轮次（默认 3 轮），全部无果才返回「所有上游模型均不可用」。
- **⑧ 新增 API**：`/api/multikey/keys`（GET/POST/DELETE + `/reset`）、`/api/multikey/pools`（GET/POST/DELETE）、`/api/multikey/usage`。

### v1.318.16（获取模型改「先看后选」+ 修 p数字模型对普通 key 不显示）
- **① 服务商「获取模型」流程重做**：新增「获取模型」按钮 → 拉取上游 `/v1/models` 清单**不入库** → 弹窗内逐个或「全部测速（仅新模型）」→ 「只选测速通的」 → 「添加勾选的模型」。已在库的标「已在库」不重复添加；测速通的自动勾上。老的「一键同步」保留为兼容入口。
- **② 根因修复 `/v1/models` 列表显示不全**：线上实测同一库管理员看到 57 条、普通用户 Key 只看到 18 条 —— 39 个已启用模型是 `owner_id=0 && is_public=0` 的「无主私密」状态（同步入库时没写归属，默认 ownerId=0 / isPublic=false），被 `isPublic || ownerId==自己 || authorized` 全部挡掉。
- **③ 统一模型可见性判定（`ModelVisibility`）**：管理员全见 / 无属主请求全见 / 公用可见 / 私有仅属主与授权人 / **系统模型（owner_id=0）默认对全体用户可见**（可用 `gateway_config` 的 `system_model_visible=false` 关掉回退严格口径）；替换原来 8 处各自写死的过滤。
- **④ 归属继承**：同步/批量添加的新模型一律继承服务商归属（`ownerId=provider.ownerId`，`isPublic=provider.isPublic||ownerId==0`），不再产出不可见模型；启动迁移把历史 39 条标为公用（打标只跑一次）。
- **⑤ 连带修复**：测速与多通道探针原来固定用直连客户端，绕过了「绑定代理」，绑定代理的服务商一测速必超时；现统一走 `UpstreamClient.getClientForProvider`。

### v1.318.15（代理设置上线：HTTP / HTTPS / SOCKS5 + 绑定服务商多选）
- **① 新增「代理设置」页面**：后台侧边栏「智能体运维」分组内（导航项 <code>proxies</code>），可新建/编辑/启停/删除/测连通出站代理，支持 HTTP · HTTPS · SOCKS5 三种类型，可选填代理认证账号密码（保存后密码不回显，编辑留空即保持原密码）。
- **② 绑定服务商多选**：一个代理可同时勾选多个服务商；被绑定的服务商出站请求一律走该代理；同一服务商命中多条已启用代理时取 id 最小那条；未勾选任何服务商 = 不参与出站。
- **③ 四条出站路径统一生效**：主转发、调度大脑、连接预热、拉取服务商模型列表与测速全部走同一「按服务商 → 绑定代理」判定，不再只有主转发走代理。
- **④ 代理客户端不再污染全局**：按代理档案缓存独立 OkHttpClient（无需临时改写全局配置），高并发下不会串到别人的代理；代理变更后自动清缓存立即生效。
- **⑤ 权限收紧**：代理属基础设施敏感信息（地址/端口/账号），仅管理员可读可改可测；普通用户读到的代理列表为空。
- **⑥ 修掉旧版遗留隐患**：`getClientForProxy` 构建客户端时会临时改写全局 `currentConfig` 并还原，并发下可能把 A 服务商的代理套到 B 的请求上；改造为无副作用构建。

### v1.318.14（官网首页恢复 + 入口纯前端分流）
- **① 官网首页回归**：v1.313「页面层不再鉴权」把 `/` 直接改成返回后台壳，未登录访客也落进控制台，官网首页变成死代码。现新增 `/landing` 显式路径返回官网首页（功能特性 / 快速部署 / API 对接全保留）。
- **② `/` 改成纯前端分流门户**：localStorage 有 `qt_token` → 自动进 `/admin`；没有 → 自动进 `/landing`。服务端零鉴权，完全遵守 v1.313 铁律，不会再把管理员锁在门外；JS 不可用时给出两个入口按钮，绝不白屏。
- **③ 官网内容补齐**：新增「MCP 工具对接」功能卡与「✅ 支持 MCP 对接」徽章，机器人接入卡片补写说明。
- 入口：`/` 门户 · `/landing` 官网 · `/admin` 控制台 · `/dev` 开发者面板 · `/login` 登录。

### v1.318.13（MCP 账号授权码打通 + 全站 MCP 管理 + 节点 MCP 标记）
- **① 6 位账号授权码（新表 `mcp_tokens`）：一个码三处通用**
  - 网页个人中心拿码 → QQ/微信群里发「账号授权码 123456」即绑定登录（自动获取账号信息与权限，无需私聊）。
  - 同一个码填进 MCP 客户端 `Authorization: Bearer 123456`，外部 Agent 就以**你的身份**调用本站 MCP 工具。
  - 支持生成 / 轮换（旧码立即失效）/ 停用 / 删除，并记录 `last_used_at` 便于后台看谁在用。
  - 旧「QQ 绑定码」一次性 5 分钟码继续兼容，老流程不失效。
- **② MCP 鉴权升级 + 匿名只读降级**
  - 两处 `/mcp`（网关端口 18889、Web 端口）统一按 **6 位授权码 → API Key → 会话** 的顺序解析身份。
  - 不带任何凭证不再直接 401：降级为**匿名只读**，可查 `tools/list` 与只读工具，写/改类工具一律拒绝并提示怎么拿授权码。
- **③ 账号上下文自动注入（每次发话自动带上）**
  - `initialize` 的 `instructions`、`tools/list` 与 `tools/call` 响应均附 `_context`（用户名 / 角色 / 余额 / 可用工具范围），外部 Agent 不必再问「我是谁、我还剩多少钱」。
- **④ 工具清单按身份裁剪**
  - 匿名 = 只读且非管理员专属；普通用户去掉管理员专属；管理员全量。省 token、不误导外部模型。
- **⑤ 后台 MCP 管理页重做**
  - 新增「本站 MCP 服务」卡片：**管理开关**（一关全站 MCP 对接被拒）、接入地址一键复制、工具总览四类计数、查看全部工具清单。
  - 新增「我的账号授权码」卡片：生成 / 轮换 / 停用 / 删除 / 最近使用时间。
  - 服务器列表加**全选 + 批量启用 / 批量停用 / 批量删除**。
- **⑥ 首页节点卡片标注 MCP**
  - 标题加「本站支持 MCP 对接」徽章；**每个节点行下都给出该节点的 MCP 地址**（同域名 `/mcp`）并可一键复制。
- **⑦ 沙盒动态 MCP 工具权限提级**
  - `服务器名__工具名` 动态工具此前落到 `else` 分支被当成 `user/read` 放行，现显式提级为 `user/modify`，与 `mcp_call` 口径一致。

### v1.318.12（单选模型失败重试无效 / 最终返回空白 —— 五处缺陷修复）
- **① 全部失败兜底流式响应空白（最高）**
  - 兜底 SSE 分支直接写**裸 JSON**，缺 `data: ` 前缀，客户端一个帧都解析不到 → 显示空白。
  - 已改为 `data: <json>\n\n` 标准 SSE 帧（与 v1.296b 同一类教训）。
- **② 重试判定被并发请求污染（高）**
  - `lastUpstreamCode` 是类级 `@Volatile` 字段，同一 Proxy 实例服务所有请求：请求 A 撞 429 写入，请求 B 读到 429 → 白等重试 + 误记冷却。
  - 改为 `AttemptOutcome` 按请求传递，类级字段彻底删除。
- **③ 严格单模无同名通道时没有任何备选（高）**
  - 线上 `deepseek-flash` 仅 1 条启用通道，重试耗尽后直接落「全部失败」。
  - `same_model_retry` 默认 `1 → 2`（coerce 0..4）、`upstream_retry_delay_ms` 默认 `1500 → 600`，与 Android APP 版一致。
  - 兜底提示补真实失败原因与状态码（429 限流 / 402 余额不足 / 401 鉴权失败 / 404 模型不存在 / 504 超时 / 5xx 服务异常 + 上游错误摘要）。
- **④ 上游忽略 stream=true 回普通 JSON → 空白（高）**
  - 新增 `chatCompletionJsonToSse`（对齐 APP 版 `OpenAiStreamCompat`）：把 chat.completion JSON 本地转成完整 SSE 序列（content 帧 + finish 帧 + `[DONE]`），支持 `tool_calls`-only 合法形态。
  - 转换失败（无 choices/无正文）按语义失败处理，换下一个模型，绝不把空内容当成功。
- **⑤ 流式预读字节未计入流量统计（中）**
  - 预读门控扣住的 `preBytes` 现在也累加进 `downloadBytes`，避免「只收到首块」的流被误判成「上游没给数据」。

### v1.318.11（群管功能五处缺陷修复）
- **① 「允许管理操作」开关形同虚设（高）**
  - `adminManage` 字段一直存在数据库与后台弹窗里，但执行链路从不读取 —— 关掉开关照样能禁言、踢人。
  - 新增统一闸门 `groupAdminDeny(groupOpenid, needFlag)`，三层判定：群是否登记 → 总开关 → 分项开关（禁言/踢人）。
- **② 群未登记时整条权限校验被跳过（高）**
  - 旧写法 `if (gc != null && flag != true) return deny` —— `gc == null`（群不在后台登记）时条件为假，**直接放行**，等于任何陌生群都能用群管命令。
  - 改为 **fail-closed**：群未登记一律返回「本群未在后台登记，群管功能默认关闭」。
- **③ 中文连写命令必然失败（高）**
  - 旧实现要求空格分隔，群内发「踢xxx」永远匹配不上。
  - 现在 `matchBuiltin` 依次尝试：空格 → 中文冒号 → 英文冒号 → 直接跟在「踢/踢出」后；执行处再用 `split(Regex("[\\s@,，、]+"))` 剥离昵称干扰。
- **④ 卡片模式永远改不了（中）**
  - `/api/qq/groups/update` 忽略 `cardMode`、`/api/qq/groups` 白名单漏该字段、前端也不传 → 全链路断开。
  - 三处全部补齐，群配置弹窗新增「💬 回复模式」区块。
- **⑤ 群管无独立日志（中）**
  - 4 处群管日志 type 全写 `command`，线上无法区分是否真执行过（`qq_logs` 里零条记录也是这个原因）。
  - 改为 `group_admin`，可直接 SQL 取证。

### v1.318.10（线上 UI 审计修复）
- **① 弹窗键盘避让失效**：尾部 `modal-box` 覆盖规则压掉了全局避让，已删；`.topbar/.content/.sidebar` 补 `env(safe-area-inset-top)`。
- **② 首页轮询风暴**：2s 轮询各自发请求，单屏十余个请求/2s。抽出 `applyPoolStatus/drawLiveModel/drawChannelRuntime`，轮询与首屏各收敛为 1 次。
- **③ 字号过小**：全局字号下限抬升，11px 仅保留给辅助信息（`.side-foot` / `.copy-tag` / `.cmdk-hint`）。
- **④ 配色变量修正**：`--orange` 不存在 → 改 `--amber`；补 `.live-dot.pooled/.idle` 呼吸灯状态。
### v1.318.9（多 key 多线路真并发 + 选模型不再空白 + 对外 p1-模型名 + 通道/强制切换语义分离）
- **① 「选了自定义名模型返回空白」真根因修复**
  - 线上取证：别名解析其实是**正常的**（日志 `model=deepseek-flash 首选=1`，custom_alias 十六进制与期望一致）。真因是 `P2`（綦桐合作商1rrx，**单 key 且未启用密钥池**）撞 `429 RateLimitExceeded.EndpointTPMExceeded` 后进入 180 秒模型冷却，而**显式选模型模式下候选只有 1 个**（严格单模，为的是不偷偷换模型）→ 直接落到「全部失败」→ 客户端看到空白。
  - 现在：严格单模模式仍不换模型，但会追加「**同名模型的其他通道**」作为备选（排除冷却中的）。用户选的是这个模型，不是这一家的这个模型 —— 名字不变、配置不变、点灯语义不变，只换条线路继续跑。实测日志会打印 `同名模型其他通道备选 N 个`。
- **② 多 key 密钥池真接入（不是随机挑一把了）**
  - 新增 `KeyPoolManager`：**轮转**（round-robin）分配保证每把 key 均匀用到；**失败按状态码冷却**（429→60s / 401·403→10min / 402→5min / 5xx→30s / 网络超时→15s）；池空/未启用自动退化为主 key。
  - `forwardToUpstream` 改成**一次请求内多把 key 依次尝试**：某把网络失败或撞 key 级错误（429/401/402/403/5xx，或响应体含 tpm/rpm/quota/rate_limit）→ 标记冷却 + 等待 `key_retry_delay_ms`（默认 300ms）后换下一把立刻重试，**不换模型、不让用户看到错误**；全部失败才判该模型失败。
  - 调度大脑（SmartDispatcher）也改用同一套轮转，避免「随机连撞同一把限流 key → 大脑时不时不工作」。
  - 后台改服务商（池内容/开关）后自动 `KeyPoolManager.reset(providerId)`，新 key 不会被旧冷却状态拖累。
- **③ 上游卡了自动等待重试（对齐「不断线」诉求）**
  - 新增 `same_model_retry`（默认 1，可调 0~3）与 `upstream_retry_delay_ms`（默认 1500ms）：上游超时后**先等一会儿重试同一模型**，超过次数才判失败换模型。彻底解决「上游还在思考，这边已经把它判死换模型 / 直接断线」。
  - 新增 `key_retry_delay_ms`（默认 300ms）。三项均可在「网关设置 → ④ 线路重试」里调。
  - 新增 `rate_limit_retry`（默认 2，可调 0~4）：上游返回 **429/402 限流**时也走「同模型等待重试」，**指数退避**（1.5s → 3s → 6s，上限 15s）。这是线上 `deepseek-flash` 单通道撞 `tpm/rpm limit` 导致空白的正解 —— 实测 429 两次后第 3 次成功，全程 1.7s，用户无感知。400/404/422 这类参数错不重试（等多久都没用），直接换下一个。
- **④ 服务商限额改为「排队等待」而不是直接拒绝**
  - 新增 `RateLimiter.acquireProviderAwait`：RPM/并发到上限时**挂起等待名额**（每 400ms 探一次，默认最多 25s），并发名额用 CAS 抢占防超限放行。旧行为是直接拒绝并跳过该模型 → 用户体感「明明能用却被换成了差模型」。
- **⑤ 对外模型名规则：默认 `p1-模型名`，自定义名不加前缀**
  - `/v1/models` 的 `id` / `display_name`：有 `customAlias` → 直接用别名（不加前缀）；否则 → `{通道标识}-{模型名}`（如 `p1-deepseek-flash`）。
  - 同时保留 `model_id` / `raw_model_id` 真实模型名（对接方可直接用裸名调用），新增 `channel_model_id` / `is_alias` 字段。
  - 请求侧新增 `ChannelResolver`：只有「剥掉前缀后**确实是该服务商下的已启用模型**」才认前缀，避免把 `gpt-4o-mini`、`deepseek-v3-0324` 这类天生带连字符的模型名误截断；裸模型名请求完全兼容。
  - 修掉原来带 customAlias 的模型在 `/v1/models` 里**重复出现两条**（主条目已用别名，别名条目再去重）。
- **⑥ 首页新增「通道动态」（多用户多 key 实时观测，绝不切换主用模型）**
  - 新增 `ChannelRuntime`：按服务商聚合在途请求数、正在跑的模型、密钥池健康（总/冷却/可用）。**纯只读**，绝不写 `active_model_key` / `forced_pool_keys`。
  - 首页主用模型那一行明确标注「主用模型」，下方独立一块「🔀 通道动态（只观测，不改主用模型）」—— 落实「通道是通道，强制切换是强制切换」。
  - 未启用密钥池的通道显示「单 key」，有冷却的通道池状态变橙色提示。
- **⑦ 服务商设置「只存不生效」字段补齐**
  - `supportsSystemRole` 以前只在后台存着、转发时从不读取。现在真正生效：不勾选时，网关把 system 提示词**合并进第一条 user 消息**再转发（适配只接受 user/assistant 的上游），并打印日志。
  - 后台服务商表单补上「支持 system 角色」开关入口（原来根本没有 UI）。
  - 密钥池输入框文案更新为「轮转 + 冷却 + 换 key 重试」，并提示支持逗号/分号分隔（不再写「随机选一个」）。

### v1.318.8（点灯真正生效 + 灯跟随 + 首页实时模型呼吸灯）
- **① 点灯不生效的真根因：大脑绑定抢了模型解析权**
  - `resolveModelId` 里 `qtai_brain` 排在最高优先级。只要配过「智能调度大脑」，用户点灯**永远被覆盖** —— 点 A 实际一直跑 B。
  - 对照 APP 版找到权威语义：`GatewayService.kt` 7 处完全一致地写 `if (modelId=="qtai-sj") modelId = activeNodeName`，**brain 完全不参与模型解析**（它只在机器人硬指令/群聊那条独立分支用）。
  - 现在优先级改为与 APP 一致：`用户 active（点灯）→ 用户池首 → 全局 active → 全局池首 → 用户 brain 绑定（仅无点灯时兜底）→ 智能路由`。
- **② 点灯被能力分层挤走**
  - 旧实现无条件 `poolCapOk + poolCapUnknown` 重排候选池，用户点的模型若「能力未知」而池里别的声明支持工具，请求要工具时就被排到后面 → 点了灯还是别人在答。
  - 现在点灯模型**永远置首**（用户明确指定 > 能力猜测），能力分层只作用于点灯之后的候选。
- **③ 点灯模型匹配不到就静默退化为池序**
  - 旧实现只在用户配的池字符串里按 modelId 反查，一旦出现「同名模型属于别的服务商」「池被清过」「别名差异」就匹配失败 → 静默退化 → 看着就是点了没用。
  - 现在直接读权威 `active_model_key`（`providerId::modelId`）在全部已启用模型里精确取，不受池内容影响；取不到会打印 `⚠ 点灯模型 xxx 未在已启用模型中`，不再无声失败。
- **④ 点灯失败不再假成功**
  - `userForceModel` 旧实现失败只 `println` 就返回，接口照样回「已强制切换到 xxx」→ 用户看到成功 toast，灯却不跟随。
  - 现在返回 Boolean，接口如实 400 报错，并回滚刚写进池的脏项。
- **⑤ 灯的呼吸动画被轮询抹掉**
  - `renderPoolLightsFromServer` 每 3 秒只 `toggle('on')`，把 `calling`（调用中脉冲）/`lit`（池首待命）两个类全清掉了 → 呼吸灯闪一下就没了。
  - 现在完整复现三态：`calling > on(live) > lit(池首/点灯) > pooled`，轮询周期 3 秒 → **2 秒**（对齐 APP 版 `MainScreen` 的 2 秒 activeModel 轮询）。
- **⑥ 点灯后整排灯瞬灭**
  - `forceSwitchModel` 乐观更新时 `remove('on')` 把所有灯清空，等 3 秒才回来，用户以为点灯失败。
  - 现在只迁移「点灯态」到目标灯，其他灯的真实运行态不动；成功后再整体校正 + 立即重渲染首页。
- **⑦ 首页新增「正在使用模型」实时动态呼吸灯（对齐 APP 版 active_model 行）**
  - APP 做法：`LaunchedEffect` 每 2 秒读 `activeNodeName` 刷新文字。Docker 版同样每 2 秒拉 `/api/gateway/forced-pool/status`。
  - 四态显示：`调用中`（青色呼吸点 + ⏳）/`刚刚命中 Ns前`（绿色实点）/`点灯待命`（空心绿边 + 🎯）/`强制模型：xxx`（无流量兜底）。
  - 新增 `.live-dot` 三态 CSS + `liveDotCalling` 呼吸关键帧。

### v1.318.7（非推理端点不再打上游 · 修「线上总是掉」的隐藏元凶）
- **① 核心修复：非推理端点一律本地终结，绝不转发上游**
  - **事故实证**：客户端（APP／第三方）轮询 `/v1/usage` 等余额/用量接口时，被兜底路由接住 → 透传给**全部 56 个上游** → 每家都返回 `404 Invalid URL (POST /v1/usage)`。
  - **灾难链**：每个 404 都被当成「模型坏了」→ `markModelFailed` 把该模型健康状态写成不可用 + `failStreak` 累加（实测 nvidia/* 达 21、openrouter/* 达 23，均超切换阈值 20）→ 全站模型被逐轮拉黑 → 用户观感就是「线上总是掉」「点灯没用」「模型乱切」。
  - **现在**：`/v1/usage`、`/v1/credits`、`/v1/balance`、`/v1/models` 等非推理端点**在本进程内直接应答**（返回本地真实统计），未知端点返回本地 404，**一个字节都不发往上游**。只有 `/v1/chat/completions` 等真正的推理端点才允许转发。
- **② 通用防护：非推理路径的失败永不污染模型健康状态**
  - 即使将来新增未收录的端点，它失败也不会记冷却、不会记失败统计、不会把模型标记为不可用 —— 健康状态只反映「这个模型能不能推理」。
- **③ 启动自愈：自动清理历史脏数据**
  - 升级后首次启动会把被污染的超阈值失败连击（内存 + 落库 `model_fail_streak_*`）一次性复位，只动失败计数，不动成功统计、速度数据与任何用户数据。日志：`[UsageStats] 自愈完成：…复位 N 个`。
- **④ 可观测**：每笔本地终结的请求都会打印 `[Gateway][Local] 本地终结非推理端点 /v1/xxx（owner=N），不转发上游（保护模型健康状态）`。
- **⑤ 对齐 APP 版**：APP 从不把非对话端点交给模型去答，它自己返回本地统计；本次让 Docker 版行为一致。

### v1.318.6（上下文限制开关 + 超出的 token 排队不删除 + 点灯强制生效可回滚）

- **① 上下文限制总开关，默认不拦 token**
  - 后台「网关设置」新增 `⚠️ 启用上下文限制`，**默认关闭＝完全不管 token**，请求原样转发，与 APP 版一致。
  - 开启后按「模型 context_window」和「服务商上下文上限」计算预算：`预算 = 窗口 × 0.9 − 预留输出`。
- **② 超出的 token 排队提交，绝不删除**
  - 以前超预算直接把最旧的消息丢掉 —— 用户的对话记忆被永久删除，回头问「刚才说的那个」模型已经不记得。
  - 现在被挤出的消息会进入**延迟队列**（按 用户 + 服务商 + 模型 隔离，滚动 200 条），后续请求可补发；日志会写「移出 N 条，排队 N 条（队列共 N 条）」。
- **③ 点灯＝强制使用该模型，不允许旧缓存干扰**
  - 点灯成功后依次清理：响应缓存、当前命中灯、延迟队列，并刷新点灯保护期。
  - 修的是「点了灯，回答还是旧模型给的」——响应缓存按 messages 做键，不清就会直接命中别人的答案。
- **④ 点灯可一键回滚**
  - 点灯前自动保存 `active_model_key` + `forced_pool_keys` 快照（每用户仅 2 个键）。
  - 强制故障池卡片新增「↩ 回滚点灯」按钮，误点可一键退回上一次点灯前的状态。
- **⑤ 可观测**：`/api/status` 的 `limits` 新增 `contextLimitEnabled`、`contextQueueKeys`。

### v1.318.5（限额开关默认不限制 + 服务商限额真正生效 + 测速不再自伤）

- **① 限额总开关，默认不限制**
  - 后台「网关设置」新增 `⚠️ 启用限额强制拦截`，**默认关闭 = 任何人都不会被限流挡住**，与 APP 版行为一致。
  - 关闭时：QPS / 每日 / RPM / TPM / 服务商 RPM / 服务商并发，全部不作拦截。
  - 开启后：只有「填了数字」的项才生效，填 0 的项仍然不限制。
- **② 修「聊着聊着就掉线」**
  - 根因：旧版给所有用户套了硬编码默认值（QPS 60 / 每日 10000 / RPM 600 / **TPM 100000**），没配过也会被拦；长上下文对话几轮就把 10 万 token 打满，直接 429。
  - 修法：默认值全部改为 0 = 不限。
- **③ 服务商的「每分钟请求数 / 最大并发」终于真正生效**
  - 这两个字段以前只在后台表单里存着、从未执行（纯摆设）。现在打开总开关后按服务商维度做分钟窗限流 + 并发闸门。
  - 超限不会把 429 甩给用户，而是**跳过该模型换下一个候选继续试**，用户仍然能拿到回答。
- **④ 测速不再把自己打爆**
  - 根因：任何触发方（多用户自动测速、线路管家、请求内联）都能随时开跑一轮全量测速，且每个模型还要额外测 4 个模态。几路并发叠加，上游配额被打光，真实对话撞 429 掉线。
  - 修法：全局互斥（同一时刻只跑一轮）+ 最小间隔（默认 10 分钟，可配 `speed_min_interval_min`）。后到的调用直接拿现有缓存，不排队、不重跑。
- **⑤ 可观测**
  - `/api/status` 新增 `limits.enforced`、`limits.speedMinIntervalMin`。
  - 日志新增「服务商限额拦截 xxx」「已有一轮全量测速在跑，本次跳过」「全量测速距上次 Ns < 600s，本次跳过」。

### v1.318.4（首次请求不再空白 + 预热切换对齐 APP 版）

- **① 修「第一次请求直接返回空白」**
  - 根因：有的上游会正常返回 200 + `data: [DONE]`，但一个 `content` 都不给（额度耗尽、风控拦截、空模型）。旧版只判断「上游有没有字节」，这种空壳流被判成功 → 用户看到空白。
  - 修法：新增正文判定（`delta.content` 非空 或 `tool_calls` 非空，排除只有 `role` 的首块和 `content:null`），并在**提交响应头之前**预读验证；读到结束仍无正文就干净换模型重试，客户端一个字节都不会收到。
  - 预读窗口 12 秒 / 32KB：秒回空壳当场抓出换模型；真正慢热的思考型模型超窗放行，由心跳保活，不会因为等首字而断开。
- **② 预热切换完整对齐 APP 版**
  - 提前预测「下一个要切过去的模型」并把连接握手好（TCP+TLS+HTTP/2），真发生故障转移时目标连接已就绪，切换几乎无感。
  - 与旧版的关键差别：现在**按本次请求真实的故障转移顺序**预测，而不是只看 qtai-sj 的强制池首 —— 用户显式选了别的模型时，预热目标也终于是「这个请求真会切过去的那一个」。
  - 修正命中统计：只有**真的发生了模型切换**才清空预热态；旧版每轮请求成功都清一次，预热好的「下一个」永远等不到命中。
- **③ 可观测**
  - 日志新增 `[Prewarm] 当前模型 → 预热下一个 目标（候选 N 个）`。
  - `/api/status` 的 `prewarm` 对象新增 `candidatesCount`、`contextModel`，可直接确认预判用的是真实候选序。

### v1.318.3（首页「等待」不再消失 + 断流判失败）

- **① 首页卡片不再「请求一次显示一次」**
  - 根因：`InFlightTracker` 是「按上游尝试」记录的，每次尝试结束都 `remove` —— 故障转移期间卡片「消失→再出现→消失」反复闪。
  - 修法：改成「按请求」——一个请求全程只有一条记录，切换模型只更新 modelId/provider（attemptNo 递增），只有整个请求真正结束才摘灯。
  - 实测：一个 18 秒才回字的请求，全程 `reqId` 不变、`count=1` 持续 45 次采样，结束才归 0。
- **② 新增两态显示**
  - `⏳ 等待上游响应`（WAITING，琥珀色点）：请求已发出，还没拿到首字节
  - `🟢 正在输出`（STREAMING，绿色点）：已开始出字
  - 静默超过 15 秒额外显示「静默 Ns」，两者都不消失。
- **③ 断流判失败（修「跑着跑着就断了」）**
  - 根因：`runCatching { source.read(buf) }.getOrNull() ?: -1` 把「读异常」当成正常 EOF，且没检查流是否以 `data: [DONE]` 收尾。上游半路掐连接时，系统误判成功，既不重试也不报警。
  - 修法：区分「正常 EOF」与「读异常」，并检查 `[DONE]`；没正常收尾就判失败（无产出时重试换模型，已有产出时记录降级避免下次再选）。
  - 实测：模拟上游发一条就断连，日志打出 `上游流未正常收尾（streamBroken=false sawDone=false output=115B）`；正常流不会误判。

### v1.318.2（点灯直接切过去 · 对齐 APP 版 · 修「跑一半停」）

- **① 点灯没用（核心修复）**
  - 根因：`setActive` 有一道「模型必须在强制池内」的前置校验，点池外模型直接返回失败；前端又照样提示成功，于是「点了灯什么都没变」。
  - 修法：对齐 APP 版 `forceModel` —— 点灯 = 把这个模型**无条件提到池首位**并写入生效，池空就新建成员，不再要求「必须在池内」。
  - 实测：点池外的 `9001::good-b` → `ok=true`，池 `good-a,dead-x` 变为 `good-b,good-a,dead-x`，`active=9001::good-b`。
- **② 点灯后仍然跑别的模型（点灯保护期）**
  - 新增 `lit_lock_seconds`（默认 300 秒）：手动点灯后 5 分钟内，qtai-sj **只试点灯那个模型**，不自动切换、不扩兜底池。
  - 失败就如实报错，让用户知道这个模型挂了，而不是偷偷换一个让他以为点灯没生效。
  - 实测日志：`点灯保护期（11s / 300s）：只试 good-b，不自动切换` / `首选=1 兜底池=1`。
- **③ 跑一半停了（两个模型来回踢）**
  - 根因：切换暂存超窗后**无条件回滚**，而回滚目标当时也挂着（两边都 429），于是 `切换→回滚→再切换→再回滚`，请求被打断。
  - 修法：回滚前先校验原模型的健康度与冷却状态，它自己也不健康就**放弃回滚**（回滚过去也是死）。
- **④ 去掉「v46」这种内部版本号提示**
  - 之前 toast 把 `active_version` 拼在文案后面，显示成「已切到 xxx v46」。现改为 `✅ 已切到 xxx`。
- **⑤ 点灯期间不参与切换暂存**：手动点灯 60 秒内的自动切换不暂存、不记录回滚，避免把用户刚点的灯改回去。

### v1.318.1（修复 No user query found + 对齐 APP 版「保持通话不断话」）

- **① 修复 `No user query found in messages`（严重）**
  - 根因：上下文裁剪只保「最后一条消息」，工具轮次里最后一条往往是 `assistant/tool`，前面的 `user` 全被当历史丢掉 → 上游 400。
  - 修法：显式锚定「最后一条 user」永不丢弃，并在重建时兜底保证结果里至少有一条 user（`trim` 与 `forceFit` 都改了）。
- **② 修复「裁得太狠，把对话记忆全丢了」**
  - 根因：不少模型 `context_window` 沿用默认 4096，而所在服务商上限是 256000，裁剪按 4096 算预算（2662）→ 8.5 万 token 历史被砍掉 233 条。
  - 修法：模型窗口远小于服务商上限（4 倍以上）时，按服务商上限算预算。宁可少裁，也不瞎裁。
  - 实测：同一份 243 条消息，`cap=0` 时丢 197 条，`cap=256000` 时丢 0 条。
- **③ 对齐 APP 版「上游卡住也保持通话」**
  - 非流式总超时 25s → 120s（思考型模型 + 长上下文，25s 根本不够，一掐断就成了用户看到的「出错断开」）。
  - 流式读空闲超时 60s → 180s。
  - 新增 **SSE 心跳**：上游思考期间每 15s 给客户端发 `: keep-alive` 注释行，防止 Nginx/客户端读超时掐断连接。
  - 实测：上游静默 25 秒后正常吐字，网关全程保持连接（HTTP 200 / T=25.97s）。

### v1.318.0（切换暂存 · 20 秒窗口等下一次请求验证）

- **核心机制**：自动故障转移把请求从 A 换到 B 之后，会把「原来在用的 A」暂存下来，进入 20 秒观察窗。
  | 结果 | 触发条件 | 行为 |
  |---|---|---|
  | 确认 | 窗口内下一次请求命中的仍是 B | 清空暂存，切换正式生效 |
  | 回滚 | 20 秒内没有下一次请求 | 下一次请求发起时回滚到 A |
- **为什么是 20 秒**：APP 版原窗口 10 秒，实测偏短（一轮思考+工具调用就可能跨过）；本版放宽到 20 秒。
- **为什么不用定时器**：定时器会在用户盯着页面时偷偷把灯改回去，观感是灯自己乱跳；改成在「下一次请求发起」这一刻检查，回滚永远发生在有真实流量要进来的时间点。
- **点灯优先**：用户手动点灯会直接清空暂存，不会被 20 秒窗口回滚掉（手动意图最高）。
- **可见性**：首页新增「🔀 切换暂存中」卡片，显示「从 X 切到 Y，剩 Ns / 共 20s」；`/api/status` 与 `/api/gateway/forced-pool/status` 暴露 `switchStage` / `switchStageWindowMs`。
- **隔离**：按用户维度暂存（`ownerId<=0` 为全局作用域），A 用户的切换回滚不会打到 B 用户头上。

### v1.317.0（绿灯重做 · 三态对齐 APP 版 + qtai-sj 大脑真正“懂事”）

- **① 绿灯三态（对齐 APP 版语义）**：原来只有一个「最近命中」灯，几小时前的一次命中也会常亮，看着像还在用。现在拆成三态：
  | 状态 | 外观 | 含义 |
  |---|---|---|
  | 调用中 | 青色脉冲 | 此刻请求正在这个模型上跑 |
  | 刚刚命中 | 实心绿灯 | 30 秒内真的用过（= APP 版 active 语义），并显示「N秒前」 |
  | 点灯待命 | 空心绿边 | 池首/被点灯选中，轮到它就会用 |
- **② 30 秒活跃窗口**：后端新增 `runtimeServedActive` / `runtimeServedAgeMs`，按 APP 版「30 秒内有流量才算 active」判定；超过窗口灯自然转成「待命」而不是继续常亮。
- **③ 在途脉冲灯**：新增 `inflightKeys`，请求跑着的时候对应模型显示脉冲灯，结束即熄 —— 一眼看出「现在到底在用哪个」。
- **④ 命中记录回退**：无 API Key 的本地/后台请求只写全局命中，导致管理员后台看不到自己刚测的结果（灯不亮）。现在用户级为空时回退全局，既不串号也不会「看不见」。
- **⑤ qtai-sj 大脑真正懂事**：原来只给大脑「能力 + 战绩 + 速度」三张表，它只能按分数机械排序。现在额外喂：
  - **用户本轮原话**（真理解意图：写代码/长文/看图/工具/闲聊，选对能力的模型）
  - **用户排的池序**（`poolRank`，越前越优先，无故不许违背）
  - **当前在干活的是谁**（`current`）
  并在系统提示词里加 3 条硬规则：看懂用户的话、尊重用户池序、不要每次请求都换模型（不折腾才叫稳）。

### v1.316.1（紧急修复 · 服务商编辑弹窗白屏）

- **现象**：后台「服务商 → 编辑」打开即报 `Uncaught SyntaxError: Invalid or unexpected token`，弹窗白屏打不开。
- **根因**：v1.316.0 删除冗余的「上下文长度」输入框时，字符串被截断（`'+...+'` 少了收尾引号），且多出一行空片段，导致整段 JS 语法错 —— 而这行在 `pvGpInit` 的数组字面量里，语法错会让**整个页面脚本**挂掉。
- **修法**：按备份还原该行结构，仅把 `pvMaxCtxLen` 改名为 `pvCtxLen`（长度不变，不会被截断），并补回丢失的 `</div>'` 闭合行。
- **加固**：发布前新增「抓真实页面 HTML 里的 `<script>` 拼成文件跑 `node --check`」的验证步骤 —— 只校验 `AdminJs*.kt` 的 raw string 是不够的，拼接后的完整页面才是浏览器真正执行的东西。本次线上实测 488,612 字节 JS，`node --check rc=0`。

### v1.316.0（上下文超限根治 · 请求前自动裁剪 + 上游超限自动收缩重试 + 服务商上下文合并为一个字段）

- **① 请求前自动裁剪（核心修复）**：之前 `maxContextLen` 只用来收缩输出的 `max_tokens`，**输入从不裁剪**，20 万 token 的历史原样转发给 20 万窗口的模型，必然被上游拒：
  > This model's maximum context length is 200000 tokens. However, your prompt contains at least 200001 input tokens...

  现在转发前按「模型上下文 × 0.90 − 预留输出」算预算（`ContextTrimmer`），超出就：**保留 system 与最后一条提问 → 从最旧的中间历史开始丢 → 仍超则截断最后一条文本**。实测：367,876 tok → 自动裁到 159,997 tok，上游 200 成功。
- **② 上游仍报超限 → 自动收缩重试一次**：模型声明的窗口可能小于上游真实限制（或估算偏小）。现在识别上游 400/413 里的 `context length` / `maximum context` / `input tokens` 关键字，按更小预算（×0.6×0.5）强裁后**自动重试一次**，用户不会再看到那条英文报错。实测：est 2812 被拒 → 强裁到 495 → 重试 200 成功。
- **③ 服务商上下文字段合并**：原来「上下文长度」与「最大上下文长度」语义重复、常配不一致（正是 bug 来源）。现在**只保留一个「最大上下文长度」**，保存时同步写双字段兼容旧数据，历史记录的旧值也会自动迁移读取。
- **④ 修掉重试成功后误判为失败**：`isSuccess` 在重试前就已求值，重试成功后仍按失败分支处理（日志会出现「上游失败 code=200」）。改为可重算变量。
- **⑤ 裁剪日志可追溯**：每次裁剪都打印 `≈输入→输出 tok（预算N，丢M条，原因）`，方便定位「模型为什么没看到前面的话」。

### v1.315.0（路由语义修正 · 显式选模型不再走强制池 + 首页实时「正在调用」）

- **①显式选模型 = 只用它（核心修正）**：以前「直接选某个模型、不选 qtai-sj」也会被强制池接管，出现「选了 DeepSeek-F 却走了别的模型」。现在：
  - 强制池**只服务 qtai-sj**（每个隔离用户各自的 qtai-sj），显式模型请求一律不掺池；
  - 显式模型**连续失败达到阈值**（`model_failover_threshold`，默认 20 次，可配）后，才启用测速排行兜底；
  - 未达阈值时**严格单模**：首选池与兜底池都只有它自己，绝不「一次错就切」。
- **②修掉「一次错就切」**：原 `poolExtended` 无条件追加 12 个测速排行模型，导致首个模型一失败立刻换人。现改为阈值门槛 + 显式模型严格单模短路。
- **③命中记录按用户隔离**：`lastServedKey` 原为全局单值，普通用户在首页会看到别人跑的模型。改为按 ownerId 分别记录，`/api/status` 按登录用户返回自己的最近命中。
- **④首页实时「正在调用」**：新增在途追踪（`InFlightTracker`），首页卡片实时显示 **服务商 / 模型 · 已跑秒数**，请求一结束立刻消失、不留残影；多请求并发时逐条列出，故障转移时标注「第 N 次尝试」，qtai-sj 请求带徽标。
- **⑤修前端字段名错误**：系统动态里读的是 `st.runtimeActiveMid`（后台从未提供该字段，恒 undefined），改为 `runtimeActive` 并显示真实命中的服务商。
- **⑥冷却策略补齐**：401/403 冷却 10 分钟、5xx 冷却 2 分钟、408/504 冷却 45 秒（原只有 429 与网络异常生效）。

### v1.314.0（调度大脑升级 · 会看战绩预判、不按速度乱切、返回体自己体检）

- **①真实战绩分档（根因）**：原来只有总成功率，一个模型纯文本很稳、带 tools 就崩，总账被摊平看不出来。`ModelUsageStats` 现在按需求分档记录 `toolCalls/toolOk`、`visionCalls/visionOk`、`audioCalls/audioOk`，并单记 `emptyReply`（200 空回复）、`truncated`（finish_reason=length）、`toolMiss`（带工具没发起调用）。综合分也改成分档：工具请求里该档成功率占 70%、总成功率占 30%（样本 ≥3 才启用）。
- **②返回体自判（新增 `inspectResponse`）**：HTTP 200 不再等于成功。空回复、`tool_choice=required` 却没 `tool_calls` → 判硬失败，直接换下一个模型，绝不把假成功发给用户；`tool_choice=auto` 模型选择直接回答 → 只记软信号不打断；`finish_reason=length` → 记截断。连续 2 次语义失败自动撤销该模型 TOOL 实测位（`degradeChannel`），等探针复测恢复。
- **③切换护栏（新增 `applyStickyGuard`）**：当前模型健康、满足本次能力、没连续失败时，挑战者综合分必须领先 ≥12 分（`qtai_sj_switch_margin`，可配）才允许换；当前模型该档成功率 ≥80% 时阈值自动再抬 50% —— 越稳越不折腾。日志打印保持/切换的真实分数对比，不再「快一点就换」。
- **④通道位持久化**：`healthCache` 是内存，管家补测出的工具/图片通道位只 merge 不落盘，重启就没了。新增 `cap_channel_mask_v1` 独立掩码配置，merge/degrade 后 15 秒节流落盘，启动 warmup 时与 `speed_history` 按位并集恢复。
- **⑤巡检补测做到极致**：工具通道不再看声明，池内缺位就真探；新增图片通道复测（`supportsVision` 缺位即补一张 1×1 PNG 探针）；单轮补测上限默认 10 个（`qtai_sj_steward_mask_probe_max`），工具 6 小时、图片 24 小时各一套节流；巡检摘要分列工具/图片实测通过名单。
- **⑥后台管家卡片新增**：图片复测间隔、单轮补测上限、切换护栏开关、允许切换的最低分差。

### v1.313.12（弹窗配色重做 · 底部按钮条去掉纯白贴纸感）

- **现象**：浅色 + 玻璃模式下，弹窗面板透出底下被蒙黑的页面（实测 #D2D2D2 灰块），主体分组卡片是 #F3F5F7，最底下按钮条又是纯白 #FFFFFF —— 灰叠灰再压一条白，三色拼接，「保存/取消」那块看着像贴了张白纸。
- **根因**：`.modal-foot` 写死 `background: var(--surface)`，浅色主题下 `--surface=#FFFFFF`，在半透明面板上就是一块不透明白条；同时玻璃模式 `[data-glass=on] .modal-box` 用 68% 白 + blur 叠在黑色遮罩上，整块发灰。
- **修法**：弹窗在玻璃模式下强制实心（与抽屉同策略），只留投影表达悬浮；`.modal-foot` 背景改透明、只留一条 1px 分隔线，自然继承面板色，浅色/深色/玻璃三种主题都不再有白条；标题区补一条同款细线，上下呼应。
- **按钮重排**：取消（描边次级）在左、保存（实心主色）在右，桌面右对齐定宽，手机端保存 `flex:1` 撑满、取消定宽 88px、高度 42px，保留 safe-area 避让。
- **浅色层级**：浅色弹窗分组卡片由 `--inset`(#F4F5F7，与页面底色同值、铺在白弹窗上发脏) 换成 `--surface2`(#EDF0F3)，输入框反而改白底，形成「白字段—浅灰分组—白面板」三层，层次清楚不再灰套灰。

### v1.313.11（调度大脑输出解析与归一化 · 不再把字段名当模型名）

- **现象**：40 分钟内多次出现「大脑选了候选外的 key，作废」—— 小模型当大脑时普遍只回裸模型名，而校验要求完整 key，于是每次都作废回退确定性排序，大脑白烧一轮 LLM 还不起作用。
- **修法**：新增 `normalizeChosen`，裸名按候选项后缀反查，唯一命中即补全；同名多服务商有歧义时不猜、仍作废。重写 `extractKey`：先归一全角引号 → 严格 JSON → 按 `key` 字段精确取值 → 完整 `x::y` → 裸模型名（排除 `key/why/model/null` 等保留词）。
- System Prompt 增加硬性要求：key 必须原样照抄候选数组的 `key` 字段。

### v1.313.9（大脑候选收窄到强制池 + 修掉「加回恢复的」断链）

- **候选收窄**：带 tools 的请求候选原报全站 56 个（池内 6 + 池外 50），大脑仍可能把池外模型顶上来。现在池内有健康模型时，候选只收窄到强制池；池外仅作故障转移兜底。日志新增「候选收窄到强制池 N 个」。
- **修 v1.303 遗留真 bug**：巡检只测池内模型，被移出的模型不在池内 → 永不进入 measured → `auto_readd` 条件恒不成立，「加回恢复的」根本没实现。新增 `qtai_sj_steward_pending_readd` 待复检清单：移出登记、每 30 分钟补测（单轮 ≤8 个）、健康即加回池尾并出清单、模型删除/停用自动清出。
- 巡检摘要口径修正：按池内计数并单列「待复检 N 个」。

### v1.313.8（能力感知调度 CapabilityRouter + 真实调用统计 + 综合分调序）

- **根因**：大脑只拿到 TTFT/TPS/健康/通道数，不知道这次请求要什么能力 → 带 tools 的 Agent 请求被切到「快但不会函数调用」的模型，任务崩后再故障转移到另一个同类模型。
- **新增 CapabilityRouter**：从请求体识别 Need（tools/functions/tool_choice/tool 角色 → 工具；image/audio/video 内容块 → 多模态；估算 token → 上下文护栏），从 `channelMask` 实测位 + `supports*` 声明解析 Cap（2=实测 / 1=声明 / 0=未知），按「上下文装不下 > 能力满足度 > 健康 > 综合分」四层排序。
- **新增 ModelUsageStats**：真实调用成功率/失败连击/延迟 EMA，60 秒落 `gateway_config`，不动表结构。
- **SmartDispatcher**：Prompt 三条硬规则（工具/多模态/上下文）+ 真实成功率优先；决策缓存按「用户 + 需求签名」区分；大脑输出做程序级校验，不满足能力需求直接作废回退确定性排序。
- 综合分 0~100 = 真实成功率 40% + 速度 30% + 能力可信度 20% + 权重 10%，用于排行榜与池内调序。

### v1.313.7（移动端弹窗保存按钮修复 + 侧边菜单视觉回退）

- **移动端底部弹窗保存按钮被顶出屏幕**：高度单位改 `dvh` 并保留 `vh` 回退；`.modal-box` 改 flex 纵向（头部/底部 `flex-shrink:0`，`#modalBody` `flex:1 + min-height:0` 自己滚）；新增 `.modal-foot` sticky 底栏 + 安全区避让；新增 `syncModalViewport()` 用 `visualViewport` 写 `--vvh`，键盘弹出不遮保存按钮。
- **侧边抽屉菜单视觉回退**：12 个分组标题全部加线性图标（17px / stroke 1.8 / gap 11px），与一级项同轴；分组标题升一级层（14px / 600）；`chevron` 统一单字符 `›`，命中区 `min-height:44px`。

### v1.313.6（移动端抽屉层叠与玻璃透明度修复）

- `.sidebar` z-index 统一为 **1080**：高于 topbar/bottom-nav(1000)，低于 modal(1200) / cmdk(1400) / toast(1500)。
- 玻璃模式 `[data-glass=on]` 下侧栏强制实心（`background: var(--surface)` + `backdrop-filter: none`），修复主内容文字从抽屉背后透出、整片模糊。

### v1.313.5（UI 微调 · 字号比例回调到正常区间）

- **背景**：v1.313.4 禁用浏览器自动放大后，之前为对抗放大而设的极端比例（分组标题 10px vs 菜单 16px，差 1.6 倍）反而失衡，看起来像两个世界。
- **调整**：

| 元素 | v1.313.4 | v1.313.5 |
|---|---|---|
| 分组标题 | 10px / 400 / opacity .75 | **12px / 500**（去掉 opacity 和字距） |
| 菜单项 | 16px / 500 | **15px / 400** |
| 菜单 padding | 11px | **10px** |

- **效果**：分组标题 : 菜单项 = 12:15（约 0.8 倍），这是正常的一级/二级菜单比例。
- `text-size-adjust` 保护全部保留，不会被浏览器再放大。

### v1.313.4（紧急修复 · 禁用移动端浏览器自动字体放大）

- **现象**：分组标题「模型供给」15px，而它下面的「服务商 / 模型」却是 **45px** —— 这个比例光靠 CSS 写不出来，因为 CSS 里写的是 10px 和 16px。
- **真根因**：手机 Chrome / 夸克 / UC 等浏览器在「**窄容器 + 短文本块**」时会自动把字号放大 2~3 倍来"方便阅读"。本站侧边栏只有 238px 宽，「服务商」这种 3 字条目被放大到 40px+，而「模型供给」因在 `<summary>` 里宽度不同只放大到 15px —— 两种元素被浏览器做了**不同倍数**的放大，才出现荒唐比例。
- **修复**：

| 位置 | 改动 |
|---|---|
| `html` | `-webkit-text-size-adjust:100%!important` / `-moz-text-size-adjust:100%!important` / `-ms-text-size-adjust:100%!important` / `text-size-adjust:100%!important` |
| `body` | 同上（含 `-webkit-` 前缀） |
| `.nav-group` | 追加 `-webkit-text-size-adjust:none; text-size-adjust:none` |
| `.sidebar nav a` | 同上 |
| `.sidebar nav a b` | 同上 |

- **教训**：CSS 里写的 `font-size` 只是**请求值**，手机浏览器可以改。排查「字号不对」时，**第一件事不是改 CSS，而是先查 `text-size-adjust` 是否被浏览器覆盖**。

### v1.313.3（UI 修复 · 分组标题与一级菜单的层级关系纠正）

- **问题**：分组标题「模型供给」那几个字太大太抢眼，而它下面的服务商 / 模型等一级菜单反而偏小 —— 视觉层级颠倒。
- **两个真因**：
  1. `.nav-group` 上一版被写成 `font-size:11px` + `font-weight:600` + `letter-spacing:.08em`。中文字在**粗体 + 字距**下视觉体积暴增，反而压过了 15px 常规体的一级菜单。
  2. `.nav-fold[open]>summary{color:var(--text)}` —— 展开状态的分组标题从灰色变成**亮白色**。7 组默认全展开 = 7 个标题全部高亮，这是「展开后字显得特别大」的直接原因。
- **修复**：

| 层级 | 元素 | 改动 |
|---|---|---|
| 三级（最弱） | 分组标题 `.nav-group` | 11px/600/亮色 → **10px/400/灰 + opacity .75 + 字距 .02em** |
| | 展开态标题 `.nav-fold[open]>summary` | `--text` 亮色 → **`--muted` 灰色** |
| 二级（主体） | 一级菜单 `.sidebar nav a` | 15px/`--muted` → **16px/`--text` 正文色** |
| 一级（最强） | 选中态 `.active` | 保持 `--primary` 色 + 加粗 |
- **层级定型**：分组标题 10px 灰 → 菜单项 16px 正文色 → 选中项 primary 加粗，三层区分清晰，不再互相抢视觉。

### v1.313.2（UI 修复 · 字号放大 + 底部导航补齐 + 首页置顶）

- **字号整体放大**
  | 元素 | 原值 | 现值 |
  |---|---|---|
  | 侧边栏菜单文字 | 13px | **15px** |
  | 菜单项行高 padding | 8px | **11px** |
  | 菜单图标 | 15px | **17px** |
  | 分组标题 | 10px | **11px**（加粗） |
  | 侧边栏宽度 | 212px | **238px** |
  | 底部导航文字 | 10px | **12px** |
  | 底部导航图标 | 17px | **22px** |
- **底部导航补齐 4 项**：原先 dev 壳只写了 3 项、用户壳只有 2 项，注释却写着「4 个核心」。现两壳统一 **首页 / 聊天 / 用量 / 我的**，与侧边栏 `data-page` 对齐，高亮不会错位。另加 `justify-content:center` 与 `env(safe-area-inset-bottom)` 适配全面屏手势条。
- **首页独立置顶**：原来首页被塞进「账户」分组（dev 壳）/「概览」分组（用户壳）的最后一项，要点开折叠才看得到。现提取为**独立置顶项**，加 `.nav-home` 圆角卡片样式常驻可见；用户壳同时删掉只剩一项的「概览」空分组。
- **实测**：底部导航 4 项顺序正确；两壳侧边栏首项均为首页且不进任何折叠组；7 个折叠组默认全展开。

### v1.313（架构纠正 · 页面层不再做鉴权，管理员功能彻底恢复）

> 这是 v1.311 / v1.311.2 两次"管理员功能消失"的根治版本。

- **共同病根**：本项目登录态是 `localStorage.qt_token` + 前端 `fetch` 手动加 `Authorization` 头。浏览器做**页面导航**时既不带这个头，也不带 cookie（登录接口从未 `Set-Cookie`）。所以页面路由里任何 `call.authUser()` 判断，对浏览器永远是"未登录"。
  - v1.311：`/` 改成按角色分流 → 管理员被当成普通用户，只剩 14 项导航
  - v1.311.2：`/dev` 加登录校验 → 点开发者面板直接被踢回登录页
- **正确架构**：页面路由只负责**发页面**，一律返回全量开发者壳（33 项）；身份与角色由前端调 `/api/auth/me` 拿，壳切换纯前端完成。真正的安全边界在 **API 层**——每个接口都校验 token 与角色。页面层做强鉴权既无效（可绕），又必然把管理员锁在门外。
- **路由统一**：`/`、`/admin`、`/dev` 完全等价，裸请求实测均返回 **200 + 33 项导航**；`/app` 保留用户壳兼容旧链接。
- **壳判定**：`currentShell()` 优先级为 `__SHELL__`（显式指定）> `localStorage.qt_role`（本机缓存角色）> 默认 `user`。新增 `setRole` / `applyShell` / `syncRole` / `toggleShellView`。
- **隐藏代替拦截**：`applyShell()` 按角色隐藏导航项，不再弹窗 + 跳转。不满足条件的 `.nav-fold` 折叠组整体隐藏。
- **壳切换纯前端**：「开发者面板 / 查看用户视角」改为 `toggleShellView()`，不再 `location.href` 整页跳转——整页跳转会丢失请求上下文，正是原来被踢登录的直接原因。
- **实测**：
  | 场景 | 结果 |
  |---|---|
  | 裸请求 `/`、`/admin`、`/dev` | 200，33 项导航 |
  | 管理员 | 33 项（含终端/用户管理） |
  | 普通用户 | 14 项 |
  | 管理员查看用户视角 | 14 项，可切回 |
  | 刷新页面 | 仍按角色正确判定 |
  | 普通用户调 `/api/admin/cards` | **403** |
  | 管理员调同接口 | **200** |

### v1.311.2（紧急修复 · 管理员登录后功能全消失）

> 双壳改造的衔接事故：功能没丢，是管理员被关在了门外。

- **事故现象**：站长登录 `ai.jili5.cn` 后，左侧导航只剩 14 项个人功能，服务商 / 模型 / 用户管理 / 终端 / 日志等全部看不到，像源码被删。
- **源码核实**：`src` 下 `.kt` 从 113 增至 114 个、总行数 46491 → 47157（**+666 行**）、34 个页面容器一个不少，**无任何功能被删除**。
- **根因一（双壳设计缺陷）**：`adminHtml()` 在 v1.311 被改成 `shellHtml(false)` 即用户壳，而 `get("/")` 与 `get("/admin")` 对所有登录用户一律返回 `adminHtml()` —— 管理员也被降级到 14 项用户壳。
- **根因二（更隐蔽）**：`get("/")` 只从 `Authorization` 请求头取 token，**不读 `qt_session` cookie**。浏览器登录只带 cookie，于是管理员打开域名直接被当成未登录，落到官网首页，导航 0 项。
- **修复**：`get("/")` 改用 `call.authUser(database)`（同时支持请求头与 cookie），按角色分流：管理员 → `devHtml()`（33 项全量导航），普通用户 → `adminHtml()`（14 项）。`/admin` 同样按角色分流，并支持 `?shell=user` 让管理员临时查看用户视角。
- **壳判定权威化**：`WebUi` 注入 `window.__SHELL__`，`currentShell()` 优先读它，URL 前缀仅作兜底。否则管理员在 `/` 上拿到 dev 壳却被前端判成 user 壳，点运维页会被弹窗拦截。
- **补齐 dev 壳缺失的 5 项**：内置聊天 / API 密钥 / 记忆 / 知识库 / 工单 原先只存在于用户壳，管理员在开发者壳里点不到。新增「个人与内容」折叠组收纳。死链「返回用户面板」改为「查看用户视角」指向 `/admin?shell=user`。
- **实测**：管理员 `/` → 200 / 33 项 / 含终端 / `shell=dev`；普通用户 `/` → 200 / 14 项 / 无终端 / `shell=user`；普通用户 `/dev` → 无权限提示；未登录 `/` → 官网首页。

### v1.311（数据隔离 P0 修复 · 会话越权封堵 + 六表补属主 + 管家按用户分实例）

> **本版分两批发布**：第一批 tag `v1.311` —— 数据隔离 P0 安全热修；第二批 tag `v1.311.1` —— Step4~8 功能补齐（余额/额度管理、双壳界面与 `/dev`、Agent 轨迹回放、移动端自适应）。两批 jar 版本号统一为 `1.311`，分两批是为了让安全补丁不被界面改造拖住发布。

- **P0-1 内置聊天跨用户越权（安全漏洞）**：`/api/conversations/{id}` 的读/删/改名/改消息/压缩 5 个接口原先只校验登录、从不校验会话归属，任意登录用户拿到会话 ID 即可读删他人会话。新增 `http/Ownership.kt` 统一归属层（本人/管理员可访问，他人一律 404 不泄露资源存在性，`user_id IS NULL` 的历史公共会话保持向后兼容），5 处路由全部接入；`Database.kt` 补 `getMessageById()` 做消息级双重校验。实测：他人会话 5 个接口全部 404，本人仍 200。
- **P0-2 六表补属主列**：`qq_bots` / `weixin_bots` / `mp_bots` / `scheduled_tasks` / `mcp_configs` / `chat_messages` 补 `user_id`（0=全局、N=用户私有、chat_messages 允许 NULL 表示历史公共行），并**回填历史数据**（`UPDATE chat_messages SET user_id = conversations.user_id`，实测 8/8 全部回填，零遗漏），补 7 个索引。注：`providers`/`api_keys`/`skills`/`models`/`routing_rule` 早在 v1.173 起已用 `owner_id` 表达属主且读写层已收口，本版沿用不重复加列。
- **P0-3 qtai-sj 管家按用户分实例（真根因）**：原实现只跑全局池（`readPoolKeys` 固定读 `forced_pool_keys`），而转发时优先读 `user:{id}:forced_pool_keys`——**普通用户配了强制池管家从来没巡检过**。改为注册表模式：`instances: userId -> Job`，启动时扫库批量挂载所有配了池的用户，用户在池上做任何操作即刻 attach/detach。实测 **11 个用户实例并行独立巡检**（user24 清掉 2 个失效 key、user31/user68 各清 1 个），互不串台。
- **三道保护（缺一个就出事）**：①协程上限默认 200（`qtai_sj_steward_max_instances`），超出按 LRU 淘汰最久无活动实例，绝不无限开协程；②写入全部走 `ActiveModelWriter` 的版本号乐观锁，禁止裸 `setConfig`；③手动静默期默认 180 秒（`qtai_sj_steward_manual_grace_sec`），静默期内只测速不调序不切活跃。
- **裸写 100% 收口**：`ActiveModelWriter` 新增 `versionKey(userId)` / `activeKeyName` / `poolKeyName` / `manualKeyName` / `markManual` / `manualAt`，以及后台任务专用写入口 `setActive(userId, key, reason)`（跳过池内校验但有回读验证）、`setPool` / `removeFromPool` / `appendToPool` / `reorderPool`（全部带回读校验，写失败不再报成功）。`QtaiSjSteward`（原 6 处）、`V155Ext2`（5 处）、`SkillExecutor`（3 处）、`Main.kt`（2 处）、`GatewayService`（1 处）**全部迁移**，全仓裸写清零（仅剩一行历史注释）。
- **智能体点灯跨用户污染修复**：`gateway_forced_pool` / `gateway_active_model` / `failover_switch` 原先无论谁调用都写全局池，普通用户一次操作就能改掉全站路由。现按作用域隔离：管理员→全局，普通用户→仅自己的池。
- **steward 接口作用域化**：`GET /api/qtai-sj/steward?userId=N` 可查指定用户状态；返回新增 `instances`/`instancesDetail`/`maxInstances`/`manualGraceSec` 运维总览，`POST` 的 `action=run` 支持 `userId` 定向巡检。
- 修复：`Ownership.kt` 注释里 `/api/conversations/*` 的 `/*` 被 Kotlin 当作嵌套块注释起始导致编译失败（Unclosed comment），改用省略号。
- **Step4 余额「加/减/覆盖」+ 改名 + 额度包剩余可调**：`Database.kt` 新增 `setBalance`（`admin_set` 必留痕）、`adjustBalance`（余额不足拒绝，不做出负数）、`renameUser`（2~20 字 + 查重）、`setSubQuotaRemaining`（剩余不得超过上限）、`subPackWatermark`、`userSubscriptions`；五个接口 `POST /api/admin/user/balance/{add,sub,set}`、`POST /api/admin/user/rename`、`POST /api/admin/user/sub/quota/set`，全部 **reason 必填**（空则 400）+ 写 `balance_log` 与 `op_logs`；改自己余额强制 `confirmSelf=true` 二次确认。另加 `GET /api/admin/subs/watermark`（全站水位）与 `GET /api/me/subscriptions`（用户侧**服务端**裁剪掉 price 字段，同一个表两个壳）。
- **Step5 双壳界面 + `/dev` 开发者面板**：`WebUi.kt` 侧边栏抽成 `navHtml(dev)` 参数化——**用户壳 14 项**（首页/用量/额度/价格/密钥/路由/聊天/技能/工作流/记忆/知识库/工单/备份/个人中心，零运维页泄漏），**开发者壳 28 项**分 6 组 `<details class="nav-fold">` 可折叠（模型供给/渠道接入/用户与钱/智能体运维/系统/账户），底部导航也按壳隔离。`shellHtml(dev)` 共用页面骨架，**34 个页面渲染函数一行未动**。新增 `GET /dev`（未登录 302→/login，非管理员返回 403 页，管理员正常渲染）、`forbiddenHtml()`。`AdminJs1.kt` 的 `switchView` 加壳判定：用户壳误点 dev 页时确认后跳 `/dev?p=`；`AdminJs3.kt` 启动时解析 `?p=` 直接落地对应页。
- **Step7/8 Agent 执行轨迹回放**：新增 `http/AgentReplay.kt`（按**真实表结构**实现——实库无 `run_id`/`seq` 列，统一用 `agent_traces.trace_id` 当 runId、`bot_events.id` 自增序当步骤序；解析 `role='step'` 的 `#N call tool args => obs` 与 `role='audit'` 的 `tool=x perm=Y => outcome`，关联 `sandbox_jobs`）。四个接口 `GET /api/agent/runs/active`、`GET /api/agent/traces/recent`、`GET /api/agent/runs/{runId}/replay`、`POST /api/agent/runs/{runId}/cancel`，**全部校验 trace 归属**（不存在一律 404，不泄露存在性）。高危工具（terminal/shell/gateway_* 等）自动标 `risk=high` 供前端内联确认。
- **移动端自适应 CSS**：`.nav-fold` 折叠组、`.resp-table` 窄屏转卡片（`td[data-label]`）、`pre/.log-line` 强制 `max-width:100%;overflow-x:auto`（长行撑宽是自适应最常见的单一原因）、`.modal-box` `max-height:85vh` 防顶出屏幕。
- 修正三处「补丁与实库不符」：`users`/`model_subscriptions` **无 `updated_at` 列**（补丁假设有）、`model_sub_packs` 排序列是 **`sort`** 不是 `sort_order`、`model_subscriptions` 是 **`enabled`** 不是 `is_enabled`；`addBalanceLog` 实际 **4 参数**（无 balanceAfter）。

### v1.310（强制池「点灯」实时切换彻底修复 · 真根因：qtai-sj 池序忽略点灯值）
**一、🔍 排查结论：不是缓存问题**
直改 DB 后下一条请求立刻跟随 → 转发链路本来就是实时读库、无内存缓存。
真正的问题是「写入的键」与「使用的值」对不上。

**二、🔴 真根因（3 层叠加）**
1. **写入层分裂**：管理员点灯（）与智能体点灯（）**只写全局** ，
   而  **优先读用户级**  —— 只要调用方有用户级值，点灯完全不生效。
2. ** 不校验返回值**： 吞掉一切异常，写失败也报成功。
3. **🔴 最关键**： 的 qtai-sj 分支**直接 return 强制池顺序，完全不看 modelId**。
   点灯写入的值只影响了 ，但 qtai-sj 分支忽略它 →  永远走池首，点灯对它 100% 无效。

**三、✅ 修复**
1. 新增  作为**统一读写层**：
   - 管理员点灯 = 全站语义（写全局 + **清空所有用户级 active** + 版本号+1）
   - 普通用户点灯 = 个人语义（只写自己）
   - 全部校验写库结果，失败明确报错，不再静默成功
2. ：**点灯模型置首**，其后才是池内其余按序（核心修复）
3.  新增 ，点灯时清 20 秒大脑决策缓存
4. 新增 ：返回 effectiveActive / globalVersion / runtimeServedKey / brainEnabled，排障一眼定性
5. 前端乐观点灯：点击立即标亮（呼吸动画）+ 防重复点击 + 失败回滚 + 3 秒轮询校正
6. 点灯校验：模型必须**真实存在且已启用**，否则 400（防止 active 被写成幽灵模型导致全量故障转移）

**四、📋 验收实测（10 条）**
| # | 用例 | 结果 |
|---|---|---|
| 1 | 点灯后第 1 条请求就命中 | ✅  |
| 2 | 点灯后 20 并发 | ✅ 20/20 全同一模型，无混流 |
| 3 | 不存在的模型 | ✅ HTTP 400 + 明确提示 |
| 4 | 跨 30 秒大脑缓存周期 | ✅ 仍是被点的模型 |
| 5 | 跑完自动测速后 | ✅ active 不变、请求不变 |
| 6/7 | 流式上游失败 | ✅ 自动切池内下一个（MiniCPM 挂 → 切 agnes） |
| 8 | 多端一致 | ✅ status 两次调用结果一致 |
| 10 | 错误模型 | ✅ 20ms 快速失败，不卡死 |

---
### v1.309（版本号单一来源治理 + 补全漏版日志 + 发版闭环铁律）
**一、🔍 「系统检测到 v1.128」排查结论**
全量扫描确认：v1.128 只存在于 README/Database 的历史更新日志条目与历史代码注释中，**属正常历史记录，不是版本不一致**。

**二、🔴 但查出了 3 处真正的硬编码残留（这才是会报旧版本的真因）**
1. `McpServer.kt` → `SERVER_VERSION` 写死 `1.264`
2. `Main.kt` → 两处 `/mcp` 端点 JSON 里 version 写死 `1.264`
3. `SandboxEngine.kt` → `git_version` 沙盒命令 `db.getConfig("app_version", "1.218")` 兜底默认值写死 `1.218`
   - **而库里根本没有 `app_version` 这个键**，所以查版本时一直走兜底、报 1.218
4. 三处全部改为引用 `AppInfo.version` 单一来源

**三、📝 补全 v1.303~v1.306 缺失的更新日志**
这 4 个版本当时只编译部署了 jar，**Git 里没有任何 commit/tag**，个两处更新日志也全缺失。现按代码里的 `v1.303b/c/d` 注释与实际实现还原补入：
- v1.303 线路管控引擎 · v1.304 healthCache 专用通道 · v1.305 自愈与调序稳定性 · v1.306 首页卡片骨架

**四、📕 DEV_GUIDE 新增两条铁律**
1. **版本号单一来源**：只改 `Models.kt` 的 `AppInfo.version` 与 `build.gradle.kts` 的 `version`；禁止 `sed` 全局替换（v1.218 洗串、v1.307 硬编码两次事故）；附验证命令。
2. **发版闭环**：`version` 变了就必须当轮 commit + tag + push + Release + 更新日志，禁止攒到下一版；附防「版本号孤岛」自检命令。

---
### v1.308（Agent 引擎页「加载超时」根治 + 内置技能自动播种 0→6）
**一、🐞 根治 Agent 引擎页永远显示「⚠️ 加载超时（12秒未响应）」**
1. **真根因**：`av2LoadStatus()` 的调用点只有一处——`av2RenderPane()` 内部的 **test 页签分支**。默认的 overview 页签路径从来不调用它，导致顶部 `#av2Status` 占位「加载中…」永不替换，12 秒后被 v1.218 的全局加载守护改成「加载超时」。
2. **表面像整页加载失败，其实只烂了一个状态条**：概览表格、工具列表、技能表格当时都已正常渲染。
3. **修复**：`loaders.agentv2` 进页面即调用 `av2LoadStatus()`，与页签切换彻底解耦。

**二、🧩 解决「系统不自带工具技能绑定」**
1. `SkillLoader` 读 `SKILLS_DIR ?: "skills"` → 容器内 `/app/skills`，而宿主机、容器内、compose 三处都没有该目录，所以 `skillCount` 必然是 0 —— 不是加载失败，是根本没有技能可加载。
2. **新增 `BuiltinSkills.kt`**：启动时目录为空则自动播种 6 个内置技能，每条都写清「何时用 + 调哪个已注册工具 + 参数怎么给 + 失败怎么兜」：
   - `gw-model-health` 模型健康诊断 / `gw-route-switch` 路由与故障池 / `gw-quota-check` 配额余额
   - `sandbox-run` 沙盒执行 / `reminder-proactive` 定时提醒 / `apikey-admin` 密钥管理（高危）
3. 已存在的同名技能目录一律跳过，**绝不覆盖用户改动**。
4. **技能目录持久化**：`SKILLS_DIR=/data/qitong/skills` 落在已挂载数据卷内，容器重建不再丢技能。

**三、🛡 按钮健壮性**
`toast()` 增加 `#toast` 元素空值守卫，避免元素缺失抛 TypeError 导致 onClick 整段中断（表现为「点了没反应」）。

---
### v1.307（qtai-sj 线路管家卡片「加载超时」+ 版本号硬编码治理）
**一、🐞 修复卡片永远「加载超时」**
1. `renderSteward()` / `renderSmartDispatch()` 在 `box.innerHTML = [...]` **之前**被调用，此时 `#stwBody` / `#sdBody` 尚未存在于 DOM，函数内 `if(!el) return` 静默退出 → 「加载中...」原地不动，12 秒后被全局守护替换成加载超时。
2. 零报错、零网络异常、Promise 也不挂起，**表象极像网络问题，实际是纯前端时序 bug**。
3. 修复：渲染调用移到 `innerHTML` 注入之后；DOM 缺失时改有限重试（最多 10 次 × 300ms，避免无限定时器）。

**二、🔧 版本号硬编码治理**
`AppInfo.version` 此前硬编码 `1.306` 未随 `build.gradle.kts` 升级，导致部署新 jar 后 `/api/status` 仍报旧版本，让人误判发布失败。现统一为单一来源。

---
### v1.306（qtai-sj 线路管家卡片接入首页 + 骨架定型）
1. 把后台 7×24 巡检能力接到首页卡片（仅管理员可见）：展示巡检运行状态、上次巡检时间、池内模型数、手动保护剩余时间、上次调序状态、上轮结果摘要。
2. 提供六项配置：启用开关、巡检间隔、连续失败移出阈值、恢复自动加回、自动调序、排行榜第一自动入池。
3. 提供「立即巡检一次」手动触发按钮。

---
### v1.305（巡检引擎自愈与调序稳定性打磨）
1. **失效 key 自愈**：池内模型已被删除时直接清出池，不再每轮报「失效 key N 个」。
2. **滞后保护防抖动**：测速波动大，若每轮严格按 TPS 重排会导致池顺序反复翻转，改为只有新排序明显优于当前才调整。
3. **调序冷却**：默认 20 分钟内不再重复调序，避免高频重排造成线上流量来回跳。
4. **布尔配置统一读取**：所有开关统一按兼容语义解析，避免字符串/布尔混用读错配置。

---
### v1.304（测速结果进 healthCache 专用通道）
1. 新增 `applyStewardHealth` 单模型测速回写方法：线路管家只测故障池内模型，把单模型测速结果直接写入 `healthCache`。
2. **不触发全站 `refreshHealthCache`**：全站测速要几十分钟且会打爆上游配额。
3. 字段语义与全站测速保持一致（healthy / TTFT / TPS / 失败原因 / 通道掩码），保证首页排行榜与巡检数据同源可对账。

---
### v1.303（qtai-sj 自主线路管控引擎 QtaiSjSteward）
1. 新增后台 7×24 值班的线路管家：定时（默认 5 分钟，最小间隔保护 3 分钟）**只测「强制故障池内」模型**。
2. 模型确认挂了（连续失败达阈值）立即移出池，**不受手动保护限制**；恢复后自动加回池尾。
3. 按测速结果自动调序（快的前）。
4. **克制的日志纪律**：仅在链路有实际变更时才写 `gateway_logs`（该表只留 30 条），避免刷屏。
5. **尊重人工选择**：用户手动调序/点灯后 30 分钟内不自动调序。
6. 与 v1.299 SmartDispatcher 实时决策层分层协作：**管家刷新数据、大脑做决策**。

---
### v1.302（Agent 引擎页修复 + 合并子Agent + 五页签重构）

**一、🐞 修复「Agent 引擎页面空白」（两个 bug 叠加）**
1. **DOM 嵌套错误**：`view-agentv2` 被写在 `view-subagent` 内部，且带内联 `style="display:none"` —— 内联样式优先级高于 `.view.active`，切页面时永远不显示。
2. **父容器被覆盖清空**：`loaders.subagent` 用 `box.innerHTML = ...` 重写 `view-subagent`，把嵌套在里面的 `view-agentv2` 整个 DOM 删掉；之后点「Agent 引擎」时 `$('view-agentv2')` 返回 `null`，loader 里 `if(!box) return` 直接静默退出 → 纯空白。

**二、🔀 合并「子Agent」进「Agent 引擎」**
- 左侧导航去掉独立的「子Agent」菜单，「Agent 引擎」一个入口覆盖全部能力。
- 旧路由 `subagent` 保留为别名，自动重定向到「Agent 引擎 → 🤖 子Agent」页签，老书签不会 404。

**三、🗂 页面重构为五页签（对齐现有 `.qq-tabs` 风格，移动端可横向滚动）**
| 页签 | 内容 |
|---|---|
| 🧠 概览 | 装配状态 / 接管开关 / 沙盒后端 / 工具数 / 技能数 / 待触发提醒 + 两个开关的说明，附接管、影子、人设三个操作按钮 |
| 📋 运行轨迹 | 最近 50 条 trace，可点「步骤」展开 |
| 🔧 工具/技能 | 工具清单（按 group 分组、标风险与最低权限）+ 已加载技能 + 沙盒执行记录 |
| 🤖 子Agent | 子任务列表（原「子Agent」页完整迁移，含详情弹窗与删除） |
| 🔬 验收试跑 | 输入一句话 + 选权限 + 「自动确认高危」勾选框，结果只回页面不推 QQ/微信 |

**四、🧪 试跑增强**
- 试跑请求超时从 15s 提到 180s（Agent 循环含工具调用本来就要几十秒，15s 必然误判为网络错误）。
- 新增「自动确认高危」勾选框 → 传 `autoConfirm`，可端到端验证沙盒链路。
- 试跑结果直接展示状态/步数/权限/沙盒/回复/逐步轨迹。

### v1.301（QQ/微信机器人 Agent V2：沙盒执行修复 + 高危确认闭环）

**一、🧩 Agent V2 运行时（骨架落地）**
- 新增 `com.qitong.gateway.agent.v2` 全套流水线：统一事件 `UnifiedBotEvent` / 平台适配器 SPI / 九段 Pipeline / `AgentLoop` 规划循环 / `ToolRegistry` + `ToolExecutor` / 记忆三件套（画像·摘要·召回）/ `SandboxPool` / `CronDispatcher` / `SkillLoader`。
- 权限四级 `OWNER / ADMIN / MEMBER / STRANGER`：模型侧只下发该权限可见的工具 schema（群友看不到 `gateway.admin.*` / `host.terminal`）。
- 默认**不接管**（`agent.v2.enabled` 关闭），未启用时对现有 QQ/微信零影响；QQ 群/私聊与微信 ilink 各加一处拦截 hook，可一键开启接管。

**二、🛠 沙盒三档后端自适应（无 docker 时显式降级，绝不退化到宿主 shell）**
- `DOCKER`（强隔离：`--network none --memory 512m --cpus 1 --pids-limit 64 --read-only --tmpfs`）→ `PROOT`（受限隔离：独立临时目录、清空环境变量、`ulimit` 限 CPU/文件/进程、超时强杀进程树）→ `NONE`（明确拒绝并说明原因）。
- 线上容器实测走 `PROOT` 档。

**三、🐞 本版修复的真实缺陷（均为验收实测发现）**
1. **容器内没有解释器** → 镜像补装 `python3` + `nodejs`，`sandbox.exec` 才能真正跑代码（此前 python/node 全部失败）。
2. **`proot --kill-on-exit` 不被支持** → 改为运行时探测 `proot --help` 只加真正支持的选项，并保留最保守组合兜底。
3. **`-b host:/work` 导致 node `MODULE_NOT_FOUND`** → proot 默认 rootfs 下宿主绝对路径本就可见，改用宿主绝对路径做 cwd，去掉多余绑定。
4. **工具反射调用按值顺序传参错位** → 改为 `callSuspendBy(map)` / `callBy(map)` 按 `KParameter` 精确映射（此前报 `expects 5 arguments, but 4 were provided`）。
5. **可空参数被误判必填** → `timeoutMs: String?` 这类无默认值的可空参数改为传 `null`，不再让模型首轮就白重试。
6. **高危确认重入丢失上下文** → `AgentLoop.run(resume=true)` 复用同 traceId 轨迹与 history，并注入「用户已确认，请立即执行」系统提示（此前确认后模型会重新问一遍用户）。
7. **确认只放行一次导致死循环** → 本轮内对已确认工具持续放行（仅限该工具名），参数修正后重调不再被拦。

**四、🧪 试跑与验收接口**
- 新增 8 个 `/api/agent-v2/*` 管理接口：状态/轨迹/轨迹步骤/沙盒记录/工具清单/技能清单/试跑。
- 试跑支持 `autoConfirm`（仅后台试跑用，线上会话仍走「确认」二字重入，保证高危闸门不被绕过）。

### v1.299（智能调度大脑 + 模型额度卡密 + 订单可改删 + 套餐实时人数 + 服务商高级配置）

**一、🧠 智能调度大脑（测速排行页）**
- 新增「智能调度大脑」卡片：可**绑定一个大模型作为 qtai-sj 的独立大脑**。开启后，qtai-sj 每次请求会先把强制池内所有模型的实时数据（TTFT / TPS / 总耗时 / 实测通道 / 失败原因 / 冷却状态）交给大脑模型分析，由它自主决定「本次实时切到哪个模型」。
- 决策结果**缓存 20 秒**（省 token），单次决策超时 14 秒；决策失败 / 超时 / 返回不合法一律**自动回退到原有测速排序**，绝不因大脑不可用而影响可用性。
- 稳定性设计：候选集合校验（决策结果必须命中当前候选池才采用）、按用户配置优先、管理员可全局设定。

**二、● 强制池「点灯」语义修正（不置顶）**
- 点灯 = **立即切到该模型实时输出，但不改变池内顺序**。此前点灯会把模型提到池首，导致原池首（故障转移第一优先）被顶掉。
- 现在：已在池内 → 只切当前生效模型，顺序不动；不在池内 → **追加到池尾**（作为最后一道兜底候选），绝不置顶。

**三、🎟 卡密中心支持「模型额度卡」**
- 卡密新增类型：**余额卡** / **模型额度卡**。模型额度卡可指定服务商 + 模型 + token 额度 + 有效天数。
- 兑换模型额度卡时**直接开通该模型的订阅额度**（不增加账户余额），立即生效。
- 卡密列表新增**类型徽章**、**多选批量删除**（含已使用卡密），生成弹窗支持批量数量、批次号。

**四、📦 订阅订单管理员可改可删**
- 「模型额度」页的订阅订单表新增 **改 / 删** 操作：可修改额度上限、到期时间、备注等字段，可单条删除或批量删除。
- 用于纠正用户误购、客服补偿、清理测试订单。

**五、🔍 额度包绑定模型支持搜索**
- 订阅/额度包绑定模型的下拉由「只能滚动选择」改为**可搜索选择**（按模型名 / 服务商筛选），模型数量多时不再找不到。

**六、📊 套餐管理实时人数**
- 套餐定义列表新增**当前用户数**实时统计（按套餐 code 精确统计），并按用户数**降序排列**，一眼看出哪个套餐最热。

**七、⚙️ 服务商高级配置（三段式）**
- **上下文**：上下文长度（k tokens）、最大上下文长度（k tokens），超限请求自动收缩 `max_tokens`。
- **生成参数**：`temperature` / `top_p` / `max_tokens` / `presence_penalty` / `frequency_penalty` 等逐项开关 + 取值，仅对含 `messages` 的请求注入，不影响其他接口。
- **请求队列**：RPM 限速、最大并发数。
- **API 密钥池**：可开启多密钥轮换，批量粘贴导入（每行一个），自动按请求轮换使用，单密钥失效不影响整体。

### v1.298（个人中心加载不出来修复 + 首页额度上首页）

- **修复个人中心整页「加载中」不出来（严重）**：`AdminJs3` 里启动段的 `api('/api/me/language').then(...)` 少了闭合，把后面 `loaders.plans`、`loadMyQuota`、`toggleDebit` 等全部吞进了一个未结束的回调内部，导致这些函数不在全局作用域。表现就是个人中心「我的额度」永远停在「加载中」、余额账单/模型扣费记录/限流/人格等下方内容也全部加载不出来。已补齐闭合，全部恢复正常。
- **首页新增「我的额度」总览卡**：首页余额卡下方直接显示 免费额度 / 套餐额度（有套餐时才显示）/ 额度包 / **合计可用额度**，右侧显示余额与「扣余额」开关状态，扣费顺序一目了然。重要数据不必再进个人中心找。
- **首页余额卡的额度项更名**：由笼统的「额度(token)」改为「套餐额度(token)」，避免与免费额度、额度包混淆。
- **防回归**：新增的首页额度渲染做了容器缺失兜底（找不到容器自动插到余额卡之后），不会因页面结构调整而空白。

### v1.297（额度提示体验修复：流式额度提示不再空白 + 免费额度可真正设为 0）

- **修复流式额度提示显示空白**：额度用尽时流式（`stream:true`）返回的 SSE 少了 `data: ` 前缀，客户端解析不到内容只能看到空白。补齐前缀后，流式与非流式一样能正常显示「额度已用完」及可操作引导。
- **修复免费额度无法设为 0**：免费套餐用户 `quota_limit=0` 原会被当作「未初始化」自动回填默认免费额度，管理员/用户想彻底关闭免费额度做不到。现按 `free_quota_inited` 标记区分「从未初始化」与「显式设为 0」，显式 0 真正生效。
- **兼容性**：老用户（`quota_limit>0`）行为完全不变，仅在从未初始化时做一次性默认额度落库，不影响任何既有账单与展示。

### v1.296（额度体系重构：免费额度优先 + 余额扣费开关 + 全站额度管理）

- **扣费优先级重构为四层**：免费额度 → 该模型额度包（订阅）→ 付费套餐额度 → 余额。前一层扣完才动下一层，任意一层有剩余都不会扣余额。
- **余额扣费改为用户自主开关（默认关闭）**：个人中心新增「额度用完扣余额」开关，关闭时额度耗尽即停止扣费（绝不静默扣钱），开启后才允许额度用尽时自动从余额按比例扣费。
- **个人中心「我的额度」总览**：分别展示免费额度、套餐额度、额度包额度（含进度条）与合计可用额度 token，并给出余额、扣费顺序说明；额度耗尽时红字提示下一步怎么做。
- **额度用完提示补全**：付费模型在无任何可用额度时不再返回 404/500，而是像正常 AI 回答一样返回可操作文案（开启扣余额开关 / 充值 / 购买额度包或升级套餐），流式与非流式都覆盖。
- **管理员不参与计费**：管理员调用模型不扣额度也不扣余额，但保留全站额度管理能力。
- **全站额度管理补全**：用户编辑弹窗新增「免费额度上限」与额度总览（额度包剩余 / 余额 / 扣费开关状态）；新增 `/api/admin/user/quota`、`/api/admin/user/free-quota`；额度包页面新增「全站用户额度包记录」表（用户 / 剩余 / 进度 / 价格 / 到期），额度包「排序」字段控制货架前后顺序。
- **免费额度独立记账（零迁移）**：免费额度独立存放于 `user_config`（`user:{id}:free_quota_limit / free_quota_used`），首次读取自动按原 `users.quota_limit` 初始化，老用户额度感知不变；付费套餐额度仍存 `users.quota_limit/quota_used`，两套账互不串味，避免免费与付费混算。
- **封堵重复白送额度（安全修复）**：套餐额度只认后台 `plan_defs` 中真实存在的套餐 code，临时/脏 plan 标识（如历史遗留的 `sub`）不再被当作套餐额度，防止「订阅额度 + 套餐额度」双重叠加白送。
- **公开仓库脱敏**：`DEV_GUIDE.md` / `TASK_STATE.md` / `compose.yaml` / `scripts/smoke_test.sh` 移除公网服务器地址与部署私钥路径，改环境变量注入（本地私有仓库与线上公开仓库物理隔离）。

### v1.294（订阅额度核心修复：买完不扣 / 首页不显示 / 到期不失效）
> 2026-12-04 线上实测（用户 qitong/买 P6 千万 token 包）复盘三个缺陷并修。

**一、订阅额度永远不扣（核心 bug）**
- 根因：`purchaseSubPack` 生成订阅实例时，`provider_id/model_id/quota_limit` 一笔读的是 `pack["providerId"]`（蛇形）、另一笔读的是 `pack["quotaLimit"]`/`pack["modelId"]`（骇峰）——实际对不上 key，实例的 provider 写成 0、额度写成 0，消费时 provider 匹不上全部 continue，永远一个 token 都不扣。已修复对齐骇峰 key（providerId/modelId/quotaLimit）。
- 附带：`consumeModelSubQuota`/`getAvailableModelSubQuota` 对 provider 为空的历史型实例改为「该模型任意服务商通用」（容容量，防老数据笨笠）。

**二、首页/个人页面不显示套餐**
- 根因：买订阅包后 `users.quota_limit/plan/plan_expire_at` 一点都没动，展示层完全没变化。现购买成功自动同步：套餐额度取包上限（只升不降），`plan='sub' + plan_expire_at=最晚订阅过期时间`，首页/个人页卡片立即可见。

**三、订阅到期失效失控**
- 新增 `sweepExpiredSubs()`：启动时扫描，全部订阅过期的用户 plan 降回 free（订阅额度受过期实际失效，防永久白用）；quota_limit 不削（产权不丧，重新买即复活）。

⚠️ 免费模型（price=0/-1）不走任何额度扣减，是设计行为（免费不扣费）；测讥订阅应在付费模型上进行。

### v1.293（微信机器人可靠性深度修复：模型健康兑底 + 空回复兑底）

> 2026-12-04 线上复盘微信「听不懂话/做不成工作」真实根因：链路全部正常（长轮询收消息、工具真实执行全 ✅），卡点在模型出口——微信机器人配的 bot.aiModel（如 glm-5.3）上游持续 400（Role invalid）/404，全池 40 个候选故障转移后全部打穿，首调流式返回空内容，代码静默 return null，用户只看到工具结果、拿不到任何文字答复。

**一、微信模型健康兑底（不健康自动切）**
- 新增 `healthyModelFor(requested, db, userId)`：请求前查健康缓存（smartSort 健康优先 + 测速排序取前 10），bot.aiModel 不健康/不存在时自动切第一个健康候选；`qtai-sj` 直接走健康智能路由。
- 微信 v1 循环全部模型调用（首调流式 / 引导重试 / 工具回填决策 / 收尾」5 处）一律改用 `effModel`；v2 引擎路径同步用 `effModelV2`。
- 切换时写 `[WeixinBot] 分配模型健康切换: X -> Y` 日志，排查可见。

**二、空回复兑底（绝不了静默没回复）**
- 首调流式空内容：不再 `return null`，改返回如实文案（工具结果已发、总结这轮没成功、可发「继续」补总结），同时上报 AgentStats ERROR + weixin_logs定录；外层原有「处理失败」文案作双保险。

### v1.292（单模型订阅额度 + 计费优先级重构 + MCP 能力实装）

> 2026-12-04 本版把「计费」从单一套餐额度升级为三层优先级，并把 MCP 从「能连」补到「模型真能用」。

**一、💰 计费优先级重构（订阅额度 → 套餐额度 → 余额）**
- 扣费统一入口 `Database.chargeUsage(user, providerId, modelId, tokens, cost, remark)`，严格按三层顺序执行：① 扣该模型订阅额度 → ② 扣套餐额度 → ③ 未抵扣 token 按比例折算余额。
- 免费调用（`cost <= 0`，如永久免费模型）直接返回 0，**不扣任何费用**。
- `GatewayProxy.recordUsage` 改为委托 `chargeUsage`；分佣逻辑改为**仅在 `paidCost > 0` 时才触发**，避免订阅额度全抵时误结佣金。
- **前置检查同步放开**：不再单看「套餐额度是否用尽」，改为「套餐额度还有 / 该模型有订阅额度 / 余额足够」三者任一即放行——根治「买了订阅额度却被前置检查挡住」的错扣。

**二、🎟 单模型订阅额度管理**
- 新增两张表：`model_sub_packs`（货架：名称/服务商/模型/额度/价格/时长/简介/启停/排序）、`model_subscriptions`（实例：用户/包/额度上限/已用/有效期/启停）。
- 新增接口：`GET /api/sub-packs`（用户看已上架、管理员看全部）、`POST /api/admin/sub-pack/save|delete`、`POST /api/sub-packs/buy`（扣余额购买，管理员可指定目标用户）、`GET /api/me/subscriptions`、`GET /api/admin/subscriptions`。
- 消费策略：按 `expire_at` 升序先过期先扣，不足时跨订阅包累加，直到满足 token 数或全部用完。
- 后台新增「模型额度」菜单：用户自购 + 管理员定义货架/查看订阅记录。

**三、🔌 MCP 能力实装（从「能连」到「模型真能用」）**
- 根因：此前 MCP 只有 `mcp_list` / `mcp_call` 两个泛化入口，模型不知道有哪些具体工具，只能碰运气先探查再猜；且系统提示词是**启动期常量**，动态清单根本注不进去。
- 重构：`SYSTEM_PROMPT` 拆为静态主体 `PROMPT_BODY` + 动态拼装 `systemPrompt(db)`（静态主体 + 实时能力清单）。
- 已启用 MCP 服务器的工具按 `<服务器名>__<工具名>` 形式注入能力清单，带 **5 分钟进程内缓存 + 失败静默降级**（MCP 挂了不影响主流程）。
- 沙盒新增 MCP 动态路由直调：模型按该名字调用即可真实转发到对应服务器（参数自动按 JSON 解析，非 MCP 命名**零侵入**走原分支）。
- 四渠道（内置聊天 / QQ / 微信 / 公众号）与子 Agent 全部改调 `systemPrompt(db)`，MCP 增删、插件热重载后**立即生效**。

**四、✅ 验证**
- 8/8 冒烟全通过：MCP 工具进入清单 / 带来源标记 / 内置函数不丢 / 直调真实转发 / 服务器收到正确工具名与参数 / 非 MCP 名不误伤 / 内置函数正常。
- `chargeUsage` JVM 单测五类场景全符合预期：订阅额度全抵 / 订阅耗尽降级套餐 / 免费零扣减 / 跨模型走套餐 / 套餐打光扣余额。

### v1.291（微信机器人听不懂话 / 做不成工作修复）
> 2026-12-04 针对微信渠道反馈的可靠性问题做根因修复。
- 提示词注入对齐 QQ 侧追加式组装，不再 `when` 短路丢人格/群设定/主人设定。
- 工具调度与执行结果回填链路补齐，回复收敛不复述已推送结果。

### v1.290（安全统一防护层 + 真实时终端 + 智能体工作模式进化）
> 2026-12-03 延续 v1.289 攻击事件复盘，本版把「漏洞修补」升级为「统一安全层」，并把终端从「一次性等结果」改造为真实时滚动输出。

**一、🛡 新增统一安全防护层 `SecurityGuard.kt`（292 行，零 DB 依赖）**
- **IP 通用限流**：环形 60 秒滑窗计数，IP 桶上限 20000 并惰性清理，所有敏感路由共用一套。
- **登录防爆破**：同 IP 连续 5 次失败锁定 15 分钟，锁定期内**校验密码之前**就拦截（省掉哈希开销），成功登录清零；失败计数 15 分钟自然衰减。
- **SSRF 防护**：协议白名单（http/https）+ 拒绝内网/回环/保留地址（127./10./172.16-31./192.168./169.254./100.64-127/::1/fc/fd/fe80）+ 拦截十进制 IP 绕过（`2130706433`≡127.0.0.1）+ 十六进制 `0x` 绕过 + 禁 URL 内嵌认证（`user:pass@`）+ 禁 `.local/.internal/.localhost`。
- **入站 token 常量时间比较**：渠道未配置 secret 时不再「直接放行」，改为要求调用方提供由渠道 id 派生的 token（`qitong-inbound-{id}-2026` 的 SHA-256 前 24 位）。

**二、🔒 三个新增漏洞闭环修复**
- **V4 入站回调免鉴权烧钱**：`/api/channels/{id}/inbound`（GET/POST）原来 secret 为空即放行，攻击者可无偿触发 LLM 调用耗光余额；现加限流（60/min/IP）+ 派生 token 校验。
- **V5 技能导入 SSRF**：`/api/skills/import` 原来可让服务器代任意登录用户请求任意 URL；现加 SSRF 校验 + 禁跟随重定向（防 302 绕过）+ 响应体 2MB 上限 + 20/min/IP 限流。
- **V6 登录爆破无锁定**：原来只在第 5 次失败发一次告警但不阻断；现自动锁定 15 分钟，返回 429 并提示剩余可试次数。

**三、📡 真实时终端（长命令边跑边看，不再是「卡死」体感）**
- `TerminalManager` 异步任务改增量缓冲：读线程每读 4KB 立即写入线程安全缓冲（上限 512KB），`snapshot()` / `deltaFrom(offset)` 随时可取当前输出，运行中也能看到进度。
- 新增 5 个接口：`POST /api/terminal/run-async`（启动返回 taskId）、`GET /api/terminal/stream`（SSE 每 300ms 推增量，心跳防代理 30s 断连，单连接硬上限 30 分钟）、`GET /api/terminal/async-status`（结构化轮询兜底）、`GET /api/terminal/async-list`（任务清单）、`POST /api/terminal/async-stop`（**主动中止**，原来只能干等 5 分钟超时）。
- SSE 鉴权兼容：浏览器原生 `EventSource` 无法携带 `Authorization` 头，端点额外接受 `?token=`（与 Bearer 等价），前端不再必然 401。
- 后台终端视图新增「📡 实时终端」面板：命令输入 + 滚动输出框 + 状态标签 + 快捷按钮（磁盘/内存/容器/负载/进程/测网速），SSE 失败自动降级 800ms 轮询。
- 异步任务表加了容量护栏（>60 惰性清理、>200 拒绝），修复「跑 11 分钟才结束的任务刚查就被清掉」的计时口径错误。

**四、🧠 智能体工作模式进化（`AgentWorkMode`，5 层增强）**
- **planFirst 先规划**：复杂请求先产出 6 步内执行计划注入上下文，避免「边想边乱撞」。
- **reflectEvery 周期自检**：每 4 轮自问「已完成哪几步 / 还差哪几步 / 下一步做什么」。
- **selfHeal 失败自愈**：工具失败回灌结构化信息（参数 + 原因 + 「可换参数重试」提示），同一工具签名允许换参重试 1 次，防死循环。
- **planNudges 未完成追问**：模型自称完成后用 `looksFinished()`（完成词 vs 待办词双判）校验，判定半途则最多追问 2 次继续推进。
- **无进展检测**：连续 2 轮相同工具签名触发「换思路」提示。
- 渠道差异：QQ/微信全开（`standard`）；内置聊天关规划与追问、保自愈（轮数少，避免拖慢首响）。

- ✅ **验证**：`gradle compileKotlin --offline` PASS（零错误）；42.7 万字符 AdminJs 全量 `node --check` 通过；线上健康检查待部署后回归。

### v1.289（紧急安全修复：关闭开放注册 + 收紧管理接口权限）
> 2026-12-03 检测到攻击（183.226.141.72 批量注册 probe\* 账号后经 `/api/linux/exec` 开 shell），本版紧急止血。
- 🔒 **关闭公开注册（V1）**：`/api/auth/register` 默认拒绝开放注册，仅邀请码或管理员配置 `allow_public_register=true` 可注册，杜绝「注册即得 shell」。
- 🛡 **Linux 系统接口收紧为仅管理员（V2）**：`/api/linux/distros` / `create` / `exec` / `sessions` / `delete` 全部加 `role=="admin"` 校验，普通用户无法再经 proot 开 shell。
- 🔐 **网关配置接口仅管理员（V3）**：`/api/config` GET 加 admin 校验，普通用户不再能读到服务商/密钥/余额等全局配置。
- ✅ **验证**：`gradle compileKotlin` PASS；线上 health version=1.289；公开注册返回「系统已关闭公开注册」。

### v1.288
**实测通道回写：checkbox 勾选状态与测速结果对齐**
- **AdminApi.providerToMap 补 supportsVision/Audio/Video/Tool 四字段**：编辑弹窗 checkbox 勾选状态依赖此四字段渲染，此前缺少导致勾选状态丢失。
- **测速结果回写 AiModel.supports\***：测速逻辑末尾将本次实测通过的通道写回 `database.updateModel(model.copy(supportsVision = visionOk, supportsAudio = audioOk, supportsVideo = videoOk, supportsTool = toolOk))`，仅当任一字段与实测不一致时才更新，避免无谓写入。
- **日志**：回写时打印 `[SpeedTest] 回写实测通道` 便于排查。
- **验证**：`gradle compileKotlin` PASS；产出 `qitong-gateway-server-1.288.jar`。

### v1.287
**QQ 机器人修复 + 测速排行优化 + 强制池防死锁**
- 🐛 **QQ 机器人 ignoreSelf 修正**：改用 `bot.botOpenid` 比较（原 v1.218 误用 `bot.appid`，AppID 与 openid 语义不同永远不相等 → @机器人不回复）
- 🎨 **测速排行通道显示不隐藏**：全部按实测结果展示（绿=通/红=不通/灰=未测），不再因 `!supportsVision` 等声明隐藏
- 🗑 **测速排行删除「类型」列**：与模态通道列信息重复，精简列宽
- ⚡ **AdminApi.speedTestOneModel 全通道测速**：不再依赖 `model.supportsVision/Audio/Video/Tool` 声明，全部 5 通道都测
- 🔒 **GatewayProxy.buildAttemptModels 强制池重试上限 10 次**：超出后跳出强制池，追加测速排行兜底，避免强制池内模型全挂时无限循环卡死

### v1.286
**断链监控归因：agent_runs 落库 end_reason + 真断链率口径修正**
- **根因定位**：v2 引擎灰度后 `agent_runs` 断链率虚高 87.5%，实为统计口径问题——正常闲聊无工具（COMPLETED 路径）被误计入断链，与 `qq_logs` 交叉验证 8 条样本全部是正常闲聊回复（`type=ai` 自然对话），非模型调用失败。
- **agent_runs 表新增 `end_reason` 列**：DDL + 旧库 `ALTER TABLE` 自动迁移（`NOT NULL DEFAULT ''`）；`upsertRun` 增第 12 参数透传（默认值保证旧调用点零改动）。
- **AgentRunTracker 增强**：`RunState` 新增 `endReason` 字段，`persist()` 透传，新增 `finishWithReason()` 便捷方法。
- **QQ/微信双侧 v2 收尾捕获真实结束原因**：`AgentRunner.run()` 返回 `String` 不带 reason，改从 `onEvent` 回调捕获 `RunEnd.reason`（`AgentEndReason` 8 值枚举：COMPLETED / MAX_ROUNDS / TIMEOUT / USER_STOPPED / TOOL_BUDGET / NO_CALL_FALLBACK / EMPTY_REPLY / ERROR），空值兜底 COMPLETED。
- **统计口径修正**：真断链 = `end_reason NOT IN ('COMPLETED')`；正常闲聊（无工具）与用户主动停止不再计入断链率。
- **灰度复核**：v2 灰度 9 条样本全部 QQ 渠道，8 条为正常闲聊回复，真实断链率 0%。

### v1.285
**测速目标全生命周期 + 模型类型标记（文本/图片/语音/视频/工具）**
- **新增「工具」通道（supportsTool）**：`models` 表新增 `supports_tool` 列并自动迁移旧库；模型编辑页新增「🛠 工具（函数调用）」勾选；测速新增 tools 探针——声明一个必调函数（`get_time`）并带 `tool_choice=auto`，非 2xx 一律判不通（宁严勿虚报）。
- **通道位掩码扩展**：`ChBit.TOOL = 16`，通道数 = `Integer.bitCount(mask)`；测速排行、首页排行、机器人查询三处展示口径统一。
- **测速排行新增「类型」列**：文本 / 图片 / 语音 / 视频 / 工具 五个标签，绿=实测通过、红=声明支持但上游不接受、灰=未测；「模态通道」列新增 🛠 实测图标。
- **测速排行新增行内 CRUD**：每行「测速 / ✏️编辑 / 🗑删除」；顶部新增「➕ 添加测速目标」弹窗（服务商 + 模型ID + 显示名 + 类型勾选 + 立即测速）。
- **新增接口 `POST /api/speedtest/targets`**：模型不存在则自动入库再测速（= 测速后自动添加该模型），存在则按当前配置直接测；`POST /api/speedtest/one` 新增 `autoAdd=true`，老调用方零改动。
- **机器人 / 智能体**：`speedtest_rank` 工具输出附带类型标记（`文本✓/图片✗/工具✓`），QQ / 微信 / 内置智能体可直接回答「哪些模型支持工具调用、哪些模型实测不通」，不必再靠猜。
- **文档**：新增 `docs/测速排行与模型类型指南.md`；`DEV_GUIDE.md` 补充类型标记与探针说明。
- **验证**：`gradle compileKotlin` PASS；产出 `qitong-gateway-server-1.285.jar`。

### v1.284
**接入：微信渠道 AgentRunner 接管 + QQ 侧缺陷修复（灰度 v2 第二渠道）**
- **新增** `WeixinBotManager.runWxAgentV2()`——微信侧按 QQ 侧同一契约接入统一 AgentRunner，`agent.engine=v2` 时生效，默认 v1 路径零变更。
- **修复（QQ + 微信双侧）上下文重复注入**：`callModel` 的 lambda 中 `hist` 已写入本轮 `userText`，而 AgentRunner 的 `messages` 也会追加同一句，导致每轮上下文重复两遍（模型视角看到两遍同一提问，易诱发重复回答/幻觉）。修复为：`hist` 只取「本轮之前」的上下文（末尾若是本轮 user 则 `dropLast(1)`），`messages` 全部追加。QQ 侧 2853-2861 行、微信侧 1308-1316 行。
- **修复 `ToolTagParser` 解析语义对齐**：原实现只用 `CALL_RE` 正则匹配 `[[沙盒:fn(a=1,b=2)]]` 单一格式，而线上模型实际可输出 8 种格式（`[[沙盒:...]]` / `<dots_function_call>` / `<function_call>` / `<invoke>` / 内嵌 JSON / 全角字符 / 竖线畸形标签 / 自然语言调用描述），直接接入会漏解析绝大多数工具调用。改为**主路径委托 `SandboxEngine.parseCalls`**（保留原正则作为离线单测兜底），与 v1 路径解析能力完全一致。
- **限额对齐核验**：`AgentChannelConfig.forQq()/forWx()` 的 maxRounds=30 / maxMillis=900_000 / maxToolsPerRound=8 / heartbeat=20_000 与 `AgentLimits` 逐项对齐，零行为回归。
- **工程卫生**：清理 `src/main/kotlin/` 下 10 个误落备份文件，统一移入项目根 `backup/`（DEV_GUIDE 规范：备份不落 `src/`）。
- **验证**：`gradle clean compileKotlin` PASS；`gradle clean build -x test` 产出 `qitong-gateway-server-1.284.jar`（38M，13574 entries）。
### v1.283
**接入：QQ 渠道 AgentRunner 接管（灰度 v2 第一渠道）+ Agent 运行统计**
- **背景**：v1.282 落下 Agent 骨架但未接入任何渠道。本版正式为 QQ 渠道接入，通过配置 `agent.engine` 灰度：`v1`（默认，走原 `askModel` 单体循环，行为零变更）/ `v2`（走统一 `AgentRunner`），可随时回退。
- **新增** `QqBotManager.runQqAgentV2()`（约 240 行）——把原 `askModel` 750 行单体函数收敛为「上下文组装 → 装配三个能力槽（callModel / execTool / onEvent）→ runner.run() → 收尾写回 hist」。系统提示词组装、权限判定、记忆沉淀、停止信号全部沿用原逻辑。
- **新增 Agent 运行统计**：`AgentEndReason` 上报（8 种结束原因 + `isHealthy`），catch 块安全引用（统计变量提到函数作用域），用于量化「断链率」，为后续彻底切换 v2 提供数据依据。
- **验证**：`gradle compileKotlin` PASS（0 error）。
- **下一步（v1.284）**：微信渠道按同一契约接入。
### v1.282
**重构：Agent 运行时三层解耦骨架（断链根因治理 · 第一步）**
- **背景**：QQ / 微信 / 内置聊天三套 Agent 循环各自实现，同一个语义写三遍——看门狗、停止信号、工具去重、工具预算、假调用引导、承诺兜底，全部重复；**17 处 break 各写各的退出原因**，日志里分不清"为什么断"，于是出现"跑着跑着就断了，且 QQ 断微信不断、换模型又不一定断"这类无法复现的问题。
- **新增 3 个文件（共 649 行，纯骨架，不接入任何渠道、零行为变更）**：
  1. `agent/AgentEvent.kt`（201 行）——统一事件模型。`AgentChannel` 枚举 + `AgentChannelConfig`（`forQq()/forWx()/forChat()` 工厂消除渠道字面量漂移）+ `AgentToolCall/AgentToolResult` + `AgentEvent` sealed interface（11 种事件：RunStart / ModelReply / HumanLine / ToolsPlanned / ToolStart / ToolDone / Heartbeat / NoCallGuide / RunEnd / Warning / Error）+ `AgentEndReason`（8 种结束原因 + `isHealthy` 属性，**用于统计断链率**）。
  2. `agent/AgentTurn.kt`（163 行）——单轮状态机。`roundsUsed / toolsUsed / executedSigs / hasExecutedTools / noCallGuides / lastToolFailed` 等累计状态收敛到一处；`checkContinue()` 统一判定停止条件；`fallbackText()` 为四种结束原因生成差异化兜底文案（含"已查到啥"的阶段结果）。
  3. `agent/AgentRunner.kt`（285 行）——循环本体。**一切外部能力通过 lambda 注入**（callModel / executeTool / onEvent / stopSignal / clock），不 import OkHttp/Ktor/Database/SandboxEngine，不持有渠道对象。含 `AgentMessage` 统一消息结构与 `ToolTagParser` 纯逻辑解析器（可单测）。
- **设计原则**：全程同步阻塞，与现有代码 100% 一致（不做协程改造，避免牵动连接池/停止信号/看门狗三条既有链路）；渠道差异全部通过 `AgentChannelConfig` 注入，循环本体零渠道分支。
- **验证**：`gradle compileKotlin` PASS（0 error 0 warning）；`gradle fatJar --rerun-tasks` 产出 `qitong-gateway-1.282-all.jar`（38M）。
- **顺带修正**：`WebUi.kt` 的 `VER` 从 v1.274（落后 7 个版本，导致"关于网关"页版本不一致）同步到 v1.282。
- **下一步（v1.283）**：QQ 渠道接入 AgentRunner，`askModel` 750 行单体函数收敛为「上下文组装 + 一行 runner.run()」。

### v1.281
**新增：DeepSeek 官方余额接口格式（真·一模一样）**
- **背景**：v1.280 解决了路由 404 问题，但部分第三方客户端 / APP 内置的「DeepSeek 余额查询」模板是**直接按 DeepSeek 官方响应结构解析**的，而网关 `/user/balance` 当时返回扁平 `{code,msg,data}`，字段对不上，依然读不到余额。
- **修复**：新增 `respondDeepSeekBalance`，`/user/balance` 与 `/v1/user/balance` 改为返回 **DeepSeek 原生格式**（顶级平铺，无 `code/msg/data` 外壳）：
  ```json
  {
    "is_available": true,
    "balance_infos": [
      { "currency": "CNY", "total_balance": "10.00",
        "granted_balance": "0.00", "topped_up_balance": "100030.00" }
    ]
  }
  ```
- **对齐细节**：金额全部为**字符串**（保留 2 位小数），`balance_infos` 为数组，字段名 `is_available` / `currency` / `total_balance` / `granted_balance` / `topped_up_balance` 与官方逐字一致。
- **语义映射**：`is_available` = 余额 > 0；`total_balance` = 当前余额；`granted_balance` = `0.00`（网关无赠送额度概念）；`topped_up_balance` = 累计充值额，保证 `total = granted + topped_up` 自洽。
- **错误处理**：无 / 错 API Key → 401 标准 OpenAI 错误体；用户不存在 → `{"is_available":false,"balance_infos":[]}`。
- **其余别名保持不变**：`/credits`、`/v1/credits`、`/balance`、`/v1/balance` 仍是扁平格式，`/billing/usage` 仍是 OpenAI 兼容格式，老客户端零影响。
- **实测（香港服务器 v1.281）**：`/user/balance` 与 `/v1/user/balance` 均返回 `is_available=true, total_balance=10.00, topped_up_balance=100030.00`；无鉴权返回 401 空结构；`/v1/credits` 回归正常 ✅

### v1.280
**修复：外部 APP 按 `{{baseUrl}}/credits` 查不到余额（404）**
- **根因**：第三方客户端配置的 baseUrl 只填到域名（不含 `/v1`），拼接后请求的是 `/credits`，而网关只注册了 `/v1/credits`，路由不存在直接 404。接口逻辑本身完好。
- **修复**：注册 6 条**无 `/v1` 前缀**的余额兼容别名，无论客户端怎么拼都命中：
  - `GET /credits`、`GET /balance`、`GET /v1/balance`、`GET /user/balance`、`GET /v1/user/balance` → 扁平格式 `{code,msg,data}`
  - `GET /billing/usage` → OpenAI 兼容格式 `{object:"billing",data:{...}}`
- **扁平格式增补别名字段**：在原有 `balance/used/totalRecharge/quotaUsed/quotaLimit/username` 之外，额外提供 `quota`、`remain`，对齐常见第三方取值习惯，减少对接摩擦。
- **租户隔离**：全部别名复用同一鉴权链（`validateApiKey` → `ApiKeyOwnerKey` → `getUserById`），按 API Key 属主返回各自余额，无 key 返回 401，不泄露他人数据。
- **老接口零影响**：`/v1/credits`、`/v1/billing/usage`、`/v1/dashboard/billing/credit_grants` 行为完全不变。
- **实测（香港服务器 v1.280 status=ok）**：6 条别名全部返回完整数据；`qtgf520` → `balance=0.0, totalRecharge=100020.0, quotaUsed=98317`。
### v1.279
**修复：本地/内网请求带 key 时余额类接口返回空壳**：
- **根因**：`GatewayProxy.validateApiKey` 的执行顺序是「先判本地 IP 放行，再解析 key」。命中 `isLocalRequest` 就直接 `return true` 并且**不解析 Authorization 头**，导致 `ApiKeyOwnerKey` 永远不设置、`ownerId` 恒为 0，余额类接口只能返回空壳 `{}`。该缺陷自 v1.170（`credit_grants`）起就存在，v1.278 两个新接口同样受影响。
- **影响面**：公网用户不受影响（公网 IP 走完整校验链）。受影响的是**服务器本机脚本、容器内服务、内网调用**——即使带了合法 API Key 也查不到自己的余额。
- **修复**：`validateApiKey` 改为**优先解析 Authorization 头**：带 key 且校验通过 → 写入 `ApiKeyEntryKey/ApiKeyLabelKey/ApiKeyOwnerKey` 并放行；无 key 或校验失败 → 再走原有逻辑（`require_api_key=false` 全放行 / 本地 IP 免 key / 公网返回 false）。语义：**带 key 一定按 key 解析属主，不带 key 才享受本地免校验**。
- **实测验证（香港服务器 v1.279）**：
  - 本地 `127.0.0.1 + 合法 key` → `/v1/credits`、`/v1/billing/usage`、`credit_grants` 三接口均返回完整数据（修复前全部为空壳）✅
  - 公网无 key → 401；公网错 key → 标准 OpenAI 错误体；公网正确 key → 完整数据 ✅
  - 回归：本地无 key 调 `/v1/chat/completions` 正常返回模型回答；带 key 调 `/v1/models` 正常返回列表 ✅

### v1.278
**新增通用余额查询通道（对接第三方客户端的简洁配置习惯）**：
- **背景**：网关原有 `GET /v1/dashboard/billing/credit_grants`（v1.170）采用 OpenAI 官方嵌套格式（`object:credit_grants` + `grants[]` 数组），而不少第三方客户端/APP 的余额查询配的是扁平结构 —— `{{baseUrl}}/credits` + `Authorization: Bearer {{apiKey}}` + 取 `data.total_usage`，格式对不上就读不到数。
- **新增 `GET /v1/credits`（扁平格式）**：返回 `{code:0, msg:"ok", data:{balance, used, totalRecharge, quotaUsed, quotaLimit, username}}`，金额统一 2 位小数，`used = 累计充值 - 当前余额`（不出现负数）。
- **新增 `GET /v1/billing/usage`（OpenAI 兼容格式）**：返回 `{object:"billing", data:{total_usage, total_balance, total_recharge, quota_used_tokens, quota_limit_tokens, username}}`，字段名与 OpenAI `billing/usage` 对齐，直接取 `data.total_usage` 即可。
- **租户隔离**：两个接口均复用 `credit_grants` 的鉴权链（`validateApiKey` → `ApiKeyOwnerKey` → `getUserById`），按 API Key 属主返回该用户自己的余额；无 key / 本地免 key 请求返回空壳，绝不泄露他人余额。缺少 key 返回标准 OpenAI 风格 401。
- **老接口零影响**：`credit_grants` 保持原样不动，已接入的客户端不受影响。
- **实测（香港服务器）**：`/v1/credits` → `balance=0.0, used=100020.0, totalRecharge=100020.0, quotaUsed=98317`；`/v1/billing/usage` → `total_usage=100020.0, total_balance=0.0`；无 key → 401；`credit_grants` 回归一致。

### v1.277
**测速页恢复「排行榜」视图（真正修好「没有老早以前功能好」）**：
- **根因（前端从未处理）**：v1.255~v1.276 一系列测速修复全部落在后端数据层，`/api/speedtest/models` 一直返回全量 669 个模型，前端表格把 669 行原样铺开——真正的可用模型（30 个）被淹没在 639 个从未成功的模型里，用户观感就是「排行榜没了」。老版的语义是按成绩排序的榜单，新版变成了全量清单。
- **后端 `scope` 三档**：`GET /api/speedtest/models?scope=` 支持 `ranked`（默认）/ `enabled` / `all`。`ranked` 判据为「已启用 **或** 实测成功过（`lastHealthy` / `lastTps>0` / `lastChannelMask>0`）」——注意不能用「有测速记录」判定，因为 `speed_history` 覆盖全部 669 个模型（其中 667 个只有失败记录），那样等于没过滤。
- **`rankComparator` 排序**：`lastHealthy==true` 优先 → `lastTps` 降序 → `lastTotalMs` 升序 → `enabled==true` 优先 → `modelId` 字典序。榜首即最快模型。
- **前端榜单化**：测速页新增 `🏆 测速排行 / ✅ 已启用 / 📋 全部模型` 三档切换（`localStorage.stScope` 记忆）+ `#stSearch` 关键字搜索（modelId / 显示名 / 服务商 / 别名）+ 排名列 `#`（榜首绿色高亮）+ 顶部统计条 + 空态提示。
- **不破坏批量测速**：`POST /api/speedtest/start` 显式传 `scope="all"`，「开始批量测速」仍然覆盖全部模型（含未启用、从未测过的），保住 v1.231 的 autoEnable 语义。
- **实测（香港服务器）**：`ranked=30`（28 健康 + 2 仅启用）、`enabled=30`、`all=669`；榜首 `particle-ai/particle-1:free` 427.7 tok/s、`MiniCPM-V-4.7-1B` 303.4 tok/s、`baidu/ernie-5.5-flash-preview:free` 253.7 tok/s。
- **顺带修复**：`build.gradle.kts` 版本号上一轮遗漏（停在 1.275），本轮补齐；`.kt` 备份文件误落在 `src/main/kotlin/`（会被 Gradle 当源码编译导致 Redeclaration 失败）已全部迁到 `backup/`。

### v1.276
**测速失败可见原因 + 推理模型不再误判（修「测速排行依然不能用」）**：
- **根因①（推理型模型误判）**：sensenova 等 R1 类推理模型上游返回体只有 `reasoning`（思考内容）而无 `content`（最终答案），旧逻辑只取 `content` → 空字符串 → ttft=-1 判死。v1.276 `measureModel` 非SSE分支与 `parseDelta` 流式分支均加入回退：`content` 空时依次尝试 `reasoning_content` → `reasoning`（含顶层字段）。sensenova 由「失败/ttft=-1」变为「可用/2030ms」。
- **根因②（失败原因黑盒）**：新增 `ModelHealth.failReason` 字段 + `classifyFailReason()` 归类：地域限制 / 鉴权失败 / 余额配额不足 / 无权访问(403) / 模型不存在(404) / 限流(429) / 上游异常(5xx) / 请求失败(code)。测速失败不再笼统「失败」，而是显示具体人话原因。
- **前端三处展示**：首页排行榜 `statusBadge`、测速页表格状态列、单模型/批量结果渲染，失败徽章统一显示 `❌ + 具体原因`，hover 显示完整原因；`speedTestModels` 新增 `lastFailReason`，刷新页面后仍可见。
- **数据完整性**：`/api/status` 的 `healthCache` 补齐 `channelCount`/`channelMask`/`failReason` 三字段（原首页排行榜拿不到通道图标与失败原因）；`healthCacheSnapshot` 补 `failReason`；`batchSpeedTest` 结果补 `failReason`。
- **实测**：香港服务器 provider 23 (OpenRouter) 7 个 `:free` 免费模型全部测速通过（296~1405ms），付费模型地域限制已明确标注而非误判失败。

### v1.275
- **修复**：测速状态历史回落不完整。v1.274 只把 `channelMask` 从 `speed_history` 回落，`lastHealthy/tTFT/TPS/总耗时/检测时间/通道数` 在缓存为空时仍返回默认值，导致「有通道图标却显示未测速」的自相矛盾。v1.275 将 `/api/speedtest/models` 全部字段在缓存缺失时统一从最近一条历史记录回落。
- **优化（根治）**：启动时用 `speed_history` 预热 `healthCache`（`GatewayScheduler.warmupFromHistory`），零网络请求、零 token 消耗，进程重启后**立刻**可见历史通道图标与可用状态，彻底消除原来 30 秒自动测速前的「测速排行/首页空白窗口」。日志可查 `[Gateway] history warmup healthCache: N`。
- **对齐**：`/api/speedtest/rank` 补齐 `channelMask`/`channelCount` 字段，与 `/api/speedtest/models` 返回结构一致。

### v1.274
**实测通道落库（修「重启后测速排行通道图标全丢」）**：
- **缺陷**：`speed_history` 表建表时就没有 `channel_mask` 列，v1.273 的通道掩码只存内存 `healthCache`，进程重启即归零，测速页「实测通道」列全部变灰，与首页快照不一致。
- **修复**：`SpeedHistory` 新增 `channelMask` 字段；`speed_history` 表新增 `channel_mask` 列（含老库 `ALTER TABLE` 自动迁移）；`addSpeedHistory` 写入、`getSpeedHistoryByModel` 读出；`GatewayScheduler` 测速落库时带 `channelMask`。
- **回落逻辑**：`getSpeedTestModels` 在内存无记录时回落最近一条落库历史，重启后仍能正确显示上次实测通过的通道。
### v1.273
**多模态通道真探针（测速/首页统一显示「真测通的」通道图标）**：
- **根因**：`probeModality` 的音频/视频探测是假的——直接返回 `supportsAudio`/`supportsVideo` 能力声明值，只有 vision 有真实 PNG 探针；且 `refreshHealthCache` 只在文本失败时才补测多模态。
- **重写 `probeModality`**：三模态真实探针（vision=1x1 PNG、audio=60ms 静音 WAV、video=1 帧极简 MP4），全部内联 base64、`max_tokens=8`、零外部依赖；非 2xx/网络异常一律判不通（宁严勿虚报）。
- **`ModelHealth` 新增 `channelMask` 位掩码**（1文/2图/4音/8视）+ `hasChannel`；`refreshHealthCache` 与 `speedTestOneModel` 改为多模态全量实测。
- **前端**：测速排行模态列按实测 mask 三态渲染（绿=实测通过/红=声明支持但上游不接受/灰=未声明未测），首页模型排行榜新增「实测通道」列与测速页完全同步。
### v1.272
**上下文预算压缩引擎 ContextCompressor（修「长文撑爆 context_length 导致机器人不回」）**：

- **根因**：QQ/微信多轮历史此前只按「条数」裁剪（QQ `HISTORY_MAX=10` → 上限 20 条；微信硬编码 20 条），完全不看 token 数量。用户贴长文（代码/日志/大段资料）时，20 条历史轻易突破几万 token，直接撑爆上游模型上下文窗口，表现是「机器人突然不回了 / 回个空字符串」。
- **新增 `sandbox/ContextCompressor.kt`**：本地 token 估算（中日韩字符 1 字≈1 token，其余 4 字符≈1 token，偏保守）+ 预算触发（默认 6000 token）+ 压缩策略（保留最近 6 条原文，更早消息本地结构化拼接成「用户说…/你回答…」摘要并以 system 消息插回历史开头）。**全程纯本地字符串处理，不额外调用模型，零 token 成本。**
- **接入**：QQ 群聊/私聊、微信单聊的 `askModel` 历史快照点统一接入 `trimAndCompress()`，条数上限与 token 预算双重裁剪；压缩产生的摘要同时持久化到 `memory_summaries` 表（按 `qq_group:xxx` / `qq_c2c` / `wx_c2c` 场景 tag 区分），跨重启不丢关键上下文。
- **防退化**：旧摘要再次压缩时原样继承（去标签后重新包裹），不会层层嵌套成「摘要的摘要的摘要」。

### v1.271
**context_window 根因修复：同步模型时写入上游真实上下文窗口（修「668 个模型全被 4096 占位值污染」）**：

- **根因定位**：`syncProviderModels` 里 `addModel` 未传 `contextWindow`，`AiModel.contextWindow` 默认值 4096 生效，新同步的模型一律被写成 4096。此前唯一填了真实值 100,000,000 的 `deepseek-ai/deepseek-v4.1-flash` 处于停用状态，其余 668 个模型全是占位值，长对话被硬截断、模型不断丢上文。
- **修复**：同步时从上游 `/v1/models` 响应里提取真实窗口，兼容 OpenAI 的 `context_window` / `context_length` / `max_context_length` / `max_tokens` 四种字段名；上游未返回任何窗口字段时才兜底 4096。新同步的模型携带真实值，不再被默认值污染。
- **影响范围**：仅影响**新同步**的模型（`getModelByKey` 判重只拦新增，不更新已存在模型）；已存在的 668 个模型需在下次同步时由判重逻辑决定是否更新，或手动触发全量同步。

### v1.270
**测速通道判定落地：真实通道数 + 通道级自动启停（修「测速失败仍显示 N 通道」「自动启停不生效」）**：

- **通道数改为真实实测值**：文本 / 图片 / 语音 / 视频 各算一个通道，**只统计真正测通的**。原先公式 `1 + 能力声明` 导致文本失败也硬算 1 通道、测速全失败仍显示「N通道」，现在失败即显示「—通道」。
- **自动启用按通道判定**：任一通道通 且 当前停用 → 自动启用；**全通道不通且连续 2 次**才自动停用（单次失败只累计，防误杀）。这就是「不停用模型 + 通道满足条件自动启用」的落地。
- **healthCache 新增 channelCount**：测速页 / 首页排行刷新后仍显示上次真实通过的通道数，不会退回按能力虚算。
- **测速页状态列**：`✅ 可用·N通道` 的 N 为实测通道数；未测/全失败显示 `—通道`，一眼分辨能不能用。

### v1.218
**在线插件市场前端入口 + 备份位置规范（.kt 备份禁落 src）+ 编译 PASS**：

- **插件市场前端入口**：插件管理页 action-bar 新增「🏪 插件市场」按钮 → prompt 填索引地址（install:false 预览）→ 按行展示 🆕/⬆️/✅ 状态、可装项给「安装」按钮 → install:true 安装后 toast + 刷新列表（仅改 AdminJs10.kt）。
- **备份位置硬性规范**：所有 .kt 备份一律放项目根 backup/，严禁落 src/（Gradle 把 src 下 .kt 当源码 → 备份文件类重复声明 Redeclaration → 编译 FAILED）；5 个残留备份已移入 backup/，src 残留 0；DEV_GUIDE.md 第 14-15 行已写入规范。
- **编译验证**：gradle compileKotlin PASS（备份移出后无 Redeclaration，error 0）。
- 版本号：Models.kt / build.gradle.kts / WebUi.kt / Main.kt 均升 1.218。

### v1.217
**插件市场后端真实现 + 插件运行时隔离（错误边界 + 守护线程超时）+ 插件管理页入口**：

- **marketPull 真实现**：拉取 JSON 插件索引（{plugins:[...]} 兼容顶层数组）→ 比对本地版本（🆕可安装/⬆️可更新/✅最新）→ install=true 时下载 zip 解压、校验 plugin.json、失败回滚、scanAll 热重载，sanitizeName 防路径穿越；Main.kt POST /api/plugins/market（admin 鉴权，透传 install）。
- **插件运行时隔离**：@Volatile pluginTimeoutMs=5000L 可配 + 守护线程池 pluginExecutor（daemon）；invokePluginAction 用 Future+cancel(true) 真取消；onMessage runCatching 包裹，单插件异常/超时打印 插件id/耗时 后 continue，不拖垮其它。
- 版本号升 1.217。

### v1.216
**「子Agent任务 / MP关键词 / 知识库」页面"加载中…加载不完"根治（JS .take() 误用）**：

- **根因实锤**：前端 JS 误用 Kotlin 的 `.take(N)`（如 `t.taskDesc.take(50)`）——JS String 无 take，列表非空渲染抛 TypeError 卡"加载中"（空列表走"暂无"分支不崩，一有任务就崩）。
- **修复**：AdminJs1.kt 全局补 `String.prototype.take` polyfill（一处生效覆盖子Agent/MP关键词/知识库 3 处），同时修复编辑时误伤的 esc() 引号实体。
- 版本号 1.216。

### v1.215
**外部借鉴来源名全量清零 + 一键扫除（合规铁律）**：
- **grep 全项目扫描外部借鉴来源名残留**：清除注释与历史条目中的外部产品/框架名，统一改为自研描述（"自研多功能 AI 网关"、"指令式便捷体验"、"自主式实时进展"）。
- 覆盖 AdminJs6.kt / AdminJs5.kt / Database.kt(注释+历史条目) / QqBotManager.kt / WeixinBotManager.kt / README.md。
- 目的：代码/文档/开源包零外部来源名，符合"库里不线上名字"铁律，开源合规。

### v1.214
**MCP 权限修正（普通用户也可用自己配置的 MCP 业务工具）+ 智能体能力增强**：

- **mcp_list / mcp_call 从 admin 放开到 user**：系统提示承诺"MCP 是用户合法能力、必须调用"，但权限表把它锁在 admin——普通用户调 MCP 被拒（口是心非）。现在 mcp_list=user/read、mcp_call=user/modify，用户配置的合法业务工具（天气/新闻/域名查询等）普通用户也能用；危险操作由 MCP 自身限制。
- 保持管理类接口（terminal/linux/配置修改等）仍 admin 锁定，安全边界不破。

### v1.213
**智能体接口补齐 + 实用功能开箱即用（天气/翻译/新闻）+ 接口三处一致性审计**：

- **沙盒接口全量对齐**：KNOWN_FNS 声明 ↔ 知识库 func() 参数声明 ↔ when(fn) 执行体 三处 154:154 全对齐，`announcement_list` 补校验声明，`skill_add/del/toggle/my` 补参数声明（模型可查到怎么调）——修复"给智能体的接口有没给的"。
- **实用内置三件套（免费无 key 开箱即用）**：`weather_now(city=城市)` 查天气、`translate(text=, to=)` 文本翻译、`news_top()` 今日热点新闻——智能体一句话"查下北京天气/翻译这句话/今天有啥新闻"即可真执行。
- **覆盖检查**：高频能力（web_search/send_sticker/send_message_to_user/image_gen/workflow/linux_run/terminal/memory/skill/sys_health/user_balance 等）全部在册。
- 防御兜底：未知函数返回"❌ 未知沙盒函数"提示；执行超时 30s 自动中止提示。

### v1.212
**QQ/微信机器人推送大修（实锤 15+ 个 bug 全修复，綦桐逐条验证发现）**：

- **① 同句推两次**：模型完整回复被当过渡话术推一次+又当最终答案推一次 → 无工具调用轮不再推过渡话术（那轮话术=最终答案只发一次）。
- **② 💭💭 双前缀**：content 自带 💭 又加 💭 → 剥离已有前缀再加。
- **③ 空壳回复推给用户**：`✅已完成，结果已实时推送` 占位直接发 → 空壳拦截（过程已推送过，空壳不发）。
- **④ "我确认一下"连推两条**：引导推送去重（lastSpokenText 统一判重）。
- **⑤ "我正在进行第N步"框架💭与过渡话术重复**：删掉框架「第N步调用」推送（过渡话术已表达在干活）。
- **⑥ "好的，我继续查"与⏳进度乱序刷屏**：进度推送收敛（15s 一次、第4轮后才发、去重），引导话术去重。
- **⑦ 答非所问**（模型收尾说"我没调用工具"）：closeBody 提示词明确"你已真执行工具，严禁否认话术"（QQ/微信同步）。
- **⑧ 承诺长话术漏拦**（71字"哎，你别急，我这就…马上查！"没被兜底）：isPromiseOnly 剥离语气词+取前60字判断+新增"我再…看一遍"模式（QQ/微信同步）。
- **⑨ 过渡话术误伤完整回复**：过渡话术收敛为「≤40字+含行动词」才推。
- 连接稳定：掉线/重连 0 次，链路正常。

### v1.211
**模型过渡话术/承诺逻辑收紧**：只有本轮有工具调用才推模型过渡话术（防无调用轮重复），引导话术去重（"我确认一下"），进度推送收敛。

### v1.210
**模型思考话术无条件推送（v1.209 只推有调用轮次的缺陷修复）**：无调用时短口语过渡话术也推；后随 v1.218 再次收敛为有调用才推（防重复）。

### v1.209
**模型思考话术实时推送（像真人边想边讲）**：模型每轮输出的真实思考人话（「嗯嗯好的」「我这就去」「我正在…」）剥掉函数调用标签后实时推到群里（💭 前缀）；隐藏/显示步骤都推。

### v1.208
**QQ「问了回答了然后没了」根治（被动回复业务失败自动降级主动消息）**：

- **根因实锤**：用户用「綦小桐 xxx」唤醒前缀提问（非@全量消息）→ 最终回复带 msg_id 走被动回复 → QQ 官方对**非@消息的被动回复返回 HTTP 200+业务错误码**（旧代码只看 HTTP 状态误判成功）→ 回复生成了但用户永远收不到（消息记录中心只有 in 无 out）。
- **源头修复**：非@消息（GROUP_MESSAGE_CREATE 全量/唤醒前缀触发）回复一律走**主动消息**（不挂 msg_id），只有真 @ 消息(GROUP_AT_MESSAGE_CREATE) 才用被动回复（passiveAllowed=msg.isAt）。
- **兜底修复**：sendGroupMessage 检测 QQ 业务错误码（11205/11252/11260/11262/11272/4003/4004，HTTP 200 但 body 带错），失败自动**降级主动消息重发一遍**，绝不再无声丢消息。
- **注入 @ 提问者**：主动消息升级点名前缀（`<@!提问者openid>`）即使非@也能 @ 到本人，配合 v1.207 的 atAsker 开关。

### v1.207
**群聊回复自动 @ 提问者本人（像真人点名回答，丢给在问的人）+ 自然分段讲话**：

- **群聊回复 @ 提问者**：QQ 群里机器人所有最终回复自动带上 `<@!提问者openid>` 前缀（点名丢给在问的人），过程推送不 @（防刷屏）；长回复分段时每段都带 @，读者始终知道在回谁。
- **后台开关 atAsker**：机器人设置页 QQ 卡片新增「群聊回复自动@提问者本人」开关（默认开）；智能体可一句话「把QQ回复@本人关掉」遥控。
- **自然分段讲话**：接续 v1.206 的 1800 字分段能力，最终回复按段推送不丢字。
- 私聊不受影响（私聊无需 @）。

### v1.206
**隐藏步骤语义重构（思考不隐藏只藏工具细节）+ QQ发信三重加固 + 万能表情包**：

- **隐藏步骤语义重构（QQ/微信同步）**：发「隐藏步骤」后**只隐藏工具调用细节**（🔧正在执行/💭调用/✅完成），**思考内容（💭思考中/⏳处理中）与执行进度照常推送，最终答案必达**；「显示步骤」全量推送（思考+工具细节都有）。不再出现"跑一半停掉/执行了但没答案"。
- **过程推送预算根治**：原工具细节预算 5 条太紧，长任务 6~14 轮工具调用全部被静默（日志实锤"预算已耗尽 14/5"）→ 预算提到 20 条且**只约束工具细节**，思考/进度/最终回复永不被吞。
- **QQ 发信三重加固**：群/私聊发送 401（AccessToken失效）改**二次强制刷新+退避重试**（原一次刷新，缓存竞态仍失败）；重试失败不静默。
- **万能表情包**：群里发「表情包」「表情包 点赞/大笑/加油/666/比心」等→ 内置 35+ 表情包池按关键词发 QQ 官方 [face:N] 表情组合（好玩、活跃群气氛）；新增沙盒函数 `send_sticker`，qtai-sj 智能体可自主给用户/群发表情包；私聊/微信/公众号渠道同样可用。
- **QQ 富媒体接口预备**：QqApiClient 新增发群图片（msg_type=1 富媒体）与群消息表态（reaction，官方表情点赞）接口，供后续图床/素材对接。

### v1.202
**设置体系补全3项（引用回复开关·黑白名单·冷却参数化）** —— P0-2 剩余设置补齐：

- **引用回复开关（quoteReply）**：默认开=被引用/回复时触发；关=引用不触发
- **黑白名单**：黑名单（关键词/openid 命中直接忽略不回复）、白名单（非空时仅白名单成员可触发），QQ 群消息入口真实拦截
- **冷却参数化（joinCooldownSec）**：群聊插话冷却秒数从写死 20 秒改为后台可配（0-600）
- **四层全打通**：后台机器人设置页新增引用回复开关+黑白名单输入框+插话冷却输入；智能体可一句话「把广告加进黑名单」遥控

### v1.201
**唤醒/回话设置体系** —— 补齐机器人唤醒/回话完整设置（@必回开关、唤醒前缀、私聊开关、忽略自己）：

- **@回话开关（atReply）**：默认开 = 群聊@机器人必回；关 = @也走插话决策
- **唤醒前缀（wakePrefix）**：如「小桐」——群里消息以它开头即使不@也触发（被叫必回，叫名字就应）
- **私聊自动回复开关（c2cAuto）**：关 = 私聊不自动 AI 应答（管理指令仍可用），微信/QQ 双端生效
- **忽略自己消息（ignoreSelf）**：防机器人自我循环
- **设置四层全打通**：后台机器人设置页新增 4 个唤醒开关 + 唤醒前缀输入；智能体可一句话「把@必回关掉」「设置唤醒前缀小桐」遥控

### v1.200
**QQ 反复断登根治** —— 修复 QQ 机器人一直断登（invalid session 死循环 + 主动消息无权限防护）：

- **根因**：服务器日志 invalid session 265 次 vs READY 仅 3 次——AccessToken 被 QQ 吊销后换新失败仍降级用死 token → identify 永远 INVALID_SESSION → 无限重连
- **修复①**：`getAccessToken` 换 token 失败/网络异常时**不再降级死 token**，清缓存返回 null，由上层走"换取失败稍后重试"
- **修复②**：token 缓存提升静态伴生共享，`op 9 invalid session` 时**立刻清共享缓存 + 断旧连 + 立即重连**（下次 connect 换新 token）
- **修复③**：群聊插话 20 秒冷却（同群只插一句），防主动消息配额耗尽触发 40034105 无权限
- **保留** 401 自动刷新兜底

### v1.199
**QQ 群聊自由插话（不@也接话）** —— 让 QQ 机器人在群里像真人一样自动参与讨论：

- **底层通道**：QQ 官方机器人 API 支持 `GROUP_MESSAGE_CREATE` 全量群消息事件（开放平台开启「接收所有消息」后，群里每条消息不@也推送）
- **参与决策三级策略**：
  - 提到机器人名字（小桐/綦桐/机器人/助手/AI）→ 必回应
  - 求助/提问意图（帮我/查一下/谁知道/怎么/如何/有没有/推荐/分析等 25+ 关键词）→ 高概率参与
  - 闲聊 → 按概率（默认 8%）偶尔插话，避免刷屏
- **开关配置**：后台「机器人→机器人设置」QQ 卡片新增「群聊自动参与」开关 + 参与概率输入；智能体可一句话「把QQ群聊自动参与打开」遥控
- **@消息必回不受影响**，消息记录中心照常留存全量消息

### v1.198
**机器人说了就干（承诺闭环根治）** —— 根治机器人在群里说「我帮你看一下」「我这就去查」后没下文的断链问题：

- **根因**：模型输出承诺话术（我帮你/我看一下/帮你查/稍等一下）但没输出工具调用标签时，引导失败后直接把空承诺发出去 = 任务根本没执行
- **QQ/微信三处断链点全覆盖**：首次引导失败 → 二次引导失败 → 循环结束仍未执行工具，只要检测到承诺话术就派子Agent真执行用户原话
- **新增 SubAgentEngine.runSync**：同步执行器，45 秒内必出结果
- **承诺话术检测 isPromiseOnly**：我帮你/我看一下/我这就去/帮你查/稍等/等我一下等 20+ 前缀（排除含结果数字/链接/✅的真回复，不误杀）
- **结果必达**：先推「⏳ 我这就去处理」→ 子Agent真执行 →「✅ 任务完成 + 完整结论」，绝不放行空承诺当答案

### v1.197
**机器人平台设置 + 统一消息记录中心 + 智能体遥控** —— 把机器人平台配置体系拉到一流智能体平台水平：

- **机器人设置页**（机器人→机器人设置）：QQ/微信/公众号三渠道独立设置面板
  - **AI 智能回答开关**：关=该渠道机器人不 AI 应答（管理指令仍可用），三处消息入口真实生效
  - **消息记录开关**：关=该渠道不再留存消息记录
  - **主动问候开关**：关=心跳智能体不再对该渠道主动冒泡
  - **默认欢迎语 / 默认模型 / 默认人设**：按渠道兜底配置
- **统一消息记录中心**（机器人→消息记录）：QQ/微信/公众号三渠道收发全量消息（方向/渠道/目标/模型），可筛选渠道、查看内容、清空，超 8000 条自动滚动
- **智能体遥控平台开关**：沙盒新增 `platform_settings_get` / `platform_settings_set` / `platform_messages`，一句话「把QQ的AI开关关掉」「查下微信最近消息」即可代改代查
- 网关全接口远程可控原则延伸：平台级配置纳入智能体按身份操作范围

### v1.196
**加载中永不消失根治 + 主动发消息工具** —— 让后台/前端永不再卡「加载中」，让智能体能主动找用户说话：

- **加载态根治三连**：`api()` 加 15 秒 fetch 超时（AbortController）+ timeout 标志，请求挂起不再让「加载中」永远不消失；新增统一请求函数 `apiL()`（加载态控制 + 失败重试按钮）；全局「加载中」守护（12 秒未响应自动替换为 ⚠️ 加载超时 + 刷新按钮，兜底所有页面）
- **主动发消息工具 `send_message_to_user`**：智能体可自主给用户/群主动推送消息（对标一流智能体平台 proactive message，自研实现）
  - QQ 渠道：`group:群号` 发群 / `user:openid` 私聊（新增 QqBotManager.sendToUserC2C）
  - 微信渠道：调 sendActiveGreet 发指定 openid
  - 公众号渠道：调 MpPush 客服消息推粉丝
  - 权限 user/modify（用户只能发自己会话）
- **全量外部项目名残留清零**：历史注释里的外部开源项目名全部改写为自研描述（界面零外部来源名）

### v1.195
**多子 Agent 调度 + Cron 定时 AI Agent** —— 让智能体拥有"分身干活"能力，对标一流智能体平台的多 Agent 架构：

- **多子 Agent 调度**：主 Agent 通过 `subagent_run` 派发子任务（独立上下文、真工具调度、后台并行），可 `subagent_result` 查结果；沙盒工具新增强大编排能力
- **子 Agent 独立执行**：每个子任务独立上下文/最多 8 轮/可自主调工具/并发上限 8 个，干完才出结论
- **后台任务管理**：管理页「智能体 → 子Agent」查看所有子任务状态/结果/删除，普通用户看自己的
- **Cron 定时 AI Agent**：计划任务内容新增 `ai:` 前缀 → 到点调 AI 智能体真执行（如 `ai:查一下今天服务商健康并汇报`），配合已有 cron 表达式定时主动干活，扩展现有 cmd:/wf:/mail: 前缀
- 心跳引擎到期任务扩展：支持 AI 智能体执行

### v1.194
**知识库（RAG 检索增强）** —— 上传文档让 AI 基于你的资料精准回答，对标一流智能体平台的核心能力：

- **多知识库管理**：后台「知识库」页可新建/编辑/删除多个知识库（公开/私有），每库独立文档
- **文档上传自动分块**：粘贴文档内容（txt/md），自动按段落/句子边界递归分块（500 字/块、80 字重叠），中文英文混合识别
- **BM25 检索**：自研稀疏检索（词频+逆文档频率打分，无需 embedding 离线可用），按检索词相关性取最相关内容
- **三渠道自动注入**：内置聊天/QQ/微信用户提问时自动检索知识库，命中结果注入 Prompt 让 AI 优先参考文档回答
- **沙盒工具**：智能体新增 `kb_list`（列出知识库）/ `kb_search`（检索知识库）可自主调用
- **检索测试**：管理页知识库详情可直接输入检索词验证命中效果
- 权限隔离：公开库所有人可用，私有库仅管理员/属主可见

### v1.193
**微信公众号接入（webhook 回调模式 · 多公众号 · 关键词回答 + AI 智能回答 · 步骤显示开关）** —— 跟 QQ/微信机器人并行的第三渠道，公众号粉丝可直接对话 AI：

- **多公众号管理**：管理页「机器人 → 公众号」新增独立模块，每号独立 AppID/AppSecret/Token/加密模式/AI模型/人设/欢迎语；列表直接展示每个号的 **Webhook 回调地址**（微信公众平台「服务器配置」填这个）
- **关键词回答**：每个公众号独立关键词规则（触发词 → 固定回复 / AI 智能回答 / 忽略），支持精确/包含/正则三种匹配，命中即 5 秒内被动回复秒回
- **AI 智能回答**：关键词未命中且 AI 开关开时走网关大模型（复用 qtai-sj 等），每粉丝 openid 独立多轮上下文；先回"处理中"防 5s 超时，AI 结果通过**客服消息**异步推送
- **步骤显示开关**：默认不推过程，粉丝发「**显示步骤**」开启（AI 干活步骤实时推送），发「**隐藏步骤**」关闭——按公众号绑定账号记忆
- **粉丝绑定**：公众号粉丝 openid 可绑定网关账号（权限/余额/用量对齐 QQ/微信）
- **URL 验签**：GET /mp/webhook/{id} 用 sha1 签名完成公众平台配置校验
- 公众号运行日志全程记录，管理页可查

### v1.192
**价格表指定价格全局生效（0=免费公益）+ 消费分佣（下级返佣 + 模型归属分成）** —— 让模型定价真正全局可控、让代理真正能靠消费赚钱：

- **指定模型价格全局生效**：模型价格表里设置某个模型的输入价后，全平台所有用户调用该模型都按这个价计费；输入价填 **0 = 该模型免费（公益）**，不再回落默认价
- **未设置价格的模型**：才按 模型单价 → 内置默认价 计费；免费模型不套计费规则，免费就是免费
- **消费分佣 ① 下级消费返上级**：用户每次消费付费模型扣费成功后，他的邀请人（上级/代理）按自己的佣金比例自动获得返佣入账
- **消费分佣 ② 模型归属者分成**：别人用了我添加的模型（私有模型 ownerId>0）时，模型添加者按自己的佣金比例自动获得分成入账
- 佣金实时进余额、记入返佣流水（个人中心余额账单绿字+可见），个人中心展示**累计佣金收益与佣金比例**，管理员在用户管理里可编辑每个用户的**佣金比例**（默认10%）
- 连带修复：余额不足的用户看可用模型时，价格表设为0的免费模型正确可见

### v1.191
**说了不做根治（意图识别扩大 + 真执行才标完成）** —— 让智能体真正做到"说了就做、不做不标完成"：

- **意图识别大扩展**：QQ/微信首次无标签分支从只认 5 个词扩展到 **30+ 做事动作词**（抓取/爬取/打开网站/查看/查找/搜索/查询/读取/浏览/检查/重新/试一下/访问…），模型说"我重新抓取一下页面内容"这类做事意图也识别并引导输出真标签继续执行，不再直接 break 返回空话
- **真执行才标完成**：QQ/微信全部收尾路径的 finish 条件统一改为 executedCalls 判断——真执行过工具才标 ✅ 任务完成，只说了没动手标 ⏹ 已结束（本轮未执行真实工具），后台沙盒不再出现"空话还标完成"的假完成
- 沙盒状态如实反映执行进度

## v1.190
**后台实时沙盒状态完善（模型回复/任务完成实时刷新）** —— 面板不再一直"等待模型回复"：

- **模型回复实时上报**：QQ/微信每次模型回复到达（含首次+多轮工具循环内），后台实时刷新为"模型已回复：内容摘要"
- **任务完成实时收尾**：QQ/微信 Agent 循环跑完（全部收尾路径：closeBody/清洗/普通返回），后台立即标记"✅ 任务完成"——不再一直 running
- **面板展示**：复用 currentAction/toolResult 字段，"等模型回复"→"模型已回复：…"→"✅ 任务完成"，全程实时可见

## v1.189
**双模式智能体规约（闲聊自然陪聊 + 任务自主 Agent，无缝切换人格不变）** —— 让网关智能体能像真人一样"该聊就聊、该干就干"：

- **最高优先级规则注入**：作为 System Prompt 最前段，长对话也不会被冲刷——每轮先自检"闲聊还是任务"
- **模式A 日常陪聊**：聊天/倾诉/唠嗑/生活话题 → 保持人格自然回应，绝不调工具、不列功能清单
- **模式B Agent 自主执行**：修bug/写代码/网关配置/查余额/部署/排查/运维等任务 → 自动 ReAct 循环（拆解→调真实工具→评估→收尾），**完成任务但人格底色不变**（口语化有温度，不机械冰冷）
- **专属场景**：查余额调 user_balance 拿真实数值；机器人对接排查输出适配网关的修复方案

## v1.188
**Agent 卡死根治（网络工具短超时 + 循环看门狗）** —— 让智能体像真 Agent 一样"边想边干边讲、永不卡住"：

- **根因① 网络工具无限超时**：`web_search` 每次 `new OkHttpClient()`（readTimeout=0 无限超时）、`web_browse` 用 UpstreamClient（60s 长连接）→ 目标站挂起时线程永久阻塞，外层 `withTimeout(35s)` 取消不了同步阻塞 IO → Agent 循环等结果等不到 → **卡死**
- **修复①**：新增 `WebToolClient`（connect 8s / read 15s / callTimeout 20s，不重试），web_search / web_browse / image_gen 全部改用它 → 任何网络工具 20s 内必返回，配合 35s withTimeout 兜底，Agent 永不卡死
- **根因② 循环无总耗时护栏**：QQ/微信 Agent 循环最多 20 轮但轮内可长时间阻塞，卡住就无限等
- **修复②**：QQ/微信 Agent 循环新增**看门狗**——单任务 90s 强制中断并提示"任务处理超时已自动结束"，配合后台面板 90s 无进展标记，哪里卡住都能兜底收尾

## v1.187
**节点域名体系（自定义接入域名，首页隐藏 IP 优先显示节点）** —— 让网关接入地址告别裸 IP：

- **节点域名管理**：新增 `node_domains` 表 + `/api/nodes` CRUD——域名 / 端口（默认 80 无需填写，443/8443 自动 https）/ 国家 / 说明 / 启停 / 设为默认 / 删除 / 编辑
- **自动获取**：`POST /api/nodes/auto-detect` 一键把当前访问域名加入节点（首次安装引导：无节点时首页顶部提示"添加绑定域名"，支持自动获取或手动填写）
- **首页接入实例**：有节点时默认显示节点域名（隐藏 IP），多个节点全部列出可复制，带 ☆默认 / 国家 / 说明 / ·当前标记；无节点才显示 IP 兜底

## v1.186
**QQ 私聊不回复 + QQ 不自然修复（AccessToken 401 自动刷新 + 收敛误触发）**：

- **QQ 私聊收不到回复根治**：日志实锤「私聊消息发送失败 HTTP 401 AccessToken无效或过期」——模型正常处理、结果已生成，但发送时 Token 被官方吊销而本地缓存仍认为有效（7200s 未到期）→ 用户永远看不到回复。修复：私聊/群消息/卡片发送遇 401 **自动强制刷新 AccessToken 并重试一次**（forceRefreshToken 清缓存 → 换新 token → 重新发送）
- **QQ 不像人/总解释"我没真调工具"根治**：原 closeBody 收敛触发条件用 `loopGuard > 0`（只要循环过就触发），但假调用引导（模型说"正在调用"却无标签 → 引导）也会 +1 → 纯聊天被诱导"总结已推送的工具结果"却没结果 → 编出"我没真调任何工具"式空转话痨。修复：改用 `executedCalls`（真执行过工具才触发收敛总结），完全对齐微信

## v1.185
**进度模式一句话控制 + 智能体全量管理权限** —— 聊天更简洁、网关全部设置一句话搞定：

**① 进度模式（隐藏/显示步骤，按用户+渠道隔离）**
- 对 QQ/微信说「隐藏步骤/别发步骤/只回结果/简洁模式」→ 开启简洁模式：干活过程不再推送，只回最终结果
- 说「显示步骤/打开步骤/完整模式」→ 恢复实时过程推送（💭→🔧→✅）
- 按绑定用户存储（progress_mode），QQ/微信各自生效

**② 智能体管理权限补齐（沙盒新增 3 函数）**
- `provider_sync`：同步服务商模型（管理员）
- `model_hide` / `model_unhide`：按当前用户隐藏/恢复模型（用户级，自己管自己可见的）
- 已注册 KNOWN_FNS / 权限表 / 知识库三处同步，qtai-sj 可直接自主调用

## v1.184
**管道 Stage 深化（限流/白名单 Stage 真正接管三渠道）** —— 统一编排层从"骨架"到"真正生效"：

- **新增 PipelineGate 管道预检**：三渠道（内置聊天/QQ/微信）消息进入正式处理前统一过预检
- **限流 Stage 真正生效**：绑定用户按配额（QPS/每日/RPM/TPM）检查，管理员不限——之前限流只存在于管道骨架、没接进实际链路，现在 QQ/微信/内置聊天 四入口全部接入
- **白名单 Stage 可配**：`pipeline_whitelist_enabled=true` 时未绑定用户仅放行绑定类指令（默认关，不破坏未绑定可聊体验）
- **零侵入**：只加判断不改原流程，与现有 askModel/并发池完全兼容

## v1.183
**记忆沉淀事件接入（MEMORY_SAVED 发布 → 首页系统动态）** —— 事件总线四项事件全部闭环：

- **三渠道统一发布**：在记忆落库统一入口 `addMemory` 发布 `memory.saved` 事件（内置聊天/QQ/微信所有记忆沉淀全覆盖，一次接入），携带 userId/title/content/type/importance/source
- **订阅→系统动态**：高价值长期记忆（importance>=7，如 v1.177 个人信息）实时写入首页「⚡系统动态」——"记住用户"一目了然
- **可扩展**：任意新增插件/记忆分析/用户画像订阅 `memory.saved` 即可联动
- **至此事件总线四项事件全部闭环**：message.received / message.replied / tool.executed / memory.saved

## v1.182
**工具执行事件接入（TOOL_EXECUTED 发布 → 首页系统动态实时可见）** —— 兑现事件总线完整价值：

- **三渠道统一发布**：在沙盒统一执行入口 `executeSuspend` 发布 `tool.executed` 事件（内置聊天/QQ/微信所有工具执行全覆盖，一次接入），携带 fn/args/result/userId/channel
- **订阅→系统动态**：订阅事件并把**重要工具执行**（modify 类操作 + 失败/异常）写入首页「⚡系统动态」实时可见；高频只读查询自动过滤不刷屏
- **可扩展**：任意新增插件/审计/统计订阅 `tool.executed` 即可联动，无需改核心执行链路

## v1.181
**QQ 对话自然化（移除静默冷却 + 过程推送配额保护）** —— 让 QQ 像微信一样自然接话、长任务反馈不中断：

- **移除 3 秒静默吞消息**：AI 路径原来的 `onCooldown 3s` 会把用户 3 秒内连发的【不同】消息静默吞掉（无任何回复）→ 表现"QQ 不接话、像被指令了一下"。改为【仅同内容防刷屏】——3 秒内相同内容才拦截，不同消息立即并发处理（v1.166 并发池），QQ 恢复"有来有回、连续对话"
- **过程推送配额保护**：QQ 主动消息有每日配额，长任务多轮工具调用逐条烧会提前耗尽→ 中途推送全失败、用户看到"机器人突然不说话"。方案：单次任务过程推送（💭/🔧/✅）默认最多 5 条（可配 `qq_progress_budget`），超预算后静默、把配额留给最终回复（必达）。微信无此限制不受影响

## v1.180
**QQ 在线静默守护（修复微信能聊 QQ 收不到消息）** —— 根治 QQ 机器人"状态在线却收不到消息"的假死问题：

- **根因锁定**：QQ 官方 WebSocket 在推送通道损坏时不会主动报错（状态仍 ONLINE），旧掉线监控只看 ERROR/OFFLINE 检测不到 → 表现为"微信（长轮询主动拉）正常、QQ（WS 被动收）失灵"
- **在线假死检测**：QqGatewayClient 记录最后一次收到业务消息（Dispatch）的时间，暴露 `lastDispatchAtMs`
- **静默守护**：掉线监控增强——状态 ONLINE 但超过阈值分钟无任何业务消息推送 → 判定通道假死自动重启（收消息即恢复；默认 30 分钟，可配 `qq_silent_guard_min`，设 0 关闭）

## v1.179
**三渠道（QQ/微信）全面接入事件总线** —— 补全 v1.178 统一消息管道的三渠道覆盖：

- **QQ 群/私聊接入**：群消息（带 groupOpenid 语义）与私聊消息进入管道时发布 `message.received` 事件
- **微信接入**：微信消息进入管道时发布 `message.received` 事件
- **三渠道闭环**：内置聊天 + QQ + 微信全部走统一事件总线，任何新增能力只需订阅事件即可三端同时生效

## v1.178
**统一消息管道 + 事件总线 + 平台适配（三渠道接入）** —— 把学习到的架构思想真正落进网关主项目：

- **统一消息模型**：新增 `MessageBus`（消息总线）+ `MessagePipeline`（可插拔管道），把三渠道（内置聊天/QQ/微信）散落的消息处理收拢成统一入口
- **责任链式 Stage**：消息处理 = 白名单 → 限流 → Agent → 回复，每段可插拔、可独立开关，新增能力只需加一个 Stage
- **平台适配器模式**：三渠道差异收敛到适配层，核心逻辑只写一次；新增渠道（如 Telegram/飞书）只需实现一个适配器
- **事件驱动解耦**：消息收发/回复/工具调用/记忆存取全部走事件总线，各模块解耦，新增插件只需订阅事件

## v1.177（2026-11-04）· 记忆智能化（个人信息自动提炼 + 主动回忆）+ 智能体体验打磨
- 🧠 **个人信息自动提炼**：聊天中用户透露的名字/职业/喜好/习惯/家庭等（如「我叫小明」「我喜欢写代码」）自动识别为高价值长期记忆，与普通寒暄分开沉淀
- 💬 **主动回忆**：新消息提到过往关键词（上次/之前/我记得/名字）时，机器人自动翻阅历史记忆自然接话，像老朋友一样记得你
- ✨ **对话更懂你**：记忆按重要性排序注入上下文，寒暄自然不背诵，重要约定不遗忘
- ⚡ 智能体过程推送精炼（工具结果不刷屏，一句话同步进度）
### v1.176（2026-11-04）· 内置聊天接入沙盒工具 + 存储治理铁律
- 🔧 **修复内置聊天不调用工具**（真根因）：AdminApi.chat 漏注入沙盒 SYSTEM_PROMPT（QQ/微信都有、独缺内置聊天），导致模型看不到任何工具从不输出调用标签。已补注入，内置聊天现在同 QQ/微信一样能自主调用 linux_run 等全部沙盒工具
- 🐧 **Linux 端到端打通**：内置聊天「用 Linux 执行 uname」实测模型自主调 linux_run → qtai-sj 专属终端真实执行（proot 固化进镜像，重启不丢）
- 🗄️ **存储治理铁律**：每次部署必清（旧 jar/tgz 各留 1 + docker 镜像/缓存全清 + 容器日志截断 + /tmp 清理 + 磁盘复核），防止存储爆满锁机（本次因堆积锁机教训已写 DEV_GUIDE）
### v1.175（2026-11-04）· Linux 接入智能体 + 沙盒卡顿修复 + 执行可见
- 🐧 **Linux 接入智能体**：qtai-sj 沙盒新增 linux_run / linux_list / linux_create 工具——QQ/微信/内置聊天可直接在 Linux 系统（Alpine/Debian）里执行命令，智能体自己会用专属终端干活
- ⚡ **执行卡住修复**：Linux 长命令改异步任务（不再同步等 30 秒卡死沙盒），沙盒 35s 超时与单轮 60s 对齐，Agent 循环卡点消除
- 📊 **执行可见**：AgentRunTracker 循环结束标记完成、异常标记，实时沙盒面板看清干到哪一步、为什么停
- 👥 管理员/用户代理/普通用户都可让智能体用 Linux 工具，权限隔离
### v1.174（2026-11-04）· 隐藏延伸至测速/接口 + 沙盒运行可视化 + Linux终端系统
- 🙈 **隐藏功能延伸**：模型隐藏不再只影响模型管理页——首页测速排行、OpenAI 接口 /v1/models 同样按当前用户隐藏过滤（跟停用一个道理，对你彻底不可见）
- 📊 **沙盒 Agent 运行可视化**：QQ/微信/内置聊天 正在跑的 Agent 任务实时步骤（第几轮/调什么工具/结果）后台可视化面板可看，按绑定用户隔离；群内消息保持简洁
- 🖥 **Linux 终端系统**：终端页可下载安装适配的 Ubuntu/Linux rootfs（proot 运行，真实 Linux 环境）；新建终端可改时长（默认 30 分钟、可设永久）；qtai-sj 专属永久终端（不可删除，Agent 可操作）
- 👥 **全员可用**：后台管理员、用户代理、普通用户都可用终端系统 + 沙盒可视化，按用户隔离
### v1.173（2026-11-04）· 服务商Key密码验证提取 + 模型按用户隐藏
- 🔐 **服务商 API Key 全面脱敏**：后台服务商列表 Key 一律掩码显示（管理员也不例外），不再直接明文展示
- 🔑 **密码验证提取**：点「提取完整Key」需输入该服务商添加者（属主）的登录密码验证；系统级服务商验证当前管理员自己的密码；其他管理员也无法直接查看，杜绝互相窥探
- 🙈 **模型按用户隐藏**：模型列表每行新增「隐藏」按钮，隐藏后对当前用户关闭显示（非全局，各用户独立）；提供「显示已隐藏」开关随时恢复
- 👥 **全员可用**：后台管理员、用户代理、普通用户都可对自己的模型列表执行隐藏/恢复，互不影响
### v1.172（2026-11-03）· 预测式自动切换（思考阶段预热，故障转移毫秒级）
- 🔮 **预测式预热（对齐原APP v3.18.24）**：请求发出时（QQ/微信/qtai-sj 大脑均覆盖），自动记录当前模型特征，按三级策略后台预建"下一个故障转移目标"连接
- 🎯 **三级预测策略**：①强制故障池当前命中模型的下一个（池序=切换优先）→ ②测速排行榜当前模型的下一个健康模型 → ③兜底全局最优模型
- ⚡ **连接预建**：对预测目标发轻量 HEAD 请求（5s 超时、后台异步、失败静默），提前完成 TCP+TLS+HTTP/2 握手，连接复用 OkHttp 共享连接池，故障转移时切换毫秒级完成（零感知）
- 📊 **命中统计**：`/api/status` 新增 `prewarm` 状态（已预热目标/累计预热次数/累计命中次数）
### v1.171.2186-11-02）· 模型customAlias直接作对外别名 + 显示名按钮颜色修复
- 🏷️ **模型配置的自定义别名（customAlias）直接对外生效**：单独模型编辑里填的别名现在跟「显示名管理」一样直接出现在 `/v1/models`（`id`=别名、`display_name`=别名、`alias_of`=真实模型）；用别名请求时网关自动映射回真实模型转发（`findModelByAlias` 实时查库，改配置立即生效）
- 🎨 **修复「🏷️ 显示名管理」按钮文字看不见**：青色文字在靛蓝背景上对比度不足，改纯白
- 📱 **Shizuku 保活**：宿主APP 与綦桐AI网关（`com.qtwl.gateway`）后台运行白名单 + 前台服务许可 + 设备空闲白名单 + standby active
### v1.170（2026-11-02）· 模型试用401修复 + 模型自定义显示名 + OpenAI余额查询
- 🔧 **修复模型页「试用」401**：`tryModel` 的 fetch 请求没带 `Authorization` 头（`/api/chat/stream` 强制登录鉴权），补 `Bearer token` 后试用恢复正常。
- 🏷️ **模型自定义显示名（对外别名）**：复用 `model_mappings` 表并新增 `owner_id` 做用户隔离——管理员映射全局共享；普通用户可自建自己的别名（如「DeepSeek 免费」→ 真实 `deepseek-chat`）。`/v1/models` 对外列表在真实模型后追加别名条目（`id`=别名、`display_name`=自定义名），外部 APP 拉模型列表看到的就是自定义名；用别名请求时网关自动反查映射到真实模型转发。后台模型页新增「显示名」管理入口（管理员=全部映射，用户=自己的）。
- 💰 **OpenAI 兼容余额查询**：新增 `GET /v1/dashboard/billing/credit_grants`（按 API Key 属主隔离，普通用户只看自己的余额/累计充值/配额用量），对接方可像 OpenAI 一样查余额。
- ⚡ **模型测速与速度排行**：沿用现有用户隔离逻辑不变（`/api/status` 的 `healthCache` 只显示当前登录用户可见的模型），普通用户看不到别人的数据。
### v1.169（2026-11-01）· 修复工具重复执行（Agent 循环跨轮去重 + 统一标签清洗）
- 🐛 **修复「同一工具被执行两遍」**（如「开一个终端开了俩」）：模型同一轮输出 `[[沙盒:fn()]]` 标签 + 「正在调用 fn()」自然语言描述、或在下一轮复述上一轮调用描述时，自然语言识别被二次解析为真调用，导致同一工具被执行两遍。双保险修复：
  - 🔒 **解析侧跨轮去重**：`SandboxEngine` 新增带已执行集合的 `parseCalls` 重载 + `callSignature`（函数名+参数排序签名）。QQ / 微信 / AdminApi 三渠道 Agent 循环统一在循环外维护 `executedSigs`，每次工具执行**成功**后登记签名，下一轮自动过滤已执行过的调用——同一 `fn+参数` 不会被二次执行；执行失败（抛异常）不登记，允许模型改参数重试
  - 🧹 **回传侧统一清洗**：新增 `SandboxEngine.cleanCallTags` 统一清洗器（覆盖原 QQ/微信各自 `cleanFunctionTags` 的全部规则，并新增「正在调用 fn() / 调用 fn() / 我需要调用 fn()」自然语言调用描述抹除），三渠道 `cleanFunctionTags` 全部改为委托它——从源头不给模型照抄的机会
  - 🎯 **格式 9 收紧**：自然语言描述识别仅在严格格式（标签/YAML/JSON）一个都没命中时才启用，且函数名必须真实存在于知识库 `KNOWN_FNS`
### v1.168（2026-11-01）· QQ 私聊/群记忆场景隔离 + 会话防串台 + 聊天风格自然化
- 🧠 **QQ 私聊/群记忆场景隔离**：私聊与群聊长期记忆各自独立读写，不再串台（与是否管理员无关）。绑定账号用户私聊 `qq_c2c`、群聊 `qq_group:{群号}`；未绑定用户私聊 `qq:c2c:{用户}`、群聊 `qq:{群}:{成员}`。读取时新场景记忆为空自动回退老数据，存量记忆不丢失。
- 🔑 **会话历史加 botId 前缀**：`{bot.id}:g:群:成员` / `{bot.id}:c:用户`，多机器人同手机也不串台。
- 👻 **修复幽灵回调**：被遗弃的旧 WebSocket 延迟回调不再触发误重连。
- 🗣️ **QQ 聊天风格自然化**：QQ 渠道新增聊天风格段，说话更像真人朋友、有来有回，但沙盒铁律不受影响（仅 QQ 渠道，微信侧零变化）。
### v1.167（2026-11-01）· 修复机器人上下文串台（问他这个他说那个）
- 🐛 **修复「问他这个他说那一个」**：QQ/微信机器人 Agent 循环把**工具调用文本 + 工具执行结果**写进了多轮历史，且用户原文滞后补写、收尾重复/缺失 assistant 写回、并发无同步保护 → 下一条新消息进来时，模型看到错乱的上下文尾部，误判为旧任务延续，答非所问。双侧统一修复：
  - **入口幂等写入**：清尾部脏 user → 锁内快照 → 写本次 user（上限 20），同一会话并发新消息顶掉未完成的旧尾
  - **工具过程不进历史**：工具调用与执行结果只在本请求的临时上下文（nextBody）内传递，多轮 hist 只留「真实 user 原文 + assistant 最终回复」
  - **收尾只写 assistant**：收敛/普通/非沙盒三条收尾路径统一写回最终回复，带**归属保护**（尾部已不是自己的 user 原文则放弃写入）
  - **并发保护**：全部 hist 读写加 `synchronized(hist)`，防 ConcurrentModificationException
  - **隔离不变**：QQ 群聊/私聊独立上下文、微信多 bot 按 `bot.id:from` 隔离，各聊各的不串台
### v1.166（2026-10-23）· 修复具体模型请求被强制池错误接管（连接卡顿/断连）
- 🐛 **修复连接一卡一卡 + 发出去就断**：v1.159 把强制故障池错误应用到所有请求，导致具体模型请求（如 deepseek-chat）被强制池接管、请求的模型没置首、全部走池内模型还都失败→卡顿/断连。现对齐原APP精确语义：
  - **qtai-sj → 强制切换**：请求 qtai-sj 时走强制故障池（大脑绑定→用户池→全局池→活跃→智能路由兜底），按池顺序故障转移
  - **其他模型 → 测速排行**：请求具体模型时 = 请求模型置首 + 强制池其余按序作候选，无池时按测速排行故障切换；**不再接管请求**
- 📝 保留 v1.159 的主页系统动态持久化（gateway_logs 表）+ 强制池表格化展示
- 🧹 顺带修复：WebUi 顶栏版本号 VER 历史残留（v1.133 → v1.166），此前多轮升级漏同步导致页面顶栏显示旧版本
### v1.159（2026-10-22）· 强制故障池对齐原APP结构 + 主页动态持久化
- 🧭 **强制故障池重构对齐原APP**：① qtai-sj 专用配置（大脑绑定）真正生效——请求 qtai-sj 时优先走大脑绑定模型，其次按用户强制池顺序 → 全局池 → 活跃模型，最后才是智能路由/测速排行兜底，不再一上来就跳测速排行；② 强制池卡片改为表格化展示（对齐测速排行榜：序号/模型/服务商/状态/操作列），每个模型独立一行，▲▼调序 / 点灯强制切换 / 移出池按钮分开独立，不再挤成一排
- 📝 **主页系统动态持久化**：新增 gateway_logs 表，模型切换/测速完成/故障转移/启动/停止等重要事件落库保存；首页「⚡系统动态」先渲染最近 10 条历史记录，刷新页面不丢，再实时增量推送新事件
- 🧹 顺带修复：WebUi 顶栏版本号 VER 历史残留（v1.133 → v1.159），此前多轮升级漏同步导致页面顶栏显示旧版本
### v1.158（2026-10-22）· 强制故障池支持调顺序（序号=切换优先，对齐 APP 拖拽排序）
- 🔀 **强制故障池可调顺序**：首页「强制故障池」每个模型新增 ▲▼ 排序按钮，点 ▲ 上移（提高切换优先）、点 ▼ 下移（降低切换优先）；**序号=切换优先**，越靠前越先尝试，故障转移严格按池顺序走
- 🎛 **后台接口同步**：`POST /api/gateway/forced-pool` 新增 `action=move`（body 带 `dir=up/down`），管理员操作全局池、普通用户操作自己的池（按用户隔离）
- 🤖 **智能体远程可控**：沙盒函数 `gateway_forced_pool` 新增 `move` 动作 + `dir` 参数，QQ/微信/qtai-sj 发「把故障池里 xxx 上移/下移」即可远程调顺序
- 🧹 顺带修复：WebUi 顶栏版本号 VER 历史残留（v1.133 → v1.158），此前多轮升级漏同步导致页面顶栏显示旧版本
### v1.157（2026-10-21）· 六大能力升级（2FA 安全 + 模型映射四件套 + 冒烟测试）
- 🔐 **两步验证 2FA**：个人中心可开启 TOTP 两步验证（身份验证器/微信小程序扫码），开启后登录需输入 6 位动态码，防密码泄露/暴力破解（纯自研 RFC6238，无外部依赖）
- 🧭 **模型映射**（自研）：外部请求名 → 内部模型列表按序路由，客户端用一个别名即可享受多模型自动故障转移（如 model=fast-ai → deepseek→kimi→qwen 依次切换）
- ⚖️ **表达式计费**（自研）：按 模型/角色/时段 差异化定价（覆盖价或倍率），计费优先级：计费规则 → 自定义价格表 → 模型单价 → 内置表
- 🔀 **渠道分组**（自研）：模型归入 fast/cheap/stable 等组，用户请求 model=组名 时只在该组内按权重/健康自动选择
- 🧠 **记忆分组管理**：记忆页按来源（账号/QQ/微信/群）筛选 + 批量删除
- 🧪 **自动化冒烟测试**：新增 scripts/smoke_test.sh，发版后自动验证 /health / 前端功能进包 / 鉴权（防止改一处崩三处）
### v1.156（2026-10-21）· 机器人提速 + 元宝Bot下线 + 模型权重 + 在线试用（自研实现）
- 🐛 **QQ/微信回复提速**：单轮超时 90s→60s、网关流式空闲超时 300s→120s（全链路收敛，超时快速失败触发故障转移，不再干等 5 分钟）
- 🗑 **元宝 Bot 彻底下线**：路由/菜单/表/前端全链路移除（后台更简洁）
- 🤖 **自主式自动化编排增强**：沙盒 System Prompt 新增「失败自动重试(2次)/多步任务不中断/异步长任务轮询/批量并行/主动补全」铁律
- ⚖️ **模型权重负载均衡**（按渠道优先级加权落地）：模型新增 weight 字段（默认50），故障转移同延迟权重高优先，管理员可调
- 🧪 **Playground 在线试用**（自研落地）：模型页每行新增「试用」按钮，弹窗输入→流式试玩（复用 /api/chat/stream）
- 🔀 **强制切换即时生效**（已对齐 APP 点灯）：点灯=置池首位+活跃模型同步，远程不断连
### v1.155（2026-10-20）· 智能体全接口对齐：网关接口全部开放给沙盒 Agent
- 🤖 **沙盒智能体全接口补齐**：QQ/微信/qtai-sj 沙盒 Agent 新增 40+ 网关函数，后台全部接口远程可控——价格表（查询/自定义增删改/清空）、用量统计、网关总览、系统监控、数据备份/恢复、套餐管理、卡密生成/兑换、SSH 远程执行、工单列表/创建/详情、操作/登录/QQ/微信日志、记忆库查看/添加/清空、QQ用户列表/积分调整、网关全局启停、我的API开关、活跃模型查看/切换、强制故障池管理、自动测速开关、通知配置/测试、路由规则增删查、我的会话
- 🔐 **双层权限隔离**：普通用户只读+自助（查价格/用量/工单/兑换卡密/管理自己的API与故障池），管理员全权（价格表/备份/SSH/日志/卡密/网关全局控制）
- 🧹 顺带修复：WebUi 历史残留颜色值 `#1.154C` → 规范卡片色 `#1E293B`（此前批量升号误伤）
### v1.154（2026-10-20）· 用户管理菜单修复 + 价格表可维护 + 个人中心额度显示
- 🐛 **修复用户管理菜单消失**：侧边栏「系统」分组补回「用户管理」菜单入口（视图/loader 一直在，只是菜单被历史版本误删——触犯「菜单入口绝不删」铁律，已补回）
- 💰 **模型价格表可手动维护**：新增 model_prices 数据库表 + 接口（GET/POST/DELETE/clear）——管理员可在价格表页「添加自定义价格 / 编辑 / 删除 / 清空」，自定义价格优先于内置价格表与模型单价（计费优先级：自定义表 → 模型单价 → 内置表），未收录模型按默认价
- 📊 **个人中心额度显示**：账户卡补「额度使用（已用/总量）」+「到期时间」，套餐卡保留剩余额度/续费
- 🕵️ 扫 bug：价格表只读→可维护全链路；计费取价逻辑对齐自定义表（余额检查+扣费两处）
### v1.153（2026-10-20）· 心跳指定目标推送 + 记忆并入总记忆多选 + 页面多选下拉
- 🔔 **心跳推送只发指定目标**：不再全群/全联系人广播——QQ 发配置的群（heartbeat_target_qq），微信发配置的 openid（heartbeat_target_wx），没配置才兜底发第一个群/最近联系人
- 🧠 **记忆并入总记忆 + 备注来源**：管理员记忆页可见全部来源（账号/QQ用户/微信用户/QQ群），每条备注来源（如「QQ用户 xxx」）；普通用户仍只看自己的
- ☑️ **记忆页多选**：复选框全选 + 批量删除 + 按来源筛选下拉（账号/QQ/微信/群）
- ☑️ **模型页多选改下拉**：批量操作从按钮改为下拉选择（批量启用/停用/设公用/删除）+ 执行按钮
- ☑️ **服务商页多选**：复选框全选 + 下拉批量（删除/启用/停用）
- 🐛 修复：记忆批量删除接口类型错误；心跳推送目标逻辑
### v1.152（2026-10-19）· 修复长文截断 + Agent 半途而废（自主式干完才停）
- 🐛 **修复长文被截断**：工具结果推送从 `take(120)` 摘要改为**完整推送**（QQ/微信单工具+并行全改）——之前查个长列表/大文件只回 120 字，用户看不到完整结果
- 🐛 **修复「说要继续查却停了」**：Agent 循环里模型说「我继续查/接着弄/下一步」但没输出调用标签时，原来直接 break（半途而废）；现在**识别继续意图并引导输出真标签再执行**（最多2次，仍无调用才收尾）——像自主 Agent 一样干不完绝不听
- 📚 **closeBody 收敛放开**：最终答复提示词强调「该长则长、分多段/列表输出」，不再人为压缩成一句话
- ✅ 分段推送确认无丢尾巴（QQ splitText / 微信 splitMessage v1.133 已修复，保留单行超长尾巴）
### v1.151.2186-10-19）· 全部模型走沙盒Agent + 重要消息主动推送 + 自主化
- 🤖 **QQ/微信全部模型走沙盒 Agent**：以前只有配 qtai-sj 模型的机器人有工具调度能力，配了具体模型（如 deepseek-flash）的机器人只会纯对话。现在**无论配哪个模型都进完整沙盒 Agent 循环**（自主规划→调工具→结果回填→多轮执行，轮数20），自主式调度
- 🔔 **重要消息主动推送**：心跳引擎新增「模型健康告警」——可用模型占比 <30% 自动汇报（🔴 主动感知健康，QQ群+微信双推）；沙盒新增铁律「重要消息醒目呈现」——关键结果前置（✅充值到账/🔴模型掉线）、异常主动汇报、过程克制结果满足
- 🌐 **web_browse 权限补齐**：网页浏览纳入沙盒读写权限表（user/read），与 KNOWN_FNS/函数定义三处同步
- 🦞 **沙盒自主化**：自主循环20轮 / 并行批处理 / 异步终端轮询 / 主动记忆检索 / 技能自提炼 / 网页浏览 / 模型健康感知，全链路像自主 Agent 一样自主决策、自己调工具、重要结果主动可感知
### v1.150（2026-10-19）· 十项体验升级：官网首页/权限收紧/模态路由/多选/智能体增强
- 🌐 **官网首页上线**：`/` 根路径新增深色科技风官网（未登录显示功能特性/快速部署/API对接，已登录自动进控制台），反代理文档同步更新
- 🔐 **网关开关权限收紧**：普通用户不再显示「启动/关闭」按钮（前端隐藏 + 后端 `/api/gateway/toggle` 非管理员返回 403）；新增独立 `/api/gateway/user-toggle` 管理用户自己的 API 开关
- 🔐 **服务商 Key 仅原添加者可见**：非属主/非管理员显示 **** +「仅属主可见」提示，编辑弹窗 key 留空不可改
- 🎛 **模态路由配置**：网关设置新增「模态路由」卡片——文本/图片/语音/视频/输入/输出 六类请求可指定固定模型转发（不设置=默认全通），命中配置直接转发不走故障转移
- 🐛 **QQ 机器人掉线重连修复**：退避策略改进——连续失败 10 次后固定 60s 周期（不再无限翻倍），连上即复位；掉线不用重启容器能自动恢复
- 📊 **系统动态优化**：去重（同内容 10 秒内不重复推）、只留重要事件（模型切换/测速完成/启动）、样式更低调（小字号/少分隔线/最多 15 条）
- ☑️ **模型页多选批量操作**：表头+操作栏全选，批量启用/停用/设公用/删除（串行 150ms 防风暴）
- 🌐 **智能体新增 web_browse**：沙盒函数抓取网页提取标题/正文/链接（felinks 式文本浏览），与 web_search 互补
- 🔧 **QQ 思考反馈优化**：确认 v1.133 修复无残留，closeBody 收敛 + 过程推送保持
- 📋 全库 INSERT 参数扫描 + 服务商同步/Key 权限链路复核
### v1.149（2026-10-18）· 修复服务商同步模型全部失败（SQLite 参数错位）
- 🐛 **修复「服务商获取模型仍失败」真正根因**：`addModel` 的 INSERT 语句 16 个占位符却传了 19 个参数（v1.105 加授权字段时尾部 supportsVision/Audio/Video 重复复制三遍）→ JDBC「Parameter index out of range」异常，**只要该服务商有新增模型同步就必然失败**
- 🔍 **排查过程**：Docker 容器内实测上游 /v1/models 全部 HTTP 200、key 有效、itboy 62 个模型都能拉到，但落库为 0 → 定位 SQL 参数不匹配
- ✅ 已修复参数对齐；顺带全库扫描其他 INSERT 均正常（无其他参数错位隐患）
### v1.148（2026-10-18）· 服务商获取模型失败精准修复
- 🐛 **修复「服务商无法获取模型」**：原来同步模型固定走代理通道，服务商直连地址全失败且只返回「同步失败或没有新模型」
- 🔄 **直连+代理双通道**：优先直连（与聊天转发同通道），失败自动切代理兜底，直连服务商也能正常拉取模型
- 📋 **具体错误原因展示**：区分网络不通 / HTTP 401鉴权失败 / 403 / 404接口不支持 / 429限流 / 5xx / 返回格式异常，前端直接显示原因（如「同步失败：直连通道 HTTP 401：API Key 无效，请检查服务商秘钥」）
- 🦙 **兼容 Ollama models[] 格式**：同时兼容 OpenAI data[] 与 Ollama models[] 两种响应结构
### v1.133（2026-10-15）· 机器人全面审计修复（自主闭环式）
- 🐛 **审计 QQ/微信 askModel 代码，定位并修复 7 大缺陷**：
- ① 微信 loop++ 双递增 bug（每轮+2 → 任务最多跑10轮就被截断=「卡住」元凶）
- ② QQ 缺假调用引导（模型说在调用但没输出标签 → 直接中断，对齐微信 v77）
- ③ QQ 单工具执行无异常保护（execute 抛异常 → 整个任务崩溃）
- ④ QQ 预推假思考（一进循环就推「正在处理」，与实际脱节，改真思考）
- ⑤ hist 不记执行结果（「接着弄」时模型看不到之前干了啥，上下文断档）
- ⑥ 微信 send lambda 无异常保护（推送失败中断 AI 思考）
- ⑦ 循环内记录工具调用结果到上下文（连续操作上下文不断链）
- 🦞 目标：像自主 Agent 一样自主决策、自己调工具、过程实时推送、最终简洁收尾

### v1.131.2186-10-15）· 机器人不重复内容（自主式收敛修复）
- 🐛 **修复「重复执行里的内容」**：过程推送已实时展示工具结果，但最终回复模型又复述一遍 → 现在执行过工具后，最终**强制收敛为一句简短自然收尾**（如「✅ 搞定，结果都在上面了～」），绝不复述已展示的结果/数据
- 🎯 QQ 补上微信已有的 closeBody 最终收敛（循环结束且执行过工具 → 单独调模型生成简短收尾）
- ✏️ newPrompt 精修：明确「用户已经看到结果，只做决策，严禁重复粘贴」
- 🦞 对齐自主闭环式精髓：过程实时推送 + 最终简洁收尾，不啰嗦不重复

### v1.130（2026-10-15）· 机器人自主智能进化（QQ/微信）
- 🦞 **自主实时进展**：QQ/微信 Agent 循环从「静默模式」改为每步实时推送——💭 正在调用什么工具 → 🔧 执行细节 → ✅ 每步结果 → 继续下一步，全程看得见在干嘛
- 🧠 **真思考模式**：不再预先推假的「🤔 思考中」，模型真在调用工具才推进展；无工具调用直接自然出答案
- ⏱ **进度心跳 10s**：长任务每 10 秒推一次「还在处理」（原来 30s 太疏，像卡死）
- 🔄 连续操作不停息：轮数 20 轮，用户不喊「停止」就一直干、一直推，直到彻底完成
- 🛑 停止即时生效：用户发「停止/停一下」立即打断当前思考/执行（保留）

### v1.128b（2026-10-13）· 修复内置聊天 401 流式失败
- 🐛 **修复内置聊天发消息报「流式请求失败（401）」**：根因是 v1.127 前端直调网关 `/v1/chat/completions` 时用了后台登录 token，而网关接口只认 sk- 格式 API Key
- 🔄 新增后端 SSE 流式代理 `/api/chat/stream`：后台登录鉴权 → 回环转发网关 → SSE 字节透传，前端只改一行 URL
- ✅ 保留打字机逐字流式 + 思考过程实时展示，多轮对话正常

### v1.128（2026-10-13）· 悬浮胶囊玻璃顶栏
- ✨ **顶栏悬浮胶囊化**：顶部标题栏改为悬浮胶囊样式（顶部 10px 留白 + 左右 16px 边距 + 圆角 + 阴影），与玻璃拟态风格统一，视觉更精致
- 📐 全端联动适配：侧边栏顶部下移至 72px、内容区/聊天区/toast 同步下移，桌面/移动端聊天均确保「顶部不被遮挡、底部输入框贴导航」
- ✅ 保留 v1.120b 修复成果：聊天页顶部留白不被标题栏遮挡、底部输入框贴住底部导航

### v1.127（2026-10-13）· 内置聊天 SSE 流式流水
- ⚡ **聊天 SSE 流式**：内置聊天改为流式输出（fetch ReadableStream 逐字渲染），AI 回复像打字机一样实时流出，不再等待全部完成
- 💭 流式中实时展示「思考过程」折叠（reasoning_content 分块累积）
- 🔄 流式完成后自动落库（新会话自动生成 ID），历史消息仍走结构化渲染
- ⏱ 60ms 防抖渲染，长回复不卡顿

### v1.126（2026-10-13）· 故障转移超时防卡顿 + 模型价格表 + 接口兼容
- ⏱ **故障转移超时兜底**：上游挂起不吐数据 300s 判失败自动切下一模型（原来无限等待=卡死/卡断），每次尝试 320s 总超时，切换间隔缩短到 150ms
- 🔄 **自动测速重启自恢复**：开启自动测速后重启容器会自动恢复（原来重启后 config 还在但协程没起来=开关无效）
- 💰 **模型价格表**：新增「模型价格表」菜单，展示全部 77 款模型默认价（输入价/输出价），未收录模型统一按默认价
- 🔌 **接口兼容**：请求/响应剥离 Safety 元数据字段（Gemini/Claude 的 Safety 字段别的 APP 不认识会显示异常），参数越界修正更稳
- 🛡 全链路健康：首页「系统状态」+「系统动态」保留，模型不可用自动切换不空白

### v1.125（2026-10-13）· 首页一体化重构 + RPM/TPM 限流 + 重复功能整合
- 🏠 **首页一体化**：系统监控合并进首页「系统状态 · 实时监控」（CPU/内存/磁盘/网络/线程/GC/流量/缓存一屏全览），删掉重复的独立监控页
- ⚡ **系统动态实时流**：首页新增「⚡ 系统动态」卡片，实时滚动显示模型切换（故障转移）、自动测速完成、网关启动等事件
- 📊 **RPM/TPM 限流**：借鉴企业级网关速率模型，新增每分钟请求数（RPM）与每分钟 Token 数（TPM）双重限流，请求完成后按实际 token 用量记账，防刷防滥用更强
- 💾 **备份中心美化**：新增备份总数/总大小统计卡、最新备份高亮标记、「↩ 恢复」操作、刷新按钮
- 🧹 全面检查清理：去除重复菜单/视图，首页与监控页不再功能重叠

### v1.124（2026-10-13）· 系统监控 + 备份中心
- 📊 **系统监控**：新增「系统监控」页，实时展示 CPU 使用率/负载、JVM 内存、磁盘占用、网络上下行速率、线程数（每 3 秒自动刷新）
- 💾 **备份中心**：新增「备份中心」页，一键备份 SQLite 数据库（在线一致性备份不中断服务）、备份列表（大小/时间）、一键恢复（重启生效）；自动保留最近 10 份
- 🖥 纯 JVM 实现（读 /proc + JMX），零外部依赖；备份用 VACUUM INTO 在线一致性快照

### v1.123（2026-10-11）· 性能监控实时化 + 多模态自动切换（图片/语音/视频）
- 📊 **首页性能监控实时化**：内存/线程/GC/流量/缓存命中率每 10 秒自动刷新（原来只在页面加载时显示一次死数据），离开首页自动停
- 🖼 **多模态能力标注**：模型编辑页新增「图片理解 🖼 / 语音 🎤 / 视频 🎬」三个能力勾选，模型列表显示对应标识
- 🔄 **按模态自动故障转移**：发送图片/语音/视频请求时自动识别模态（支持 OpenAI 多模态格式），故障转移时优先选支持该模态的模型，不会跳去纯文本模型
- 🗄 旧库自动迁移：models 表自动补 supports_vision/audio/video 三列（无需手动改库）

### v1.122（2026-10-11）· 聊天 Markdown 渲染全面增强 + 消息一键复制
- 📄 **Markdown 全面增强**：标题（#~######）、表格（| 分隔）、无序/有序列表、任务清单（- [x]）、引用块、行内代码、斜体、链接全部原生渲染，气泡内排版清晰不再一坨文字
- 📋 **消息一键复制**：每条助手回复右上角加 📋 按钮，点一下整段复制（含代码/表格原文）
- 🎨 表格/引用/任务清单配套样式（主色边框、hover 高亮、响应式滚动）

### v1.121.2186-10-11）· 聊天理解链结构化流水渲染（思考→工具→结果→答案）
- 🧠 **理解链全流程可视化**：助手回复里的思考过程、工具调用、工具结果、最终答案不再挤成一坨文字，而是**折叠成独立卡片按顺序铺开**——「💭 思考」卡、「🔧 工具调用」卡（带调用参数）、「📦 结果」卡，点击展开/收起，答案正文保持在最下方
- 🔗 **多轮工具自动成组**：思考+连续多次工具调用自动合并成「思考与工具 (N)」一组，一眼看清这轮 AI 干了什么
- 📜 **历史消息同样结构化**：打开旧会话时自动把已存回复解析成卡片（无需重新生成）
- ⚙️ 纯自研内容解析器（支持 thinking/think/tool/tool_result/search/details 标签），无外部依赖

### v1.120（2026-10-09）· 聊天界面全新改版（全屏贴合）
- 💬 **聊天界面全面焕新**：左上角 ☰ 三横线展开/关闭会话列表抽屉（280px 侧栏 + 半透明遮罩 + 平滑过渡动画），布局完全贴合界面不再中间留白
- 🖥 **桌面端**：聊天区撑满整个可视区（去掉卡片圆角/边框/阴影留白），消息气泡圆角优化、用户气泡主色半透明、助手气泡独立配色，输入框圆角胶囊样式
- 📱 **移动端**：会话抽屉 84vw 宽、消息区/工具栏/输入区紧凑撑满，避开底部导航不被遮挡
- ✨ 会话列表项带头像/标题/时间、hover 高亮、当前会话主色标记，删除/新建会话操作保留


### v1.118（2026-10-08）· 技能/工具用户自管理
- 🧩 **技能自管理**：QQ/微信发「添加技能 名称|触发词|回复内容」即可创建自己的技能，发「我的技能 / 删除技能 编号 / 停用技能 编号」管理自己的技能
- 🤖 **智能体技能函数**：qtai-sj 新增 skill_my/skill_add/skill_del/skill_toggle（普通用户可添加自己的技能，管理员可管理公共技能）
- 🔧 学到的技能 QQ/微信/网页三端自动生效（命中触发词自动回复）
- 🛡 技能归属隔离：普通用户只能管理自己的技能，管理员可管理全部

### v1.117（2026-10-08）· 机器人全接口远程化（网关全部功能远程可查可改）
- 🌐 **网关全接口远程化**：服务商/模型/密钥/用户/配置/公告/工单 全部支持 QQ 机器人 / 微信 / qtai-sj 远程查询、添加、修改、删除
- 🛠 **新增一批智能体管理函数**：provider_list/add/update/delete/enable/disable、model_set_name/price/public/authorized/delete、api_key_list/create/delete、user_list/set_balance/set_role/delete、config_get/set、announcement_list/add/delete、ticket_reply/close
- 🔐 **权限模型**：管理员=全量读写；普通用户=只读自己的数据（公告人人可读）；危险操作（增删改）一律 admin 校验
- 🔄 三通道（QQ/微信/qtai-sj）共用同一套沙盒函数，不用改机器人代码即可远程管理网关

### v1.116（2026-10-08）· 页面重划 + 机器人流畅性三连修 + Git版本查询
- 🧭 **个人中心/网关设置重划**：个人人格配置、修改密码、大脑绑定、界面语言、限流设置移入「个人中心」；网关设置保留全局配置（API校验/故障转移/心跳/缓存/计划任务/通知/备份，管理员专属）
- ⚡ **机器人停止即时生效**：发「停止」立即中断当前模型调用与任务（不再等跑完/等45秒超时）
- 💬 **不间断追问**：任务执行中发新消息立即取消旧任务、把新内容接入上下文继续干（模型理解你改主意/补条件）
- 🧠 **多思考不停息**：Agent 轮数 8→20（QQ/微信），单轮等待提至 90 秒，干不完继续干除非你说停；长任务每 30 秒推一次进度
- 🔖 **智能体可查 Git 版本**：qtai-sj 新增 git_version（查版本号/最新提交/tag）、git_log（查最近提交历史）能力

### v1.115（2026-10-08）· 记忆补全 + 扣费显示 + 统计并发安全
- 🧠 **微信长期记忆补全**：未绑定账号的用户也按 openid 记忆（对齐 QQ），不再「没记忆」；绑定账号仍走账号记忆
- 👥 **群级公共记忆**：QQ 群内话题公共沉淀、群成员共享上下文（发「群记忆」相关话题能记住群里聊过什么）
- 💰 **扣费金额精度**：余额账单小额扣费（<¥0.005）用 4 位小数显示，不再显示成 ¥0.00，「模型扣了多少」看得见
- 📊 **统计并发安全**：API Key 标签改参数传递（原全局变量在万人并发流式响应期间会被覆盖→按密钥统计串号/不同步）
- 📈 **用量统计补全**：普通用户统计补上行/下行字节列（对齐管理员视图）
- 🧹 新增微信/群记忆管理接口（管理员可查/清）

### v1.114（2026-10-08）· 功能快捷面板（QQ/微信）
- 🧰 **功能快捷面板**：QQ/微信发「功能/帮助/怎么用」一键看常用指令（签到/查余额/网关状态/体检/提醒/待办/切换人格/画图等），管理员额外显示管理指令
### v1.113（2026-10-08）· 人格切换（多角色对话）
- 🎭 **人格切换**：QQ/微信发「切换人格 程序员/知心姐姐/翻译官/老师/助手/默认」即可切换 qtai-sj 角色卡，对话风格随之改变（按用户独立存储，发「查看人格」看当前设定）
### v1.112（2026-10-08）· qtai-sj 更聪明（主动记忆+任务节奏+对话温度）
- 🧠 **主动用记忆**：用户提到以前聊过的事/人/偏好，qtai-sj 先搜索记忆回忆上下文再作答，对话有延续感
- 🗺 **任务规划有节奏**：复杂任务先说一句话计划再执行，关键步骤简短同步进度，不刷屏，最后汇总交付
- 💬 **对话有温度**：像真人朋友口语化表达、自然回应夸奖/吐槽、不知道就承认、重要结论大白话讲清
- ❓ **追问有度**：一次只问最关键 1 个问题，能用默认值先干，干完说明假设
### v1.111.2186-10-08）· 菜单分类重构 + 网关设置瘦身
- 🗂 **菜单重分类**：5 大板块——概览（首页/用量统计）、模型接入（服务商/模型/测速/路由/密钥）、机器人（QQ/微信）、智能体（聊天/技能/工作流/MCP/记忆/终端/工单）、系统（个人中心/日志/网关设置/公告/用户管理/关于）
- 🔒 **网关设置瘦身**：改为管理员专属（普通用户访问自动跳个人中心），个人化配置（人格/记忆/密码/大脑绑定）归位个人中心与记忆页，全局配置/通知/语言/备份保留
- 🧑🤝🧑 **用户隔离全面核验**：技能/工作流/MCP/工单/日志/公告全部按当前用户隔离（admin=全部，普通用户=自己的），API Key 按属主隔离
### v1.110（2026-10-08）· 静默Agent+充值权限修复+机器人掉线修复
- 🔒 **修复严重bug：余额不足却充钱**——充值/扣款技能编码（900020/900021）无管理员权限校验，任何QQ/微信用户发「充值 用户名 金额」就能给任意人充钱；已加管理员/代理身份守卫，非管理员直接拒绝
- 🤫 **Agent 静默模式（QQ/微信）**：思考→自己找工具→不再逐条推送「第N步/💭/✅」步骤，只回最终结果（完整、自然、像真人，包含关键数据）
- 🧠 **智能理解**：qtai-sj 系统提示词增强「像真人干活、自主找工具、少问多干、交付真实成果」
- 🔄 **机器人掉线自动重连**：优化重连机制，断线自动恢复，不再需要重启镜像
### v1.109（2026-10-08）· 费用修复 + API 持久不掉线（超时兜底）
- 💰 **费用不再 0.000**：模型未设自定义价时自动用价格表默认价计费（PricingTable），之前只有设了自定义价的模型才扣费导致大部分费用显示 0
- ⏱ **API 调佣持久不掉线**：非流式请求加 60s 读超时 + 120s 总超时（上游挂起 60s 内快速失败→故障转移→友好提示，不再无限等）；流式 SSE 加 5 分钟空闲超时（上游无数据自动断开）
- 🔄 故障转移失败后快速返回友好提示（像正常 AI 回答），对接者不再收到「重试5遍不回复」
### v1.108（2026-10-07）· 用量统计修复（token/费用/密钥统计全正常）
- 🔑 **修复 API 密钥用量统计不到**：currentApiKeyLabel 从未赋值（一直空）导致按密钥统计被过滤——现已从请求 attributes 正确读取密钥标签，按密钥用量按当前用户隔离展示
- 📊 **修复流式 token 全 0**：流式 SSE 透传时解析流内 usage（prompt/completion/total tokens），费用随 token 正确计算
- 🗑 **按模型用量汇总加删除按钮**：每个模型行可直接删除该模型全部用量统计
- 💰 传输明细费用修复：token 正常后费用不再为 0（按模型单价计费）
### v1.107（2026-10-07）· 用量统计完善 + 万人并发 + 多项体验修复
- 📊 **用量统计完善**：按API密钥用量表新增「删除」按钮（可单独删某个Key全部统计），传输明细单条删除保留，按模型清理保留
- 🚀 **万人并发转发**：OkHttp 连接池 5→200、每host并发 5→200、Dispatcher 256 线程、maxRequests 512——顶得住高并发
- 🏷 **API模型列表按测速排序**：/v1/models 能用的模型排前面，附 healthy 状态；修复不可用模型返回空白（SSE空响应探测→故障转移/友好提示）
- 💰 **余额账单对账**：扣费流水备注带模型名（如「模型调用扣费·deepseek-v4-pro」）；管理员可在用户管理直接「调整」余额和累计充值
- 🧰 **移除智能工具页**：侧边栏入口+页面删除（QQ/微信机器人入口保留）
- 📐 **弹窗滚动优化**：所有编辑/添加弹窗支持上下滑动（移动端底部抽屉式 92vh 可滚）
- 📏 **首页布局**：运行时长/故障转移统计卡片与网关控制上下隔开
### v1.106（2026-10-07）· 对外模型展示服务商 P 标识
- 🏷 **对外 /v1/models 展示 P 标识**：每个模型显示「P几 · 模型名」（P几=服务商自定义ID或P+ID），并新增 provider_label / provider_name 字段——对接方一看就知道模型挂在后台哪个服务商下
- 🎨 后台同步：模型页服务商列、聊天页模型下拉、密钥页模型选择器全部显示 P 标识，前后台一一对应
### v1.105（2026-10-07）· 密钥页模型用户隔离 + 模型可授权用户（定制模型独立收费）
- 🔑 **密钥页模型列表按当前登录用户隔离**：添加/编辑密钥时的可选模型动态拉取当前用户可见的模型（管理员=全部，普通用户=公用+自己的+被授权的），不再复用全局缓存导致显示全部模型
- 👥 **模型可授权用户**：定制模型可授权给指定用户/代理单独使用（授权用户+属主可见可用，配合自定义单价独立收费），支持公用/私有/授权三种可见模式
- 🔗 网关 API 与 /v1/models 同步按 API Key 属主隔离模型列表（被授权用户用自己的密钥/余额调用授权模型，按模型自定义价扣费）
### v1.104（2026-10-06）· admin 页面 JS 语法错误修复
- 🐛 **修复 admin 页面 SyntaxError**（`missing ) after argument list`）：文件管理器重命名/删除按钮 onclick 传文件名用引号转义嵌套破裂——全部改用 encodeURIComponent 传参、函数内 decodeURIComponent 还原，彻底告别引号地狱
- 🔧 修复 fmLoad/fmGlob/fmRename/fmDelete 函数闭合结构错乱问题
### v1.103（2026-10-06）· SSH持久化 + 文件管理增强 + Agent进度 + 每日体检
- 🔌 **SSH 配置持久化**：保存的连接写入数据库（ssh_configs 表），重启不丢
- 📁 **文件管理器增强**：新增重命名/删除（带安全护栏，禁删关键目录）
- 💭 **Agent 进度增强**：QQ/微信多步工具执行显示「第 N 步/共 M 步」「第 N 轮并行批处理」，用户看到整体进度不觉得卡
- ⏰ **每日自动体检**：启动自动预置每天 8 点跑 sys_health 的计划任务（幂等，推送 QQ群+微信）
### v1.102（2026-10-06）· 计划任务到期执行真动作
- ⏰ **到期任务动作执行器**（任务引擎真执行）：计划任务 content 支持前缀分派——`cmd:命令`跑终端、`wf:工作流名`触发工作流、`mail:收件人|主题|内容`发邮件、默认纯提醒
- 🚀 定时任务从「只提醒」升级为「真干活」：到点自动执行终端命令/工作流/发邮件，结果随心跳推送
### v1.101.2186-10-06）· Agent 卡顿修复（说执行必返回）
- ⚡ **模型调用总超时**：QQ 120s→45s、微信 30s→40s（callTimeout 兜底）——模型慢/挂起时快速返回「处理超时」提示，不再让用户干等（根治"说在执行但不返回"）
- 🚀 每轮模型调用硬超时，Agent 循环不会无限卡住
### v1.100（2026-10-06）· UI修复 + 终端增强 + 指南同步
- 🐛 **修复「关于我们」被遮挡**：移动端侧边栏最底部「关于我们」被底部导航盖住看不见（能点但看不见）——侧边栏底部留出导航高度
- 🐛 **修复终端「永久」时长bug**：选「永久」被 `parseInt||30` 误存成 30 分钟——改 isNaN 判断
- 📋 **更新日志全量同步**：关于页更新历史每次启动自动补齐，与 README CHANGELOG 全量一致（最新在上）
- 🖥 **终端增强**：文件管理（像文件管理器浏览/预览）+ 共享存储挂载真实目录
### v1.98（2026-10-06）· 待办到点提醒闭环
- ⏰ **待办自动提醒**：todo_add 支持 remind_minutes（多少分钟后提醒），到点自动推送 QQ 群 + 微信（todos 表加 remind_at/remind_sent 列 + 每 5 秒调度器扫到期，防重复推送）
### v1.97（2026-10-06）· 智能路由
- 🧠 **智能路由（RouteLLM 思路落地）**：简单问题（复杂度 0-1）自动走便宜快模型（mini/flash/lite 按延迟排序），复杂任务（复杂度 2+）自动选强模型（pro/max/sonnet/deepseek-r1 按上下文+延迟）；用户点灯/强制池/全局活跃模型仍最高优先
### v1.96（2026-10-06）· 内置聊天页自定义技能自动触发
- 🧠 **后台聊天页技能触发**：skills 表技能命中触发词直接执行（对齐 QQ/微信）——skill 编码走网关技能执行器、沙盒函数名走沙盒、固定回复直接发文本、其他走工作流引擎
### v1.95（2026-10-06）· 工作流模板市场 + 沙盒函数兼容
- 📦 **工作流模板市场**：后台工作流页新增「模板市场」按钮——内置 3 个常用自动化模板（每日网关体检 / 余额+用量报告 / 模型速查）一键创建，触发词即可运行
- 🔧 **沙盒函数兼容**：工作流/技能里的 skill 步骤现在支持沙盒函数名（sys_health/cache_stats/update_logs/todo_list 等）——非纯数字编码自动走沙盒执行，不再执行失败
### v1.94（2026-10-06）· 技能市场 + 自定义技能真执行修复
- 🎯 **技能市场**：后台技能页新增「技能市场」按钮——内置 10 个常用技能包（查状态/查余额/测速排行/活跃模型/全部模型/网关体检/待办列表/更新历史/缓存统计/已学技能）一键安装
- 🐛 **重大修复**：自定义技能命中只发文本不执行（v90 遗留）——QQ/微信两侧按动作类型真执行：技能编码走网关技能执行器、沙盒函数名走沙盒、固定回复直接发文本、其他走工作流引擎
### v1.93（2026-10-06）· 响应缓存后台管理
- ⚡ **缓存管理 UI**：后台设置页新增「启用响应缓存」开关 + 「缓存统计」按钮——实时查看缓存条数/命中次数，可一键清空
- 🔌 新增接口 /api/config/cache-stats、/api/config/cache-clear
### v1.92（2026-10-06）· 网关增强：响应缓存 + 记忆闭环 + 技能自进化
- ⚡ **响应缓存**：相同请求 5 分钟内直接返回——实测首请 10.8s → 命中 0.02s，快 480 倍，省 token 省延迟（response_cache 表 + 网关代理接入 + 沙盒 cache_stats 可查/清）
- 🧠 **记忆闭环**：微信 qtai-sj 模式也自动沉淀长期记忆（对齐 QQ）——跨天记得用户偏好
- 🤖 **技能自进化**：新增 skill_auto_learn 沙盒函数——模型完成可复用任务后主动把步骤沉淀为技能，越用越聪明；SYSTEM_PROMPT 新增「自进化」章节引导
### v1.91.2186-10-06）· QQ 机器人稳定化
- 🐛 **掉线修复**：重连调度不再叠加多个 Timer（onClosed/onFailure 连续触发导致反复连接抖动）——重连前先取消旧 Timer
- 🐛 **重登修复**：换 token 失败不再把旧连接停掉（之前先停旧再换，失败就彻底下线）——先换 token 成功才停旧连接，失败保留在线
- 🔄 **启停按钮动态**：状态表格 + 启用/停用按钮 5 秒整块自动刷新，在线/离线/按钮文字实时变；掉线自动重登监控从 5 分钟提速到 60 秒
### v1.90（2026-10-05）· 技能自动触发 + 图像生成封装
- ⚡ **技能自动触发**：skill_learn 学会的技能 dispatch 自动匹配——用户说触发词（contains/regex/exact）直接执行技能内容，QQ/微信全通道生效
- 🖼 **image_gen 图像生成**：沙盒函数自动扫描已配置 MCP 找图像工具（image/draw/生成图片），找到引导用 mcp_call 调用；找不到提示接入图像模型
- 🎯 技能从「学会」到「自动用」闭环打通
### v1.89（2026-10-05）· 文件操作 + 技能自动提炼（能力补齐二波）
- 📁 **文件操作**：file_read/file_write/file_search——沙盒内读/写/搜文件（管理员），qtai-sj 可「帮我读一下 /tmp/xx.txt / 写个文件 / 看看目录」
- 🧠 **技能自动提炼**：skill_learn——完成复杂任务后把步骤沉淀为可复用技能（触发词→执行步骤），下次用户说触发词直接复用；skill_list 查看已学技能
- 🎯 补齐技能自进化精髓 + file_tools
### v1.88（2026-10-05）· 代码执行 + 记忆搜索 + 待办任务（能力补齐）
- 🖥 **code_run 代码执行**：Python/Shell 沙盒跑代码（10秒超时，输出2000字）——qtai-sj 可直接「帮我算一下/跑个脚本/执行命令」
- 🔍 **memory_search 记忆搜索**：按关键词跨对话检索历史记忆（对齐 session_search）——「我之前说过啥关于 xxx 的」
- ✅ **todo 待办任务**：todo_add/todo_list/todo_done/todo_del——QQ/微信/qtai-sj 都能建待办/查待办/勾完成/删除（todos 表，每用户隔离）
- 🎯 补上参考项目核心能力缺口：代码执行 + 会话搜索 + 待办看板
### v1.87（2026-10-05）· 微信机器人状态显示完善（在线/离线 + 消息动态数）
- 🟢 **微信状态稳定化**：长轮询每轮不再跳"连接中/在线"来回闪——成功后保持 ONLINE 稳定显示；真正断线/报错才变「离线·异常」；启动先显示「连接中」
- 💬 **消息动态数实时涨**：微信每收到一条真实消息 messagesHandled+1（之前只定义没累加）——动态预览/机器人列表的「消息数」真会跳了
- 📡 **动态预览 5 秒自动刷新**（对齐 QQ）：实时动态流（消息/状态/命令）+ 友好状态文字（在线绿/连接中橙/离线·异常红/风控暂停橙）
- 🎨 动态预览 + 机器人列表都套用 wxStatusText（不再显示英文 ONLINE/OFFLINE）
### v1.86（2026-10-05）· 树形对话分支 + 上下文压缩（Context Compact）
- 🌳 **树形对话分支**：chat_messages 加 parent_id 列——聊天界面每条用户消息可 ✏️ 编辑、每条助手消息可 🔄 重新生成（截断其后形成新分叉），重生成走 regenFrom 从基点重建上下文
- 🧹 **上下文压缩 Context Compact**：工具栏「🧹 压缩」一键把该会话更早的消息折叠成摘要、保留最近 12 条原文——长对话省 Token 不丢脉络（/api/conversations/{id}/compact）
- 🎛 新路由：POST /api/conversations/{id}/messages/{mid}/edit（编辑历史消息）+ POST /{id}/compact（压缩）+ /api/chat 支持 regenFrom/parentId
### v1.85（2026-10-05）· 更新历史系统 + 固定间隔循环任务 + 能力全量补齐
- 📋 **更新历史系统**：新增 update_logs 表 + /api/update-logs + 前端「关于」页更新历史卡片 + 沙盒 update_logs 函数——后台/QQ/微信/qtai-sj 全能查「更新了啥」
- 🔁 **固定间隔循环任务**：scheduled_tasks 加 interval_minutes 列；task_create 支持 interval 参数（一次性/cron周期/固定间隔 三选一）；到期自动执行并滚动到下一周期——「每30分钟提醒我喝水」真能循环跑
- 🧠 task_create 知识库更新（三模式说明）
### v1.84（2026-10-05）· cron 周期任务调度引擎
- ⏰ **标准 cron 周期任务**：支持 分 时 日 月 周 表达式（如 0 8 * * * 每天8点、*/30 * * * * 每30分钟、*/5 9-18 * * 1-5 工作日每5分钟）——列表/范围/步进全支持
- 🔁 **到期自动滚动**：cron 任务执行完自动推进到下一匹配时刻，长期任务无人值守持续跑
- 📋 task_list 显示周期表达式 + 下次执行时间
### v1.83（2026-10-04）· 返回内容不截断（完整结果推送）
- 📤 **工具结果不再 take 截断**：微信/QQ 单调用+并行分支的 ✅ 推送去掉 .take(300/500)——完整结果交给 send/smartSend 内置分段（超长自动多条推，不丢内容）
- 📤 **工作流/终端输出也不截断**：工作流执行结果、AI终端、终端命令的 .take(800/700) 全部放开——长输出完整送达
- 🧹 日志保留截断（不影响用户展示）；插件菜单/成员列表等 UI 级限制保留
### v1.82（2026-10-04）· 并行工具执行（并行批处理）
- ⚡ **QQ/微信 Agent 循环并行执行**：模型一次输出多个独立调用 → 线程池并发跑（最多5线程，30s超时）→ 结果按序推送——「查状态顺便看余额再体检」几秒全出，不再一个个串行等
- 🔄 单调用走原路径、多调用自动并行；失败单条报错不拖累整批
### v1.81.2186-10-04）· 融合 Agent 执行纪律（qtai-sj 更聪明）
- 🧠 **Agent 执行纪律升级**：新增铁律14-18——【说了就必须做】每轮要么调工具推进要么交付结果，禁只描述计划；【少问多干，先查再问】有默认解读直接执行，缺信息先用 help()/mcp_list() 查再问；【交付真实成果】禁止编造假数据假输出；【完成前自我验证】正确性/依据/格式自查；【并行批处理】独立查询合并一轮并发调
- 🎯 目标：根治「模型光说不练/假调用/反问过多/只给计划不给结果」
### v1.80（2026-10-04）· 邮件发送真功能 + "（已调用）"假象根除
- 📧 **新增沙盒 mail_send 真实发信**：复用网关 SMTP 通知配置（NotificationManager.sendMail），支持任意收件人——QQ/微信发「给 xx@xx 发邮件」真能发出去，不再假调用
- 🐛 **"（已调用）"假象根除**：QQ cleanFunctionTags 把未解析沙盒标签替换成"（已调用）"占位文字推给用户（v55 遗留）→ 改为直接移除，用户不再看到假调用痕迹
- 🧠 沙盒铁律 13：**找不到工具必须如实说**——没有对应工具时明说「❌ 当前没有这个能力/工具」，禁止编造"已调用/已执行"假装完成
### v1.79（2026-10-04）· MCP Agent 集成增强（终端沙盒隔离 + MCP schema 面板 + 连接状态）
- 🔒 **终端沙盒按用户隔离**：TermSession 新增 ownerUserId——创建/复用带归属，exec/set-ttl/close 全部校验归属（管理员看全部、普通用户只看自己的）
- 📋 **MCP 工具面板增强**：结构化返回（name/description/inputSchema/outputSchema），前端渲染每个工具卡片（入参必填标红 + 返回结构预览），对齐豆包方案 Kai UI
- 🟢 **MCP 连接状态标识**：列表每行「未握手/已连接/连接失败」badge——工具展开/测试后自动更新
- ✅ 豆包方案盘点：MCP 列表/增删改/测试/工具展开、qtai-sj Agent 大脑、故障转移、会话隔离、内置聊天、管理员看全部会话均已实现——本版补齐剩余 3 项差距
### v1.78（2026-10-04）· 微信最终回复去重（结果已推送不重复）
- 🔁 **微信最终回复收敛**：工具结果已实时推送（💭→✅）后，最终回复不再返回模型复述结果的总结——改为让模型生成一句简短收尾/AI意见（失败用兜底「✅ 已完成，结果已实时推送」），对齐 QQ v60 收敛逻辑
- 🐛 修复 v77 假调用修复后的副作用：推完结果又重复推一遍
### v1.77（2026-10-04）· 微信假调用修复 + 个人中心模型扣费记录
- 🐛 **微信假调用修复**：模型输出「正在调用 xxx()」等自然语言描述时也能被识别为真执行（parseCalls 新增格式9 + KNOWN_FNS 校验）；Agent 循环无调用时自动引导模型输出真标签（最多2次）——不再「只见思考不见干活」
- 💰 **个人中心模型扣费记录**：新增卡片显示模型扣费明细（模型/扣费/Token/时间），支持单条删除、清空全部、按模型清理（复用 /api/usage/recent + clear + delete + clear-model）
### v1.76（2026-10-04）· 心跳高级配置 + 计划任务 + 远程启停 + 微信提醒/记忆全打通
- ⚙️ **心跳高级配置**（网关设置页 UI）：间隔可配（默认 60 分钟）、活跃时段（默认 5:00-23:00，非活跃跳过自检）、心跳提示词可配——无用户输入时检查记忆+任务
- ⏰ **计划任务**：新增 scheduled_tasks 表 + 沙盒 task_create/task_list/task_cancel——AI 可安排未来执行任务/提醒，心跳扫描到期推送到 QQ+微信双渠道
- 🎛 **机器人远程启停**：沙盒新增 weixin_bots_list/weixin_bot_start/weixin_bot_stop/qq_bot_start/qq_bot_stop——管理员可在 QQ/微信直接启停机器人
- 🧠 **微信长期记忆**：绑定账号后对话存储大脑记忆 + 每条消息注入上下文（对齐 QQ；memory_enabled 开关控制）
- 🔔 **微信提醒**：复用 scheduled_tasks——「提醒我 10分钟后 喝水/查看提醒/取消提醒」微信可用
- 🎚 设置页新增记忆系统/计划任务开关（memory_enabled / scheduled_tasks_enabled）
### v1.75（2026-10-04）· qtai-sj 真人化增强（自主找工具 + 微信停止信号 + 管理员功能打通）
- 🧠 **qtai-sj 像真人一样干活**：系统提示词新增铁律 10-12——先想清楚要什么→自主挑工具→说「💭 我在帮你xxx」→调工具→拿结果→大白话总结；自主找工具不等用户点名（找不到就 help()/mcp_list() 找）；自由停止（停止/停/中断/不干了/算了 立即停）
- ✋ **微信停止信号**：微信对齐 QQ——用户发「停止」立即打断 Agent 循环（stopSignals 每用户隔离，大模型自由调度感知）
- 👑 **微信管理员功能打通**：管理 状态/体检/机器人/模型/余额 全部真执行（走 SkillExecutor + sys_health）
- 🔗 双渠道声明：qtai-sj 提示词统一为「QQ与微信双渠道」，微信/QQ 共用同一套沙盒调度
### v1.74（2026-10-03）· 微信多轮上下文 + qtai-sj 完整 Agent 循环 + 思考推送
- 💬 **微信多轮上下文**：WeixinBotManager 新增每用户 history（openid 隔离，保留 20 条注入 messages）——微信不再「失忆」
- 🔄 **完整 Agent 循环（最多5轮）**：思考推送「💭 我在帮你处理，正在调用 fn(args)…」→ 真执行 → 「✅ fn：结果」→ 结果回填再调模型继续决策
- 🧠 思考消息写 weixin_logs type=think 并实时推送（AI 自己讲在干嘛、调了什么工具）
- 🐛 修复 WeixinBotManager JSON 链右括号 bug（JSONArray 包 4 个 put 需 3 个右括号）
### v1.73（2026-10-03）· 微信功能对齐 QQ（技能/游戏/插件/工作流全打通）
- 🔀 **QQ功能融合微信**：微信通道复用 QQ 技能匹配/文字游戏/插件分发/工作流——「查状态/查余额/排行榜」「猜数字/成语接龙/骰子/抽卡」「菜单/插件命令」「执行工作流 xx」微信里全部可用
- 🧩 QqBotManager 新增 public 复用方法：matchGatewaySkillPublic / handleGamePublic / matchPluginPublic
- ⚙️ 工作流按名称触发（微信发「执行工作流 名称」）
### v1.72（2026-10-03）· 智能工具真融合 + 微信动态预览 + 日志管理
- 🔀 **智能工具真融合**：状态一览加载真实数据（QQ/微信在线数·消息数·插件·工作流·游戏·提醒），不再是空壳快捷方式
- 📊 **微信动态预览**：微信页新增「动态预览」tab（对齐QQ动态概览：在线数/消息数/机器人状态）
- 🗑 **微信日志管理**：日志单条删除 + 清空全部（/api/weixin/logs/{id} DELETE + /api/weixin/logs/clear）
- 🧬 **人格回显修复**：微信 bots 列表接口补 systemPrompt 字段（编辑弹窗人设不再空白/保存不丢）
### v1.71.2186-10-03）· 大消息分段推送 + 人设生效 + 智能工具中心
- 📨 **大消息不截断**：QQ/微信 大消息自动分段推送（超 1800 字符按行切多条，模型列表/长回复全部送达不丢）
- 🧬 **系统人设生效**：微信/QQ 用户设置的人设始终注入（qtai-sj 时追加到沙盒提示词后，不被覆盖）
- 🧰 **智能工具中心**：侧边栏新增「智能工具」汇总页——QQ/微信机器人/技能/MCP/工作流/终端/聊天/记忆 卡片入口 + 通道状态一览
- 📄 **关于页修复**：loaders.about 渲染版本信息页（不再空白/被挡）
### v1.70（2026-10-03）· 微信编辑保存修复（token 不覆盖 + 真实id启动）
- 🔧 后端保存：botToken 空且已存在 → 保留原 token（修复编辑保存后机器人死）
- 🚀 保存/扫码后取真实 id 再 startBot（修复一直显示停止）
### v1.69（2026-10-03）· 微信 ilink 通道（微信扫码登录 + 微信管理网关）
- 📱 **微信通道上线**：新增 `weixin/` 包（对齐 QQ 结构）——微信个人号通过腾讯官方 ilink Bot API 接入，扫码登录后可直接在微信里管理网关
- 🔐 **协议实测**：基于官方 ilink Bot API v2.4.9 协议——get_bot_qrcode 扫码 / getupdates 长轮询收消息(35s) / sendmessage 发消息 / 游标续传 / ret=-14 风控暂停1h
- 🛡 **管理能力**：微信里发「绑定账号 用户名 密码」或「绑定码 xxx」绑定网关账号；管理员可查状态/余额/体检/管理指令（非管理员拦截）
- 🗄 **存储**：新增 weixin_bots / weixin_user_bindings / weixin_logs 三表；后台管理 API（/api/weixin/*）+ 启动自动拉起
- ⚠️ 个人微信自动化有风控/封号风险（官方通道风险最低），接口为腾讯灰度能力可能变更
### v1.68（2026-10-03）· 终端危险命令加固（防删容器/镜像/数据）
- 🛡 **危险命令黑名单加固**：TerminalManager + SandboxEngine 同步新增 docker 全家桶拦截（docker rm/rmi/volume/network/compose down/stop/kill/prune/restart）+ 高危系统操作（systemctl stop、kill -9 1、umount、mv /、cp -r / /、crontab -r、userdel、find / -delete、fork炸弹等）
- 🚨 **事故复盘**：线上容器被删根因——旧黑名单只拦 rm -rf / 等，未拦 docker 命令；已用现有镜像+数据恢复线上（数据库 gateway.db 完好）
- ✅ 恢复流程：docker compose up -d（用现有镜像秒级恢复）→ --build 重建应用新 jar
### v1.67（2026-10-02）· 全功能在线体检 sys_health
- 🏥 **全功能体检**：沙盒新增 sys_health() 一键体检——网关/模型/服务商/心跳/QQ机器人/终端/工作流/MCP/磁盘/内存 全部在线状态汇总
- 🤖 **SYSTEM_PROMPT 铁律9**：用户问「体检/检查全部功能/在线状态/功能是否正常」→ qtai-sj 自动调 sys_health 并汇报异常项修复建议
- 📊 普通用户可查（只读），管理员/绑定账号权限全兼容
### v1.66（2026-10-02）· QQ机器人启停/重连状态日志可见化
- 📡 **状态写日志**：QQ机器人 连接中/登录成功/离线重连(动态退避秒数)/连接异常/已停止 全部写入 qq_logs（type=bot_status），后台「运行日志」实时可见
- ⏹ **停止彻底**：stopBot 记状态离线 + 写「已停止」日志；QqGatewayClient.stop 已确认置 stopped + 清 heartbeat/reconnect timer + 关 ws（不再幽灵重连）
- 🔄 **重连动态秒数可见**：重连时日志显示「📡 已离线，Xs 后重连（动态退避重连中）」——指数退避 2s→60s 过程看得见
### v1.65（2026-10-02）· 异步终端长任务 + 自主式轮询等待
- ⏱ **异步终端任务**：TerminalManager 新增 startAsync/asyncStatus——长命令（后台/循环/下载/编译/大输出）后台线程跑，不再 10 秒超时中断（cat os-release 等大输出不再被杀）
- 🔄 **terminal_status 轮询**：沙盒新增 terminal_status(id=task-xxx) 查询任务状态/结果；SYSTEM_PROMPT 铁律8 教大模型——长任务启动后继续轮询 terminal_status 直到「✅ 任务完成」，像自主 Agent 一样等任务跑完再向用户总结（所有工具都支持）
### v1.64（2026-10-02）· QQ令牌缓存防掉线 + 停止指令 + 并发确认
- 🔑 **令牌缓存防掉线**：AccessToken 7200s 有效期带缓存（提前5分钟自动刷新），换 token 失败/网络异常时降级用旧 token——过夜不再因每次现取失败而掉线
- 🛑 **停止指令**：发「停止/停一下/中断/不干了/算了」→ 立即断开当前 Agent 思考与执行（stopSignals 信号，大模型自由调度感知停止，非硬编码死指令）
- 👥 **多用户并发**：确认每用户独立 Mutex（key=群:成员），A/B/C 同时发消息各自独立回复不串台
### v1.63（2026-10-02）· MCP工具调用 + 工作流沙盒 + 侧边栏滑动修复
- 🔧 **MCP 工具必须调用**：SYSTEM_PROMPT 新增铁律——用户配置的 MCP 工具（防红制作/域名查询/天气等）是合法业务能力，用户要求使用时必须输出 mcp_call 真调用，禁止以「无法帮助/违反法规」拒绝
- ⚙️ **工作流沙盒**：新增 workflow_run（按名称执行）/ workflow_list（查看列表），qtai-sj 能自主触发工作流
- 📜 **侧边栏滑动修复**：sidebar 改 flex 布局 + nav 独立滚动区（移动端菜单多时上下滑动生效）
### v1.62（2026-10-02）· 终端创建/列表 + 禁止假调用 + 失败重试
- 🖥 **终端创建/列表**：沙盒新增 terminal_create（创建临时终端，如「终端1」）/ terminal_list（查看终端列表）——qtai-sj 现在能真创建终端、真跑命令
- 🚫 **禁止假调用**：SYSTEM_PROMPT 强约束「绝对禁止输出（已调用）空壳文字」——用户查排行/终端时模型必须输出 [[沙盒:函数()]] 真执行，不再文字假装已调用
- 🔄 **失败重试**：大模型调用失败（HTTP/异常）自动重试2次，不再动不动「处理失败」
### v1.61.2186-10-02）· 沙盒扣款功能 + 充值权限修正
- 💰 **扣款功能**：新增沙盒 user_deduct 函数 + 技能 900021（扣款 用户名 金额），管理员可给任意网关用户扣款（余额可扣成负数标记欠费），记 balance_log 流水
- 🔧 充值（user_recharge）已确认绑定 admin/agent 账号可正常调用（沙盒 isAdmin 透传绑定账号角色），普通 user 身份调用会被权限拦截
- 📊 扣款/充值都在余额账单流水可见（admin_deduct / recharge 类型）

### v1.60（2026-10-02）· 最终回复不重复已推送结果（收敛优化）
- 🎯 **结果不重复**：qtai-sj 过程推送（💭调用→✅结果）已把真实结果实时展示给用户，最终 @ 回复不再拼回已推送的结果——只保留模型简短收尾/AI 意见（像自主 Agent 一样跑完就结束，不重复）
- 🔧 模型无收尾兜底时只回「✅ 已完成以上任务，结果已实时推送」，不再拼接 results
### v1.59（2026-10-02）· 全功能 qtai-sj 自由调度（自主式找工具）
- 🤖 **全功能自由调度**：选中 qtai-sj 模型时，QQ 机器人不再被技能/游戏/工作流/AI终端等硬编码分支拦截——用户说任何话都由大模型自己理解意图、自主选工具执行（自主式）
- 🛠 **terminal_run 增强**：沙盒终端支持中文自然语言直接转命令（`扫一下 xxx`、`看磁盘`→自动 getent/dig/df），管理员高危命令不再二次确认拦截直接执行
- ⚙️ 技能/游戏/工作流/终端关键词分支保留给非 qtai-sj 模型，两套调度并行互不干扰
### v1.58（2026-10-02）· 终端思考中占被动回复名额静默修复 + AI 自主工具链增强
- 🐛 **思考中静默修复**：AI终端分支「🤖 AI 思考中」裸 send 占用唯一次被动回复(msg_id)名额，导致后面结果推送全部静默——改为 smartSend：思考中/结果走主动消息，最终汇总才被动回复
- ⏱ AiTermHelper 大模型超时 60s→20s（防卡住无下文）
- 🌐 关键词兜底增强：任意域名提取（luolitu.vip/jili5.cn），命中 跑一下/查/看看/扫/IP/域名/解析 都出 getent/dig/nslookup 解析命令

### v1.57（2026-10-02）· 终端关键词扩展 + 正在思考展示 + 静默兜底
- 🔑 QQ 终端分支识别扩展：用终端/终端跑/终端执行/帮我终端/跑终端/终端命令 均触发 AI 终端（不再只认「AI终端」前缀）
- 🤔 大模型对话前推「正在思考…」过程提示；模型无回复时兜底提示「处理失败」绝不静默
- 🛡 AiTermHelper 关键词兜底命令（扫IP/磁盘/内存/端口/nginx/进程），大模型失败时返回兜底命令而非空串

### v1.56（2026-10-02）· 智能识别 YAML 函数调用 + 过滤误匹配 + 执行后收敛
- 🧠 **YAML 风格识别**：`function_name: gateway_status` 纯文本格式正确识别函数名（不再误配成 params 调用）
- 🚫 **过滤无意义调用**：`params`/`parameters`/`arguments`/`name` 等字段名不再当函数执行
- 🎯 **智能收敛**：函数执行成功且拿到完整结果后直接收尾，不再反复调模型补话（像自主 Agent 一样跑完就结束）

### v1.55（2026-10-02）· 修复 XML 函数调用标签泄漏（畸形格式/JSON 不再发给用户）
- 🐛 **XML 标签泄漏修复**：qtai-sj 返回畸形调用格式（全角`＜｜invoke｜＞`、JSON 内嵌 `{"name":...}`）时不再原样发给用户——解析器兼容全角/竖线归一 + JSON 格式提取，返回前必清洗函数标签
- 🔧 parseCalls 增强：格式 7 JSON 内嵌调用；预处理全角尖括号/竖线；返回路径统一 cleanFunctionTags（防泄漏）
- 🧪 截图样例（`<｜invoke name="help">`、`<dots_function_call>:{"name":"account_info"...}`）可正确解析/清洗

### v1.54（2026-10-01）· 余额查询自动用绑定账号 + Agent 过程推送精简
- 💰 **余额查询优化**：`user_balance` 无参时自动用绑定账号查自己余额（不再报「用户 不存在」），查余额一步到位
- ✨ **Agent 过程推送精简**：「💭 正在调用 xxx() …」→ 执行完推「✅ xxx：结果」，不再重复「执行完成」；最终回复才算结束——像真实思考跑代码

### v1.53（2026-10-01）· 绑定后技能查询权限修复（查余额/用量/分销用绑定账号身份）
- 🔧 **绑定后权限修复**：网关技能执行处（查状态/余额/用量/分销/充值）从固定全局 userId 改为绑定账号 userId——绑定成功后「查余额」「查用量」等拿到绑定账号真实数据
- 🐛 修复 QQ 插件技能、内置网关技能执行的 userId 透传（runSkillCode + matchGatewaySkill 都传绑定账号）
- 👤 绑定账号（qitong）现在能查自己账号下的全部信息

### v1.52（2026-10-01）· QQ 绑定码登录（群里登录，无需私聊/加好友）
- 🎟 **绑定码登录**：网页后台→个人中心→「QQ 绑定码」生成 6 位一次性码（5 分钟有效）→ QQ 群里发「绑定码 123456」→ 自动绑定当前账号（无需私聊、无需加好友）
- 🔐 **安全**：绑定码一次性使用、5 分钟过期、绑定后自动用账号权限查全部功能
- 🔄 与私聊「绑定账号 用户名 密码」两种方式并存

### v1.51.2186-10-01）· 绑定流程修复（分步引导 + 提示语清晰）
- 🔐 **分步绑定引导**：发「绑定账号」→ 机器人逐步引导输入用户名 → 密码 → 完成绑定；支持「取消」中断；一次发「绑定账号 用户名 密码」直接绑定
- 💬 **提示语修复**：参数不足不再说「请私聊发送」（易误解），改为「请发送账号用户名 / 请发送账号密码」分步引导
- 👤 绑定后自动用绑定账号权限查询全部功能（余额/用量/分销/模型）

### v1.50（2026-10-01）· QQ 远程登录绑定网关账号（私发账号密码即绑定，不退出一直有效）
- 🔐 **QQ 远程登录绑定**：QQ 用户私聊发「绑定账号 用户名 密码」→ BCrypt 验证 → 绑定网关账号，自动获得该账号权限并同步管理级（管理员/代理）
- 👤 **我的账号**：发「我的账号」查绑定账号（角色/余额/累计充值/绑定模型）；「退出账号/解绑」解除绑定
- 🤖 **沙盒账号函数**：qtai-sj 新增 `account_info`/`account_bind`/`account_unbind`，绑定后沙盒调用自动用绑定账号 userId（权限/余额/用量对齐该账号）
- 💾 `qq_user_bindings` 加 `bound_user_id` 列（迁移自动），绑定持久化不退出一直有效

### v1.49（2026-10-01）· 心跳可控（设置页+沙盒）+ XML 函数调用解析修复
- 🔔 **心跳设置与控制**：网关设置页新增「启用自主心跳」开关 + 间隔分钟配置（保存生效）；沙盒新增 `heartbeat_status`/`heartbeat_start`/`heartbeat_stop`/`heartbeat_check` —— qtai-sj / QQ 机器人可直接控制心跳
- 🐛 **XML 函数调用解析修复**：兼容 `<dots_function_call><parameter name="query">值</parameter>` 格式（外层无 name 时从参数名推断函数：query→web_search）；清洗函数同时清掉 parameter/param 标签，不再把原始 XML 发给用户

### v1.48（2026-10-01）· MCP 工具展开 + 内置聊天沙盒 + 技能启停管理
- 🔍 **MCP 工具展开**：MCP 列表每行新增「🔍工具」按钮，点击展开握手后该服务器可调用的全部工具清单（后端 /api/mcp/{id}/tools 调 tools/list）——对齐 Kai 展开所有工具
- 🤖 **内置聊天沙盒**：内置聊天选 qtai-sj 也走沙盒（不配 QQ 机器人也能调用全部网关功能）——AdminApi.chat 解析函数调用并执行，结果追加回复 + 记日志
- ⚙️ **技能启停管理**：技能列表新增「启用/停用」切换按钮；后端 saveSkill 支持只传 id+enabled 部分更新（保留原字段）

### v1.47（2026-10-01）· 对齐 Kai 9000 全部能力（MCP 真调用 + 自主心跳 + 联网搜索 + 记忆提升）
- 🔌 **MCP 服务器真调用**：新增 `sandbox/McpClient.kt`（Streamable HTTP JSON-RPC），沙盒函数 `mcp_list`（列出服务器+工具）、`mcp_call`（调用工具）——对齐 Kai 的 MCP server 支持
- 🔔 **自主心跳 Heartbeat**：新增 `sandbox/HeartbeatEngine.kt`，每 30 分钟后台自检（网关状态/活跃模型/磁盘压力/高价值记忆），发现问题推送到 QQ 群，没问题保持沉默——对齐 Kai 的 Autonomous heartbeat
- 🌐 **联网搜索**：沙盒函数 `web_search(query=关键词)`（DuckDuckGo 免费接口），qtai-sj 可自主搜索——对齐 Kai 的 Web search
- 🧠 **记忆提升机制**：记忆命中 5 次自动提升进系统提示词（`getQqBrainPromoted` + access_count 累计），重要信息永久记住——对齐 Kai 的 Memory promote
- 🖥 终端真执行保留 + 操作日志完整

### v1.46（2026-10-01）· qtai-sj 升级自主式 Agent（自主循环 + 过程推送 + 终端真执行 + 全日志）
- 🤖 **Agent 自主循环**：qtai-sj 自己规划 → 自己执行 → 结果回填 → 继续下一步，最多 8 轮循环直到任务完成（自主式多步任务自动完成）
- 📤 **过程实时推送**：每步执行前推「💭 qtai-sj 正在执行：函数()」，执行完推「✅ 函数执行完成：结果」——用户实时看到 AI 在干活，不再干等
- 🖥 **终端真执行**：`terminal_run` 从拦截提示改为真调 TerminalManager.runOnce 执行命令（危险命令拦截 + 10 秒超时 + 输出截断），输出真实回传
- 📋 **操作全日志**：每次工具调用记入 qq_logs（sandbox 类型：函数名+参数+结果+耗时），后台可查
- 🔄 权限调整：终端命令降为 modify（管理员直接执行），删除类才是 high 需确认

### v1.45（2026-10-01）· qtai-sj 沙盒调度全网关能力（对标豆包文档）
- 🧠 **qtai-sj 沙盒调度引擎**（新增 `sandbox/SandboxEngine.kt`，复用 SkillExecutor 不重写业务）：QQ 机器人选中 qtai-sj 模型自动启用沙盒调度，注入专属系统提示词 + 网关能力知识库（18 个函数，含权限/风险等级）
- 🤖 **自主规划多步骤任务**：qtai-sj 输出 `[[沙盒:函数名(参数)]]` 调用指令 → 沙盒引擎解析 → 底层权限校验（管理员/普通用户）→ 风险分级（read/modify/high）→ 执行网关真实接口 → 结果回填继续推理
- 🛡 **安全防护**：双层权限校验（模型 Prompt 仅引导，沙盒底层独立校验 QQ 身份）、高危操作（终端/删除）拦截需确认、每次沙盒调用记入审计日志
- 🔄 **模型切换降级**：机器人切非 qtai-sj 模型自动关闭沙盒，恢复普通对话
- 📚 能力覆盖：模型测速/列表/启停、服务商、网关状态、测速排行、流量、Token、用户余额/充值、QQ 机器人/群配置、积分排行

### v1.44（2026-09-30）· 网友更新检查 + 原版指南融合（对照备份法/双轨Git/工具编辑优先）
- 🔍 **网友 zip 检查**：解压对比 qitong-ai-gateway-v2.5-think-code.zip（v1.25），逐文件 diff——网友版无我们缺的新功能（我们 v43 已含 QQ 全套/插件/卡片/Workflow），确认无需合并
- 📚 **DEV_GUIDE.md 融合原版 v18 指南**：吸收「对照备份法」（备份文件做编译参照，防花括号错乱）、「编译报错先恢复 .bak 禁 git checkout」、「改代码优先工具编辑」、「合并外部代码先对比再合」5 条铁律

### v1.43（2026-09-30）· 插件管理增强（启停/配置/文件编辑）+ QQ卡片/文本模式 + 群内改群备注
- 🧩 **插件管理增强**：后台插件列表新增「启用/停用」切换、「⚙️配置」（改标题/描述/版本/菜单指令）、「📁文件」（列出游戏脚本，点开直接在线编辑保存，改动即时生效）
- 🎴 **QQ 卡片/文本模式**：群里发「切换卡片」→ AI/插件回复用 markdown 卡片（msg_type:2）；发「切换文本」→ 回普通文本；按群独立记忆
- 🏷 **群里改当前群备注**：管理员(3+)群内发「修改群备注 新群名」直接改当前群备注
- 🔌 插件启停即时生效：停用后 QQ 里不再匹配该插件命令

### v1.42（2026-09-30）· QQ 插件包上传系统 + 群聊天记录独立管理 + 用户记忆单条管理
- 📦 **QQ 插件包上传系统**：后台 QQ管理→「📦插件包」tab 上传压缩包(zip)，填写插件名/描述/版本/菜单说明，一键安装
- 🎮 **插件分发器**：QQ 群发「菜单」列出已装插件菜单；发插件命令（如"抽奖/打怪"）自动匹配插件目录脚本随机回复（支持 UTF-8/GBK 双编码 + $变量$ 替换）
- 🗂 **群聊天记录独立管理**：运行日志页可按群清理该群聊天记录（接口 /api/qq/logs/clear-group），群记录单独记录
- 🧠 **用户记忆单条管理**：查看用户记忆明细、单条删除、清空（QQ 用户列表🧠记忆按钮扩展）
- 🎮 **内置游戏编译为綦桐独有插件**：百度网盘小游戏目录（84 个游戏脚本）可直接打包上传成为插件

### v1.41.2186-09-30）· 全量备份 + 记忆独立页 + 记忆默认启用
- 💾 **全量备份**：管理员导出包含 QQ机器人/群配置/用户/系统配置/API密钥（原只有服务商/模型/人格/记忆），导入自动恢复
- 🧠 **记忆独立页**：侧边栏新增「记忆」入口——大脑记忆列表（添加/删除/清空）+ 记忆配置（启用/模型独立/保存模式/沟通风格）
- ⚡ **记忆默认启用**：修复"记忆没启用"根因——未建人格的用户记忆不注入；现在默认开启，未建人格也注入，qtai-sj 同样有记忆
- 🤖 **记忆自动保存**：每次 AI 对话自动存一条短期记忆（供后续对话参考）
- 📚 **QQ 长期记忆专页**：QQ用户列表加「🧠记忆」按钮，查看/清空该用户长期记忆
- 👥 **群成员管理**：管理级(3+)用户在群内发「群成员/成员列表」查群成员 openid；发「踢 用户openid」踢出群成员（机器人需群主/管理员）
- 🔒 双重权限校验：用户需管理级 3+ 且群配置开启「群员管理」开关
- 🎓 依据 QQ 官方文档 api-v2 补全群聊管理能力

### v1.39（2026-09-30）· QQ群隔离回退 + 群配置完善（欢迎语/群名/群提示词）
- 🔄 **群隔离回退**：QQ 用户恢复全局唯一（同一 openid 群/私聊共享记录），不再按群复合记录，功能更简单稳定
- ✏️ **群配置完善**：欢迎语=欢迎语（新群自动发）、群名称/备注可正常修改保存
- 💬 **群专属提示词**：每个群可单独设置 System Prompt（覆盖机器人默认人设，群内 AI 回复用它），优先级：群提示词 > 用户人设 > 机器人默认
- 🐛 修复群隔离遗留的接口/方法冲突

### v1.38（2026-09-30）· QQ机器人群内回复修复 + 备注修改
- 🐛 **群内不回复修复**：v34 群隔离后，群内消息查用户用旧方法（不带群号）导致权限/AI开关判定错乱，改为 `getQqUserByGroup(openid, 群)` 按群取用户（私聊群为空），群内 AI 对话恢复正常
- ✏️ **备注修改**：群/私聊发「改我名字 新备注」修改自己的备注（按群生效、后台 QQ 用户管理可见）
- 👥 **管理员帮改**：管理级(3+)用户发「改备注 用户openid 新备注」可直接帮别人改
- 📝 群成员昵称自动记录（消息触达时登记 qq_nick）

### v1.37（2026-09-30）· 聊天思考修复 + 操作日志全记录
- 🐛 **聊天"思考中 null"修复**：API 返回 data=null 时不再崩溃（前端判空显示"请求失败"），思考过程完整展示不丢失
- 🧠 **思考链抓取增强**：兼容 reasoning_content / reasoning / think / thinking 四种字段名，更多模型的思考过程能显示
- 📝 **操作日志全记录**：AI 对话（模型/提问/回复）、模型切换全部记入操作日志，管理员可查全部、普通用户看自己的
- 🔀 模型切换（active-model）操作记日志

### v1.36（2026-09-30）· QQ群管配置按钮修复 + 积分按群独立
- 🐛 **群管配置按钮修复**：群列表「配置」按钮原来传 JSON 对象（裸引号 bug 导致点击没反应），改为传 openid + 函数内重新拉取，弹窗正常弹出
- 💰 **积分按群独立**：同一 QQ 在不同群积分隔离（qq_points 加 group_openid 复合主键），群内签到记入本群、私聊记入独立空间；积分排行/调整按群过滤
- 📊 积分排行接口支持按群查询（?group=群openid），管理员调整积分可指定群

### v1.35（2026-09-30）· QQ插件指令七种动作强化
- 🧩 **插件动作扩展**：新增 🖥终端命令 / ⚙️网关技能 / ⚡工作流 / 🎨AI画图 四种动作（原 3 种 → 7 种）
- 💬 回复固定文案 · 🌐 HTTP 接口 · 🤖 AI 角色扮演（原有）
- 🖥 终端命令：内容=Linux 命令，触发即执行返回输出（需用户管理级3+权限）
- ⚙️ 网关技能：内容=技能编码（600001查状态/600002测速排行等）
- ⚡ 工作流：内容=工作流名称，触发执行整条工作流
- 🎨 AI 画图：内容=提示词前缀，调网关 /v1/images/generations 生成
- 📖 插件开发说明更新为七种动作 + 表单动作下拉新增选项 + 内容提示联动

### v1.34（2026-09-30）· QQ群/人隔离管理 + 群管权限开关 + 插件强化
- 👥 **QQ 群/人独立管理**：群可单独删除（连带群内用户/自动化）；用户可单独删除；群名/QQ号展示
- 🔒 **群隔离**：同一 QQ 在不同群独立登记、独立权限、互不干扰（好友私聊=独立空间）
- 🛠 **群管权限开关**：每个群可单独开/关「全员禁言 / 群员管理 / 管理操作」权限，机器人群管指令按群生效
- 🤖 **群管功能**：全群禁言/解除（机器人需群管理员），按群配置控制
- 🧩 **插件强化**：指令插件支持更多动作类型（HTTP/终端/技能/工作流扩展）
- 🐛 **避险学习**：依据原版指南加强 JS 括号平衡检查，防白屏

### v1.33（2026-09-29）· QQ机器人掉线自动重登 + 余额账单流水 + 聊天富渲染
- 🤖 **QQ 机器人掉线自动重登**：重连时用 AppID+AppSecret 重新换 AccessToken（不再用过期 token 导致永远连不上）+ 每 5 分钟监控掉线自动重启
- 💰 **余额账单流水**：充值/扣费/返佣/管理员扣款全部记入 balance_log，个人中心新增「余额账单」卡片可查（有充值就有扣费，明明白白）
- 💬 **聊天富渲染升级**：代码块代码壳（复制/下载按钮）+ think 标签剥离 + 加粗 + 图片圆角
- 🧠 **深度思考开关**：聊天顶部工具栏新增「🧠 深度思考」按钮，开启后请求带 thinking 参数（思考型模型生效）

### v1.32（2026-09-29）· 修复连续对话消息覆盖 bug
- 🐛 **修复连续发送覆盖上一条**：原代码每条消息助手占位都用固定 `id="assistantCol"`，`getElementById` 永远返回第一条，导致新回复写进上一条容器、把上一条替换掉。改为 `createElement` + `querySelector` 局部引用，每条消息独立容器，连续对话不再覆盖
- 🐛 **同步修复**：`waitBubble` 固定 id 同样问题，改为 `.chat-wait-bubble` class 局部查找

### v1.31（2026-09-29）· 聊天思考链展示 + 代码块渲染 + 附件上传（合并远程4提交）
- 🧠 **思考链展示**：AI 回复带思考过程（reasoning）时逐步展示，先思考后回答
- 💻 **代码块渲染**：消息内代码块高亮 + 复制按钮
- 📎 **图片/文件上传附件**：聊天支持发送图片/文件附件
- 📱 **移动端聊天高度修复**：撑满到底部导航，消除底部空白

### v1.30（2026-09-29）· 聊天会话列表抽屉式悬浮（合并远程提交）
- 💬 **会话列表改为抽屉式悬浮**：默认收起、☰ 汉堡按钮常驻顶部、点击展开遮罩侧栏、选中会话后自动收起
- 🖥️ **聊天体验优化**：消息区全宽，会话列表不再占固定宽度，手机/桌面统一交互

### v1.29（2026-09-29）· 聊天全屏沉浸式重做 + 设置页清理 + 记忆修复
- 💬 **内置聊天全屏沉浸式重做**（参考全屏聊天应用：左侧会话列表+右侧消息区）：撑满视口、卡片圆角+阴影、会话项带头像（首字母圆形）、消息气泡 14px 圆角、输入框胶囊固定底部、顶部工具栏显示当前会话标题+模型下拉+删除按钮
- 📱 **移动端适配**：会话列表窄栏、消息区更大、气泡 82% 宽度、输入框始终贴底不滑走
- 🧹 **设置页清理**：删除重复的「分销中心/邀请」卡片（邀请只留个人中心）与「自定义技能」卡片（技能已有独立管理页），清理对应死代码（addSkill/delSkill/importSkillFromGit 等）
- 🧠 **记忆修复**：确认大脑记忆/记忆配置/大脑绑定/记忆增删清空等全部正常，按用户独立存储
- 🐛 **修复**：AdminJs3 设置页残留加载逻辑（distCard/skillCard）已彻底移除

### v1.28（2026-09-29）· QQ开放平台机器人 + 签到积分 + 长期记忆 + 管理员便捷操作（合并远程8提交）
- 🤖 **接入 QQ 开放平台官方机器人**（多号管理 + 大模型回复 + 后台管理页）：后台新增「QQ管理」页，支持添加/编辑/启停/重启/删除多个机器人，群配置管理、动态概览面板、全量日志
- 🧩 **指令式增强**：插件指令引擎（自定义指令/回复）、独立用户隔离、全量日志、动态概览面板
- ✍️ **签到积分系统**：群内签到赚积分 + 积分排行 + 管理员调整积分（QQ侧）
- 🔇 **群全员禁言**：QQ 群一键全员禁言（QQ侧）
- 🧠 **长期大脑记忆**：QQ 用户长期记忆（跨会话记住用户偏好/上下文）+ 记忆自动过期
- ⚡ **模型页单行测速**：每个模型行内直接测速 + 动态被测高亮 + 群欢迎自动下发
- 👤 **管理员直接添加用户**：用户管理页新增「添加用户」按钮，管理员可直接创建账号（无需注册）
- 💬 **聊天新聊天按钮**：内置聊天页新增「新聊天」按钮，一键开新会话
- 🏠 **首页故障池常驻 + 真实余额**：故障池状态常驻展示（不再需要手动刷新）+ 首页显示真实余额
- 🐛 **修复**：QQ概览页补回「添加机器人」按钮及编辑/启停/重连/删除操作；强制故障池灯跟随实际命中模型

### v1.25（2026-09-28）· 统计用量清理/删除/按模型管理 + 首页域名显示 + 反代理文档
- 🗑️ **统计用量页新增「清理/删除/按模型管理」**（每个用户独立管理）：
  - **清理全部用量**：普通用户只清自己的，管理员清全部（POST /api/usage/clear）
  - **单条删除**：传输明细每行红色「删除」按钮，普通用户只能删自己的（越权返回 403「只能删自己的记录」）
  - **按模型清理**：下拉选择模型一键清空该模型用量（POST /api/usage/clear-model，返回删除条数）
- 🎨 **UI 搭配玻璃拟态控制台风**：顶部 action-bar 操作栏（红色清理按钮 + 幽灵按钮下拉），右侧提示「仅清理当前登录用户自己的数据」，不破坏原布局
- 🌐 **首页网关地址三地址显示**：本地地址 / 服务器 IP 地址 / **当前访问域名地址**（自动匹配反代域名，如 https://ai.jili5.cn/v1，无域名则不显示域名行）
- 📖 **README 新增《域名反向代理 Nginx 配置教程》**：宝塔/通用 nginx 配置，/v1 → 18889、/ → 18080，`proxy_buffering off` 保流式 SSE、`X-Forwarded-For` 保限流/日志识别真实 IP、HTTPS 建议
- 🐛 **修复 gradle 缓存导致前端改动未进 jar**：`--rerun-tasks` 强制重编译，确保 AdminJs 改动打包生效

### v1.22-glass（2026-09-27）· 合并群友玻璃拟态UI v2.0.2
- 🎨 **控制台风 UI**：中性灰阶 + 单一强调色（#3E7BFA），类 Grafana/Cloudflare Dashboard 观感，无渐变堆砌、无 emoji（改用 SVG 图标导航）
- 🪟 **玻璃拟态**：backdrop-filter blur 毛玻璃卡片，登录页 + 后台全适配
- 🌗 **深色/浅色主题**：主题切换按钮 + localStorage 记忆（AdminJs4 控制）
- 🎨 **7 种自定义强调色**：默认蓝/青碧/苔绿/琥珀/绯红/黛紫/石墨，全站生效
- ⚡ **UX 增强包（AdminJs4）**：命令面板 / 表格筛选排序 / 接入示例 / 自动刷新 / CSV 导出 / 液态玻璃开关
- 🔒 **保留全部功能**：后台测速（离开页面也在跑）、限流设置（QPS+日配额）、按key用量、普通用户启停等 v21/22 功能已合并进新 UI

### v1.22（2026-09-26）· 修复普通用户首页启停按钮状态不刷新
- 🔧 **普通用户启停按钮修复**：`/api/status` 的 running 字段——管理员返回全局网关状态，普通用户返回自己的 `api_enabled` 开关状态；点「我的API控制」按钮后按钮/状态/点灯立即正确切换（实测 qitong 用户：已停止→运行中 ✅）
- 🐛 **根因**：之前 `/api/status` 对所有用户返回全局 running，普通用户点自己的 API 开关后，首页重载显示的仍是全局状态 → 按钮"没反应"

### v1.21.2186-09-26）· 用户数据全面隔离 + 后台测速 + 友好错误（自主自检）
- 🔒 **测速排行榜按当前用户显示**：普通用户只看「公用+自己的」模型（管理员看全部），不再全部显示
- 🔒 **统计用量按当前用户**：`/api/stats` 模型汇总 / 传输明细 / 按密钥分组全部按当前登录用户隔离（管理员看全部，普通用户只看自己）
- ⚡ **后台批量测速**：离开页面也在跑，回来看进度/结果；新增 `/api/speedtest/start` + `/api/speedtest/progress`；前端进度条 + 轮询 + 结果回填
- 🎨 **首页UI重叠修复**：统计卡包进卡片容器 + grid-4 响应式降级（1200px→2列，768px→1列）
- 💬 **错误返回像AI回答**：全部上游失败时不再返回 5xx 报错，改为 HTTP 200 + 正常 chat completion 格式（流式也返回 SSE 提示），客户端显示对话内容
- 🔧 **测速权限修复**：普通用户可测速自己可见的模型（不再被 SYS_SPEED 权限挡住）
- 📊 **用量页新增「按API密钥用量」表**（对齐原APP apiKeyUsageRows）

### v1.20（2026-09-26）· P0邀请码修复 + P1限流防刷 + 安全加固（规划Agent自主）
- 🔧 **P0 邀请码 Bug 修复**：老用户空邀请码自动生成并持久化（QT+随机），个人中心与分销中心显示一致，邀请注册真正生效
- 🛡️ **P1 API 限流防刷**：新增 RateLimiter——每秒 QPS + 每日配额（按 Key + 用户隔离，管理员/本地不限），超出返回 429 中文提示；个人中心新增「限流设置」卡
- 🚨 **P1 暴力破解告警**：同 IP 连续 5 次登录失败自动触发钉钉/邮箱通知
- 🐛 **安全修复**：validateApiKey 漏读 owner_id 字段（导致用户级启停/限流失效），已修复

### v1.18（2026-09-25）· 移动端底部导航精简
- 📱 底部导航只留 4 个核心（首页/服务商/模型/内置聊天），其他收进侧边菜单

### v1.17（2026-09-25）· 语言国际化 + UI美化 + 体验优化（自主完善）
- 🌐 **i18n 多语言引擎**：15 语言全界面翻译（菜单/底部导航/按钮/提示），切换语言立即生效并重渲染当前页；登录页也支持语言选择（记住偏好）
- 📊 **首页数据看板**：运行时长 / 可用模型数 / 健康率 / 故障转移状态 四联统计卡
- 🎨 **UI 美化**：卡片悬停上浮动效、统计卡渐变、页面切换淡入动画、骨架屏加载、在线状态呼吸灯
- 💬 **聊天打字机效果**：AI 回复逐字显示（带光标 ▍），体验更流畅
- ⚡ **测速进度条**：批量测速时显示实时进度（百分比 + 当前序号）
- 🔍 **全局搜索**：顶栏搜索框，中英文模糊匹配快速跳转页面（首页/服务商/模型/测速/聊天/密钥/路由/用量/工单/个人/设置/日志/公告/用户/关于）
- 📱 登录页语言选择器（15语言，记住选择）

### v1.16（2026-09-24）· 全模型故障转移 + 个人中心 + 绑定邮箱
- 🔄 **全模型故障转移**：选择任意模型（DeepSeek/GLM等）失败时，自动跳转排行榜其他能跑的模型（不只 qtai-sj）；除非全部不可用才返回
- 💬 **中文友好提示**：全部失败时返回"所有上游模型均不可用，已自动尝试：xxx。请稍后重试或检查服务商配置"，绝不空白断开
- 👤 **个人中心**（用户+管理员各有自己的）：个人资料 / 昵称 / 余额 / 累计充值 / 邀请码 / 注册时间
- 📧 **绑定邮箱**：个人中心可绑定邮箱 + 开启邮件提醒开关（后期提醒用）
- 👥 **用户中心（管理员）**：用户管理表格新增邮箱列，管理员可看到每个用户的绑定邮箱
- 📱 底部导航新增"我的"，侧边栏新增"个人中心"

### v1.15（2026-09-24）· 点灯强制切换 + 用户级隔离 + 通知系统
- 💡 **点灯=强制切换**：排行榜点池灯/池卡片点击 → 强制切换到此模型（置为池首位 + 活跃模型），qtai-sj 优先走它；池灯绿色=当前活跃、黄色=池内备用
- 🔒 **用户级隔离**：每个 key 属主的强制池/活跃模型完全独立，互不串；管理员=全局池，用户=自己的池；qtai-sj 按用户 key 解析对应活跃模型
- 🎫 **工单/注册通知**：新用户注册、新工单提交自动通知管理员
- 🔔 **通知系统**：设置页新增「通知设置」卡（仅管理员可见）——钉钉 Webhook（对齐 dingtalk-notification.php）+ 邮箱 SMTP（支持 SSL），含发送测试按钮
- 🔄 **技能增强**：查网关状态/切换模型/上个/下个/清强制全部按用户隔离执行；技能结果返回真实活跃模型

### v1.14（2026-09-23）· 流式修复 + 聊天外键修复
- ⚡ 修复 qtai-sj 流式返回空白（SSE 字节直通，不再逐行抠 usage）
- 💬 修复内置聊天 conversationId=0 外键约束 500

### v1.13（2026-09-23）· 公告/工单/操作日志/记忆配置/权限管控
- 📢 **公告系统**：管理员发布/编辑/置顶/删除公告，首页顶部展示公告（所有用户可见）
- 🎫 **工单中心**：用户提交工单，管理员可查看全部+回复+关闭，聊天式对话界面
- 📜 **全部操作日志**：记录登录/发布公告/提交工单等关键操作（仅管理员可见）
- 🧠 **记忆配置**：对齐原APP MemoryConfig——记忆开关/保存模式/共情力/思考深度/口头禅/禁用词/专业领域/沟通风格 + **模型独立记忆开关**
- 🔒 **权限管控**：网关设置卡仅管理员可见；普通用户隐藏 admin-only 菜单；操作日志/公告管理/用户管理仅管理员
- 📥 **Git/URL 导入技能**：自定义技能支持从 Git raw / 任意 JSON URL 一键导入
- 🧠 **记忆注入聊天**：内置聊天自动注入用户历史记忆（按配置启用，模型独立时按当前模型过滤）
- ℹ️ **关于我们**：对齐原APP（应用信息/核心功能/联系方式）

### v1.12（2026-09-23）· 测速逐个动态显示 + 传输明细
- ⚡ **测速页面**：默认显示全部已启用模型（待测速态）→ 逐个测速逐个显示（TTFT/TPS/总耗时实时刷新）
- 📊 **传输明细**：每次 API 调用一条记录（模型/Prompt/输出/总Token/上行/下行/费用/密钥/时间），对齐原APP TokenUsage
- 🔧 修复流式传输字节为-1、token全为0的统计缺陷

### v1.11.2186-09-23）· 备份导入导出 + 自定义技能UI
- 💾 数据备份导入导出（APP↔线上JSON互传）
- 🧰 自定义技能 UI（添加/删除/触发词）
- ⚡ 测速排行动态显示 + 5分钟倒计时

### v1.10（2026-09-22）· 最终版
- 服务商/模型列表显示属主用户名
- MCP 控制接口（status/setbrain/setactive/speedtest/toggle/forced）

### v1.9（2026-09-22）· 人格技能系统
- SkillRegistry 技能池 30+ 技能 + SkillExecutor 执行器
- 聊天注入技能提示 → AI 回复带【指令】→ 自动执行

### v1.8（2026-09-22）· 多语言 + 远程控制
- 15种语言切换（按用户独立）
- 远程控制：喊人格名直接触发大脑绑定模型

### v1.7（2026-09-22）· 大脑记忆 + qtai-sj绑定
- brain_memory 表按用户隔离 + 设置页记忆管理
- qtai-sj 大脑绑定（按用户）

### v1.6（2026-09-22）· 内置聊天修复
- 会话按用户隔离 + 可见模型过滤 + 人格注入

### v1.5（2026-09-22）· 免登录 + 分销 + 手动扣款
- sessions 表 7 天免登录 + 分销系统（邀请码+返佣）+ 管理员手动扣款

### v1.4（2026-09-22）· 多租户核心隔离
- 用户级启停/强制池/自动测速 + 排行榜可见性过滤 + Key属主显示

### v1.3（2026-09-22）· 商业化
- 余额/充值/扣款 + 模型定价 + Key脱敏私有化

### v1.2（2026-09-22）· 多租户权限管控
- 8 个权限位细粒度授权

### v1.1.2186-09-22）· 三指标测速 + 强制池 + 模型启停
- TTFT/TPS/总耗时测速器 + 强制故障池 + 模型启停

### v1.0（2026-09-22）· 首个 Docker 版
- Ktor 双端口（网关18889 + 后台18080）
- 深色科技风 UI（对齐安卓版主题）
- 服务商/模型/测速/密钥/路由/用量/用户管理

---

**⭐ 如果这个项目对你有帮助，请给个 Star 支持！**