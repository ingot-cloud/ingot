# 持久化安全会话账本

Auth事务账本是OAuth授权、会话代次、token生效、幂等与撤销的唯一权威。Redis仅保存可重建的非敏感派生数据，故障或回滚不能证明身份有效。

本能力为已验收开发基线；性能和目标环境尚未通过，正式发布继续独立阻断。

- [刷新与 JDBC 分段计时验证](../../../changes/archive/2026/20261231-security-ledger-observability/VALIDATION.md)
- [大组分批回收及超时隔离验证](../../../changes/archive/2026/20261231-security-ledger-retention/VALIDATION.md)
- [首装收尾与长期回收验证](../../../changes/archive/2026/20261230-security-storage-closeout/VALIDATION.md)
- [当前规格](./SPEC.md)、[会话管理与并发](../session-safety/SPEC.md)、[同源登录](../same-origin-login/SPEC.md)
- [迁移与运维](../../../../databases/auth/README.md)、[IAM持久化](../../iam/database-persistence/SPEC.md)
- [归档变更](../../../changes/archive/2026/20261112-security-tenant-organization-switch/README.md)、[最终证据](../../../changes/archive/2026/20261112-security-tenant-organization-switch/LEDGER-F14-RECOVERY-AT-ONLY.md)
- [调度与容量验证归档](../../../changes/archive/2026/20261115-security-session-ledger-performance/README.md) · [独立性能门禁](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance)、[目标环境验收](../../../changes/active/20261031-security-same-origin-release-acceptance/README.md)

所有者：Auth维护权威账本与密钥，IAM维护账号业务变更结果，BFF/Gateway/资源服务通过受认证内部通道访问。
