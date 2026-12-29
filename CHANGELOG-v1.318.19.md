# v1.318.19 — 彻底修：多key 添加 403「缺少服务商」

## 问题
用户反馈 v1.318.18 后点「+ 添加 Key」仍提示缺少服务商、就是添加不了。

## 取证
线上 `docker logs` 21:25:17~21:27:16 共 9 次 `POST /api/multikey/keys` → HTTP 403：请求确实发出，被 v1.318.18 新加的校验拦住。

## 根因
v1.318.18 的 `usableProviders` 把「可用服务商」按「该用户有可见模型」收紧，线上 13 个服务商 owner 为 1/16/36，普通用户可见模型极少 → 下拉近乎空 → providerId=0 或选了不可用服务商 → 403。

## 改动文件
- `http/MultiKeyManager.kt` — `usableProviders`：admin 全量 / 非 admin 全部「已启用」服务商（去掉模型可见性过滤）；`saveKey` 删掉 `canAttachTo` 权限校验（不再 403），仅保留「服务商必须真实存在」硬校验
- `AdminJs12.kt` — `mkEditKey(id,_retry)` 列表空时自动先拉 `GET /api/multikey/providers` 再开弹窗；空态文案改为「当前没有任何「已启用」的服务商…」+ 刷新按钮
- `model/Models.kt`、`build.gradle.kts` — 版本号 1.318.19
- `db/Database.kt` — 更新日志种子新增 v1.318.19
- `README.md`、`TASK_STATE.md`

## 验证（本地烟测 18095，v1.318.19）
- user18 `/api/multikey/providers` 返回 11 个已启用服务商
- user18 `POST /api/multikey/keys` providerId=2 → code 0「已添加」id=3
- 缺 providerId → 「缺少服务商（请先在弹窗里选择所属服务商）」；providerId=9999 → 「服务商不存在（可能已被删除），请重新选择」
- 页面拼接 JS node --check 语法校验通过（`scripts/check_adminjs.py`）
