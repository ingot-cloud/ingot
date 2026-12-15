# JWT 签名密钥生命周期与签发优化

> 状态：completed

2026-12-15 · 20261215-security-jwt-key-lifecycle · 后端 Auth、IAM、Gateway 与站点运维。用户确认本轮先建 Spec 再实施。关联 ingot-admin 同 ID 安全中心，仅平台宿主。正式性能和现场发布继续由 20261031-security-same-origin-release-acceptance 独立验收。

[需求](REQUIREMENTS.md) · [设计](DESIGN.md) · [接口](API.md) · [任务](TASKS.md) · [验证](VALIDATION.md)

2026-12-15 用户明确同意按已讨论的方案创建规格并开工，draft → approved → implementing。首版实现后转入 validating。

2026-12-15 用户明确确认两种执行方式及单密钥行为，按本次调整同步更新双仓规格，继续实施。普通部署默认直接执行，独立签批可配置，受管站点保留原保护。

## 归档结论

2026-12-15 用户确认本机功能验收通过，授权两仓本地提交并归档。本仓功能已提交到本地 `main`，提交为 `446c6361c0`，对应[平台页面](../../../../../../ingot-admin/specs/changes/archive/2026/20261215-security-jwt-key-lifecycle/README.md) `242de0b822`。未推送或发布。

更新 [JWT 签名与密钥管理](../../../../current/security/jwk-management/SPEC.md)、[会话账本](../../../../current/security/session-ledger/SPEC.md)及[受管策略](../../../../current/security/secrets-lifecycle/SPEC.md)。初版仅支持受管申请。经用户确认，普通部署改为直接执行并保留独立签批开关。紧急吊销在补钥前先提交拒绝状态。验收时合并读取和写入的实时权限判定。

[本机验收证据](./VALIDATION.md)与[发布专项](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#jwt-key-lifecycle)分别记录。实际环境的写入、独立签批投递、跨节点与外部缓存确认及正式性能仍待验。
