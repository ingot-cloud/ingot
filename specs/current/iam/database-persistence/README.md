# IAM 数据结构与关系持久化

manifest 管理 IAM 共库的 67 张表和 570 个字段，其中 56 张由 IAM 维护，11 张由框架模块维护。中文说明在权威 DDL 维护，关系保存按差量执行。委派接收成员关系使用 IAM Leaf 显式主键。下载任务表 `iam_download_task` 归 [公共下载中心](../../framework/download-center/README.md)。成员导入任务表 `iam_member_workbook` 归 [租户成员](../tenant-members/README.md)。部门导入任务表 `iam_department_workbook` 归 [租户部门](../tenant-departments/README.md)。

- 负责人：jy；当前基线日期：2026-12-22。
- 关联模块：`ingot-iam-provider`、`ingot-security-credential-data`、`ingot-id`、`ingot-file-client`。
- [当前结构与写入规则](SPEC.md)
- [数据库初始化及依赖库脚本索引](../../../../databases/README.md)
- [数据字典](../../../../docs/modules/iam/DATA-DICTIONARY.md)
- [主键与索引评估](../../../../docs/modules/iam/DATABASE-REVIEW.md)
- [字段说明与关系写入验收](../../../changes/archive/2026/20261020-iam-schema-relations/README.md)
- [接收成员主键与密码索引验收](../../../changes/archive/2026/20261020-iam-recipient-primary-key-password-index/README.md)
- [租户角色分配覆盖索引实现与迁移验证](../../../changes/archive/2026/20261109-iam-post-login-read-performance/VALIDATION.md#2026-11-10-租户分配列表-10-万条分页)
- [037 运行库列顺序和分页现场验证](../../../changes/archive/2026/20261110-iam-post-login-release-acceptance/VALIDATION.md)

- [按资源存储的租户字段策略](../tenant-field-policy/SPEC.md)


## 安全变更结果

`iam_security_mutation` 记录固定安全操作、账号或原租户范围、请求摘要、执行代次、UTC 租约与截止，以及 `COMMITTED` 或 `ROLLED_BACK` 结果。表内不保存密码、令牌、Cookie 或业务载荷。初装已包含该表。存量库按顺序核对 [039 表结构](../../../../databases/iam/migrations/039_security_mutation_result.sql)和 [047 终态确认](../../../../databases/iam/migrations/047_security_retention.sql)。Auth 的九张账本表归 Auth 库，独立于 IAM 的 67 张表。

IAM业务事务在fence约束下写本地结果，Auth根据受认证结果查询推进凭据/正式撤销范围并可靠恢复；未知结果保持阻断，不删结果或清Auth栅栏冒充回滚。结构与安全门禁详见[会话账本](../../security/session-ledger/SPEC.md)。

[字段加密与索引](../../security/data-crypto/SPEC.md) · [新库验收记录](../../../changes/archive/2026/20261214-security-data-crypto/phases/VALIDATION.md)
