# 安全事件 Recording 框架

> 能力域：`framework` / `security-event-recording`

## 摘要

统一安全事件 **发布、分级队列、file spool、Transport 与 Store** 的运行时框架。业务侧只依赖 `SecurityEventPublisher`；存储与传输由 module 依赖与 `target` 配置决定。

## 模块

| 模块 | 职责 |
|---|---|
| `ingot-security-event-codes` | 事件 / 分类 code 字面量 SoT（`SecurityEventCodes` / `SecurityEventCategoryCodes`）；recording 与 api 共用 |
| `ingot-security-recording` | SPI、dispatcher、优先级、file spool、配置、Actuator；只依赖 codes，不依赖 `ingot-security-api` |
| `ingot-security-event-store-mysql` | canonical `fw_security_event` 批量写入、游标查询、retention |
| `ingot-security-event-store-log` | JSONL segment Store（无查询） |
| `ingot-security-event-transport-feign` | Feign Transport + DTO 映射 |

## 配置

**前缀**：`ingot.security.event.*`

**唯一绑定类**：`com.ingot.framework.security.recording.config.SecurityEventProperties`（`ingot-security-recording` 模块）

各服务 Nacos：L3（`enabled` / `target` / `source-module` / `categories` / `retention`）在对应 `in-service-*.yml`；七服务的 `delivery` / `mysql` 默认值在 `in-common.yml`。完整字段说明与三场景样例见 [example.yml](../../../../ingot-framework/ingot-security/ingot-security-recording/example.yml)。落点地图见 [config-governance](../../security/config-governance/SPEC.md)。

| 键 | 说明 |
|---|---|
| `enabled` | 总开关；`false` → `DisabledSecurityEventPublisher` |
| `target` | `local` \| `center`（默认 `local`） |
| `primary-store` | `target=local` 时必填，典型 `mysql` |
| `shadow-targets` | 迁移 shadow；稳定态 `[]` |
| `source-module` | 写入 `fw_security_event.source_module` |
| `categories.*` | 按 AUTH/ACCOUNT/CREDENTIAL/ACCESS 过滤 |
| `delivery.memory.*` | BEST_EFFORT 有界队列 |
| `delivery.spool.*` | DURABLE file spool；`directory` 为父目录，运行时再拼 `spring.application.name` |
| `mysql.*` | Store 写入并发与事务 |
| `retention.*` | canonical 表过期清理 |
| `priority-overrides` | eventType → BEST_EFFORT \| DURABLE |

### 各服务推荐值

| 服务 | `target` | `primary-store` | 说明 |
|---|---|---|---|
| IAM / Member | `local` | `mysql` | 写业务库 `fw_security_event` |
| Auth / BFF | `center` | — | AUTH 事件投递安全中心 |
| Gateway | `center` | — | ACCESS 事件 Feign 上报中心 |
| Security 中心 | `local` | `mysql` | 中心 admission 异步入库 |

## 观测

- Actuator：`GET /actuator/securityrecording`
- Micrometer：`ingot.security.event.*` gauges（published/accepted/persisted/dropped/failed/replayed/duplicate/shadow_failures）

## 来源变更

- `specs/changes/archive/2026/20260804-security-event-storage-pipeline/`
- `specs/changes/archive/2026/20260806-security-event-legacy-cleanup/`（legacy `mode` / 双写 / 配置类合并清理）
- `specs/changes/archive/2026/20260811-security-drop-account-security-event/`（legacy 表物理 DROP）
- `specs/changes/archive/2026/20260811-security-event-edge-dedup-lock-shortcut/`（状态变更/超阈值边沿 vs 活动遥测电平）
- `specs/changes/archive/2026/20260812-security-event-type-sot-cleanup/`（事件 code 常量模块 + api 枚举唯一 SoT）
- `specs/changes/archive/2026/20260825-framework-security-event-spool-recovery/`（DURABLE spool 按应用隔离、消费位点、state 损坏降级）
- `specs/changes/archive/2026/20260901-framework-security-event-idle-wait/`（DURABLE worker 空闲等待与队列 claim 契约收口）
- [网关蜜罐](../../../changes/archive/2026/20261214-security-gateway-honeypot/README.md)增加 ACCESS 事件 `HONEYPOT_HIT`，沿用 BEST_EFFORT 队列与中心保留策略。
