# Auth 与 IAM 首装存储收尾

> 状态：completed

## 元数据

- Change ID：`20261230-security-storage-closeout`
- 领域：security / iam / deployment
- 负责人：Ingot
- 创建日期：2026-12-30
- 目标发布日期：TBD

## 目标与范围

按 2026-12-30 用户确认的四阶段计划处理审查问题、长期回收验证、首装精简及回归。三组均未上线，不操作实际环境、历史数据或密钥。正式环境性能和故障验收继续由 20261031-security-same-origin-release-acceptance 跟踪，h2 异机托管暂缓。

## 工件

- [需求](./REQUIREMENTS.md)
- [设计](./DESIGN.md)
- [任务](./TASKS.md)
- [验证记录](./VALIDATION.md)

## 完成记录

- 2026-12-31 完成本机验收，实现提交 `99cd78baa`，未推送。
- 更新 [凭证安全](../../../../current/security/credential-security/SPEC.md)、[持久账本](../../../../current/security/session-ledger/SPEC.md)、[会话安全](../../../../current/security/session-safety/SPEC.md)、[配置治理](../../../../current/security/config-governance/SPEC.md)、[IAM 大组](../../../../current/iam/tenant-groups/SPEC.md)、[发布交付](../../../../current/framework/release-delivery/SPEC.md)。
- 实现符合批准范围。额外拒绝无法表示已用次数的旧模型重建。长周期采用隔离测试时钟，P5 与功能套件分开取证。超限组保护、未启用的短保留、复合采样限制与独立门禁见[验证记录](./VALIDATION.md)。
