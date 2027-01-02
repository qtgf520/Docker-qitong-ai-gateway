## ✅ v1.318.23（修 /v1/models 对接端口越权泄露：系统共享 key 拿到全部模型）

> 记录时间：2027-01-02 13:20 / 用户原话：「ai网关 怎么把 对接 端口查看模型 咋 把全部显示了 不是 只有公开 或自己的 模型吗？权限又给写没了？」

**线上实测（改前，34 把启用 key 全量打 18889/v1/models）**
- 普通用户 key → 6 条（正常）；管理员 key → 16 条（正常）
- **无属主系统共享 key（owner_id=0：群友接入-user权限 / 画兔子临时key）→ 16 条，全部泄露** ← 用户看到的现象

**根因**：`ModelVisibility.canSee` 的 `if (ownerId <= 0) return true` 原意只给「本地免 key 回环」；
`validateApiKey` 对「有效且 owner_id=0 的共享 key」也把 ownerId 置 0 → 两种身份撞进同一分支。
转发侧另有 2 处 `ownerId <= 0 ||` 短路（别名校验 / 通道前缀解析）同样放行。

**改动文件**
- `http/GatewayProxy.kt` — `validateApiKey` 命中 key 打标 `ApiKeyNoOwnerKey=(ownerId<=0)`；新增 `AttributeKey<Boolean>("apiKeyNoOwner")`；别名反查/通道前缀/转发候选池三处透传 `sharedKey` 并删 `ownerId<=0||` 短路
- `http/ModelVisibility.kt` — 新增 `canSeeAnon`（公用+系统模型）、`systemKeysFullAccess`（配置 system_key_full_access，默认 false）；`canSee(..., sharedKey=false)` 新参数，`ownerId<=0&&sharedKey` 走 canSeeAnon
- `Main.kt` — `/v1/models` 读 `sharedKey` 并透传；别名条目对共享 key 只列全局映射
- `db/Database.kt` — 更新日志 seed v1.318.23
- `model/Models.kt`、`build.gradle.kts` — 1.318.23
- `README.md`、`CHANGELOG-v1.318.23.md` — 文档

**回退**：`gateway_config system_key_full_access=true` 即时恢复老行为；本地回环不带 key 行为不变。

## ✅ v1.318.22（修「别人公用模型不显示」+ 回退共享收紧）

**问题1**：模型列表里别人公用的模型不显示，只有一个系统模型。
- 根因：`getVisibleModels`/`getVisibleProviders` SQL 只有 `owner_id=0 OR owner_id=?`，漏 `is_public=1`。
- 修法：SQL 补 `OR is_public=1`；系统服务商（owner_id=0）也不再要 P_MANAGE 才可见。

**问题2**：v1.318.21 理解错了——普通用户也可以共享（单独授权）与公用。
- 回退 `saveModel`/`saveProvider` 的越权拦截（不返回 -2），共享字段按提交落库；只能改自己的资源仍受 `canManageResource` 限制。
- 前端恢复公用勾选与授权多选（对所有人可见），批量设公用不拦。
- 新增 `GET /api/users/brief`（任何人可读，只回 id/username/displayName）供授权下拉选人。

**遗留修复**：`ContextTrimmer` 4096 占位值处理；`UpstreamClient` HTTPS 代理 trust-all 改为配置开关 `proxy_trust_all_certs`（默认关）。

## ✅ v1.318.21（模型/服务商共享权限收紧：普通用户与代理不能共享给其他用户）

> 记录时间：2027-01-02 03:30 / 用户原话：「模型 普通用户和代理 不能单独共享给其他用户」

**根因**：模型表单的「公用」勾选框与「授权用户」下拉对所有人开放，后端 `saveModel` 也没校验，任意用户/代理都能把私有模型设公用或授权给他人。

**改动文件**
- `http/AdminApi.kt` — `saveModel`/`saveProvider` 加共享权限硬校验（非管理员返回 -2）；非管理员的 isPublic / authorizedUsers 按库内原值落库
- `Main.kt` — `POST /api/models`、`POST /api/providers` 对 -2 回 403 明确中文原因
- `AdminJs2.kt` — 模型弹窗按角色隐藏公用/授权；批量设公用非管理员拦截；提交体缺控件回填原值
- `AdminJs1.kt` — 服务商弹窗同样按角色隐藏公用勾选框
- `model/Models.kt`、`build.gradle.kts` — 1.318.21；`db/Database.kt` — 更新日志种子
- `README.md`、`TASK_STATE.md`、`CHANGELOG-v1.318.21.md`

## ✅ v1.318.20（修「选了服务商仍报缺少服务商」：前端 api() 字符串 body 未带 Content-Type）

> 记录时间：2026-12-29 22:50 / 用户原话：「自己看 啥原因 继续修 我都选了 还是报错 无服务商？ 有毒吧」

**截图取证**：弹窗里“所属服务商”已选「綦桐合作商1rrx (P2)」、API Key 已填，点保存仍弹「缺少服务商（请先在弹窗里选择所属服务商）」—— 这句是后端 MultiKeyManager.saveKey 的文案，证明后端收到的是空对象。

**根因（两层）**
1. 前端 `api()`：只对 `typeof body === 'object'` 才 JSON.stringify 并加 `Content-Type: application/json`；而 `mkEditKey` 传的是 `body: JSON.stringify(body)`（字符串）→ 请求无 Content-Type。
2. 后端：Ktor `call.receive<JsonObject>()` 在无 JSON 头/二次字符串化时抛错，`runCatching{}.getOrElse{ buildJsonObject{} }` 吞掉 → providerId=0 → 403「缺少服务商」。
3. 为何之前快速验证通过：curl 带了 Content-Type，掩盖了浏览器端的真因。

**改动文件**
- `AdminJs1.kt` — `api()` 增加字符串 body 分支补 Content-Type
- `Main.kt` — 新增 `ApplicationCall.receiveJsonObjectLoose()`；全部 `call.receive<JsonObject>()`（172 处）改走该函数
- `model/Models.kt`、`build.gradle.kts` — 1.318.20
- `db/Database.kt` — 更新日志种子新增 v1.318.20
- `README.md`、`TASK_STATE.md`、`CHANGELOG-v1.318.20.md`

## ✅ v1.318.19（彻底修：多key 添加 403「缺少服务商」）

> 记录时间：2026-12-29 22:00 / 用户原话：「为啥 添加 时还是会提示 缺少服务商 … 还是无法添加 … 快点我着急添加」

**取证**：线上 `docker logs` 21:25:17~21:27:16 共 9 次 `POST /api/multikey/keys` → 403，请求已发出、被 v1.318.18 新校验拦住。

**根因**：v1.318.18 的 `usableProviders` 按「该用户有可见模型」过滤，线上 13 个服务商 owner=1/16/36，普通用户可见模型极少 → 下拉基本为空 → providerId=0 → 403。

**改动**
- `http/MultiKeyManager.kt` — `usableProviders`：admin 全量 / 非 admin 全部「已启用」服务商（去模型可见性过滤）；`saveKey` 去掉 `canAttachTo` 校验，保留服务商存在性硬校验
- `AdminJs12.kt` — `mkEditKey(id,_retry)` 列表空时自动拉取后重试；空态文案与刷新按钮
- `model/Models.kt`、`build.gradle.kts` — 1.318.19；`db/Database.kt` — 更新日志种子新增 v1.318.19

**烟测验证（本地 18095，v1.318.19）**
- user18 `/api/multikey/providers` 返回 11 个已启用服务商
- user18 `POST /api/multikey/keys` providerId=2 → `{"code":0,"msg":"已添加","data":{"id":3}}`
- 缺 providerId → 中文提示；providerId=9999 → 「服务商不存在」
- 页面拼接 JS 语法校验通过

## ✅ v1.318.18（修「多key 添加提示无服务商」+ 多key 对普通用户开放）

> 记录时间：2026-12-29 21:05 / 用户原话：「你继续修 添加 提示无服务商」

**根因（三条，均非表面）**
1. `mkEditKey` 里有硬拦：没在页面上方选好服务商就直接 `toast('请先在上方选择服务商')`，弹窗根本不打开 —— 而弹窗内部本来就有「所属服务商」下拉。
2. 多key 页服务商下拉读 `/api/providers`，那是「服务商管理权限」可见集；线上 13 个服务商全为某管理员私有（owner_id=1/16/36），普通用户拿到空数组。
3. 用户壳没有「多key」入口（`multikey` 在 DEV_PAGES 里被隐藏），「key 只本人可见」的多用户能力实际上只有管理员能用。

**落地内容**
- `MultiKeyManager.kt`：新增 `usableProviders(db,user)` 与 `canAttachTo(db,user,providerId)`；`saveKey` 增服务商存在性与可挂校验（`缺少服务商（请先在弹窗里选择所属服务商）` / `服务商不存在（可能已被删除），请重新选择` / `无权给该服务商添加 Key（X 对你不可用）` 403）。
- `Main.kt`：新增 `GET /api/multikey/providers`（需登录，最小字段，零敏感）。
- `AdminJs12.kt`：数据源换成 `/api/multikey/providers` → `window.mkProviders`；去掉前置硬拦；无可用服务商时给出引导卡片 + `mkReloadProviders()` 刷新；保存成功后刷新下拉计数。
- `WebUi.kt`：用户壳侧栏新增「多key」入口。
- `AdminJs1.kt`：`multikey` 从 DEV_PAGES 移出（双壳可用）。
- `Database.kt`：更新日志种子新增 v1.318.18 条目。版本号：Models.kt / build.gradle.kts = 1.318.18。

**真实输出验证（本地烟测 18095，v1.318.18）**
- `GET /api/multikey/providers`（admin）= 13 个服务商，含 `mine` / `keyCount`
- `GET /api/multikey/providers`（user18）= `[{id:2, name:"綦桐合作商1rrx", mine:false, keyCount:0}]` → 不再为空
- user18 给 P2 加 key → `{"code":0,"msg":"已添加","data":{"id":2}}`
- user18 给 P6 加 key → HTTP 403 `无权给该服务商添加 Key（Agnes 平台AI接口 免费 企业 对你不可用）`
- 给不存在服务商 9999 → `服务商不存在（可能已被删除），请重新选择`
- 不给 providerId → `缺少服务商（请先在弹窗里选择所属服务商）`
- 真实页面拼接 JS：`✅ 后台 inline JS 语法通过，长度 545890`；`/admin` 与 `/dev` 均含 `data-page="multikey"` 与 `mkReloadProviders`；`DEV_PAGES = ['providers','models',...`
- 编译 `BUILD SUCCESSFUL in 3m 42s`，jar `1.318.18` sha256 前缀 `ce31be59…`

## ✅ v1.318.17（多key 独立管理 + 积分池（通用/专属）+ 不放弃重试）
> 记录时间：2026-12-29 19:45 / 线上已验证 healthy（version 1.318.17）

需求来源：綦桐「服务商 多key 单独拎出来 在服务商上面加一个 多key 然后 选择某服务商 然后 进入后 可以 单独添加 key key只能当前用户可看其他用户无权限，每个key可以设置额度 有的 有免费额度自动更新 比如 日日新」「通用积分池 所有 Free 模型可用 周期刷新·本周余额 1,198,641.4288 / 5h 窗口可用 …/120,000 99.5% / 周额度 1,200,000 / 活动固定积分 0」「所有上游模型均不可用…这个除非重试无果几百次几千次再回这句 不然就一直重试 可以默认重试10次 10里有等待时间 无缝衔接 不然 工作跑着跑着 停了」。

### 落地内容
- 新增 `http/MultiKeyManager.kt`（约 575 行）：三张表（`provider_keys` / `quota_pools` / `quota_usage_log`）建表 + 多 key CRUD + 积分池 CRUD + 惰性周期/窗口刷新 + 请求后扣减引擎 `chargeAfterUse` + 候选 Key 解析 `keyCandidates` + 用量日志。
- 新增 `AdminJs12.kt`（约 300 行 JS，17575 字符）：多key 页面三页签（多 Key 列表 / 积分池 / 用量记录）+ 添加/编辑弹窗 + 进度条与重置时刻展示。
- `GatewayProxy.kt`：候选 Key 改走 `MultiKeyManager.keyCandidates`（用户多 key → 系统多 key → 旧池 → 主 key）；成功记账挂 `chargeAfterUse`；`same_model_retry` 2→10、`rate_limit_retry` 2→10（可调 0~50）；新增整池重试轮次 `outerRound`（`pool_retry_rounds` 默认 3，下一轮带上全量已启用模型）。
- `Main.kt`：8 个 `/api/multikey/*` 端点 + 启动 `MultiKeyManager.ensureSchema`；`WebUi.kt`：「多key」导航项（服务商上方）+ `view-multikey` 容器 + 拼接 AdminJs12；`AdminJs1.kt` DEV_PAGES 加 `multikey`；`Database.kt` 写 v1.318.17 更新日志。

### 验证（真实输出）
- 编译：`BUILD SUCCESSFUL in 2m 59s`（中间一次编译失败：`ownerId` 未在本作用域 → 改 `ownerUser?.id ?: 0L`；二次 1m 4s 成功）；产物 40752142B，sha256 `1f1c86bd87da238d078b9003087ccc1964e562e61871350fcdfca0800a2be626`。
- JS：`scripts/check_adminjs.py` AdminJs1~12 全通过（AdminJs12 17575 字符）；真实页面拼接 `tools/check_admin_js.py` 544515 字符通过。
- 本地冒烟（18095/18895，库副本 /tmp/smoke131817）：多 key 新增 → 掩码 `sk-smo****3456`；普通用户（18）列表 0 条 + 删除/改被拒（「无权限删除该 Key」「无权限修改该 Key」）；积分池创建 2 个；扣减引擎实测 `deepseek-flash-lite` 1000 → 专属池（pool2 period_used=1000），`gpt-4o` 500 → 通用池（pool1 period_used=500）；`provider_keys.quota_used=1500 / window_used=1500`；日志 `pool2:周期1000.00;`、`pool1:周期500.00;`；额度耗尽的 key 被跳过（候选只剩 main-key）、重置后重新排首位；其他用户只拿到主 key。
- 线上：`version=1.318.17`、healthy、jar sha256 双端一致、`/admin` 含 multikey 导航 + loaders.multikey + mkDrawKeys/mkDrawPools/mkEditPool、未登录 `/api/multikey/keys` = 401；`docker compose restart` 生效；jar 备份只留 1 个。

## ✅ v1.318.16（获取模型→手动测速→勾选→添加；统一模型可见性修 p数字模型 key 看不到）
> 记录时间：2026-12-29 02:40 / 线上已验证 healthy

需求来源（v1.318.15 轮）：綦桐「下一个升级内容 服务商 获取模型 添加模型 我觉得可以 获取 并手动测速 选择添加到模型列表 然后 OpenAI 列表 p数字 ID 好像 有的不显示 需要你来优化一下 我睡觉了 直接部署你自己测试完」。

### 排查结论（线上只读取证）
- 线上库（/opt/qitong-gateway/data/gateway.db）：`models where is_enabled=1` 56 条，服务商 10 个启用。
- 同一个库：管理员/owner=0 key 拉 `/v1/models` = **57 条**；普通 user 的 key = **18 条** ← 「有的 p数字 ID 不显示」的真根因。
- `select owner_id,is_public,count(*) from models where is_enabled=1 group by 1,2` → **`0|0|39`、`0|1|17`**：39 个已启用模型是 `owner_id=0 && is_public=0` 的「无主私密」。
- 成因：`AdminApi.syncProviderModels` 里 `database.addModel(AiModel(providerId=..., modelId=..., displayName=..., contextWindow=...))` 没写归属，AiModel 默认 `ownerId=0 / isPublic=false`；而 `/v1/models`、GatewayProxy 主转发、测速等 8 处都写死 `isPublic || ownerId==自己 || authorized` → 把这些模型全挡了。
- 全部 provider 的 `custom_id` 均为空 → `chLabel = P{id}`；严格比对（extId 精确匹配）MISSING=0，证明不是 `customId` 前缀解析问题。
- 附带发现：模型「隐藏」测试生效（对应 user 隐藏 1 条 → 57→58）；`system_model_visible=false` 对已迁移为公用的模型无影响（预期行为，只对未来无主模型生效）。

### 本版落地
- 新增 `http/ModelVisibility.kt`：统一可见性判定 `canSee(database, model, ownerId, isAdmin)`（管理员全见 / 无属主请求全见 / 公用可见 / 私有仅属主+授权人 / **系统模型 owner_id=0 默认对全体用户可见**，`gateway_config system_model_visible=false` 可关）；`systemModelsVisible()`。
- 替换 8 处写死过滤：Main.kt `/v1/models`、单模型测速鉴权、`/api/speedtest/rank`、配置导出 models、`/api/gateway/*` 排行榜视图；GatewayProxy.kt 主转发模型池、customAlias 反查、通道前缀反查；AdminApi.kt 模型清单、`getSpeedTestModels`、AI 对话 visibleModels；sandbox/V155Ext2.kt speedtest_rank。
- `AdminApi.kt`：抽出 `fetchUpstreamModels()`（只获取不入库，复用三通道：绑定代理→直连→代理；OpenAI data[] / Ollama models[]；解析 context_window 等）；`addProviderModels()` 按勾选批量添加（**归属继承** `ownerId=provider.ownerId`、`isPublic=provider.isPublic||ownerId==0`）；`syncProviderModels()` 改为复用 fetch 并继承归属；新增 `probeUpstreamModel()` 探针测速（不写 healthCache 不落库）。
- `Main.kt` 新增 3 个端点：`POST /api/providers/{id}/fetch-models`、`POST /api/providers/{id}/probe-model`、`POST /api/providers/{id}/add-models`（均 `canManageResource(P_MANAGE, provider.ownerId)` 鉴权）。
- `GatewayScheduler.kt`：`measureModel` 与 tool/多模态探针原来固定用 `sharedClient` 直连 → 改走 `UpstreamClient.getClientForProvider(provider.id, model.useProxy, true)`（修 v1.318.15 漏掉的测速通道）。
- 启动迁移 `Database.migrateMultimodal()`：一次性把 `owner_id=0 && is_public=0 && is_enabled=1` 标为公用（`migrate_v131816_sys_models_public=1` 打标只跑一次）。
- 前端：新建 `AdminJs11.kt`（`fetchProviderModels` / `fmRender` / `fmToggle` / `fmSelAll` / `fmQuickSel` / `fmProbe` / `fmProbeAll` / `fmAddSelected`，弹窗内「全部测速(仅新模型)」「只选测速通的」「添加勾选的模型」）；`WebUi.adminJs()` 拼接 AdminJs11；`AdminJs1.kt` 服务商行新增「获取模型」按钮（原「同步」保留为「一键同步」）。

### 验证（真实输出）
- `python3 scripts/check_adminjs.py` 全部通过（AdminJs11 8033 字符）；`python3 tools/check_admin_js.py http://127.0.0.1:18095` 真实页面拼接 **526929 字符** 通过
- `BUILD SUCCESSFUL in 4m 9s` EXIT=0；产物 `build/libs/qitong-gateway-1.318.16-all.jar` 40698453B，sha256 `39effdd53e16b58a2c715f7a3d8db4bbec38edacc08cf4bc41b4402c9cff4234`
- 本地冒烟（18095/18895，库副本 /tmp/smoke131816）：启动迁移后 `owner0 pub0 enabled` 39→**0**、`is_public=1 enabled` 17→**56**；普通 user key（13/19/24）`/v1/models` 18→**57 条** ✅；`fetch-models` 「获取到 7 个模型（其中 5 个已在库）」；`probe-model` 正常 183.0t/s 2487ms；`add-models` 添加 1 个 → `owner_id=0,is_public=1,is_enabled=1` ✅；普通用户 session 打这两个端点 → **403** ✅；隐藏模型过滤 57→58 生效 ✅
- 线上：scp 40698453B 双端 sha256 吻合；`docker compose restart` → Started；`curl /api/status` → `version=1.318.16`（jar 复核 sha256 一致）；线上 `owner0 pub0 enabled`=0、普通 key 57 条；线上 fetch-models 200「获取到 7 个模型（其中 5 个已在库）」、probe-model 200「正常 104.0t/s 2947ms」（临时 session 用完即删）；线上 `/admin` 含 fetchProviderModels×2、fmAddSelected/fmProbeAll；`docker logs` 无 exception
- Git：本地 commit `97fb54bd`（tree `8efbb9e7f28305582ec955144e1e640c60691665`）、tag `v1.318.16`（对象 9e5fc31c）；服务器中转 `git am --3way` → 远端 master `a7d525e`（tree 一致）；tag 推送成功；Release id=`501308043`
- 备份：本版 10 个 `.bak` 落 `backup/`（含 GatewayScheduler.kt 与 WebUi.kt 后补），已清 125 个过期备份（7 天 / 同类只留 3），现备 88 个

### 踩坑（写入 PITFALLS A92）
- edit_file 替换 `Triple("v1.318.15", ...)` 头部时误把 v1.318.15 的 Triple 头吃掉 → 要恢复：grep 捕出 `getClientForProvider。"),` 后的行首缩进，再用「旧串+新增 Triple 头」整体替换，别只换半截。
- 备份时机：GatewayScheduler.kt / WebUi.kt 是改完才想起备份 → 用 `git show HEAD:<path> > backup/备份_时间_v131816_<name>.bak` 补救（确保备份里是未改版本）。

## ✅ v1.318.15（代理设置上线：HTTP / HTTPS / SOCKS5 + 绑定服务商多选）
> 记录时间：2026-12-28 17:37 / 线上已验证 healthy

需求来源（v1.318.14 轮）：绥桐「官网首页 和 SOCKS5 http 代理 可以绑定服务商 多选绑定 节点 好像没了 是不是被和谐了」。

### 排查结论（只读取证）
- **从未实现过，不是被删**：`git log --all -S'socks5' / -S'setProxy' / -S'proxyHost'` 全部只命中 `a625fada`（v3.18.22 开源导入）。
- 内核代码在（`Socks5SocketFactory` / `UpstreamClient` 支持 HTTP/HTTPS/SOCKS5 + 账密），但 `setProxy(` 全库 0 处调用 → `currentConfig` 恒为 null，models 表 `use_proxy` 空转。
- 无 `proxies` 表、无 `/api/proxy*` 端点、无代理 UI。APP 端（v3.18.51）有 `ProxyProfile` + 关于页「代理设置」+ 模型级走代理开关。

### 本版落地
- `db/Database.kt`：新表 `proxy_profiles` + 7 方法（`getProxyProfiles` 脱敏只回 `hasPassword` / `saveProxyProfile`（password=`__KEEP__` 不改） / `deleteProxyProfile` / `setProxyProfileEnabled` / `findProxyForProvider` / `getProxyProfileRaw`）
- `network/UpstreamClient.kt`：`createClientWith(config)` 无副作用构建（**修掉旧版临时改写全局 currentConfig 的并发串配置隐患**）；`profileClients` 缓存 + `getClientForProxy` + `clearProxyCache`；`proxyResolver` 钩子 + `getClientForProvider(providerId,useProxy,stream)` + `hasProxyForProvider`
- `Main.kt`：启动时注入 `setProxyResolver`（读 proxy_profiles）；新增 5 个端点 `GET/POST /api/proxies`、`POST /api/proxies/{delete,toggle,test}`；**GET 与 test 也收紧为仅管理员**（代理地址/端口/账号属基础设施敏感信息）
- 四条出站路径统一走 `getClientForProvider`：主转发 `GatewayProxy`、调度大脑 `SmartDispatcher`、连接预热 `PredictivePrewarm`、拉服务商模型 `AdminApi.syncProviderModels`（先走绑定代理再回落直连/旧代理开关）、测速路径
- 前端：`WebUi.kt` 加 `view-proxies` 容器 + 侧边栏 `proxies`（智能体运维分组）；`AdminJs1.kt` 加 `DEV_PAGES` 注册；`AdminJs10.kt` 新增 `loaders.proxies` + `proxyRenderList/proxyOpenEdit/proxySave/proxyToggle/proxyDel/proxyTest`（服务商多选复选框、密码不回显）

### 验证（真实输出）
- `scripts/check_adminjs.py` 10 文件全通过；`tools/check_admin_js.py` 真实页面拼接后 518788 字符通过
- `BUILD SUCCESSFUL` EXIT=0（首次 co 5m16s，改 SQL 后重编 1m46s）
- 本地冒烟（18095/18895）：匿名 → unauthorized；管理员 GET `isAdmin=true`、POST 建代理 id=1 → `bindProviders="1,2"`；列表无 `password` 字段只有 `hasPassword`；编辑 `__KEEP__` 后库里明文仍为 `p1` ✅
- **发现并修复真缺陷**：`getProxyProfileRaw(id)` 漏传 `id` 实参 → 探针永远回「代理不存在」；修后回 `代理不通：Failed to connect to /127.0.0.1:8080（56ms）`
- 普通用户：GET 回空列表、POST 回「仅管理员可管理代理」、test 回「仅管理员可测试代理」
- **绑定生效实测**（假上游 18990 + 假 HTTP 代理 18991）：绑定后请求 `{"upstream":1,"proxy":2}`（走代理）；解绑后 `proxy` 仍为 2、`upstream` 2 → 直连回落 ✅
- 线上：scp 40665069B md5 `4c904e7709f01591052998af2487044a` 双端吻合；`docker compose restart` → `Up 30 seconds (healthy)`；`version=1.318.15`；jar sha256 `ee73082b3bdd608e1bf10930fda4b7a43ff0698436321d87f18bb0b6ba1ff968`；`docker image prune -f` 0B；线上 `/admin` 含 `view-proxies`×2 与 `data-page="proxies"`；线上 `/api/proxies` 未登录回 `unauthorized`
- Git：本地 commit `3c6b1b22`（tree `6fe1491b`，用 GIT_OBJECT_DIRECTORY + fixobj.py 绕过 FUSE），tag `v1.318.15`；服务器中转 `git am --3way` → 远端 `9e4d0dd`（tree `6fe1491b` 一致）；Release #500634090
- 备份四件套 `DockerQiTongGateway-v1.318.15-{src,jar,bundle}.zip` + `.sha256`（src 2656349B / jar 38651863B / bundle 36331854B），自动清理 v1.318.12
- 服务器旧 jar 备份已清理到只剩 1 个（`bak-v131814-20261228_173425`）

### 踩坑（已写入 PITFALLS A91）
- `getProxyProfileRaw` 的 SQL 占位符漏传实参；备份必须在 edit_file 之前做；`pkill -f` 会杀掉自己（proot 下 vpid 1 signal 15）

## ✅ v1.318.11（群管功能五处缺陷修复）
> 记录时间：2026-12-25 16:20 / 线上已验证 healthy

需求来源：世界书条目「群管 / 测试中」+ 单字「修」，未指明故障，自行取证判定「群管」= QQ机器人→群配置。

关键证据：线上 `qq_logs` 50 条**全部是 `bot_status`**，零条群管执行记录 → 命令从未跑通一次。

### 五处缺陷
1. **`adminManage` 只存不校验（高）**：字段在库与 UI 里，执行链路从不读 → 开关形同虚设
2. **群未登记时校验被跳过（高）**：`if (gc != null && flag != true) return deny` → `gc==null` 时条件为假直接放行，陌生群也能用群管
3. **中文连写命令失败（高）**：要求空格分隔，「踢xxx」永远匹配不上
4. **`cardMode` 全链路断开（中）**：API 忽略 + 白名单漏 + UI 不传，卡片模式永远改不了
5. **群管无独立日志（中）**：4 处 type 全写 `command`，线上无法取证

### 修复
- 新增 `groupAdminDeny(groupOpenid, needFlag)` 统一闸门（`permLabel` 之前），三层 fail-closed：群未登记→总开关→分项
- 4 处调用点统一 `groupAdminDeny(...)?.let { send(it); return }`
- `matchBuiltin` 踢人分支：空格→中文冒号→英文冒号→直接连写；执行处 `split(Regex("[\\s@,，、]+")).firstOrNull { it.length >= 8 }` 剥离昵称
- 4 处日志 type → `group_admin`；`Main.kt` 补 `cardMode`；`AdminJs5.kt` 新增「💬 回复模式」区块

### 验证（真实输出）
- 9 个 AdminJs `node --check` 全 OK；`BUILD SUCCESSFUL in 4m 23s` EXIT=0
- jar 40,573,113B / md5 `8525d3fc5984fc346a054c654aecd2b9` / sha256 `24a087d6c001ab0f...`
- 服务器 size+md5 双吻合；`Up 36 seconds (healthy)`；`version=1.318.11`；`Application started in 0.842 seconds`
- `javap -p` 确认 `private final java.lang.String groupAdminDeny(java.lang.String, java.lang.String);` 已进 jar
- GitHub master `f65c1da` / tag `v1.318.11` / Release 已发；TREE 三端一致

### 踩坑
- `JAVA_HOME=/root/jdk-21.0.13+11` **不存在**，实际 `/usr/lib/jvm/java-21-openjdk`
- `edit_file` 整块替换误删尾部 `return` + `}` + `"kick" -> {` 三行（已即时补回并 `sed` 复查）
- sdcard 仓库：`GIT_OBJECT_DIRECTORY=/tmp/obj` 提交后须 **`unset`**（`export ""` 会报 not a git repository），再 `cp` 回；手机端只能 lightweight tag
- 手机直连 GitHub TLS 不通，走服务器浅克隆（`fetch --depth=1` ~40s）+ `git am --3way` 中转

### 遗留（非回归）
6 个模型 `context_window` 仍 4096；旧备份 v1.314.0~v1.316.1 未清；`.git.bak_20261207_131539_ff` 未删；`deepseek-flash` 单通道持续 429 tpm exhausted。

## ✅ v1.318.8（点灯真正生效 + 灯跟随 + 首页实时模型呼吸灯）
> 记录时间：2026-12-09 00:10 / 本地端到端验证通过（mock 上游计数法）
- **① 点灯不生效真根因：brain 抢模型解析权**：resolveModelId 把 qtai_brain 排在①位，点灯值排②，配过大脑绑定就永远覆盖点灯。对照 APP GatewayService.kt 7 处 `if(modelId=="qtai-sj") modelId=activeNodeName` 确认 brain 完全不参与解析（仅机器人硬指令/群聊分支用），属移植错误。改为 `用户active→用户池首→全局active→全局池首→brain(仅无点灯兜底)→智能路由`
- **② 点灯被能力分层挤走**：`poolCapOk+poolCapUnknown` 无条件重排，点灯模型能力未知时会被声明支持工具的模型挤到后面。改为点灯模型永远置首 `listOf(litModel)+capOrdered`
- **③ 点灯模型反查不到静默退化**：旧实现只在 forcedList 按 modelId 反查，同名异商/池被清/别名差异即失败→静默按池序。改为直接读 active_model_key 在 available 精确匹配，取不到打「⚠ 点灯模型 xxx 未在已启用模型中」
- **④ 点灯失败假成功**：userForceModel 失败只 println 仍回「已切换」。改返回 Boolean + 失败回滚池项 + 接口 400
- **⑤ 呼吸灯被轮询抹掉**：renderPoolLightsFromServer 每 3s 只 toggle("on")，把 calling/lit 全清。改为完整三态 `calling>on(live)>lit>pooled` 全部显式 toggle，轮询 3s→2s
- **⑥ 点灯后整排灯瞬灭**：forceSwitchModel 乐观更新 remove("on") 清空所有灯。改为只迁移 lit 态，其他灯运行态不动
- **⑦ 首页「正在使用模型」实时动态块**：对齐 APP 版 MainScreen 每 2s 轮询 activeNodeName。新增 #liveModelBox + .live-dot 三态 CSS + liveDotCalling 呼吸关键帧，四态：调用中(青色呼吸)/刚刚命中Ns前(绿实点)/点灯待命(空心绿边)/强制模型兜底
- **实测（mock 计数法）**：① 设 brain=sensenova + active=glm-5.2 → mock 收到 `HIT model=glm-5.2`（点灯生效，brain 不再覆盖） ② 保护期设 0（过期）仍 `点灯模型精确命中：1::glm-5.2` ③ 管理员点灯清空 1 个 user:1:active_model_key（全站语义正确） ④ 点灯后 effectiveActive=pool[0]=glm-5.2，isLit 正确 ⑤ 三态 JS 单测：调用中/刚命中/点灯待命/全空 四分支全对 ⑥ AdminJs1 等 5 个文件 node --check 全过
- **编译**：BUILD SUCCESSFUL 2m36s（首次因子注释缺 */ 失败一次，已修）
- **PITFALLS**：新增 A69（brain抢解析权）/A70（能力分层挤点灯）/A71（反查不到静默退化）/A72（失败假成功）/A73（呼吸灯被轮询抹掉）/A74（整排灯瞬灭）

## ✅ v1.318.7（非推理端点本地终结 · 修「线上总是掉」的隐藏元凶）
> 记录时间：2026-12-08 23:05 / 本地端到端验证通过，发布中
- **① 入口终结（防护层1）**：`proxyRequest` 开头调 `handleLocalOnlyEndpoint`，只放行推理端点白名单（chat/completions、completions、messages、embeddings、rerank、moderations、audio、images、video、v1beta/models、responses）
  - `/v1/usage` / `/v1/credits` / `/v1/balance` / `/v1/models` 在本进程内直接应答本地真实统计
  - 未知端点返回本地 404，**一个字节都不发上游**
- **② 失败隔离（防护层2）**：循环内算 `isInferencePath`，非推理路径的失败不调 `markModelCooldown` / `markModelFailed` / `recordModelResult` / `ModelUsageStats.record`，健康状态只反映「能不能推理」
- **③ 历史自愈（防护层3）**：`ModelUsageStats.healOnStartup(database)` 在 Main 服务启动后立即跑一次（幂等 healDone 门闩），复位超阈值的 failStreak（内存 + 落库 model_fail_streak_*）
  - 新增 `Database.listConfigKeysLike(pattern)` 支持批量取键
- **④ 事故事实（线上实证）**：客户端轮询 /v1/usage → 兜底路由 post("/v1/{path...}") → forwardToUpstream「其余透传」→ 打全部 56 个上游 → 全 404 → 每个 404 都 markModelFailed + failStreak+1（实测 nvidia/* 达 21、openrouter/* 达 23，≥阈值20）→ 全站模型被逐轮拉黑 → 「线上总是掉」「点灯没用」「模型乱切」
- **实测（mock 上游计数法）**：① `/v1/usage` HTTP 200 本地统计，**上游命中 0 次** ② `/v1/files/abc` 本地 404，上游命中 0 次 ③ `/v1/chat/completions` 正常命中上游返回 MOCK_OK ④ 推理端点上游 500 时仍正常记「模型冷却 120s」（防护层2 没误伤）⑤ 注入 failStreak=21/25/30 → 重启后日志「自愈完成：内存失败连击复位 0 个、落库失败计数复位 4 个（阈值 20）」，库值全部清零 ⑥ /api/status version=1.318.7
- **编译**：BUILD SUCCESSFUL 2m31s，jar 40,532,263 B，sha256 ed89c617612c9fe2…
- **PITFALLS**：新增 A68（兜底路由透传非推理端点 → 全站模型健康被秒杀）

## ✅ v1.318.6（上下文限制开关 + 超出排队不删除 + 点灯强制生效可回滚）
> 记录时间：2026-12-08 22:20 / 本地端到端验证通过，发布中
- **① 上下文限制总开关**：新增 gateway_config.context_limit_enabled，默认 false = 完全不拦 token（请求原样转发，一次裁剪都不做）；上游 400 自动强裁重试同样受此开关控制
- **② 超出的 token 排队不删除**：ContextTrimmer 新增 deferredQueues 延迟队列（按 u{用户}:{服务商}::{模型} 隔离，上限 200 条滚动）；被挤出的消息不再丢弃而是入队，日志改为「移出 N 条，排队 N 条（队列共 N 条）」
- **③ 点灯=强制使用，清缓存**：点灯成功分支依次清 响应缓存 / 当前命中灯 / 延迟队列，并打点灯保护期时间戳。解决「点灯后答的还是旧模型」
- **④ 点灯可回滚**：新增 LightRollback.kt，点灯前存 active+pool 快照（每用户 2 个键，不膨胀）；前端强制池卡片加「↩ 回滚点灯」按钮，接口 action="rollback"，用户级与管理员全局都支持
- **⑤ 可观测**：/api/status 的 limits 新增 contextLimitEnabled / contextQueueKeys
- **实测**：① 开关关闭发 41 条消息 → 上游收到 msgs41（全原样，零裁剪）② 开关打开窗口 4000 → 日志「≈20365→2487tok（预算2576，移出29条，排队29条（队列共 29 条））」③ AdminJs 全部 node --check 通过
- **PITFALLS**：新增 A63（丢弃历史致失忆）/A64（裁剪无开关）/A65（点灯不清缓存）/A66（点灯不可回退）/A67（Git服务换纯sshd三处坑）

## ✅ v1.318.5（限额总开关默认不限制 + 服务商限额真执行 + 测速互斥防自伤）
> 记录时间：2026-12-08 13:05 / 本地端到端验证通过，待发布
- **① 限额总开关（默认不限制）**：新增 gateway_config.limits_enforced，默认 false = 完全不拦，对齐 APP 版「不断线」。后台网关设置新增开关 + 全站测速最小间隔输入框
- **② 限流默认值全部归零**：删除 QPS 60 / 每日 10000 / RPM 600 / TPM 100000 硬编码默认，全部改 0=不限（TPM 10 万是「长对话几轮就掉线」的元凶）
- **③ 服务商限额真正执行**：rate_limit_rpm / max_concurrency 以前只存不执行（纯摆设）；新增 acquireProvider/releaseProvider 分钟窗限流 + 并发闸门，在每次上游尝试前调用
- **④ 拦截不把 429 甩给用户**：超限跳过该模型换下一个候选继续试，保证用户仍能拿到回答
- **⑤ 全站测速互斥**：refreshMutex 全局互斥 + speed_min_interval_min（默认 10 分钟）最小间隔，禁止多路并发测速把上游配额打爆（线上实测 6 小时 139 次模型冷却，根因就是自己测崩的）
- **⑥ 可观测**：/api/status 新增 limits.enforced / limits.speedMinIntervalMin；日志输出「服务商限额拦截 xxx」「已有一轮全量测速在跑」「全量测速距上次 Ns < 600s」
- **实测**：① 开关关闭时连续 5 次请求（服务商配 RPM=2/并发=1）全部放行 ② 开关打开后第 3 次起精确拦截并换模型 ③ limits.enforced=false 在 /api/status 正确输出
- **页面 JS**：AdminJs1-10 全部 node --check 通过（AdminJs3 118556 字符）
- **PITFALLS**：新增 A59（字段只存不执行）/A60（默认值硬编码致掉线）/A61（测速多路并发自伤）/A62（拦截不能甩429）

## ✅ v1.318.4（首次空白修复 · 学习 APP 版预热切换）
> 记录时间：2026-12-08 05:30 / 本地端到端验证通过，待发布
- **① 首次请求直接空白**：上游 200 + `data: [DONE]` 但一个 content 都不给（额度耗尽/风控/空模型）时，旧版只判「有没有字节」→ 判成功 → 用户看到空白。
  - `chunkHasBody()` 判断 SSE 块里是否有真正正文（`delta.content` 非空 或 `tool_calls`），排除只有 role 的空壳首块与 `"content":null`
  - **预读门控**：提交响应头前先把字节读进 `preBuf` 验证，读到 EOF 仍无正文 → 干净 return false 换模型（客户端一个字节都没收到）
  - 预读窗口 12s / 32KB：秒回空壳当场抓出换模型；慢热模型超窗放行由心跳保活
- **② 预热切换对齐 APP 版**：`RequestContext` 加 `candidates`，`notifyThinkingStarted` 加同名参数，调用点后移到 `poolExtended` 构建后，传入本次请求真实故障转移顺序
  - `predict()` 新增第 ⓪ 优先级：在本次请求自己的候选序里找当前模型的下一个（旧版只读强制池/测速榜 → 显式模型白预热）
  - 单模严格模式下补测速榜前 3 个作为预热方向
  - `notifySwitchCompleted` 只在「真的发生切换」时调用（旧版每轮成功都清 → 预热好的下一个立刻被清掉，永远等不到命中）
- **③ 可观测**：`snapshot()` 加 `candidatesCount`/`contextModel`，`/api/status` 的 `prewarm` 同步输出；预热日志 `[Prewarm] 900::normal-test → 预热下一个 …（候选 N 个）`
- **实测**：① 空壳流 → 日志「上游空响应（…B · 正常收尾但无正文）」+ 返回友好提示（不再空白）② 正常流 role/正文/usage/DONE 一个不丢 ③ 预热日志 `[Prewarm] 900::normal-test → 预热下一个 4::…（候选 4 个）`
- **PITFALLS**：新增 A55（首次空白）/A56（预热只认池首）/A57（预读期间无心跳超时）/A58（预热不可观测）

## ✅ v1.318.3（首页等待不消失 + 断流判失败）
> 记录时间：2026-12-08 04:20 / 本地验证通过，待发布
- **① InFlightTracker 重构为「按请求」**：一个请求一条记录，切模型只更新字段（attemptNo 递增），整个请求结束才 complete。修复「请求一次显示一次」
- **② 两态显示**：WAITING（⏳ 等待上游响应，琥珀点）/ STREAMING（🟢 正在输出，绿点）+ 静默 Ns 提示
- **③ 断流判失败**：区分正常 EOF 与读异常 + 检查 `[DONE]` 收尾；无产出判失败重试，有产出记降级
- **实测**：① 18 秒请求全程 reqId 不变、count=1 持续 45 次采样，结束归 0；② 断流 mock 日志「上游流未正常收尾（streamBroken=false sawDone=false output=115B）」；③ 正常流不误判
- **页面 JS**：html 542,745 / js 491,503 / node --check rc=0
- **PITFALLS**：A53（按尝试记录导致闪烁）/ A54（断流被当成功）

## ✅ v1.318.2（点灯直接切过去 · 对齐 APP 版 · 修「跑一半停」）
> 记录时间：2026-12-08 03:55 / 本地端到端验证通过，待发布
- **① 点灯没用**：setActive 有「必须在池内」校验，点池外模型直接失败。改为 APP 版 forceModel 语义：无条件提到池首 + 池空新建。实测点池外 good-b → ok=true，池 `good-a,dead-x` → `good-b,good-a,dead-x`
- **② 点灯后跑别的模型**：新增 lit_lock_seconds（默认 300s）点灯保护期，期间 qtai-sj 只试点灯模型，不扩兜底池。实测日志「点灯保护期（11s / 300s）：只试 good-b」+「首选=1 兜底池=1」
- **③ 跑一半停**：pollStale 超窗无条件回滚，两边都 429 时来回踢。改为回滚前校验 fromKey 健康+冷却，不健康则放弃回滚
- **④ 去掉 v46**：前端不再把 active_version 拼进 toast（页面 activeVersion 残留 0）
- **⑤ 点灯 60s 内不参与切换暂存**，避免把刚点的灯改回去
- **页面 JS**：html 542,140 / js 490,898 / node --check rc=0
- **PITFALLS**：新增 A49/A50/A51/A52

## ✅ v1.318.1（修复 No user query found + 对齐 APP 版「保持通话」）
> 记录时间：2026-12-08 03:30 / 本地验证通过，待发布
- **① No user query found（严重）**：裁剪只保最后一条，工具轮次最后一条是 assistant/tool，user 被丢光 → 锚定「最后一条 user」永不丢 + 重建兜底至少留一条 user（trim 与 forceFit 同步）
- **② 裁太狠**：deepseek-flash 等 6 个模型 context_window=4096 而服务商上限 256000 → 预算 2662 砍掉 233 条；修为模型窗口与服务商上限相差 4 倍以上时按服务商上限算
- **③ 保持通话**：非流式 25s→120s、流式空闲 60s→180s、新增 SSE 心跳（15s 一次 `: keep-alive`，协程实现，finally cancel）
- **实测**：① user 保护：243 条含 user 的请求裁后仍有 user（两种极端场景都验）② 预算兜底：cap=0 丢 197 条 / cap=256000 丢 0 条 ③ 保持通话：上游静默 25s，网关 HTTP 200 / T=25.97s 不断

## ✅ v1.318.0（切换暂存 · 20 秒窗口等下一次请求验证）
> 记录时间：2026-12-08 02:36 / 本地端到端三路径验证通过，待发布
- **新增 `SwitchStaging.kt`**：snapshotSwitch / commitSwitch / rollbackSwitch / pollStale / snapshotOf，`STAGE_TIMEOUT_MS = 20_000L`
- **接入点**：`proxyRequest` 入口 pollStale（超窗回滚）；成功分支按「本轮命中 vs 请求发起时在用」决定 snapshot 还是 commit；`userForceModel` 点灯清空暂存
- **对外字段**：`/api/status` 与 `/api/gateway/forced-pool/status` 增 `switchStage`（fromKey/toKey/ageMs/windowMs/remainMs/reason/pending）+ `switchStageWindowMs`
- **前端**：首页新增 `switchStageCard` 🔀 切换暂存中，`renderSwitchStage()` 跟着 1s 轮询刷新
- **实测三路径**：① 暂存 `9001::ma → 9002::mb`（windowMs=20000, remainMs=18992）② 等 28.6s 无请求 → 下次请求发起时回滚 `mb → ma` ③ 窗口内（19.4s）再发请求 → `确认切换`，switchStage 变 null
- **页面 JS**：html 542,159 / js 490,917 / node --check rc=0
- **PITFALLS**：新增 A42（切换成功一次就永久生效）/A43（定时器回滚导致灯乱跳）/A44（10 秒窗口太短）/A45（$? 取到 tail 退出码）

## ✅ v1.317.0（绿灯三态对齐 APP 版 + qtai-sj 大脑真正懂事 · 已构建/已验证/本地全绿）
> 记录时间：2026-12-08 01:45 / 本地端到端三态验证通过，待发布
- **① 绿灯三态**：`.pool-dot.calling`（青色脉冲=此刻在跑）/ `.pool-dot.on`（实心绿=30 秒内命中）/ `.pool-dot.lit`（空心绿边=点灯待命）；优先级 inflight > 30s 命中 > 点灯
- **② 30 秒活跃窗口**：对齐 APP 版 `isActive = idleSeconds>=0 && idleSeconds<30`；`/api/status` 与 `/api/gateway/forced-pool/status` 新增 `runtimeServedActive`/`runtimeServedAgeMs`/`inflightKeys`/`inflightActiveCount`
- **③ 大脑扩参**：`SmartDispatcher.decide()` 增 `poolKeys`/`userIntent`，metrics 每候选增 `poolRank`/`inPool`，userPrompt 四段式，sysPrompt 加 7/8/9 三条硬规则（看懂用户的话 / 尊重池序 / 不瞎折腾）
- **④ servedKeyOf 回退**：用户级为空回退全局，解决 ownerId=0 请求「看不见」
- **验证**：调用中 `inflight=[9001::mock-model]`；刚结束 `active=true ageMs=600`；等 32 秒 `active=false ageMs=38986`；真实页面 JS `node --check rc=0`
- **PITFALLS**：新增 A38（绿灯无时效窗口）/A39（三态混用一个灯）/A40（大脑不看池序意图）/A41（用户级不回退全局）

## ✅ v1.316.1（后台白屏紧急修复 · 已构建/已推送/已 Release/✅ 已部署上线）
> 记录时间：2026-12-08 09:05 / 线上 version=1.316.1 healthy
- **现象**：后台服务商弹窗打开即 `Uncaught SyntaxError: Invalid or unexpected token (at admin:1753:5)` 整页白屏
- **根因**：v1.316.0 删重字段时把 AdminJs1.kt raw string 里的 JS 静默截断（`'+...+'` 少收尾引号）+ 多出一行只剩 ` '` 的空片段，且该行位于 `window._pvGpInit=(...,'')` 数组字面量内部
- **修法**：从备份取原完整行（269 字符）仅做 `pvMaxCtxLen`→`pvCtxLen` 等长替换（266 字符），补回 `'</div>'+` 闭合行
- **流程升级**：发布前必须校验「拼接后的真实页面 JS」：`curl / | 提取 <script> | node --check`，rc=0 才算过（PITFALLS A36）
- **台账**：commit 3885c45 / Release 473097113 / jar 40,482,269（sha256 b1ac9985…）

## ✅ v1.316.0（20 万 token 超限根治 + 服务商上下文合并 · 已构建/已推送/已 Release/✅ 已部署上线）
> 记录时间：2026-12-08 08:50 / 线上 version=1.316.0 healthy
- **根因**：`CapabilityRouter.contextFits` 只参与排序（把装不下的剔出候选），请求体从未被裁剪；`maxContextLen` 仅收缩输出 max_tokens，与输入无关
- **修法**：新增 `ContextTrimmer.kt` —— `trim()` 按 `window×0.90 − 预留输出` 算预算，保 system + 保最后一条，从最旧丢中间，仍超则截断最后一条；`forceFit()` 供上游 400/413 命中 `context length`/`maximum context`/`input tokens` 时按 ×0.6 再 ×0.5 强裁后重试
- **字段合并**：`contextLen` 与 `maxContextLen` 合一（界面只留 `pvCtxLen`，保存双写，读取 maxContextLen 优先回落 contextLen）
- **顺带修**：重试成功后 `isSuccess` 未重算导致「重试成功却判失败（日志『上游失败 code=200』）」
- **台账**：commit d5e6557 / Release 473087660 / jar 40,482,339（sha256 33182487…）

## ✅ v1.315.0（显式选模型脱离强制池 + 首页实时「正在调用」+ 命中按用户隔离 · 已构建/已推送/已 Release）
> 记录时间：2026-12-08 01:45
- **核心 bug ①**：`buildAttemptModels` 具体模型分支末尾有无条件 `if (forcedModels.isNotEmpty())` 把强制池插到候选最前，未区分 qtai-sj → 显式选模型被强制池接管
- **核心 bug ②**：请求循环 `poolExtended` 无条件追加 12 个测速排行模型 → 一次失败就换人
- **核心 bug ③**：`lastServedKey` 是 companion 全局单值 → 普通用户首页看到别人的模型
- **修法**：显式分支加 `model_failover_threshold`（默认 20）未达阈值直接 `return listOf(primary)`；循环加 `strictSingleModel` 短路；新建 `InFlightTracker`（ConcurrentHashMap + 剔 10 分钟僵尸）；`/api/status` 增 `inflight`/`inflightCount`/`modelFailoverThreshold`；companion 增 `lastServedByUser`/`servedKeyOf`；前端加 `inflightCard` + 1s 轮询
- **台账**：commit 2a8dc6b / Release 472719185 / jar 40,464,667

## ✅ v1.289（紧急安全修复：关闭开放注册 + 收紧管理接口权限 · 已构建/已推送/已 Release/✅ 已部署上线）
> 记录时间：2026-12-03 01:50 / 部署完成：线上 <香港服务器> 双端口 version=1.289（health 18889 / api/status 18080 均 ok，models_count=40）
- **攻击背景**：2026-12-03 00:31-01:01 攻击者 183.226.141.72 批量注册 probe\* 账号后经 `/api/linux/exec` 开 proot shell，还留下 `proot -R /data/qitong/linux/alpine /bin/sh -c head` 进程。
- **V1 关闭公开注册**：`/api/auth/register` 默认拒绝开放注册，仅邀请码或管理员 `allow_public_register=true` 可注册，杜绝「注册即得 shell」。
- **V2 Linux 接口仅管理员**：`/api/linux/distros|create|exec|sessions|delete` 全部加 `role=="admin"` 校验，普通用户无法再经 proot 开 shell。
- **V3 配置接口仅管理员**：`/api/config` GET 加 admin 校验，普通用户不再能读到服务商/密钥/余额等全局配置。
- **版本号 5 处同步 1.289**：build.gradle.kts / Models.kt / Main.kt(文件头+health+backup导出+api/status 4处) / WebUi.kt VER
- **Git**：commit b79974f / tag v1.289 / origin/master 已推；GitHub Release 已建（releases/tag/v1.289）
- **验证**：线上 health version=1.289、models_count=40；公开注册返回「系统已关闭公开注册」；/api/config 未登录返回「请先登录」；服务器磁盘 71%（15G 空闲）健康

## ✅ v1.288（实测通道回写：checkbox 勾选状态与测速结果对齐 · 已构建/已推送/已 Release/✅ 已部署上线）
> 记录时间：2026-12-02 / 部署完成：线上 <香港服务器> 双端口 version=1.288（health 18889 / api/status 18080 均 ok，models_count=40）
- **AdminApi.providerToMap 补四字段**：`supportsVision/Audio/Video/Tool` 输出给前端，模型编辑弹窗 checkbox 勾选状态不再丢失
- **测速结果回写 AiModel.supports\***：`speedTestOneModel` 末尾将实测通过通道 `database.updateModel(model.copy(supportsVision = visionOk, ...))`，仅任一字段与实测不一致才写，日志 `[SpeedTest] 回写实测通道`
- **版本号 7 处同步 1.288**：build.gradle.kts / Models.kt / Main.kt(横幅+health+backup导出+api/status) / WebUi.kt VER / README changelog / Database.kt seedUpdateLogs
- **Git**：commit cb2c3c1 / tag v1.288 / origin/master 已推；GitHub Release 已建（https://github.com/qtgf520/Docker-qitong-ai-gateway/releases/tag/v1.288）；gitcode 镜像仓库 403 只读跳过
- **验证**：线上 health version=1.288、models_count=40、running=true；服务器内存治理（旧 jar 备份留 1 + image prune 回收 41MB）

## ✅ v1.287（QQ 机器人 ignoreSelf 修正 + 测速排行通道显示 + 强制池防死锁 · 已构建/已推送/已 Release/✅ 已部署上线）
> 记录时间：2026-12-02 / 部署完成：线上 <香港服务器> 双端口 version=1.287（health 18889 / api/status 18080 均 ok，models_count=40，uptime≈72871s）
- **QQ 机器人 ignoreSelf 修正**：`QqBotManager` 改用 `bot.botOpenid` 比较（原用 userId 导致机器人回复自己消息）
- **测速排行通道显示**：AdminJs2.kt 全部按实测结果渲染（绿=通/红=不通/灰=未测），不再因 `!supportsVision` 等能力声明隐藏通道图标；`var mk = (last && m.lastHealthy) ? (m.lastChannelMask||0) : 0` 一行控制全部 5 个通道
- **AdminApi.speedTestOneModel 全通道测速**：不再依赖 `model.supportsVision/Audio/Video/Tool` 声明，每次测速跑全部 5 个通道探针（文本/图片/语音/视频/工具），结果写入 channelMask 与 channelCount
- **GatewayProxy.buildAttemptModels 强制池 10 次上限**：`forcedModels.take(10)`，超出后跳出并追加 `GatewayScheduler.getSortedModels` 测速排行兜底，防止强制池内模型全挂时无限循环卡死
- **版本号 6 处同步 1.287**：build.gradle.kts / Models.kt / Main.kt(启动横幅+health返回) / WebUi.kt
- **文档**：README 更新日志段落（v1.287）；CHANGELOG 已由 commit b01e0d7 更新
- **Git**：commit 1d171f2（代码修复）/ tag v1.287 / commit b01e0d7（CHANGELOG）/ HEAD=b01e0d7 origin/master 同步 / git status 干净
- **验证**：线上 health 返回 version=1.287、models_count=40、running=true；admin 页面可达

## ✅ v1.285（测速目标全生命周期 + 模型类型标记 · 已构建/已部署上线）
> 记录时间：2026-12-01 12:2x / 部署完成：2026-12-01 20:5x（香港 <香港服务器>）
- **工具通道**：`AiModel.supportsTool` + `models.supports_tool`（DDL/迁移/CRUD 全链路），`ChBit.TOOL=16`
- **探针**：`probeModality(..., "tool")` 用必调函数 `get_time` + `tool_choice=auto` 真实判定，非 2xx 判不通
- **测速排行**：新增「类型」列（文本/图片/语音/视频/工具，三态着色）+ 模态列 🛠
- **CRUD**：行内 测速 / ✏️编辑 / 🗑删除；顶部「➕ 添加测速目标」
- **新接口**：`POST /api/speedtest/targets`（不存在自动入库再测）；`/api/speedtest/one` 支持 `autoAdd`
- **机器人/智能体**：`speedtest_rank` 输出带类型标记，可直接答「哪些模型支持工具调用」
- **文档**：`docs/测速排行与模型类型指南.md` 新增；README / DEV_GUIDE / 本文件同步
- **备份**：`backup/备份_20261201_1203_v1285前`（改前 11 个文件）
- **验证**：`gradle compileKotlin` PASS

## ✅ v1.284（微信渠道接入 AgentRunner · 已构建/已推送/已 Release/✅ 已部署上线）
> 记录时间：2026-11-30 08:12 / 部署完成：2026-11-30 18:1x（香港 <香港服务器>）
- **部署验证全部通过**：jar MD5 `61382a6b01c2dce1f401909fe2ad0175` 双侧一致；容器 `Up (healthy)`；
  18889/health 与 18080/api/status 双端 version=1.284；外网 `<香港服务器>:18889/health`、`:18080/admin` 均可达且页面含 v1.284；
  jar 内 agent 包 4 主类（AgentRunner/AgentStats/AgentTurn/AgentEvent）完整；7 步存储治理后磁盘 16G 可用（70%）、内存释放约 500M
- **仍未做**：v2 灰度端到端八项对照（agent.engine=v2），线上当前仍为默认 v1，零回归
- `WeixinBotManager.runWxAgentV2()`：agent.engine=v2 时走统一 AgentRunner，默认 v1 零变更
- 修复 QQ+微信双侧「上下文重复注入」：callModel 中 hist 剔除本轮 userText，messages 全量追加（QQ 2853-2861 / WX 1308-1316）
- ToolTagParser.parse 主路径委托 SandboxEngine.parseCalls（支持 8 种线上格式），原正则降为兜底
- 清理 src/main/kotlin 下 10 个误落 .bak 文件 → backup/（DEV_GUIDE 规范）
- 限额核验：forQq/forWx 的 30轮/900s/8工具/20s心跳 与 AgentLimits 逐项对齐
- 版本号 6 处升 1.284：build.gradle.kts:10 / Models.kt:199 / Main.kt:258,3776,4620 / WebUi.kt:12
- 产物：qitong-gateway-server-1.284.jar（38M）；源码包 QiTongGateway-Docker-src-v1.284.zip
- Git：commit d3701c6 / tag v1.284 / Release 已发
- 待办：线上部署 & v2 灰度端到端验证（确认断链率 vs v1）

# TASK_STATE · P0-A/B/C + P1 稳定性三连（v1.235 已上线）+ v1.236（已构建/已推送/待部署）

## ✅ v1.236（对齐 AstrBot 的三件事，代码已 push，线上待部署）
- 模型 -1 永久免费：列表徽章「永久免费」+ 编辑弹窗三个快捷键（-1 / 0 / 1）；计费侧本就 -1→0 不扣费，之前只是显示成"默认价"让人以为没设置成功
- 插件：新增「🔗 从 URL 安装」（GitHub 仓库自动转 archive zip，zip 直链也行，单层目录自动拍平），并修中文插件名被压成 ___ 互相覆盖的 bug
- 插件在 QQ / 微信渠道真正生效（原先只接了 Telegram，等于白装）
- 官方插件市场：market/plugins.json + 3 个可用插件（签到/摸鱼/夸夸），后台市场默认地址指向本站
- 服务商「官方预设」一键填：DeepSeek/智谱/Kimi/百炼/硅基流动/火山/ MiniMax/千帆/混元/OpenRouter/OpenAI/Ollama
- 人格模板：QQ/微信 bot 设置里五个一键人格（小助理/鲸鱼娘/工程师/温柔陪聊/毒舌搭子）

## ✅ P1-1 发送幂等（v1.233，commit 见下）
- `http/SendGuard.kt`：同 (渠道,目标,msgId,内容哈希) 5 分钟内只发一次；QQ dispatch 分段发送前守卫
- 目的：修「同一条消息回两遍」

## ✅ P1-2 长任务不再被 90s 砍断（v1.234）
- 看门狗 90s → `AgentLimits.MAX_SECONDS_QQ/WX = 300s`（chat 600s），超时保留阶段结果并提示「回继续」
- 长任务心跳：超过 60s 每 60s 推「⏳ 还在处理（第N步）」
- QQ 模型单轮 read/call 超时 60s → 120s（慢模型不再被误杀）

## ✅ P1-3 掉线自愈 + 重复消息根因（v1.235）
- `http/InboundGuard.kt`：同渠道同 msgId 只处理一次（QQ dispatch / 微信 handleMessage 入口）
- 微信长轮询单实例化：`WeixinGatewayClient.stop()` 中断旧线程；`stopBot` 等旧线程退出（≤3s）
- 微信看门狗 60s → 30s 巡检 + 连续 2 次异常才重连（避免双连接并发收消息）
- 微信客户端 backoff 保持 2s→60s，成功即重置

> 记录时间：2026-11-22 02:32
> 状态：✅ 全部完成并上线，收尾清理完毕

## ✅ P0-A 记忆自动检索（已上线）
- commit `18dc3c2`（含 P0-A + P0-B 代码 + TASK_STATE 首版）
- `KBEngine.search` BM25 检索 topK=3 + score>=0.35 + 缓存 5min
- 三渠道（chat/qq/weixin）接入，命中【相关记忆】注入
- 线上验证：`[MemoryRetriever] hits=2 top=1.73 cost=18ms`

## ✅ P0-B AgentRunTracker 持久化（已上线）
- commit 同 `18dc3c2`
- `agent_runs` 表 + `upsertRun/listRunsByStatus/markRunsInterrupted`
- 启动时 running→interrupted（本地冒烟验证：`chat-test-crash-1` 重启后变 interrupted 并被查询到）
- `/api/agent/runs?include=interrupted` 支持

## ✅ P0-C Agent 循环统一限额（已上线）
- commit `cd2454d`（feat(agent): P0-C 单轮工具预算/总预算/轮数常量，4 files +94/-6）
- `AgentLimits.kt`：MAX_ROUNDS_QQ=20 / MAX_ROUNDS_WX=20 / MAX_ROUNDS_CHAT=8 / MAX_TOOLS_PER_ROUND=8 / MAX_TOOLS_PER_RUN=24
- 三渠道循环：take(MAX_TOOLS_PER_ROUND) 单轮截断 + skippedCount + runToolCount 总预算跳出 + 轮数常量引用

## ✅ 线上发布记录（服务器 <香港服务器> <部署目录>）
| 版本 | 发布 | 容器 | 备份 jar |
|---|---|---|---|
| P0-A v1.231 | DEPLOY_OK | healthy | qitong-gateway.jar.bak.1795283247 |
| P0-B v1.231 | DEPLOY_OK | healthy | qitong-gateway.jar.bak.1795284299 |
| P0-C v1.231 | DEPLOY_OK | healthy | qitong-gateway.jar.bak.1795285641 |

## ✅ Git
- 远端 master = `cd2454df897e0febbc6ef398f4809cff75d1a9c7`（直连 push 成功 a2ce87d..cd2454d）
- 本地 HEAD：`cd2454d`

## ✅ 清理
- 本地 18094 冒烟实例已 kill（PID 2465 / 1499，剩余 0）
- /tmp/smoke_p0b /tmp/smoke_data 已删除
- 编译/发布/冒烟临时日志已清理

## 下一步
- push 已直连完成无需中转；后续新需求直接开发
---

## 🔧 v1.318.12（2026-12-27）单选模型失败重试无效 / 最终返回空白

### 需求
用户：单独选某模型时，模型不行 → 等待重试没效果 → 最终返回空白。要求对齐 Android APP（v3.18.51）的强制切换/单选/qtai-sj。

### APP 侧对照取证（app621）
- `KeyPoolManager.executeWithKeyRotation`：同 key 内层重试默认 2；`backoffMs = 600ms << (attempt-1)` 上限 4000；429 等 `min(backoff, 2500)`；401/403/402 立刻换 key。
- `GatewayForegroundService`：`getSameModelRetry()`=2、`getRateLimitRetryDelayMs()`=2500、`getKeyRetryDelayMs()`=600、`getAutoFailover()`=false。
- `OpenAiStreamCompat`：上游忽略 stream=true 回 JSON → `chatCompletionJsonToSse` 本地转 SSE（Docker 版此前完全没有）。

### Docker 侧五处缺陷（已修）
| # | 缺陷 | 修法 |
|---|---|---|
| A | 全部失败兜底 SSE 写裸 JSON（缺 `data: ` 前缀）→ 空白 | 改成 `data: <json>\n\n` |
| B | `lastUpstreamCode` 类级 `@Volatile` 被并发请求污染 | 改 `AttemptOutcome` 按请求传递；类级字段删除；新增局部 `finalUpstreamCode` 供冷却分类 |
| C | 严格单模无同名通道时无备选；默认值偏保守 | `same_model_retry` 1→2 (0..4)、`upstream_retry_delay_ms` 1500→600；兜底提示带真实状态码+原因 |
| D | 上游回普通 JSON 给 SSE 客户端 → 空白 | 新增 `respondSse` + `chatCompletionJsonToSse`（含 tool_calls-only） |
| E | 预读 `preBytes` 未计入 `downloadBytes` | `downloadBytes += preBytes.size`；JSON→SSE 分支补 traffic |

### 版本
- `build.gradle.kts` / `Models.kt`：1.318.11 → **1.318.12**

### 备份
- `/storage/emulated/0/Download/QiTongGateway-backup/备份_20261227_2300_v131811前_src_main_kotlin_com_qitong_gateway_http_GatewayProxy.kt.bak`
- 同前缀 KeyPoolManager.kt / Models.kt / build.gradle.kts
- 文档备份：`备份_<TS>_v131812前_{DEV_GUIDE.md,README.md,TASK_STATE.md}.bak`

### 待办（收尾）
编译 → 部署 → Git/tag/Release → 手机备份四件套 → 存档

### ✅ 收尾完成（2026-12-27 23:35）
- 编译：EXIT=0（4m28s，文案微调后二次 1m24s）
- 部署：线上 version=1.318.12，jar sha256 `c194e00b...28fad5` 双吻合，容器 healthy
- Git：master `fc7b240`、tag `v1.318.12`、Release 499703253
- 备份：DockerQiTongGateway-v1.318.12-{src,jar,bundle}.zip + .sha256（留 12/11/10）
- 冒烟：兜底 SSE 带 `data: ` 前缀 ✅ / JSON→SSE 本地转换 ✅

---

## ✅ v1.318.13（2026-12-28）MCP 账号授权码 / 权限分级 / 后台管理

### 需求（练桐原话要点）
1. MCP key 验证 → 用账号下 6 位数字验证，验证后每次发话自动带上下文
2. MCP 工具全部可添加删除，后台加 MCP 管理开关，显示包含哪些工具
3. QQ 绑定码 → 改成「账号授权码绑定」，群里直接发码即可绑定
4. 后台全部设置按用户权限（6 位码 / key）分级操控，添加删除编辑批量都要有
5. MCP 功能要在首页标记「本站支持 MCP 对接」，每个节点下都支持

### 实现
| 模块 | 改动 |
|---|---|
| `McpServer.kt` | `handle(database, body, userId, isAdmin, anonymous, accountLabel)`；全局开关校验返 -32003；`instructions` + `_context` 注入；`toolsArray(isAdmin, anonymous)` 按身份裁剪；新增 `isReadOnlyTool()` / `accountContext()` |
| `Main.kt` | 新增 `McpAuth` data class + `resolveMcpAuth()`（6 位码 → sk- Key → 会话 → 匿名只读）；两处 `/mcp`（Web 18080 / 网关 18889）统一鉴权；新增 7 个端点；`/api/me/bind-code` 改长期授权码 |
| `Database.kt` | 新建 `mcp_tokens` 表 + 6 个方法：`ensureMcpToken` / `getMcpTokens` / `resolveMcpToken` / `setMcpTokenEnabled` / `deleteMcpToken` / `rotateMcpToken` |
| `SandboxEngine.kt` | `fn.contains("__")` 动态 MCP 工具权限提级 `user/modify` |
| `QqBotManager/WeixinBotManager/MessagePipeline/PipelineGate` | 支持「账号授权码 / 授权码 / 绑定码」三种前缀，优先 `resolveMcpToken`，旧一次性码保留回落 |
| `AdminJs1/3/6.kt` | MCP 页重建（服务卡片 + 工具总览 + 授权码卡片 + 全选批量）；个人中心改「账号授权码」；首页节点加 MCP 对接徐章 |

### 新增端点
- `GET/POST /api/mcp/settings` — 管理开关 + 统计
- `GET /api/mcp/tools-all` — 164 个工具全量
- `GET/POST /api/mcp/tokens`、`POST /api/mcp/tokens/toggle`、`DELETE /api/mcp/tokens/{code}`
- `POST /api/mcp/batch` — action=enable/disable/delete
- `GET /api/mcp/nodes` — 各节点 /mcp 地址

### 三级工具数
匿名只读 **38** < 普通用户 **65** < 管理员 **164**

### 发布数据
- GitHub：master `9ee1e02a`、tag `v1.318.13`、Release `500374500`
- 本地 HEAD：`08a4a1be`（tree `7019a001` 与远端 `9ee1e02a` 完全一致）
- 线上：`version=1.318.13`、jar sha256 `2ec01e8ec5b166725fbcf64e667b7aabb3c6fb94c3f5f817cc0a4c813bc1efa0`、容器 healthy
- 备份四件套：`DockerQiTongGateway-v1.318.13-{src,jar,bundle}.zip` + `.sha256`

### 验证
- 本地冒烟 28 项全绿（独立 DB `/tmp/smoke131813`）
- `scripts/check_adminjs.py` 通过；`tools/check_admin_js.py http://127.0.0.1:18093` 通过（511119 字符）
- 三次编译：失败（Long/Int 比较）→ 成功 4m22s → 成功 2m40s → 成功 1m13s（accountContext if/else 修复）

### 本轮新踩坑
- 见 PITFALLS.md **A86**（sdcard 仓库 `reset --hard` 拖坏工作区）与 **A87**（jar mtime 比源码旧误报）

---

## ✅ v1.318.14（2026-12-28）官网首页恢复 + 入口纯前端分流

### 起因
练桐反馈「官网首页 和 SOCKS5 代理绑定服务商 多选绑定 节点 好像没了 是不是被和谐了」。取证后分成两件事：
- **官网首页 = 真回归**：v1.313「页面层不再鉴权」把 `get("/")` 改成直接发 `WebUi.devHtml()`，`landingHtml()` 从此无人调用（死代码）。
- **代理绑定服务商多选 + 节点 = Docker 版从未实现**：`Socks5SocketFactory` / `UpstreamClient.setProxy` 都在，但 `setProxy(` 全库 0 处调用；Git 查全历史（`-S'socks5'`、`-S'setProxy'`、`-S'proxyHost'`）全只命中 `a625fada`（v3.18.22 开源导入）。APP 端有（ProxyProfile + 关于页代理设置按钮）。

### 本轮（A 阶段）实现
| 文件 | 改动 |
|---|---|
| `WebUi.kt` | 新增 `portalHtml()` 纯前端分流门户（有 qt_token → /admin，无 → /landing，无 JS 时给两个按钮）；官网首页补「MCP 工具对接」卡片 + 「✅ 支持 MCP 对接」徐章；机器人卡片补说明 |
| `Main.kt` | 新增 `get("/landing")` 返回 `WebUi.landingHtml()`；`get("/")` 改返回 `WebUi.portalHtml()`（仍零服务端鉴权，遵守 v1.313 铁律） |
| `Models.kt` / `build.gradle.kts` | 1.318.13 → **1.318.14** |
| `Database.kt` / `README.md` | 补 v1.318.14 更新日志 |

### 验证
- 编译 BUILD SUCCESSFUL 3m16s（EXIT=0）
- 本地冒烟（/tmp/smoke131814，WEB_PORT=18094）：`/` 200 含 `location.replace`/title「綦桐AI网关」；`/landing` 200 8398B title「綦桐AI网关 · AI API 中转与管理平台」；`/admin` 200 634609B；`/api/status` version=1.318.14
- JS 校验：`scripts/check_adminjs.py` 全通过；`tools/check_admin_js.py http://127.0.0.1:18094` 511119 字符通过
- 线上：version=1.318.14、jar sha256 `6a40c78e...70874d0a` 双吻合、容器 healthy；线上 `/` 门户、`/landing` 200 8389

### 发布数据
- GitHub master `345659a`（本地 `f6d5154e`，tree `c1f381a4` 与远端一致）、tag `v1.318.14`、Release `500506989`
- 四件套：`DockerQiTongGateway-v1.318.14-{src,jar,bundle}.zip` + `.sha256`

### 下一步（B 阶段，待做）
代理（HTTP/HTTPS/SOCKS5）绑定服务商多选 + 面板管理页，把 APP 的代理体系搬到 Docker 版。
