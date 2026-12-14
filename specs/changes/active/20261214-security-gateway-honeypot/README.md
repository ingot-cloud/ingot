# 网关蜜罐与命中记录

> 状态：validating

- 安全中心与网关维护者负责 `20261214-security-gateway-honeypot`。2026-12-14 建立，发布日期待定。
- 用户选择双入口网关诱饵、配置开关、平台查看，只记事件并返回 404。2026-12-14 用户批准后端实施。
- 覆盖 Gateway、事件类型与查询、IAM 目录和网关配置样例。前端同名变更见[管理台](../../../../../ingot-admin/specs/changes/active/20261214-security-gateway-honeypot/README.md)，两侧分开批准。
- [需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [查询契约](./API.md) · [任务](./TASKS.md)
- 复用[访问防护](../../../current/security/access-protection/SPEC.md)、[事件管道](../../../current/framework/security-event-recording/SPEC.md)和[授权](../../../current/framework/authorization-execution/SPEC.md)。不操作真实环境，不变更 Swarm 部署。[发布验收](../20261031-security-same-origin-release-acceptance/TASKS.md)和性能门禁保持独立。

2026-12-14 用户委托本机验收，按首次部署验收，不考虑增量上线或旧系统兼容。补齐使用与排查手册，结束时清理验收资源。

## 完成记录

2026-12-14 [本机功能验收](./VALIDATION.md)通过，临时资源已清理。[使用指南](../../../../docs/modules/security-center/GATEWAY-HONEYPOT.md)已补齐。按仓库规则，current 仅记录已上线事实。功能提交 `0b01e4ba`，尚未发布。
