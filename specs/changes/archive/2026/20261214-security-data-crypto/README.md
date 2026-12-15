# 业务敏感字段加密

> 状态：completed

20261214-security-data-crypto，2026-12-14，承接[密钥生命周期第三期](../20261210-security-secrets-lifecycle/phases/DELIVERY.md)。后端负责密码套件、持久化、密钥策略与离线工具。ingot-admin 同名 change 负责社交配置和会员搜索。按用户在本次对话的明确实施授权分阶段执行，加入 SM4。本机 DEV 已按用户授权接管原有字段密钥。其他环境的现场操作与发布不在范围。

[需求](REQUIREMENTS.md) · [设计](DESIGN.md) · [任务](TASKS.md) · [接口](API.md) · [验证](phases/VALIDATION.md)

## 完成记录

2026-12-15 用户确认以新库首次部署的本机验收结果归档。后端 `main` 包含 `cf171aa2`（字段保护与检索）和 `24ab6d24`（环境与交付）。[管理端同名变更](../../../../../../ingot-admin/specs/changes/archive/2026/20261214-security-data-crypto/README.md)对应 `d1b1e62`。本地验收完成，尚未正式发布。

- 新增[数据库字段保护](../../../../current/security/data-crypto/SPEC.md)，同步 [IAM 数据结构](../../../../current/iam/database-persistence/SPEC.md)、[平台能力](../../../../current/iam/platform-capabilities/SPEC.md)、[密钥生命周期](../../../../current/security/secrets-lifecycle/SPEC.md)和[构建交付](../../../../current/framework/release-delivery/SPEC.md)。
- 与最初设计相比，按批准的扩展将两服务密钥纳入 Setup、备份恢复、单机与独立编排加密交付，保留外置模式。补齐 Swarm 就绪检查、特殊字符口令和 Docker Desktop 镜像身份校验。最终实现符合修订后的设计。DEV 定向同步不构成通用存量迁移。
- [验证记录](./phases/VALIDATION.md)保留实际覆盖范围、既有失败和各阶段结论。实际站点、线上仓库及正式性能由[目标环境发布验收](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#data-crypto)继续跟踪。
