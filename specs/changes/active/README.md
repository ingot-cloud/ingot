# Active Changes

本目录保存正在规划、评审、实施或验证的变更。

创建规则：

```text
<YYYYMMDD>-<domain>-<feature>
```

开始实施前，change 必须具备 `README.md`、`REQUIREMENTS.md`、`DESIGN.md` 和 `TASKS.md`，且状态为 `approved`。

当前变更（以各目录 README、任务与最新暂停记录为准）

- [平台头像目录与文件管理授权](./20261222-iam-file-administrator-access/README.md)（validating，按有效角色调整文件治理资格）

- [文件管理分片可用性](./20261222-framework-file-multipart-availability/README.md)（validating，文件列表提供分片状态，关闭时本人会话查询返回空页）

- [文件服务性能与发布验收](./20261222-framework-file-release-acceptance/README.md)（draft，承接文件中心正式性能、冻结制品及现场发布门禁，当前未放行）

- [同源双入口目标环境发布验收](./20261031-security-same-origin-release-acceptance/README.md)（draft，承接账本正式性能、实际 PROD 配置、网关蜜罐、Swarm、数据库字段加密、JWT 换钥与前端容器交付现场验收，目标环境与失败恢复待验）

已完成的[部门负责人独立维护](../archive/2026/20261019-iam-department-leaders/README.md)于2026-10-20按用户验收确认移入archive。

本轮归档记录

- [前端容器联合交付与 HTTPS 入口](../archive/2026/20261215-framework-web-delivery/README.md)（completed，2026-12-16，[现场待验](./20261031-security-same-origin-release-acceptance/TASKS.md#web-delivery)）。

- [JWT 签名密钥生命周期与签发优化](../archive/2026/20261215-security-jwt-key-lifecycle/README.md)（completed，2026-12-15，[现场待验](./20261031-security-same-origin-release-acceptance/TASKS.md#jwt-key-lifecycle)）。

- [业务敏感字段加密](../archive/2026/20261214-security-data-crypto/README.md)（completed，2026-12-15，[现场待验](./20261031-security-same-origin-release-acceptance/TASKS.md#data-crypto)）。
- [网关蜜罐与命中记录](../archive/2026/20261214-security-gateway-honeypot/README.md)（completed，2026-12-14，[现场待验](./20261031-security-same-origin-release-acceptance/TASKS.md#gateway-honeypot)）。
- [Swarm 加密网络与部署检查](../archive/2026/20261214-framework-swarm-deployment/README.md)（completed，2026-12-14，[现场待验](./20261031-security-same-origin-release-acceptance/TASKS.md#swarm-deployment)）。

- [Nacos 配置归属、有效性与环境使用治理](../archive/2026/20261116-framework-nacos-configuration-governance/README.md)（completed，2026-12-13，原生 Windows 免验，实际 PROD 已[移交发布专项](./20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)）。

- [交付 Runner 发布前核验](../archive/2026/20261213-framework-delivery-runner-verification/README.md)（cancelled，2026-12-13，暂无可用 GitLab 环境，实机核验清单移入 CI 手册）。

- [环境与交付入口精简](../archive/2026/20261208-framework-delivery-workflow/README.md) · [验证记录](../archive/2026/20261208-framework-delivery-workflow/VALIDATION.md)（completed，2026-12-13）。

- [环境初始化](../archive/2026/20261208-framework-environment-initialization/README.md)（completed，2026-12-13）

- [交付加密工具依赖升级](../archive/2026/20261212-framework-release-age-dependencies/README.md)（completed，2026-12-12）

- [下线 Auth 独立登录页](../archive/2026/20261212-security-retire-auth-login/README.md)（completed，2026-12-12）

- [Ingot 2.0.0 构建、交付与 Docker 部署](../archive/2026/20261205-framework-release-delivery/README.md)（completed，2026-12-07）

- [IAM 多租户身份与访问管理重构](../archive/2026/20260912-iam-identity-access-management/README.md)（completed，2026-11-11 用户确认通过）

- [IAM 共享目录版本校验与长缓存](../archive/2026/20261109-iam-versioned-shared-catalog-cache/README.md)（completed，2026-11-10）
- [IAM 应用开通批量查询与操作目录缓存](../archive/2026/20261109-iam-entitlement-batch-action-catalog-cache/README.md)（completed，2026-11-10）
- [IAM 历史代码清理、职责分层与命名重构](../archive/2026/20261107-iam-legacy-cleanup-package-refactor/README.md)（completed，2026-11-10）
- [IAM SQL 防火墙兼容性检查与修复](../archive/2026/20261107-iam-member-groups-wall-filter/README.md)（completed，2026-11-10）
- [IAM 登录后接口现场与发布验收](../archive/2026/20261110-iam-post-login-release-acceptance/README.md)（completed，2026-11-10）
- [IAM 登录后接口提速与场景提示](../archive/2026/20261109-iam-post-login-read-performance/README.md)（completed，2026-11-10）
- [受保护接口的无令牌响应](../archive/2026/20261109-security-missing-bearer-401/README.md)（completed，2026-11-09）
- [IAM 功能目录与授权补齐](../archive/2026/20261106-iam-resource-catalog/README.md)（completed，2026-11-07）
- [授权审计游标分页与可读展示](../archive/2026/20261024-iam-authorization-audit-readable/README.md)（completed，2026-11-07）
- [20261020-iam-member-batch](../archive/2026/20261020-iam-member-batch/README.md)（completed，2026-10-21）
- [20261020-iam-tenant-member-rejoin](../archive/2026/20261020-iam-tenant-member-rejoin/README.md)（completed，2026-10-20）
- [20261020-iam-recipient-primary-key-password-index](../archive/2026/20261020-iam-recipient-primary-key-password-index/README.md)（completed，2026-10-20）
- [20261020-iam-schema-relations](../archive/2026/20261020-iam-schema-relations/README.md)（completed，2026-10-20）

- [同源登录已验收实现](../archive/2026/20261031-security-same-origin-login/README.md)（completed，2026-10-31）。

已取消归档：

- [DataScope SQL 谓词规模升级](../archive/2026/20260912-mybatis-data-scope-predicate-scale/README.md)（cancelled，2026-11-11 用户确认取消；旧 PMS 授权模型已被 IAM 替代，原规模策略未实施）

- [租户即时授权实际库发布验收](../archive/2026/20261106-iam-tenant-live-authorization-release/README.md)（cancelled，2026-11-10 确认按新库首次部署，无数据迁移）
- [IAM帮助内容方案（已取消）](../archive/2026/20261103-iam-help-center/README.md)（cancelled；2026-11-03 用户改用前端静态帮助，保留历史）
