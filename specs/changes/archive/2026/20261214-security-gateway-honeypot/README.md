# 网关蜜罐与命中记录

> 状态：completed

- 安全中心与网关维护者负责 `20261214-security-gateway-honeypot`。2026-12-14 建立，发布日期待定。
- 用户选择双入口网关诱饵、配置开关、平台查看，只记事件并返回 404。2026-12-14 用户批准后端实施。
- 覆盖 Gateway、事件类型与查询、IAM 目录和网关配置样例。前端同名变更见[管理台](../../../../../../ingot-admin/specs/changes/archive/2026/20261214-security-gateway-honeypot/README.md)，两侧分开批准。
- [需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [查询契约](./API.md) · [任务](./TASKS.md)
- 复用[访问防护](../../../../current/security/access-protection/SPEC.md)、[事件管道](../../../../current/framework/security-event-recording/SPEC.md)和[授权](../../../../current/framework/authorization-execution/SPEC.md)。不操作真实环境，不变更 Swarm 部署。[发布验收](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md)和性能门禁保持独立。

2026-12-14 用户委托本机验收，按首次部署验收，不考虑增量上线或旧系统兼容。补齐使用与排查手册，结束时清理验收资源。

## 完成记录

2026-12-14 [本机功能验收](./VALIDATION.md)通过，临时资源已清理。[使用指南](../../../../../docs/modules/security-center/GATEWAY-HONEYPOT.md)已补齐。用户确认按首次部署的开发基线归档，原 V3 的上线后归档安排调整为现场验收单独跟踪。尚未正式发布。

- 关联提交为 `0b01e4ba`（实现和初装）与 `41a69873`（手册和验收）。本轮补齐 IAM 交付来源摘要和回归测试，详见[归档复核](./VALIDATION.md#2026-12-14-归档复核)。
- 更新了[访问防护](../../../../current/security/access-protection/SPEC.md)、[平台权限](../../../../current/iam/platform-capabilities/SPEC.md)、[配置归属](../../../../current/security/config-governance/SPEC.md)、[事件中心](../../../../current/security/security-event-center/SPEC.md)、[事件投递](../../../../current/framework/security-event-recording/SPEC.md)及[交付契约](../../../../current/framework/release-delivery/SPEC.md)。
- 功能与批准后的设计一致。按首次部署范围保留初装投影，不提供旧系统增量迁移。[代理、开关与实际授权验收](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#gateway-honeypot)仍待执行，L07-P 继续独立阻断发布。
