# v1.318.18 — 修「多key 添加提示无服务商」+ 多key 对普通用户开放

## 问题
点「+ 添加 Key」直接弹提示、弹窗打不开；普通用户进来的多key 页根本没有服务商可选。

## 根因
1. `mkEditKey` 多余的硬拦：未在页面上方选服务商就 `toast('请先在上方选择服务商')`，而弹窗自身已有服务商下拉。
2. 服务商下拉数据源用 `/api/providers`（管理权限可见集），线上服务商全为管理员私有 → 普通用户空数组。
3. 用户壳没有「多key」入口（`multikey` 被 DEV_PAGES 隐藏）。

## 改动文件
- `http/MultiKeyManager.kt` — 新增 `usableProviders` / `canAttachTo`；`saveKey` 服务商存在性与可挂校验
- `Main.kt` — 新增 `GET /api/multikey/providers`（最小字段、零敏感）
- `AdminJs12.kt` — 数据源切换、去掉硬拦、空态引导卡片、`mkReloadProviders()`
- `WebUi.kt` — 用户壳侧栏新增「多key」入口
- `AdminJs1.kt` — `multikey` 移出 DEV_PAGES
- `db/Database.kt` — 更新日志种子新增 v1.318.18
- `model/Models.kt`、`build.gradle.kts` — 版本号 1.318.18
- `README.md`、`TASK_STATE.md`

## 验证
- admin `/api/multikey/providers` = 13 条；user18 = 1 条（P2，不再空）
- user18 加 P2 → 成功；加 P6 → 403「无权给该服务商添加 Key」；9999 → 「服务商不存在」；缺 providerId → 「缺少服务商」
- 页面拼接 JS `node --check` 通过（545890 字符）
- 编译 BUILD SUCCESSFUL 3m42s，jar sha256 `ce31be59…`
