# 传输加密协议 h2：整体认证加密、算法套件与公钥签名

> 状态：implementing

| 项目 | 内容 |
|---|---|
| Change ID | `20261211-security-transport-crypto-h2` |
| 领域 | security |
| 负责人 | 安全与认证维护者 |
| 创建日期 | 2026-12-11 |
| 目标发布日期 | 待排期 |
| 关联前端变更 | [`20261211-packages-transport-crypto-h2`](../../../../../ingot-admin/specs/changes/active/20261211-packages-transport-crypto-h2/README.md) |

## 目标

框架尚未上线，直接把传输层信封加密重定义为协议 `h2`，不保留 `h1` 和固定密钥模式。完成后：

- 标记了 `@InCryptoHybridContext` 的接口，请求和响应都整体认证加密，协议头、方法、路径、查询串、状态码任何一处被改都会被拒绝。
- 算法做成套件并绑定在 `kid` 上，首发提供 `RSA_AES256GCM` 和 `SM2_SM4GCM`，换算法等于换钥。
- 公钥清单由离线根密钥签名，前端验签后才使用。

## 范围

包含：

- `ingot-security-crypto` 协议、过滤器、套件抽象与密钥管理；`ingot-security-replay` 的时间窗与 nonce 语义。
- BFF、IAM、Member 现有 8 个加密接口改为整体加密。
- 删除 `CryptoType.AES/AES_GCM/RSA`、`secretKeys`、字段级与“只加密 data”模式、URL 参数加密。
- 环境准备、交付预检和测试工具对新密钥材料与签名清单的支持。
- 前端共享加密包与网络层，由关联前端变更承接。

不包含：

- nginx 之后内网链路的保护（内网 TLS 或服务间认证）。它是会话凭据安全的前提，作为发布门禁在目标环境验收中确认，不在本变更实现。
- 数据库字段加密。它属于[密钥生命周期](../20261210-security-secrets-lifecycle/README.md)的第三期，密钥只在后端，不复用本协议的模块和密钥。
- 业务幂等、按服务拆分密钥（清单结构已预留受众字段）、前向保密。

## 工件

| 文档 | 内容 |
|---|---|
| [需求与验收标准](./REQUIREMENTS.md) | 安全目标、边界、非目标、逐项验收 |
| [设计](./DESIGN.md) | 服务端结构、配置、密钥与清单、失败处理、清理范围 |
| [线协议](./PROTOCOL.md) | 协议头、密钥派生、认证数据、套件参数、签名清单格式，前后端共同遵守 |
| [任务](./TASKS.md) | 实施与验证任务、依赖和完成条件 |
| [分阶段交付](./phases/DELIVERY.md) | 四个阶段的进入、退出证据和回退边界 |

## 与其他变更的关系

- [密钥与敏感凭据生命周期](../20261210-security-secrets-lifecycle/README.md)（review）原来要求保留 `h1` 兼容和传统模式。两边都还在评审，已把对方文档里冲突的句子改成指向本变更：协议和套件在这里定义，对方只负责 `h2` 密钥的轮换和吊销。用途、套件、协议、`kid` 分离，以及向量门槛，继续按对方的算法契约执行。
- [环境初始化](../20261208-framework-environment-initialization/README.md)（implementing）的材料模型目前只生成 RSA 密钥对。T09 在其公开入口上增加套件、SM2 材料和签名清单。
- [Nacos 配置治理](../20261116-framework-nacos-configuration-governance/README.md)（validating）登记了 `in-security-crypto.yml` 的现有键。本变更增删的键已在 T09 写入该变更的配置地图、环境变量表和无效配置说明，不改变它的验收状态。
- [持久会话账本性能专项](../20261115-security-session-ledger-performance/README.md)（implementing）的发压工具打包了前端加密模块，随前端变更一起切到 `h2`。
- 前端[登录使用当前公钥](../../../../../ingot-admin/specs/changes/active/20261204-packages-login-public-key-refresh/README.md)（validating）的“登录时从网络重新取公钥”保留，取回的内容改为签名清单。

## 已知泄露材料

`databases/archive/exports/ingot_nacos_config.sql` 已进 Git，里面有 `k-2026-07`、`k-2026-08` 的 RSA 私钥和默认 AES 密钥。这两把 `kid` 和那组固定密钥作废，不再加载。新环境生成新密钥。规格和提交说明里不摘录密钥原文。是否改写 Git 历史由仓库负责人另定，本变更至少保证工作区里这份导出不能再被当成可用配置导入。

## 已确认的交付

2026-12-11 确认：

- 非安全上下文不加密。直输 `http://服务器IP` 不能登录，也不做纯 JS 降级。
- 客户同意安装根证书时，使用现有 `https://IP:8443` 与 `https://IP:9443`。根证书由客户 IT 统一推送，或从交付包里已有的可信渠道安装。管理台页面不能代替这次安装。
- 客户拒绝安装根证书时，允许运行后续变更提供的免安装单文件连接器。连连接器也不能运行的纯浏览器 `http://IP` 不支持。
- 清单最长 30 天，每 14 天续签。根私钥由发布负责人主保管，另一名维护者备份并复核。参数见 [DESIGN](./DESIGN.md#清单与根私钥)。

## 实施进度

2026-12-11 更新。状态仍是 implementing。验收通过前不改 `current/`、不归档、不填写完成日期。

已完成：

- T01–T09。协议实现、两套套件、签名清单、过滤器、旧模式删除、三环境配置和预检、调用方、配置治理登记。
- V01。服务端和前端加载同一份 `h2/vectors.json`，正反例都已跑通。条目写在 [TASKS.md](./TASKS.md)。
- V02。登录、账号、重置口令、清除应用、成员创建、转移所有者和 Member 用户 GET 都有搬移密文、改查询串、重放和认证前失败的测试。当前口令沿用已有回归。

未完成：

- V03。同源 nginx、网关、服务和浏览器的实链路没有跑。内网明文仍是发布门禁，不在这次代码里。
- V04。换 `kid`、切换套件、回滚清单和根密钥双签没有在隔离环境演练。
- 完成检查。A01–A11 还没有全部对上证据。前端变更尚未验收。`current/security/transport-crypto` 仍是旧协议。

## 完成记录

- 完成日期：
- 关联提交或 PR：
- 更新的 current capability：
- 与原设计的差异：
- 取消原因：
