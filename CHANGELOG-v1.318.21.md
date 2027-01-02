# v1.318.21 — 模型/服务商共享权限收紧：普通用户与代理不能共享给其他用户

## 需求
模型 / 服务商，普通用户和代理不能单独共享给其他用户。

## 根因
模型编辑弹窗的「公用（所有用户可见可用）」勾选框与「授权用户（Ctrl 多选）」下拉对所有人开放，
任意用户/代理都能把私有模型一键设成公用或授权给他人；后端 `AdminApi.saveModel` 没有任何校验，照单全收。
服务商侧同样（服务商承载 apiKey 通道，设为公用等于把渠道共享全站）。

## 改动文件
- `http/AdminApi.kt` — `saveModel`：非管理员（role != admin，含 user 与 agent）提交 `isPublic=true`（库内原本非公用）
  或 `authorizedUsers` 里出现库内原本没有的新用户 → 返回 -2 拒绝；非管理员提交的 isPublic / authorizedUsers 一律按库内原值落库
- `http/AdminApi.kt` — `saveProvider`：非管理员不得把自己的私有服务商改成公用（-2），isPublic 按原值落库
- `Main.kt` — `POST /api/models`、`POST /api/providers` 对 -2 回 403 明确中文原因
- `AdminJs2.kt` — 模型弹窗按角色隐藏「公用」勾选框与「授权用户」下拉，改显示提示；
  批量「批量设公用」非管理员弹提示拦截；提交体缺控件时回填库内原值（避免误清空）
- `AdminJs1.kt` — 服务商弹窗同样按角色隐藏「公用」勾选框
- `model/Models.kt`、`build.gradle.kts` — 1.318.21
- `db/Database.kt` — 更新日志种子新增 v1.318.21
- `README.md`、`TASK_STATE.md`

## 管理员不受影响
仍可设公用、可授权任意用户；普通用户/代理只能自己用自己建的模型与服务商。
