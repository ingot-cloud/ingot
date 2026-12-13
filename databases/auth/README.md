# Auth 持久化安全账本迁移与运行

本地/三VM功能安全实现已验收归档；性能专项与目标环境验收仍独立未通过并阻断正式发布。不能仅执行DDL或依据归档推断目标系统已发布。批准依据和完整门禁见 [设计](../../specs/changes/archive/2026/20261112-security-tenant-organization-switch/DESIGN.md) 与 [阶段验收](../../specs/changes/archive/2026/20261112-security-tenant-organization-switch/phases/LEDGER-PHASES.md)。

## 数据库准备

显式核对目标 Auth 数据库后，按顺序执行 [001 九表迁移](migrations/001_security_ledger.sql)、[002 保留索引](migrations/002_security_ledger_retention_indexes.sql)。001 可重入；002 由部署迁移记录保证仅执行一次。控制结构版本仍为 1，002 只增加索引。classpath 的 `schema.sql` / `retention-indexes.sql` 分别与对应迁移逐字一致；后续升级新增迁移，不修改已应用脚本。

集群领取另部署 [003 虚拟通道](migrations/003_security_outbox_channel.sql) 和 [004 通道到期与租约索引](migrations/004_security_outbox_channel_indexes.sql)。两步分别登记迁移指纹，classpath 对应 `outbox-channel.sql` 和 `outbox-channel-indexes.sql`。两步均指定在线 DDL，执行窗口内监控元数据锁、临时空间、主库延迟和复制追平。发布前核对下列计数为零，检查三个成员均已应用 004。旧程序可以继续写原有列，通道由 MySQL 派生，AAD 格式沿用 v1。

```sql
SELECT COUNT(*) AS ambiguous_rows
FROM auth_security_outbox
WHERE id LIKE 'projection:%' AND root_id IS NULL AND operation_id IS NULL;
```

先在一个 Auth 节点设 `ingot.security.ledger.cluster-outbox=true` 并重启，再逐实例启用。启动校验会在列或索引缺失时报告错误。回退时设为 `false` 并逐节点重启，保留 003/004 和在途持久租约。调度间隔使用独立的 `adaptive-outbox` 开关。[验证范围和实测结果](../../specs/changes/archive/2026/20261115-security-session-ledger-performance/P04-OUTBOX-ACCEPTANCE.md)

Auth 九表与 IAM 的 [039 安全变更结果表](../iam/migrations/039_security_mutation_result.sql) 均须先部署。IAM 039 只记录操作元数据、执行栅栏和本地提交/回滚，不存密码、凭据或业务载荷。跨库未决结果必须保持阻断，不能用删除记录解除。

DEV、TEST、PROD均须在对应Nacos的 `in-database.yml` 显式选择 `ingot.security.ledger.storage-mode: standalone` 或 `group-replication`，不按profile强制GR；Auth/IAM可在自身service文件覆盖不同数据源的拓扑。同一数据源所有进程与维护工具保持一致。两模式均要求 `innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`、可写目标、UTC与允许时钟偏差。单机模式只免除GR专属检查；GR模式沿用三成员单主MySQL8.4集群验收目标、`BEFORE_AND_AFTER`、ONLINE/PRIMARY和 `group_replication_exit_state_action=ABORT_SERVER`，旧主TCP可连接也不能绕过一致性屏障。缺失/未知模式拒绝，GR故障不自动降级；修改模式需受控重建，不热切换。JDBC URL 必须包含 `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`，瞬时字段使用 UTC `DATETIME(6)`。运行账号只授予所需表的 SELECT/INSERT/UPDATE/DELETE 和必要的 performance_schema 只读权限，不授予 DDL、集群管理或强制选主权限。

## 外置配置与密钥

同一发布单元的 Auth 节点必须共享持久 `ingot.security.ledger.incarnation`、AEAD 密钥环及独立 HMAC 索引密钥。不得随机生成节点默认值。三环境配置的 `encryption-keys.v1` 使用外部 `AUTH_LEDGER_ENCRYPTION_KEY_V1`；当前版本设为 v1，若修改版本需显式提供完整新旧密钥环。

AEAD 轮换先将新旧密钥分发到全部节点，再切换 `current-key-id`；历史密钥必须覆盖仍保存的密文，包括未投递审计、跨库结果和备份。没有全量重加密/归档证据不能移除旧密钥。HMAC 索引密钥受控制记录证明约束，不能滚动替换；变更需要协调维护与全新实例/重新登录，不能以空查询结果静默收编。JWT 签名密钥保存于加密账本，轮换后保留到实际已签凭据截止与验签宽限之后。

BFF、Gateway、各资源服务到 Auth 的调用者在各自 Nacos 服务文件中固定 ID，并通过各自的 `BFF/GATEWAY/IAM/MEMBER/SECURITY_AUTHORITY_HMAC_KEY` 环境变量提供独立秘密。公共连接地址/超时在 `in-common.yml`，完整逐服务变量与迁移方式见 [Nacos 使用手册](../../nacos/README.md)。Auth 的 caller 注册限定 BFF/GATEWAY/RESOURCE 角色；Gateway 只能读取实际 Cookie，不能提交或注销。IAM→Auth 与 Auth→IAM 的 mutation-peer 使用另外的双向密钥。内部链路需要 TLS 或等效加密通道，关闭凭据/请求体日志；Inside 标识不能替代服务签名或当前用户 token。

## 协调启用

1. 备份并核对 Auth/IAM 迁移、显式存储模式对应的单机持久性或GR健康、时间、权限与外置配置。准备同一发布单元的 Auth/BFF/Gateway/IAM/资源服务和前端；用户已接受一次性重新登录。
2. 排空入口、停止并隔离旧 Auth/BFF/Gateway/资源节点，停止旧 RT/签发工作者，防止旧权威继续接流。不得将旧 Redis/JWT 会话导入新账本。
3. 使用离线维护入口对全空已迁移账本执行 `initialize`，建立 PREPARE；已有业务账本不能使用该命令。完成协调隔离后执行 `promote` 单向推进至 REQUIRED。新应用在 PREPARE 下不提供认证。
4. 启动全套兼容账本的服务，检查 Auth `/actuator/health/readiness` 的 securityLedger 和 IAM 的 securityMutation 分量；探针使用管理端口。通过真实新登录、资源鉴权、注销和故障冒烟后，按批准的门禁再执行 `allow-switch`。默认开关为关闭，新切换返回明确错误；不影响已有会话认证、注销或原结果恢复。
5. 前端与 Gateway 同步发布。旧前端缺少上下文版本时业务请求返回 409 并提示刷新，不自动重放写操作。未知注销继续 pending，只有持久撤销确认才结束；注销响应不删除正式/绑定 Cookie。

离线入口为 `com.ingot.cloud.auth.ledger.LedgerAdministration`，通过 Spring Boot `PropertiesLauncher` 的 `loader.main` 运行。命令只有 `initialize`、`promote`、`allow-switch`、`stop-switch`、`restore-prepare`。从受控环境显式注入 `LEDGER_STORAGE_MODE`（standalone/group-replication，与目标Auth数据源相同；缺失、空值及未知值拒绝）、`LEDGER_JDBC_URL`、`LEDGER_JDBC_USER`、`LEDGER_JDBC_PASSWORD`、`LEDGER_ENCRYPTION_KEYS`（版本到 Base64 密钥的 JSON）、`LEDGER_CURRENT_KEY_ID`、`LEDGER_INDEX_KEY`、`LEDGER_INCARNATION`；不要把秘密放在参数、工单或日志。CLI 不启动 HTTP，不自动执行 DDL，不导入身份；失败时保持不可用并输出脱敏错误。

## 回滚与灾备

REQUIRED 启用前可回退应用并保留新增表/索引。启用后只能回退至经过验收的 ledger-compatible 包，先执行 `stop-switch` 并协调发布；关闭新切换不能关闭撤销或权威校验。旧 Redis 权威包不能成为回滚目标，已撤销身份不恢复。没有热删表或身份回退的 down SQL；保留索引无需回退。

备份恢复先维护停服并隔离全部旧节点/工作者，按所选拓扑校验备份和恢复目标；单机不能声明GR节点切换的保障，GR恢复须核对新的RPO0存储组。配置全新 `LEDGER_INCARNATION`，另提供核对后的 `LEDGER_RESTORED_INCARNATION`，执行 `restore-prepare`。该操作只更换控制实例并清除旧签名指针，旧实例数据不被收编；确认所有新节点配置一致后再 `promote`、新登录及验收。旧 AT/RT/Cookie/事务全部拒绝，禁止自动恢复旧 scope 或会话。

## GR 成员追赶与 Clone 前置检查

正常成员追赶保持现有 authorityIncarnation，不执行 RESET GTID 或重新 bootstrap。发布前确认各容器能解析组成员通告的主机名、恢复账号具备所需权限、TLS 和 Clone 插件可用，并预留数据副本与日志恢复的空间。增量历史被清理时走受控的官方 Clone 恢复；复制完成后核对三节点同一视图、关键表校验和、GTID 包含关系、实例标识及持久性配置，再恢复应用流量。普通成员追赶与上文“备份恢复后全新 incarnation”属于不同流程。

隔离验收中曾因供体主机名解析和磁盘余量不足导致恢复失败，已单独记录基础设施证据；未把该恢复计作应用 RPO0 或网络分区验收通过。不得通过重置复制历史或建立空集群绕过追赶问题。

日志容量巡检必须覆盖数据、binlog、GR applier relay log 和恢复副本空间。维护轮转使用 `FLUSH LOCAL BINARY LOGS` / `FLUSH LOCAL RELAY LOGS FOR CHANNEL 'group_replication_applier'`，避免在成员上产生额外本地 GTID；维护连接另设 `SESSION sql_log_bin=0`。仅由 MySQL 原生机制回收已执行且不再需要的日志，不手删 relay 文件，不缩短已批准的恢复保留期以凑足验收空间。空间不足时停止验收并恢复容量后重新计数。本轮曾漏加 LOCAL 产生一条纯维护 GTID，核对事件后使用官方 Clone 恢复并逐表验证，详见 [容量故障及恢复记录](../../specs/changes/archive/2026/20261112-security-tenant-organization-switch/LEDGER-CAPACITY-RECOVERY.md)。

## 可靠投递和保留

身份清理/跨库终态、审计、Redis 非敏感派生索引分别使用持久 outbox、租约/fence 和独立执行通道。依赖故障保留原任务，审计故障不能阻塞撤销。Redis 投影不含凭据或原始 sid，使用原绝对截止 PXAT，回滚出的旧 ACTIVE 不具备认证效力。

每分钟每表最多清理 100 条，SKIP LOCKED 与版本删除，先验证密文 AAD。凭据、会话、root、绑定、事务至少保留到全部相关截止后 30 天；有活跃或未知期限引用则继续保留。已确认任务至少保留到确认后 365 天且覆盖关联 root 截止加 365 天。未确认任务、控制记录、scope/credential epoch、跨库未知结果不自动清除；IAM终态在跨账本归档协议落实前继续保留；Auth安全变更operation当前expires_at为空，包括已完成记录也不自动清除。这些归档回收缺项另行评审，本次配置治理不实现或调整期限。历史验签密钥过实际 retireAfter 加 30 天且不为当前控制指针才可回收。仅清理当前 incarnation，旧实例另行离线归档。

运行时监控 GR 成员/主角色、只读状态、复制/提交等待、连接池余量、503/409、各 outbox 积压/最老年龄/租约重试、密钥历史和保留作业延迟。依赖故障不能伪装成零候选，也不得使用 JWT-only、旧缓存或延长截止降低错误率。性能门槛及真实故障证据未通过时维持发布阻断。
