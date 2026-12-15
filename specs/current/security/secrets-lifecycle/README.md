# 密钥与敏感凭据生命周期

2026-12-15 更新的开发基线，包含密钥生命周期和操作向导的隔离验收。运行时约束只适用于显式接入的受管站点。测试部署不表示生产站点已切换。实际托管台账、现场签收、镜像投递和放量由各站点独立完成。

安全负责人维护用途及审批，签发方负责实际授权和停用，运维负责人负责节点投递、隔离及恢复。后端涉及环境插件、commons、Auth、网关及 security 模块。前端使用既有 h2 共享包与拦截器。

- [当前规则](./SPEC.md) · [签发与轮换手册](../../../../docs/guides/deployment/SECRETS-LIFECYCLE.md)
- [盘点](../../../../docs/guides/deployment/SECRETS-INVENTORY.md) · [恢复](../../../../docs/guides/deployment/SECRETS-RECOVERY.md)
- [变更及模拟验收](../../../changes/archive/2026/20261210-security-secrets-lifecycle/README.md)
- [日常操作](../../../../services-env/README.md#密钥日常操作) · [易用性变更及验收](../../../changes/archive/2026/20261213-security-secrets-usability/README.md)

[IAM 与 Member 字段保护](../data-crypto/SPEC.md) · [环境任务与恢复](../../../../docs/guides/deployment/FIELD-CRYPTO.md) · [归档记录](../../../changes/archive/2026/20261214-security-data-crypto/README.md)
