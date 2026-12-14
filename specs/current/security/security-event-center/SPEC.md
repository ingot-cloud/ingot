# 统一安全事件中心 SPEC

> 蜜罐投递链路已在本机验收。现场启用和投递结果须按实例核对。

## 1. 配置（`ingot.security.event`）

各服务独立 Nacos dataId。**唯一绑定类**：`com.ingot.framework.security.recording.config.SecurityEventProperties`（`ingot-security-recording` 模块）。完整样例见 [example.yml](../../../../ingot-framework/ingot-security/ingot-security-recording/example.yml)。

### 1.1 拓扑

| 键 | 默认 | 说明 |
|---|---|---|
| `enabled` | `true` | 总开关；`false` 时不做任何上报 |
| `target` | `local` | `local` 写本库 `fw_security_event`；`center` Feign 上报中心 |
| `shadow-targets` | `[]` | 次要投递；稳定态必须为空 |
| `primary-store` | （空） | `target=local` 时填 `mysql` |
| `source-module` | `unknown` | 写入 `fw_security_event.source_module` |

### 1.2 类别过滤（`categories.*`）

| 键 | 默认 | 说明 |
|---|---|---|
| `auth` | `true` | 登录成功/失败（AUTH） |
| `account` | `true` | 锁定/解锁/建删账号（ACCOUNT） |
| `credential` | `true` | 改密/重置（CREDENTIAL） |
| `access` | `true` | 网关封禁、限流与蜜罐命中（ACCESS）；Gateway 通常仅开此项 |

### 1.3 投递与 spool（`delivery.*`）

| 键 | 默认 | 说明 |
|---|---|---|
| `delivery.memory.queue-capacity` | `2048` | BEST_EFFORT 有界队列 |
| `delivery.memory.batch-size` | `32` | dispatcher 攒批上限 |
| `delivery.memory.poll-timeout-ms` | `100` | poll 超时 |
| `delivery.memory.shutdown-timeout-ms` | `5000` | 关闭排空超时 |
| `delivery.spool.directory` | `./logs/security-recording/spool` | DURABLE spool 目录 |
| `delivery.spool.max-bytes` | `1GB` | spool 总配额 |
| `delivery.spool.durable-ack-timeout-ms` | `20` | producer 等待 spool 接纳超时 |
| `priority-overrides` | `{}` | eventType → BEST_EFFORT \| DURABLE |

### 1.4 MySQL Store（`mysql.*`）

| 键 | 默认 | 说明 |
|---|---|---|
| `mysql.max-concurrent-writes` | `1` | 写入信号量 |
| `mysql.transaction-timeout-seconds` | `5` | 批量 INSERT 事务超时 |

### 1.5 Retention（`retention.*`）

| 键 | 默认 | 说明 |
|---|---|---|
| `retention.enabled` | `true` | 是否启用定时清理 |
| `retention.days` | `30` | 保留天数；`0`=永久 |
| `retention.batch-size` | `500` | 单批 DELETE 条数 |
| `retention.max-rounds` | `100` | 单次任务最大批次数 |
| `retention.max-duration-seconds` | `30` | 单次任务时间预算 |
| `retention.yield-queue-usage-percent` | `50` | 队列积压让步阈值 |

| 表 | 任务 | cron |
|---|---|---|
| canonical `fw_security_event` | `PurgeCanonicalSecurityEventTask` | `0 30 3 * * ?` |

> legacy `account_security_event` 已由 migration `013` 物理删除；无独立 retention 任务。

### 1.6 各服务推荐

| 服务 | `target` | `primary-store` | `source-module` |
|---|---|---|---|
| IAM | `local` | `mysql` | `IAM` |
| Member | `local` | `mysql` | `MEMBER` |
| Gateway | `center` | — | `GATEWAY` |
| Security | `local` | `mysql` | `SECURITY` |

**推荐配置（IAM/Member/Security）**：

```yaml
ingot:
  security:
    event:
      enabled: true
      target: local
      shadow-targets: []
      source-module: IAM
      primary-store: mysql
```

## 2. 上报链路

### 2.1 账号域

```text
UseCase → SecurityEventPort (CompositeSecurityEventPort)
            → SecurityEventPublisher → dispatcher → MySqlSecurityEventStore (target=local)
```

### 2.2 网关 ACCESS

```text
BlacklistEventReporter → SecurityEventReportPublisher → target=center → 中心 admission
```

`HoneypotWebFilter` 通过 `SecurityEventPublisher` 向中心尽力投递 `GATEWAY / ACCESS / HONEYPOT_HIT`。MySQL 读取保留 `extension.method`。平台[蜜罐查询](../access-protection/SPEC.md#42-平台命中记录)固定来源、类别和类型，只投影事件标识、发生和接收时间、入口、来源 IP、方法和路径。无法识别的展示值留空，存储故障返回错误。

### 2.3 中心 ingest

```text
InnerSecurityEventAPI / InnerSecurityPolicyAPI.reportBlacklist
  → SecurityEventAdmissionService → enqueue → async MySqlSecurityEventStore
```

Feign：`RemoteSecurityEventService`；DTO 含 `eventId`、`priority`（可选）。

## 3. 数据模型

IAM、Member 和 Security 各自在消费服务库安装 `fw_security_event`。建表定义由 MySQL 事件存储模块发布，完整服务脚本见[数据库脚本索引](../../../../databases/README.md)。

核心列：`event_id`(UK)、`priority`、`occurred_at`、`received_at`、`source_module`、`extension` JSON。

## 4. 失败与降级

| 场景 | 行为 |
|---|---|
| 事件失败 | 不回滚业务事务 |
| BEST_EFFORT 队列满 | DROPPED + 指标 |
| DURABLE spool 满 | FAILED + 告警；中心返回 503 |
| shadow 失败 | 主链路 ack；`shadowFailures` 计数 |
| Feign/中心不可用 | durable 本地 spool 重放 |

## 5. 观测

- `GET /actuator/securityrecording`：target、shadow、队列深度、计数器
- Micrometer：`ingot.security.event.*`

## 6. 已知限制

- 无 Platform 读侧 API（Repository 已交付）。
- ES/Kafka Store/Transport 未实现。

## 7. 迁移与回滚

首次部署使用服务完整初始化或对应模块建表脚本，再配置 recording、store 和 transport。服务版本和事件表结构配套使用。历史 012、013 和回滚 SQL 保留其原版本表名。运行时以 `eventId` 对账，并通过 `target` 或 `enabled` 控制投递。

## 8. 来源变更

- `specs/changes/archive/2026/20260804-security-event-storage-pipeline/`
- `specs/changes/archive/2026/20260806-security-event-legacy-cleanup/`（已验收归档）
- `specs/changes/archive/2026/20260811-security-drop-account-security-event/`（legacy 表 DROP）
