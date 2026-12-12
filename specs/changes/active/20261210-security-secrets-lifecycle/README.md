# 密钥与敏感凭据生命周期

> 状态：review

| 项目 | 内容 |
|---|---|
| Change ID | `20261210-security-secrets-lifecycle` |
| 领域 | security |
| 负责人 | 安全与认证维护者牵头，环境交付、中间件和各业务域负责人分别负责本域操作与验收 |
| 创建日期 | 2026-12-10 |
| 目标发布日期 | 待排期 |

## 目标与范围

环境负责人能查出某项秘密由谁保管、哪些服务正在使用、怎样单独更换，以及丢失或泄露后哪些数据和身份受影响。一次操作选定环境、用途和版本。计划轮换、紧急吊销、灾备恢复与强制重置各有业务结果及验收证据。

用户已确认交付顺序，本次交付规格供评审。首期覆盖资产清单、保管和恢复。第二期覆盖现有业务的按需轮换、泄露处置和算法扩展契约。第三期业务数据库字段加密独立立项。此前已处理的 Setup 初始化故障排除在范围外。传输层的 SM2、SM4 套件由[传输加密 h2](../../archive/2026/20261211-security-transport-crypto-h2/README.md)定义并验证。其他用途仍按本变更的算法契约另行评审。

## 工件

| 文档 | 评审要点 |
|---|---|
| [业务需求与验收标准](./REQUIREMENTS.md) | 每类密钥正常更换和泄露后的业务结果，可复验的验收场景 |
| [生命周期设计](./DESIGN.md) | 权威来源、操作入口、信任状态、部署、并发迁移和灾备 |
| [算法与格式扩展契约](./ALGORITHMS.md) | 现有协议映射、SM2/SM4 接入边界、新旧格式共存与防降级 |
| [实施与验证任务](./TASKS.md) | 任务依赖、评审决策、验收编号及完成条件 |
| [分阶段交付](./phases/DELIVERY.md) | 发布顺序、阶段退出证据和可回退边界 |

## 与现有规范的分工

- Auth 拥有账本、JWT 签发及凭据撤销语义。验收后校正 JWK 基线里的 Redis 旧路径，注明框架与当前 Auth 各自的适用范围。[会话账本](../../../current/security/session-ledger/SPEC.md) · [JWK](../../../current/security/jwk-management/SPEC.md)
- HYBRID 的轮换和吊销沿用本变更。线协议、套件和 `h1` 退役由[传输加密 h2](../../archive/2026/20261211-security-transport-crypto-h2/README.md)定义，本变更不保留 `h1` 或固定传输密钥。浏览器行为已随 `ingot-admin` 的 `20261211-packages-transport-crypto-h2` 验收，现行约束见[传输协议](../../../current/security/transport-crypto/SPEC.md)。
- 环境和部署工具承担材料接入、按服务分发与部署回退。现有初装、配置治理、交付和账本性能各有独立变更，本项通过其公开契约衔接。[环境初始化](../20261208-framework-environment-initialization/README.md) · [配置治理](../20261116-framework-nacos-configuration-governance/README.md) · [交付工作流](../20261208-framework-delivery-workflow/README.md) · [发布基线](../../../current/framework/release-delivery/SPEC.md) · [账本性能专项](../20261115-security-session-ledger-performance/README.md)

## 完成记录

当前阶段为规格评审。实施、运行时验证、current 回写与归档由[任务清单](./TASKS.md)跟踪。
