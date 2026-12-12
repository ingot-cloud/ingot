# 密钥与敏感凭据生命周期

> 状态：completed

| 项目 | 内容 |
|---|---|
| Change ID | `20261210-security-secrets-lifecycle` |
| 领域 | security |
| 负责人 | 安全与认证维护者牵头，环境交付、中间件和各业务域负责人分别负责本域操作与验收 |
| 创建日期 | 2026-12-10 |
| 目标发布日期 | 待排期 |

## 目标与范围

环境负责人能查出某项秘密由谁保管、哪些服务正在使用、怎样单独更换，以及丢失或泄露后哪些数据和身份受影响。一次操作选定环境、用途和版本。计划轮换、紧急吊销、灾备恢复与强制重置各有业务结果及验收证据。

用户已确认交付顺序和推荐方案。首期覆盖资产清单、保管和恢复。第二期覆盖现有业务的按需轮换、泄露处置和算法扩展契约。第三期业务数据库字段加密独立立项。此前已处理的 Setup 初始化故障排除在范围外。传输层的 SM2、SM4 套件由[传输加密 h2](../20261211-security-transport-crypto-h2/README.md)定义并验证。其他用途仍按本变更的算法契约另行评审。

## 工件

| 文档 | 评审要点 |
|---|---|
| [业务需求与验收标准](./REQUIREMENTS.md) | 每类密钥正常更换和泄露后的业务结果，可复验的验收场景 |
| [生命周期设计](./DESIGN.md) | 权威来源、操作入口、信任状态、部署、并发迁移和灾备 |
| [算法与格式扩展契约](./ALGORITHMS.md) | 现有协议映射、SM2/SM4 接入边界、新旧格式共存与防降级 |
| [实施与验证任务](./TASKS.md) | 任务依赖、评审决策、验收编号及完成条件 |
| [第一期验收记录](./phases/PHASE-1-VALIDATION.md) | 本机盘点、隔离演练、复验步骤和现场缺口 |
| [第二期模拟验收](./phases/PHASE-2-VALIDATION.md) | A01–A14 隔离证据、边界与后续交接 |
| [分阶段交付](./phases/DELIVERY.md) | 发布顺序、阶段退出证据和可回退边界 |

## 与现有规范的分工

- Auth 拥有账本、JWT 签发及凭据撤销语义。验收后校正 JWK 基线里的 Redis 旧路径，注明框架与当前 Auth 各自的适用范围。[会话账本](../../../../current/security/session-ledger/SPEC.md) · [JWK](../../../../current/security/jwk-management/SPEC.md)
- HYBRID 的轮换和吊销沿用本变更。线协议、套件和 `h1` 退役由[传输加密 h2](../20261211-security-transport-crypto-h2/README.md)定义，本变更不保留 `h1` 或固定传输密钥。浏览器行为已随 `ingot-admin` 的 `20261211-packages-transport-crypto-h2` 验收，现行约束见[传输协议](../../../../current/security/transport-crypto/SPEC.md)。
- 环境和部署工具承担材料接入、按服务分发与部署回退。现有初装、配置治理、交付和账本性能各有独立变更，本项通过其公开契约衔接。[环境初始化](../../../active/20261208-framework-environment-initialization/README.md) · [配置治理](../../../active/20261116-framework-nacos-configuration-governance/README.md) · [交付工作流](../../../active/20261208-framework-delivery-workflow/README.md) · [发布基线](../../../../current/framework/release-delivery/SPEC.md) · [账本性能专项](../../../active/20261115-security-session-ledger-performance/README.md)

## 完成记录

2026-12-12 按用户确认的[评审决定](./DESIGN.md#2026-12-12-评审决定)完成开发与隔离模拟验收。实现提交为 `e49154ff`。已更新[生命周期](../../../../current/security/secrets-lifecycle/README.md)、JWK、会话账本、传输加密、配置治理和发布交付开发基线。

实际交付沿用前端既有协议。站内签发由受控进程和外部调度完成，分发使用独立挂载。用户指定的模拟验收使用本机隔离进程、容器和测试身份，真实异机人工签收、客户环境部署、外部 JWKS 清退及生产批准均未执行。后续业务字段加密独立立项。
