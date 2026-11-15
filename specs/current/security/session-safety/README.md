# 会话安全与并发管理

sid会话、AT/RT撤销、强制下线与并发策略统一以Auth持久事务账本为权威。资源服务同时校验实际AT和当前在线身份；存储故障503，无JWT-only/旧Redis宽限。管理面继续归平台安全中心。

- [会话与管理规格](./SPEC.md)、[持久账本](../session-ledger/README.md)、[组织切换](../tenant-organization-switch/README.md)
- [平台管理面精确权限](../../iam/platform-capabilities/SPEC.md)、[业务授权执行](../../framework/authorization-execution/README.md)
- [组织切换与账本归档](../../../changes/archive/2026/20261112-security-tenant-organization-switch/README.md)、[最终验收](../../../changes/archive/2026/20261112-security-tenant-organization-switch/LEDGER-F14-RECOVERY-AT-ONLY.md)

Auth负责会话/密钥/撤销事实，IAM负责账号业务变更与结果，BFF负责Cookie与事务编排，Gateway/资源服务负责权威校验，安全中心负责授权管理界面。独立性能与目标环境发布验收未通过，正式发布继续阻断。
