# 租户端直接切换组织

租户以当前有效账号会话切换所属有效组织，无需重复输入密码；Auth重新解析目标成员并建立独立会话，浏览器刷新全部身份与权限上下文。平台端不提供组织切换。

这是已验收开发基线。正式发布仍受独立性能专项和目标环境验收约束，归档不表示生产已经部署。

- [当前规格](./SPEC.md)
- [会话账本](../session-ledger/README.md)、[同源登录](../same-origin-login/README.md)
- [归档变更](../../../changes/archive/2026/20261112-security-tenant-organization-switch/README.md)、[接口契约](../../../changes/archive/2026/20261112-security-tenant-organization-switch/API.md)、[最终验收](../../../changes/archive/2026/20261112-security-tenant-organization-switch/LEDGER-F14-RECOVERY-AT-ONLY.md)
- [独立性能门禁](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance)、[目标环境发布验收](../../../changes/active/20261031-security-same-origin-release-acceptance/README.md)

所有者：IAM负责组织关系与目标成员；Auth负责严格认证、幂等签发和权威会话；BFF负责绑定、事务与Cookie；Gateway和管理宿主负责上下文隔离。
