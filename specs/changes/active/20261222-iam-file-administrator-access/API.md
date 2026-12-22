# 既有文件接口的授权增量

沿用 [FC1](../../archive/2026/20261216-framework-file-center/API.md) 及 [文件中心](../../../current/framework/file-center/SPEC.md) 的方法、路由、信封、字段和错误码。浏览器仍从 `/api/file/v1/platform` 查询 files、统计、policies、storages 和配额，按会话和 operations 交集展示管理入口。

IAM 在线核验的 SYSTEM 直接分配仅可为 `iam-platform:file-policy:update` 与 `iam-platform:file-storage:create`、`update`、`quota` 提供额外资格。内部 Result 的 explicit 保持表示本次高风险操作的额外资格通过，不授予迁移、代管内容或任何组织范围。平台头像仅在来源授权通过时进入目录，文件名和敏感标签仍按来源裁剪。
