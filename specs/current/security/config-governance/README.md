# 安全配置落点（Nacos 治理）

> 能力域：`security` / `config-governance`

## 摘要

DEV、TEST、PROD 各保留 14 个同名 Data ID。七服务按功能导入共享规则，进程按需接收独立密钥。配置来源、导入顺序和生效方式见[配置地图](./SPEC.md)。

[环境准备](../../../../services-env/README.md)说明如何新建或接入实例。[Nacos 使用手册](../../../../nacos/README.md)列出各项变量、消费者与部署检查。

## 边界

- **含**：Nacos dataId 分配、前缀 → 消费者矩阵、`account.*` 前缀收口后的键名。
- **不含**：各域策略语义（见 account / access / credential / session / event / challenge 各 SPEC）；安全中心 remote 管理面。

## 所有者

- Nacos 真源：仓库 `nacos/{DEV,TEST,PROD}_GROUP/`
- 绑定类：各 `ingot.security.*` `@ConfigurationProperties`

## 文档索引

- [SPEC](./SPEC.md)：分层、import 矩阵、前缀地图
- 来源变更：`specs/changes/archive/2026/20260825-security-config-governance/`
- [独立安全文案配置](../../../changes/archive/2026/20261011-security-credential-expiry-messages/README.md)（2026-10-12 用户确认验收）
- [Nacos 配置归属、有效性与环境使用治理](../../../changes/archive/2026/20261116-framework-nacos-configuration-governance/README.md)（2026-12-13 按确认范围归档）
