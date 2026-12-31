# Auth 持久化安全账本迁移与运行

本地/三VM功能安全实现已验收归档；性能专项与目标环境验收仍独立未通过并阻断正式发布。不能仅执行DDL或依据归档推断目标系统已发布。批准依据和完整门禁见 [设计](../../specs/changes/archive/2026/20261112-security-tenant-organization-switch/DESIGN.md) 与 [阶段验收](../../specs/changes/archive/2026/20261112-security-tenant-organization-switch/phases/LEDGER-PHASES.md)。

## 数据库准备

显式核对目标 Auth 数据库后，按顺序执行 [001 九表迁移](migrations/001_security_ledger.sql)、[002 保留索引](migrations/002_security_ledger_retention_indexes.sql)。001 可重入；002 由部署迁移记录保证仅执行一次。控制结构版本仍为 1，002 只增加索引。classpath 的 `schema.sql` / `retention-indexes.sql` 分别与对应迁移逐字一致；后续升级新增迁移，不修改已应用脚本。

分类清理或集群领取均须部署 [003 虚拟通道](migrations/003_security_outbox_channel.sql) 和 [004 通道到期与租约索引](migrations/004_security_outbox_channel_indexes.sql)。两步分别登记迁移指纹，classpath 对应 `outbox-channel.sql` 和 `outbox-channel-indexes.sql`。两步均指定在线 DDL，执行窗口内监控元数据锁、临时空间、主库延迟和复制追平。发布前核对下列计数为零，检查三个成员均已应用 004。旧程序可以继续写原有列，通道由 MySQL 派生，AAD 格式沿用 v1。

```sql
SELECT COUNT(*) AS ambiguous_rows
FROM auth_security_outbox
WHERE id LIKE 'projection:%' AND root_id IS NULL AND operation_id IS NULL;
```

分类清理还须在 004 之后按顺序执行 [005 确认和引用索引](migrations/005_security_retention.sql)，与 classpath 的 `security-retention.sql` 一致。即使使用单节点领取也要有 003–005。执行前核对三张表的 SHOW CREATE TABLE、迁移指纹与回退快照。三个 ALTER 分别提交，不能直接重复执行。若中断，按实际列序和索引名逐条核对后仅续做缺项。确认所有副本追平并保留新增索引。IAM 存量库单独执行 [047](../iam/migrations/README.md#047-安全变更回收确认)。

先在一个 Auth 节点设 `ingot.security.ledger.cluster-outbox=true` 并重启，再逐实例启用。启动校验会在列或索引缺失时报告错误。回退时设为 `false` 并逐节点重启，保留 003/004 和在途持久租约。调度间隔使用独立的 `adaptive-outbox` 开关。[验证范围和实测结果](../../specs/changes/archive/2026/20261115-security-session-ledger-performance/P04-OUTBOX-ACCEPTANCE.md)

Auth 九表与 IAM 的 [039 安全变更结果表](../iam/migrations/039_security_mutation_result.sql) 均须先部署。IAM 039 只记录操作元数据、执行栅栏和本地提交/回滚，不存密码、凭据或业务载荷。跨库未决结果必须保持阻断，不能用删除记录解除。

DEV、TEST、PROD均须在对应Nacos的 `in-database.yml` 显式选择 `ingot.security.ledger.storage-mode: standalone` 或 `group-replication`，不按profile强制GR；Auth/IAM可在自身service文件覆盖不同数据源的拓扑。同一数据源所有进程与维护工具保持一致。两模式均要求 `innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`、可写目标、UTC与允许时钟偏差。单机模式只免除GR专属检查；GR模式沿用三成员单主MySQL8.4集群验收目标、`BEFORE_AND_AFTER`、ONLINE/PRIMARY和 `group_replication_exit_state_action=ABORT_SERVER`，旧主TCP可连接也不能绕过一致性屏障。缺失/未知模式拒绝，GR故障不自动降级；修改模式需受控重建，不热切换。JDBC URL 必须包含 `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`，瞬时字段使用 UTC `DATETIME(6)`。运行账号只授予所需表的 SELECT/INSERT/UPDATE/DELETE 和必要的 performance_schema 只读权限，不授予 DDL、集群管理或强制选主权限。

BFF 恢复材料擦除需要在 005 后执行 [006 恢复截止索引](migrations/006_security_recovery.sql)，与 classpath 的 `security-recovery.sql` 一致。首次部署已纳入安装顺序。存量环境先核对指纹和恢复点，在线添加 `ix_operation_recovery(authority_incarnation,recovery_expires_at,id)`。核对所有副本列序、索引名、复制追平和执行计划后再开任务。若 DDL 中断先核实实际结构，已完成时禁止重复执行。业务账号不需要 DDL 权限。控制版本、密钥版本、密文业务格式独立。

## BFF 双读与恢复材料

1. 三环境默认 `ingot.security.ledger.compact-bff-apps: []` 和 `recovery-erasure-enabled: false`。先升级 Auth 全部节点、定时任务、备份恢复工具和回退包。确认两代载荷均可读取、历史密钥仍可用，旧读取器全部退出。此时只写 v1。
2. 先单独开启 `recovery-erasure-enabled` 并核对运行指标，再按注册名逐个加入 `compact-bff-apps`，如 `[tenant-admin]`。配置随进程启动生效。新操作创建时选定资格，激活时再次检查。已经在途的 v1 操作不会中途升级，停写后尚未完成的操作可落 v1，已完成的操作不转换。保留双读直至存量、备份和工具全部退出。历史投影任务的处理和 P4 物理保留独立。
3. v2 完成态的 Cookie 索引不含凭据，operation 只在恢复窗内有一份可逆 Cookie。恢复默认 60 秒，以原截止与会话截止的较早者为准。切换或注销关闭结果，撤销后仍保留迟到注销所需的不可逆证明。后台按数据库 UTC 时间每 30 秒扫描，实时和历史分开，每页至多 100 条、每轮按 5 秒预算检查。历史补扫到尾后每小时复访。未交付先撤销再擦除，已交付仅擦除恢复值，保留原期限和版本校验。扫描有延迟也不会续期。未擦除或关联无法证明的结果受物理保留保护。
4. 关注 `ingot.security.bff.erasure` 下的 `completed`、`deferred`、`overdue`、`failure` 计数。出现逾期、失败、持续推迟或恢复与撤销异常时停止扩围，清空所有节点的写入名单。异常会锁存暂停故障节点的新写和后台擦除，需核查实例、密钥、关联、数据库及积压，修复后受控重启。需全停时另关擦除任务并暂停 P4 物理回收。正常停写时保留擦除任务清空尾量。只能回退到双读包，不重建已擦除的值，不打印或导出原始凭据。存量 v1 继续按原期限淘汰，不执行全表换写。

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

## Auth 数据源耗时

Auth 的 Druid 过滤器在原有数据源记录 Micrometer Timer `ingot.auth.jdbc.duration`。统计包含共享该数据源的其他 Auth SQL。通过受控监控通道查看，无需对外开放管理端点。

| stage | 边界 |
|---|---|
| acquire | 请求连接到取得连接或失败，包含可能的建连、校验和排队 |
| hold | 取得连接到归还池，含应用处理、SQL 和提交。归还成功不代表事务成功 |
| execute | 每次 JDBC 执行或执行批次，含驱动和网络等待，不含调用方随后遍历结果集的时间 |
| commit | 物理连接提交调用，回滚不计入提交 |

`outcome` 取 `success` 或 `failure`，Druid 借连接超时单独记作 `timeout`。指标不带语句、参数、业务主键或异常消息。按相同时间窗口看计数增量、累计耗时增量与最大值，持有时间与执行、提交存在重叠，不能相加。

排查超时时先分别检查每实例活跃连接、等待线程、主机负载和数据库锁等待。若持有及执行同步变慢，先查数据库往返与资源争用。仅借用变慢时再核对连接泄漏、池上限和多实例总连接预算。分段采样见[本机容量实验](../../tools/session-ledger-perf/README.md#本机容量实验)。

## 可靠投递和保留

Auth 已移除新会话投影生产，只处理已有投影任务。仍依赖新投影的读者或回退包须先退出。三组空库首装使用配套模板。两端开启投递证明及变更确认。IAM 的 `auth-incarnation` 必须与 Auth 的控制记录一致。保留 `legacy`、空的 `enabled` 和关闭的补扫开关。旧包、历史库及已有读者按下方分步迁移。手写配置须核对两端证明和确认开关，不能据模板推断实例已切换。

清理作业每次结束后等 60 秒，默认每表每轮一批，每批最多扫描 100 个候选，受保护行也占名额。仅 `observe` 按拟议的短期限提前取候选，`legacy` 及 `enforce` 中未启用的类别按实际保留期取候选。变更操作按已约定的绝对截止另行判断。扫描范围不代替关联、状态、投递证明及最终截止校验。

身份清理/跨库终态、审计、Redis 非敏感派生索引分别使用持久 outbox、租约/fence 和独立执行通道。依赖故障保留原任务，审计故障不能阻塞撤销。Redis 投影不含凭据或原始 sid，使用原绝对截止 PXAT，回滚出的旧 ACTIVE 不具备认证效力。

Auth 与 IAM 分别在服务文件配置 `ingot.security.retention`。默认 `legacy` 仍按链路 30 天、已确认任务 365 天、退役验签截止后 30 天处理。只处理本代，先核对任务类型、密文、父子引用、版本和各项截止。仅凭历史 DONE 无法证明投递时保留。旧实例、无期限、未决、过期租约、缺少关联、未确认变更、签名指针和补钥工单持续保护。控制记录与 scope 永久保留。事件库和业务审计继续由原作业管理。

| 允许单独启用的类别 | 最短物理期限 |
| --- | --- |
| PROJECTION | 投影退出且停止写入后，完成和链路最晚截止再加至少 1 天。退出前保留至少 365 天，较长配置始终生效 |
| SECURITY | 普通任务可靠完成和关联最晚截止再加 7 天，宽限任务须有 IAM 确认 |
| AUDIT | 固定 eventId 已获可靠接纳并写入 DONE 后 30 天 |
| CHAIN | token、operation、session、context、binding 全链最晚截止后 7 天，含恢复和绝对期限 |
| MUTATION | 两端均已确认，按较长约定，至少 90 天。Auth 的 ACKED 截止与 IAM 的 auth_retain_until 是绝对时刻，直接比较 |

开启 `enforce` 的 CHAIN 后，过期的 LOGIN、SELECT_TENANT 只有在原意图、绑定、状态索引与截止一致，且没有签发候选、有效租约或交付结果时才转 EXPIRED。指标 `expired_unissued` 只计状态转换，原链留到下一轮重验。UNKNOWN、在途、切换和证据不足的操作继续保护。观察模式不会执行该转换。

**保留期调整与积压排查**

- 调大 `mutation-days` 时先调 IAM，再调 Auth。未确认操作在领用时提高声明，已确认操作保留 IAM 原回执。Auth 在获准执行 MUTATION 时按原回执加上声明新增天数持久延长，扫描或重启不重新起算。IAM 自身原期限较长时 Auth 可能多保留一段时间。已物理删除的数据无法补延。回退前暂停清理，旧程序不得处理已带延长证明的行。
- 同一浏览器绑定的重复登录、连续切换组织或凭据轮换会积累历史行。先按最晚关联截止加任务保留期估算，再等父链释放。未启用 CHAIN 时盘点放弃登录，未启用 MUTATION 时单列已确认终态。禁止手工拆删。
- 身份组超过 `batch-size` 时，按索引分页锁读并验证全部关联。每个投递证明仍须单独符合归属和截止要求。任务未清完，或刚在本轮解除引用时，保持父链。届时每个删除子集必须包含所有引用它的行，互相引用的记录一起提交。下轮重新核验余组，重启无需补写进度。已过物理回收期限的绑定若仍指向最后上下文并形成无法拆开的长环，可先按版本清掉该指针并推进槽位代次，再于后续轮次复验。未决、仍有效、缺证明或关系不全的组不拆。
- 观察 `ingot.security.retention.rows` 的 `outcome`。同一实例、同一轮按关联行去重的已核实大组数为 `oversize_groups`，可跨轮重复。原始命中看 `oversize`，不能把这些累计值当作全库库存。大组年龄看 `ingot.security.retention.oversize.age.seconds`，按本批最老组的核验基准计算。已满足物理期限的积压秒数看 `oldest.seconds`。结合 `reused`、`sliced`、`detached`、`deleted` 和 `inseparable` 判断是否推进。不可拆分时核对引用环和单批额度。
- 取回非空页后预算耗尽记 `scan_deferred`。清理语句超时或锁冲突回滚本批，分别记 `timeout` 或 `lock`，后续表和轮次继续。按实例和表连续三轮可删无进展或持续延后时查看 `ingot.security.retention.stalled`，排查索引、长事务和数据库时延。仅预演或业务保护不计作可删。多批仅判定一次。主库、容量、完整性、版本及结果不明等异常仍锁存暂停，查看 `ingot.security.retention.failure` 的 `cause` 后按下方步骤恢复。明确的容量拒绝为 `capacity`，分别检查在线线程、复制队列及当前实例池的等待和占用。

**Auth Outbox 可选续扫**

- `ingot.security.retention.outbox-batches` 为 1–10 的整数，缺省和三组首装均为 1。只作用于 Auth 的 Outbox 清理。各批仍受 `batch-size` 限制，最多 100 行。IAM、账本其他表、回收期限、投递和重试频率不变。
- 前一批取满候选才会继续，每批重新开始短事务，检查暂停、当前主库、实例、在线线程、复制与连接池。按轮轮转类型，已扫到尾的通道本轮不再回绕。各批共用该表的 `budget-millis`，配置上限 5000 ms。Auth 扫描使用配置值与 4000 ms 中的较小值，为 5 秒事务留出提交余量。用完不再开新单元，已开始的删除子集须整体提交或回滚。数据库等待及提交的实耗仍需监测。
- 只有提交后才登记游标和删除统计。失败批次整体回滚，前面成功的批次保留。关联组的安全子集不能借用新增的 Outbox 专用额度。本轮刚解除任务引用的父链须下一轮重新核验。
- 在隔离库按真实到期量、保护比例和现行业务负载，比较默认值与候选批数，同时验证少一工作者的余量、主库连接、在线时延和各成员复制。按批准的窗口逐实例调整。若错误或资源指标超限立即暂停并核查，恢复前先在隔离副本验证。将批数调回 1 只能限制后续工作，已删除数据仍依赖可靠恢复点。

**切换和回退**

1. 仅在批准的只读快照上设 `@cutover_utc` 和 `@current_incarnation`，运行 [Auth 盘点](../../tools/security-storage/auth_retention_inventory.sql)。IAM 使用同一 UTC 分界在本库运行 [IAM 盘点](../../tools/security-storage/iam_retention_inventory.sql)。关注新旧行数、字节、无截止和未确认记录。第二组结果单列等待浏览器、已有结果索引、在途操作与恢复截止分布。到达恢复截止的行可能已经完成擦除，需继续核对作业指标。按表另取数据页、索引页和日志增量。盘点没有解密资格，不能据此直接删除。
2. 先用 `paused` 部署兼容包。核实所有旧作业与旧写入者退出，离线工具和回退包能读取新格式。IAM 配置 `auth-incarnation` 与 Auth 控制记录一致，先启 IAM 的 `confirmation-enabled`，再开 Auth 的 `proof-writes-enabled`、`confirmation-enabled`。READY 与原 DONE 一起提交，锁外走有签名的内部 POST `/inner/security-mutations/confirm`。丢失回执重试原操作，领取时允许单向增加保留天数。ACKED 与原 DONE 只能在同一事务删除。旧变更确认由单实例临时打开 `backfill-enabled`，按两类终态各单向扫一遍，完成后关掉。进程重启会重建内存游标，已确认行不再进入补扫。
3. 设 `cutover-at` 为批准的 UTC 盘点分界，例如 `2026-12-25T00:00:00Z`。它用于统计分组，不是删除上限。按类别对照 `observe` 的新候选与同快照隔离副本实删结果。observe 仍可按旧期限删除，完全停删用 paused。验收后仅一个实例使用 `enforce` 并按上表逐项增加 `enabled`，其他实例保持 paused。未开启类别沿用 legacy。两端启用 MUTATION 前复核双方期限。IAM 实删同样要求 `proof-writes-enabled`、确认开关与分界。不能在缩短保留时重算已持久化的较晚约定。
4. 固定延迟 60 秒。默认每表每轮一批，每批最多 100 行，同一表各批共用最多 5 秒。按索引游标回绕，锁内再核对。受保护记录也消耗扫描名额，大组在完整验证后按入引用分批释放。刚清除待办的父链留到下一轮。给运行账号授予对 `performance_schema.global_status`、`replication_group_member_stats` 的必要只读权限。上线前实测 `max-running-threads`、`max-replication-queue` 和池等待指标。仅核对当前业务 Druid 或 Hikari 池，有线程等候或连接已占满即停删，未知池类型也停删。监控 `ingot.security.retention` 下的 rows、oldest.seconds、batch、locked.read、failure、confirm.delay 和 confirm.failure。在线延迟、复制或连接池超预算时停止放量，连续 3 轮可删无进展需排查。
5. 主库、容量、签名确认或完整性异常时停止相应物理作业。切两端 paused，不停止撤销、任务领取、阻断收敛或确认。保留列、索引、回执和兼容读取器。锁存暂停需修复后重启并再次 observe。发现误删时停止发布并隔离恢复到已确认的恢复点，逐项核对，禁止把旧控制记录或恢复副本直接接回在线授权。恢复旧天数无法撤销删除。

运行时监控 GR 成员/主角色、只读状态、复制/提交等待、连接池余量、503/409、各 outbox 积压/最老年龄/租约重试、密钥历史和保留作业延迟。依赖故障不能伪装成零候选，也不得使用 JWT-only、旧缓存或延长截止降低错误率。性能门槛及真实故障证据未通过时维持发布阻断。
