# Spec-Driven Development

本仓库使用 SDD（Spec-Driven Development，规格驱动开发）管理需求、设计、实施、验收和系统基线。

`specs` 是公司内部规格与变更管理的事实来源，结合以下思想：

- OpenSpec：区分当前系统事实与待实施变更，并保留变更历史。
- GitHub Spec Kit：每个变更包含需求、设计、任务和验收工件。

## 1. 目录结构

```text
specs/
├── README.md
├── current/
│   └── <domain>/
│       └── <capability>/
│           ├── README.md
│           └── SPEC.md
├── changes/
│   ├── active/
│   │   └── <YYYYMMDD>-<domain>-<feature>/
│   │       ├── README.md
│   │       ├── REQUIREMENTS.md
│   │       ├── DESIGN.md
│   │       ├── TASKS.md
│   │       └── phases/
│   └── archive/
│       └── <year>/
│           └── <change-id>/
└── templates/
    └── change/
```

## 2. 区域职责

### `current/`

描述已经验收并在线生效的系统事实，包括：

- 当前能力与业务规则。
- 当前数据模型和公共接口。
- 当前兼容、安全和运维约束。

不得包含讨论过程、被否决方案、临时迁移步骤、历史任务清单或已经失效的过渡逻辑。

### `changes/active/`

保存处于规划、评审、实施或验证阶段的变更。目录命名：

```text
<YYYYMMDD>-<domain>-<feature>
```

例如：

```text
20260612-pms-application-authorization
```

### `changes/archive/`

保存已完成、取消或被替代的变更。按归档年份组织，保留完整上下文和最终结论。

### `templates/`

保存新 change 的最小工件模板。模板提供结构，不替代需求和设计对齐。

## 3. 变更工件

| 工件 | 职责 |
|---|---|
| `README.md` | 状态、目标、范围、负责人、时间和文档索引 |
| `REQUIREMENTS.md` | 用户场景、业务规则、边界、非目标和验收标准 |
| `DESIGN.md` | 架构、数据模型、接口、数据流、迁移、兼容和关键决策 |
| `TASKS.md` | 可执行任务、依赖顺序、状态和任务级验收条件 |
| `phases/` | 大型变更的阶段实现、验收、退出条件和回滚方案 |

所有变更必须具备前四个工件。只有无法在一个可控发布单元内完成的大型变更才需要 `phases/`。

## 4. 状态机

```text
draft → review → approved → implementing → validating → completed
                                                ↘ cancelled
```

| 状态 | 含义 |
|---|---|
| `draft` | 需求或设计仍在形成，不允许实施 |
| `review` | 等待相关方确认，不允许实施 |
| `approved` | 需求和设计已确认，可以开始实施 |
| `implementing` | 正在实施 |
| `validating` | 实施完成，正在测试、迁移或验收 |
| `completed` | 已验收、已更新 current，等待或已经归档 |
| `cancelled` | 已取消，记录原因后归档 |

状态必须写在 change 的 `README.md` 中。

## 5. 新功能工作流

### 5.1 Plan 模式

Agent 或开发者必须：

1. 阅读根 `AGENTS.md`。
2. 检索相关 `specs/current/`，理解线上事实。
3. 检索 `specs/changes/active/` 下的实际目录，按各 change 的 README、TASKS 和最新阶段记录识别并行、暂停或冲突变更。
4. 阅读相关代码、数据库、接口和测试。
5. 对齐需求、范围、兼容性、迁移、测试和验收标准。

需求未稳定时，不创建正式 change，也不修改业务代码。

### 5.2 创建 Active Change

方案确认后，从 `specs/templates/change/` 创建 active change，初始状态设为 `draft` 或 `review`。所有实现决策完成并获得确认后改为 `approved`。

小型变更可以不创建 `phases/`，但不能缺少 `REQUIREMENTS.md`、`DESIGN.md` 或 `TASKS.md`。

### 5.3 实施

实施前必须满足：

- 状态为 `approved`。
- `TASKS.md` 已决策完整。
- 当前任务具备明确验收标准。
- 数据迁移和破坏性操作具备回滚方案。

开始实施时将状态改为 `implementing`。实施期间：

- 行为变化同步回写 `DESIGN.md`。
- 完成任务后立即更新 `TASKS.md`。
- 不提前修改 `current/`。
- 偏离设计时先更新 Spec 并重新确认。
- 大型变更必须逐阶段验收。

### 5.4 验证与完成

实现完成后将状态改为 `validating`。完成条件：

- 所有任务完成。
- 自动化测试和阶段验收通过。
- 数据迁移验证通过。
- 实际接口、数据模型和设计一致。
- 未完成项已经拆分为新的 active change。

验收时核对 AGENTS.md、相关技能、示例和操作手册是否受影响，记录修订或无需调整的结论。单独登记的性能和目标环境门禁按各自的验收记录判断。

### 5.5 更新 Current

验收后，根据最终实现创建或更新：

```text
specs/current/<domain>/<capability>/
```

Current 必须根据最终代码整理，不得直接复制 change。一个 change 可以更新多个 capability，多个 change 也可以持续更新同一 capability。

### 5.6 Archive

更新 current 后，将状态改为 `completed`，并在 change `README.md` 记录：

- 完成日期。
- 关联提交或 PR。
- 更新的 current capability。
- 最终实现与原设计的差异。

然后移动到：

```text
specs/changes/archive/<year>/<change-id>/
```

取消的变更标记 `cancelled`，记录取消原因后同样归档。

## 6. Current 更新规则

Current capability 推荐结构：

```text
current/<domain>/<capability>/
├── README.md
└── SPEC.md
```

- `README.md`：能力摘要、边界、所有者、关联模块和文档索引。
- `SPEC.md`：当前有效的数据模型、接口、规则、约束和运行特性。

只有已上线并验收的事实可以进入 current。

## 7. 当前活动变更

- [ingot-audit 业务审计公共框架](./changes/active/20261222-framework-ingot-audit/README.md)（validating，IAM 与 File 共用审计事件、字段保护、分页和分批归档）
- [可选集中审计与 BFF 查询](./changes/active/20261223-framework-central-audit/README.md)（validating）
- [平台操作审计与日志保留](./changes/active/20261222-framework-platform-operation-audit/README.md)（validating，分级归档清理、平台授权来源与文件策略变更记录）

- [平台头像目录与文件管理授权](./changes/active/20261222-iam-file-administrator-access/README.md)（validating，按有效角色调整文件治理资格）

- [文件管理分片可用性](./changes/active/20261222-framework-file-multipart-availability/README.md)（validating，文件列表提供分片状态，关闭时本人会话查询返回空页）

- [文件服务性能与发布验收](./changes/active/20261222-framework-file-release-acceptance/README.md)（draft，承接文件中心正式性能、冻结制品及现场发布门禁，当前未放行）

- [同源双入口目标环境发布验收](./changes/active/20261031-security-same-origin-release-acceptance/README.md)（draft，实际 PROD、双入口、休眠、蜜罐、Swarm、数据库字段加密、JWT 换钥、前端容器交付、失败恢复与正式性能待验）

已归档（2026）：

### 2026-12-31 归档

- [Auth 刷新与 JDBC 耗时](./changes/archive/2026/20261231-security-ledger-observability/README.md)（completed，本机范围）。[同规模前后对照和峰值复测](./changes/archive/2026/20261231-security-ledger-observability/VALIDATION.md) · [会话账本](./current/security/session-ledger/SPEC.md)

- [Auth 大组回收与超时隔离](./changes/archive/2026/20261231-security-ledger-retention/README.md)（completed，本机范围）。[回收边界与连接复用验证](./changes/archive/2026/20261231-security-ledger-retention/VALIDATION.md) · [会话账本](./current/security/session-ledger/SPEC.md)

- [Auth 与 IAM 首装存储收尾](./changes/archive/2026/20261230-security-storage-closeout/README.md)（completed，本机范围）。[隔离验证及兼容边界](./changes/archive/2026/20261230-security-storage-closeout/VALIDATION.md)

### 2026-12-30 归档

- [IAM 大组过载治理与发布前本机模拟](./changes/archive/2026/20261229-iam-group-load-recovery/README.md)（completed，本机范围）。[逐场记录](./changes/archive/2026/20261229-iam-group-load-recovery/results.md) · [当前有效成员规格](./current/iam/tenant-groups/SPEC.md) · [现场待验](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#storage-lifecycle)

### 2026-12-28 归档

- [安全数据模型精简与存储生命周期治理](./changes/archive/2026/20261225-security-storage-lifecycle/README.md)（completed，首装与隔离功能验收）。[联合验证](./changes/archive/2026/20261225-security-storage-lifecycle/phases/24-final.md) · [账本基线](./current/security/session-ledger/SPEC.md) · [现场待验](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#storage-lifecycle)

### 2026-12-22 归档

- [默认文件服务与平台文件中心](./changes/archive/2026/20261222-framework-file-defaults/README.md)（completed，本机 DEV 与双站功能验收通过）。[当前基线](./current/framework/file-center/README.md) · [验收记录](./changes/archive/2026/20261222-framework-file-defaults/TASKS.md)
- [统一文件中心与文件资源治理](./changes/archive/2026/20261216-framework-file-center/README.md)（completed，P1–P4 本机功能验收通过）。[当前基线](./current/framework/file-center/README.md) · [正式验收](./changes/active/20261222-framework-file-release-acceptance/TASKS.md)

### 2026-12-16 归档

- [前端容器联合交付与 HTTPS 入口](./changes/archive/2026/20261215-framework-web-delivery/README.md)（completed，本机开发基线）。[交付契约](./current/framework/release-delivery/SPEC.md#前端容器与-https-入口) · [现场待验](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#web-delivery)

### 2026-12-15 归档

- [JWT 签名密钥生命周期与签发优化](./changes/archive/2026/20261215-security-jwt-key-lifecycle/README.md)（completed，本机开发基线）。[签发与换钥](./current/security/jwk-management/SPEC.md) · [现场待验](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#jwt-key-lifecycle)

- [业务敏感字段加密](./changes/archive/2026/20261214-security-data-crypto/README.md)（completed，首次部署开发基线）。[字段保护](./current/security/data-crypto/SPEC.md) · [交付](./current/framework/release-delivery/SPEC.md#字段密钥交付) · [现场待验](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#data-crypto)

### 2026-12-14 归档

- [网关蜜罐与命中记录](./changes/archive/2026/20261214-security-gateway-honeypot/README.md)（completed，双仓首次部署本机验收通过）。[访问防护](./current/security/access-protection/SPEC.md) · [现场待验](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#gateway-honeypot)
- [Swarm 加密网络与部署检查](./changes/archive/2026/20261214-framework-swarm-deployment/README.md)（completed，两轮隔离验收通过）。[部署契约](./current/framework/release-delivery/SPEC.md) · [现场待验](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#swarm-deployment)

### 2026-12-13 归档

- [持久会话账本性能专项](./changes/archive/2026/20261115-security-session-ledger-performance/README.md)（completed，本机实施与模拟已归档，[正式验收](changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance)未通过，继续阻断发布）。

- [Nacos 配置归属、有效性与环境使用治理](./changes/archive/2026/20261116-framework-nacos-configuration-governance/README.md)（completed，2026-12-13，原生 Windows 免验，实际 PROD 已[移交发布专项](./changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)）。

- [交付 Runner 发布前核验](./changes/archive/2026/20261213-framework-delivery-runner-verification/README.md)（cancelled，2026-12-13，暂无可用 GitLab 环境，实机核验清单移入 CI 手册）。

- [环境与交付入口精简](./changes/archive/2026/20261208-framework-delivery-workflow/README.md) · [验证记录](./changes/archive/2026/20261208-framework-delivery-workflow/VALIDATION.md)（completed，2026-12-13）。

- [环境初始化](./changes/archive/2026/20261208-framework-environment-initialization/README.md) · [实例验收](./changes/archive/2026/20261208-framework-environment-initialization/VALIDATION.md) · [当前能力](./current/framework/release-delivery/SPEC.md)

### 2026-12-12 归档

- [交付加密工具依赖升级](./changes/archive/2026/20261212-framework-release-age-dependencies/README.md) · [当前能力](./current/framework/release-delivery/README.md)

- [下线 Auth 独立登录页](./changes/archive/2026/20261212-security-retire-auth-login/README.md) · [当前能力](./current/security/same-origin-login/README.md)

- [传输加密协议 h2](./changes/archive/2026/20261211-security-transport-crypto-h2/README.md)（completed，2026-12-12 两仓验收通过）。[当前协议](./current/security/transport-crypto/SPEC.md) · [验证记录](./changes/archive/2026/20261211-security-transport-crypto-h2/VALIDATION.md)

- [平台和租户密码登录失败提示](./changes/archive/2026/20261212-security-login-credentials-message/README.md) · [当前能力](./current/security/credential-security/README.md)

### 2026-12-07 归档

- [Ingot 2.0.0 构建、交付与 Docker 部署](./changes/archive/2026/20261205-framework-release-delivery/README.md) · [当前能力](./current/framework/release-delivery/README.md)

### 2026-11-11 归档

- [DataScope SQL 谓词规模升级](./changes/archive/2026/20260912-mybatis-data-scope-predicate-scale/README.md)（cancelled；旧 PMS 授权模型已被 IAM 替代，原规模策略未实施，按用户决定取消）

- [IAM 多租户身份与访问管理重构](./changes/archive/2026/20260912-iam-identity-access-management/README.md)（completed；用户确认 H01–H04 全部通过，current 与两仓归档完成）

### 2026-11-10 归档

- [IAM 共享目录版本校验与长缓存](./changes/archive/2026/20261109-iam-versioned-shared-catalog-cache/README.md)（completed，合并直查功能验收通过，自然流量延期观察）
- [IAM 应用开通批量查询与操作目录缓存](./changes/archive/2026/20261109-iam-entitlement-batch-action-catalog-cache/README.md)（completed，开通与人群批量查询通过本机验收，短缓存由后续直查替代）
- [租户即时授权实际库发布验收](./changes/archive/2026/20261106-iam-tenant-live-authorization-release/README.md)（cancelled，按新库首次部署，无数据迁移）
- [IAM 历史代码清理、职责分层与命名重构](./changes/archive/2026/20261107-iam-legacy-cleanup-package-refactor/README.md)（completed，本机 P7 和 A09 验收通过）
- [IAM SQL 防火墙兼容性检查与修复](./changes/archive/2026/20261107-iam-member-groups-wall-filter/README.md)（completed，本机真实会话复测通过）
- [IAM 登录后接口现场与发布验收](./changes/archive/2026/20261110-iam-post-login-release-acceptance/README.md)（completed，两端首批成员 P95 对照、缓存分层和真实受限会话通过）
- [IAM 登录后接口提速与场景提示](./changes/archive/2026/20261109-iam-post-login-read-performance/README.md)（completed，实现及隔离验证完成）

### 2026-11-09 归档

- [受保护接口的无令牌响应](./changes/archive/2026/20261109-security-missing-bearer-401/README.md)（completed，本机 IAM 直连及网关验收通过）
- [IAM 职责与命名收尾](./changes/archive/2026/20261108-iam-responsibility-cleanup/README.md)
- [IAM 新项目初始化精简](./changes/archive/2026/20261108-iam-clean-initialization/README.md)
- [IAM 首次部署单文件初始化](./changes/archive/2026/20261108-iam-single-file-initialization/README.md)
- [IAM 与框架表命名及脚本归属](./changes/archive/2026/20261108-framework-table-ownership-naming/README.md)

- [当前数据库持久化基线](./current/iam/database-persistence/SPEC.md)

### 2026-11-07 归档

- [IAM 功能目录与授权补齐](./changes/archive/2026/20261106-iam-resource-catalog/README.md) · [当前能力](./current/iam/platform-capabilities/README.md)
- [授权审计游标分页与可读展示](./changes/archive/2026/20261024-iam-authorization-audit-readable/README.md) · [当前能力](./current/iam/platform-capabilities/README.md)
- [App 用户管理目标环境发布验收](./changes/archive/2026/20261106-member-platform-release-acceptance/README.md)（cancelled，真实会话和目标库验收未完成）

### 2026-11-06 产品验收归档

- [App 用户管理平台应用](./changes/archive/2026/20261106-member-platform-application/README.md) · [当前能力](./current/iam/platform-capabilities/README.md)
- [租户拥有者动态全权限与角色即时生效](./changes/archive/2026/20261014-iam-tenant-live-authorization/README.md) · [当前能力](./current/iam/tenant-live-authorization/README.md)
- [租户组有效成员分页](./changes/archive/2026/20261021-iam-group-effective-members/README.md) · [当前能力](./current/iam/tenant-groups/README.md)
- [所有者转交内嵌登录密码](./changes/archive/2026/20261021-tenant-owner-transfer-stepup/README.md) · [当前能力](./current/iam/tenant-settings/README.md)
- [租户角色工作区](./changes/archive/2026/20261022-iam-tenant-role-workspace/README.md) · [当前能力](./current/iam/tenant-live-authorization/README.md)
- [普通通讯录下线](./changes/archive/2026/20261024-iam-remove-directory-browse/README.md) · [当前能力](./current/iam/tenant-field-policy/README.md)
- [按资源配置字段策略](./changes/archive/2026/20261027-iam-resource-field-policy/README.md) · [当前能力](./current/iam/tenant-field-policy/README.md)
- [租户工作台统计](./changes/archive/2026/20261030-iam-tenant-workbench/README.md) · [当前能力](./current/iam/tenant-workbench/README.md)

### 此前归档

- [租户部门表格导入导出](./changes/archive/2026/20261021-iam-department-workbook/README.md)（completed，2026-10-21 用户确认测试通过）；[当前能力](./current/iam/tenant-departments/README.md)

- [租户成员表格导入导出](./changes/archive/2026/20261020-iam-member-batch/README.md)（completed，2026-10-21 用户确认验证成功）；[当前能力](./current/iam/tenant-members/README.md)

- [公共下载中心](./changes/archive/2026/20261021-framework-download-center/README.md)（completed，2026-10-21 用户确认验收）；[当前能力](./current/framework/download-center/README.md)

- [已移出租户成员重新加入](./changes/archive/2026/20261020-iam-tenant-member-rejoin/README.md)（completed，2026-10-20）；[当前能力](./current/iam/tenant-members/README.md)
- [IAM 接收成员主键与密码索引](./changes/archive/2026/20261020-iam-recipient-primary-key-password-index/README.md)（completed，2026-10-20用户验收）；[当前持久化基线](./current/iam/database-persistence/README.md)
- [IAM 字段说明与关系写入优化](./changes/archive/2026/20261020-iam-schema-relations/README.md)（completed，2026-10-20用户验收）；[当前持久化基线](./current/iam/database-persistence/README.md)

- [部门负责人独立维护](./changes/archive/2026/20261019-iam-department-leaders/README.md)（completed，2026-10-20 用户确认验收完成）；[租户部门](./current/iam/tenant-departments/README.md)、[组织成员选择](./current/iam/organization-member-picker/README.md)

- [租户按手机号添加成员](./changes/archive/2026/20261018-iam-tenant-member-onboarding/README.md)（completed，2026-10-19 用户要求归档）；[当前能力](./current/iam/tenant-members/README.md)

- [租户部门直属人数与成员部门菜单](./changes/archive/2026/20261017-iam-department-member-count/README.md)（completed，2026-10-17 用户要求归档）；[当前能力](./current/iam/tenant-departments/README.md)

- [平台能力补齐与页面归属](./changes/archive/2026/20261012-iam-platform-capability-completion/README.md)（completed，2026-10-14 用户确认验收完成）；[平台能力基线](./current/iam/platform-capabilities/README.md)

- [平台管理接口性能优化](./changes/archive/2026/20261013-iam-platform-read-performance/README.md)（completed，2026-10-14 用户确认测试完成）；[平台读取基线](./current/iam/platform-read-performance/README.md)

- [密码过期场景化提示与独立 Nacos 文案配置](./changes/archive/2026/20261011-security-credential-expiry-messages/README.md)（completed，2026-10-12 用户确认测试成功）；[当前凭证安全契约](./current/security/credential-security/SPEC.md)

- [框架统一时间契约与 UTC 处理](./changes/archive/2026/20261008-framework-time-contract/README.md)（completed，2026-10-11 联调验收完成，既有问题独立跟踪）

- [公共字段访问控制](./changes/archive/2026/20261010-framework-field-access-control/README.md)

- [多租户 RBAC、菜单解耦与数据权限](./changes/archive/2026/20260910-pms-rbac-data-authorization/README.md)
- [OSS 预签名失败回退原始路径](./changes/archive/2026/20260908-framework-oss-presign-fallback/README.md)
- [菜单 view_path 编码化与 customViewPath 下线](./changes/archive/2026/20260903-pms-menu-view-path/README.md)
- [安全事件 DURABLE 队列空闲等待修复](./changes/archive/2026/20260901-framework-security-event-idle-wait/README.md)
- [挑战验证（L6）](./changes/archive/2026/20260827-security-challenge-verification/README.md)
- [账号锁定策略 remote 模式](./changes/archive/2026/20260825-security-account-lockout-remote/README.md)
- [DURABLE spool 隔离与消费位点修复](./changes/archive/2026/20260825-framework-security-event-spool-recovery/README.md)
- [统一分层缓存框架抽象与消费者迁移](./changes/archive/2026/20260730-framework-layered-cache/README.md)
- [用枚举统一策略来源与事件投递配置](./changes/archive/2026/20260821-framework-policy-source-mode-enum/README.md)
- [会话安全（L5）](./changes/archive/2026/20260817-security-session-safety/README.md)
- [安全事件类型 SoT 收敛与 code 常量解耦](./changes/archive/2026/20260812-security-event-type-sot-cleanup/README.md)
- [安全事件边沿去重与账号锁定链路短路](./changes/archive/2026/20260811-security-event-edge-dedup-lock-shortcut/README.md)
- [物理下线 account_security_event 表](./changes/archive/2026/20260811-security-drop-account-security-event/README.md)
- [安全事件 Legacy 清理](./changes/archive/2026/20260806-security-event-legacy-cleanup/README.md)
- [安全事件统一 SPI、可靠投递与可插拔存储](./changes/archive/2026/20260804-security-event-storage-pipeline/README.md)
- [访问防护补全（L4）](./changes/archive/2026/20260729-security-access-protection/README.md)
- [统一安全事件中心（L3）](./changes/archive/2026/20260729-security-event-center/README.md)
- [账号保护全用户闭环 + remote 土台（L2）](./changes/archive/2026/20260724-security-account-protection/README.md)
- [凭证策略降级兜底与初始密码收口对齐](./changes/archive/2026/20260717-security-credential-resilience/README.md)
- [凭证安全收口（L1）](./changes/archive/2026/20260717-security-credential-closure/README.md)
- [网关自定义 Header 命名统一](./changes/archive/2026/20260715-gateway-header-rename/README.md)
- [JWK 多密钥签名 Selector 修复](./changes/archive/2026/20260713-security-jwk-signing-selector/README.md)
- [传输安全信封加密（HYBRID）与通用防重放](./changes/archive/2026/20260707-security-crypto-hybrid/README.md)
- [PMS 应用中心化授权改造（发布 A）](./changes/archive/2026/20260612-pms-application-authorization/README.md)
- [PMS 应用授权旧字段破坏性清理（发布 B）](./changes/archive/2026/20260622-pms-authorization-ddl-cleanup/README.md)

对应 current 能力：

- [iam/database-persistence](./current/iam/database-persistence/README.md)

- [framework/time-contract](./current/framework/time-contract/README.md)

- [framework/field-access-control](./current/framework/field-access-control/README.md)

- [framework/oss](./current/framework/oss/README.md)
- [framework/layered-cache](./current/framework/layered-cache/README.md)
- [framework/security-event-recording](./current/framework/security-event-recording/README.md)
- [gateway/header-conventions](./current/gateway/header-conventions/README.md)
- [security/access-protection](./current/security/access-protection/README.md)
- [security/challenge-verification](./current/security/challenge-verification/README.md)
- [security/account-protection](./current/security/account-protection/README.md)
- [security/session-safety](./current/security/session-safety/README.md)
- [security/security-event-center](./current/security/security-event-center/README.md)
- [security/credential-security](./current/security/credential-security/README.md)
- [security/secrets-lifecycle](./current/security/secrets-lifecycle/README.md)
- [security/jwk-management](./current/security/jwk-management/README.md)
- [security/transport-crypto](./current/security/transport-crypto/README.md)
- [iam/identity-access-management](./current/iam/identity-access-management/README.md)
- [framework/authorization-execution](./current/framework/authorization-execution/README.md)

- [角色版本信息与批量应用](./changes/archive/2026/20261010-iam-role-version-application/README.md)（completed，2026-10-11 人工验收完成并归档）；[当前能力](./current/iam/role-version-application/README.md)

- [角色版本应用调度优化](./changes/archive/2026/20261011-iam-role-application-scheduling/README.md)（completed，2026-10-11 验收完成并归档）；[当前运行规则](./current/iam/role-version-application/SPEC.md)

- [角色版本应用引擎职责分离](./changes/archive/2026/20261011-iam-role-application-domain-support/README.md)（completed，2026-10-11 验收完成并归档）；[当前扩展边界](./current/iam/role-version-application/SPEC.md)

- [角色详情加载优化](./changes/archive/2026/20261012-iam-role-detail-loading/README.md)（completed，2026-10-12 人工验收通过）；[当前能力](./current/iam/role-version-application/README.md)

- [内部后台同源登录与双入口部署](./changes/archive/2026/20261031-security-same-origin-login/README.md)（completed，2026-10-31用户确认两端核心流程本地验收）；[当前能力](./current/security/same-origin-login/README.md)。

- [IAM帮助内容方案（已取消）](./changes/archive/2026/20261103-iam-help-center/README.md)（cancelled；2026-11-03 用户改用前端静态帮助，保留历史）

## 2026-11-15 主变更归档

- [租户直接切换组织与持久会话账本](./changes/archive/2026/20261112-security-tenant-organization-switch/README.md)（completed；已更新current，F14功能安全收口；性能与目标发布仍独立阻断，未提交）。

- 当前基线：[直接组织切换](./current/security/tenant-organization-switch/README.md)、[会话账本](./current/security/session-ledger/README.md)。

## 2026-12-12 密钥生命周期归档

- [密钥与敏感凭据生命周期](./changes/archive/2026/20261210-security-secrets-lifecycle/README.md)（completed，开发及隔离模拟验收）。[当前开发基线](./current/security/secrets-lifecycle/README.md)

## 2026-12-13 密钥管理易用性归档

- [密钥管理易用性](./changes/archive/2026/20261213-security-secrets-usability/README.md)（completed，开发及隔离模拟验收）。[当前开发基线](./current/security/secrets-lifecycle/README.md)
