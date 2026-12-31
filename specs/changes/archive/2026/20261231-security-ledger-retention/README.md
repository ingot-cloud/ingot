# Auth 大组回收与超时隔离

> 状态：completed

- Change ID：`20261231-security-ledger-retention`
- 负责人：Ingot，security，2026-12-31
- 用户确认前次诊断的六项方案，三组首装，只在本机隔离验证并本地提交。正式性能和故障验收继续由 20261031-security-same-origin-release-acceptance 跟踪，h2 异机托管不在本次范围。
- [需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [任务](./TASKS.md)

## 完成记录

- 2026-12-31，后端实现 `9121e1d40`，本地提交。见[隔离验证](./VALIDATION.md)和[会话账本](../../../../current/security/session-ledger/SPEC.md)。
- 与六项批准范围一致。测试中补充逐层检查直接凭据归属和模拟实例独立连接池，未修改生产连接池或三组首装模板。正式验收和 h2 异机托管继续单列。
