# v1.318.22

## 修「别人公用的模型不显示」
- 根因：`Database.getVisibleModels` / `getVisibleProviders` 的 SQL 只有 `owner_id=0 OR owner_id=?`，把 `is_public=1` 的别人资源全部漏掉。
- 线上实证：5 条公用模型里 owner_id=0 仅 1 条（正好是用户看到的「系统那一 个」），其余 4 条 owner=1 全被挡住。
- 修法：两条 SQL 补 `OR is_public=1`；系统服务商 owner_id=0 不再要求 P_MANAGE 才可见。

## 回退 v1.318.21 的过度收紧
- 普通用户 / 代理 **可以**把模型设公用，**也可以**单独授权给指定用户。
- `AdminApi.saveModel` / `saveProvider` 删除越权判定；共享字段按提交落库；只能改自己的资源仍受 `canManageResource` 限制。
- 前端恢复公用勾选框 + 授权多选（对所有人可见）；批量设公用不再拦。
- 新增 `GET /api/users/brief`（只回 id/username/displayName）供普通用户授权选人。

## 遗留修复
- `ContextTrimmer`：4096 视为未声明占位值，服务商有上限按上限、否则跳过裁剪。
- `UpstreamClient`：HTTPS 代理不再无条件 trust-all，改为 `proxy_trust_all_certs=true` 才放行。
