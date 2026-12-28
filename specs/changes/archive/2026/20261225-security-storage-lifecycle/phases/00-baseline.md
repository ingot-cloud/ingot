# P0 隔离基线与复现

2026-12-25，后端 main 6ecf3dd7，JDK 21、MySQL 8.4.13 单节点 UTC（sync_binlog 和 innodb_flush_log_at_trx_commit 均为 1）、Redis 8.2.0。独立临时容器，仅回环可达，空库导入 Auth 001–004、IAM 039 和两个框架模块的原版 schema。每个事务测试另起独立库。未读取开发服务、现场库或 Nacos 实例。

## T01、T02

- 仓库三组模板的凭据默认 local，历史 5，过期关闭（90 天、预警 7 天、宽限 3 次），初始密码 72 小时。IAM 默认失败阈值 5、锁定 30 分钟、窗口 15 分钟。两个种子客户端免同意，AT 7200 秒、RT 604800 秒、授权码 300 秒，实际还受账本限制。BFF 会话 7200 秒、事务 600 秒、恢复 60 秒。IAM、Member 本地事件 30 天，集中事件 90 天。实际站点覆盖、豁免及最低回退包待核对。
- information_schema.tables 逐表检查。每表数据页 16 KiB。Auth binding/control 的二级索引为 0，context/scope/signing_key 各 16 KiB，operation/outbox/session/token 各 48 KiB。IAM mutation、expiration 各 48 KiB，lock_state、history 各 32 KiB。空库无历史和未决，Redis DBSIZE 为 0。没有日增量、无截止占比或积压样本，不把空库结果用于估算存量。
- 目标环境仍需依 TASKS T01/T02 取证，包含真实迁移冲突、已删账号、策略与历史偏差、各状态和通道分布、Redis 键与消费者。此处没有现场上线结论。

## T03 先测后改

在生产代码改动前运行 IAM provider 的 AccountFailureIntegrationTest。Spring 事务代理、数据源事务管理器、真实 Mapper 与 MySQL，外部 RPC、账号读取及事件接收器为测试替身。6 个预期失败均已复现。

| 用例 | 原行为 |
|---|---|
| rejectedConfirmationKeepsFailure | 业务异常后持久次数 0，预期 1 |
| thresholdCommitsExactlyOneLock | 前四次正常，第五次 IAM 拒绝在既有事务内发起变更 |
| registrationStoresUsableHistory | BCrypt 无法匹配刚注册的口令 |
| neverExpiresClearsBothDates | 改为 0 天后旧日期未清空，原 DDL 还禁止插入 NULL |
| shortenedPolicyConsumesGraceEvenWhenStoredDateIsFuture | 90 天改 30 天，已过去 35 天，扣减返回 -1，预期剩 2 |
| unavailableCredentialFactsBlockLogin | 模拟数据源不可用后 fill 正常返回 |

原 IAM IamSecurityMutationsIntegrationTest 5/5，Auth LedgerMutationFencesIntegrationTest 6/6、LedgerRetentionIntegrationTest 5/5、LoginEventDeliveryTest 1/1 通过。最后一项通过 Spring 异步事件模拟远端回包丢失，只发一次且携带来源租户。IAM 收件前丢失的事件没有持久重放承诺。

## V0

同一 JDBC 连接顺序执行，预热 50 次，采样 500 次，按最近秩取 P95/P99。按账号域、账号 ID 读取空锁行 316/408 μs，按 READY、available_at 和 id 取前 100 个空 outbox 候选 202/249 μs。仅作本机驱动和空库参照。正确性预算为已受理阈值丢失、重复锁定边沿、未知状态放行均为 0。真实容量、业务延迟预算和可用性仍须单独验收。P1 隔离开发所需的调用链已复现，可以进入。
