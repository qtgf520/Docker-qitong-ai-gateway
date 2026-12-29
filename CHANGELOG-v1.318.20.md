# v1.318.20 — 修「选了服务商仍报缺少服务商」：前端 api() 字符串 body 未带 Content-Type

## 问题
弹窗里「所属服务商」已选（綦桐合作商1rrx P2）、API Key 也填了，点保存仍弹「缺少服务商（请先在弹窗里选择所属服务商）」。

## 根因（不是服务商的问题）
1. 前端 `api()` 只有在 `typeof body === 'object'` 时才 `JSON.stringify` 并加 `Content-Type: application/json`；
   而 `mkEditKey` 等 9 处调用传的是 `body: JSON.stringify(body)`（**字符串**）→ 请求没有 JSON 类型头。
2. 后端 Ktor `call.receive<JsonObject>()` 反序列化失败，被 `runCatching{}.getOrElse{ buildJsonObject{} }` 吞掉 →
   空对象 → `providerId=0` → 返回「缺少服务商」。
3. 之前 curl 烟测能过，是因为脚本手动带了 Content-Type，掩盖了浏览器端真因。

## 改动文件
- `AdminJs1.kt` — `api()` 增加字符串 body 分支，补 `Content-Type: application/json`
- `Main.kt` — 新增 `ApplicationCall.receiveJsonObjectLoose()`（自读字节 + `Json.parseToJsonElement`，兼容二次字符串化 JSON，解析失败不抛 500）；全部 `call.receive<JsonObject>()`（172 处）统一改走它
- `model/Models.kt`、`build.gradle.kts` — 版本号 1.318.20
- `db/Database.kt` — 更新日志种子新增 v1.318.20
- `README.md`、`TASK_STATE.md`

## 连带修好（同一写法共 9 处曾静默失败）
多key 添加/编辑 Key、积分池保存、agent-v2 状态与试跑、记忆批量删除。
