# P4 隔离验收记录

2026-12-25，后端 main，基线 6ecf3dd7，叠加尚未提交的 P0–P3。范围为 [P4 设计](./04-retention.md) 和 [A5](../REQUIREMENTS.md)。现场迁移、确认回填、改配置、删除与发布均未执行。P5 保持未开始。

## 已交付的控制

- Auth 现有九表增加 [005 索引](../../../../../../databases/auth/migrations/005_security_retention.sql)。IAM 在原变更表增加 [047 确认列和索引](../../../../../../databases/iam/migrations/047_security_retention.sql)。无新增业务表。IAM 初装 001 和 Auth 安装清单、服务资源、数据库快照、交付指纹已同步。旧 039 不负责升级现存表。
- READY 与原任务 DONE 在同一个 Auth 事务中落地，身份变更仍通过原任务完成。确认使用独立租约，网络请求不持有数据库锁。IAM 只接受签名的 Auth 调用方、当前实例、完整原请求、执行代次和既有终态，无待锁引用方可写入。相同声明重试不续期，配置不一致取较长值。ACKED 保存固定回执和绝对截止，关联任务不能按普通 SECURITY 期限删除。
- 只有新版任务带有与 DONE 一起写入的投递证明。历史普通任务缺乏可靠完成证明时继续占用空间，相关父链也随之保留。旧变更通过专用补确认入口核对真实终态。未知根、孤立回滚、旧实例、无截止、无法证明归属和单组超出批次上限的记录都需要另行核查。
- 三组 Auth 和 IAM 模板默认 `legacy`，未打开写证明、确认、历史补扫或短保留。投影退出需同时停止写入并核对消费者。物理清理暂停不影响业务收敛。截止取数据库 UTC，严格晚于边界方可删除。详见[运行手册](../../../../../../databases/auth/README.md#可靠投递和保留)。
- 每个清理实例按表设置 60 秒固定延迟、每轮一批、每批最多 100 行、5 秒事务上限。短保留灰度期间仅启用一个清理实例。扫描名额包含受保护记录。游标对同一截止按 ID 续扫，下一圈重访，重启从头核验。若组内关联超过批次上限，作业不拆组。
- 指标按表、类别和固定结果聚合。locked.read 为带锁候选查询时间，包含读行和解密，精确锁等待另看数据库。每轮扫描字节和计数不能累加成存量。盘点须在获准快照上分别执行 [Auth](../../../../../../tools/security-storage/auth_retention_inventory.sql) 和 [IAM](../../../../../../tools/security-storage/iam_retention_inventory.sql) 只读脚本，核对页、索引、binlog 和副本增长。聚合 SQL 不验证密文，不可作为删除名单。

## A5 隔离实测

| 用例 | 实际结果 |
| --- | --- |
| 冻结任务集合 | 同一副本共 4 条 DONE。observe 预报 3 条，依次仅开投影 1 条、普通安全和审计各 1 条。差集为空，无证明的 1 条继续保留 |
| 父子顺序 | 待办消失后，下一轮才重验关联链。预演与执行均为 token、session、context 各 1 条，第三次执行无新增候选。含登录 operation 的另一组在旧期限下同批删除 4 条 |
| 期限与保护 | 校验绝对截止和 1、7、30、90、365 天的等号与后 1 微秒，拒绝零天配置。较晚恢复窗、活跃链、未决宽限、缺根、未知类型、无证明、旧实例、补钥、当前验签指针及永久栅栏均未误删 |
| 分页和并发 | 225 条积压，中途加入 25 条，三轮后分别余 125、51、0 条到期审计。第二轮另有 1 个受保护名额。占锁行由其他扫描跳过，释放后回绕重访。破坏密文时批次回滚并暂停 |
| 签名及回执 | 通过本机 HTTP 验证 UTC 微秒、签名和回执反序列化。拒绝错路径、错调用方、篡改执行代次、错实例、错误终态、待锁引用和过短回执。105 天约定不会因重试缩为 90 天，提高到 110 天后延长 |
| 宕机窗口 | 模拟丢响应、进程重建、两个 worker、过租约旧回执。仅原 READY 继续确认，不再推进 scope。已过确认绝对截止的 Auth 操作与原 DONE 同时清除，不再追加 90 天。IAM 未确认不清理，已删确认和过期 block 均未重建意图 |
| 暂停与投递 | paused 下实际执行登录凭据读取、撤销、固定 eventId 审计、变更收敛、领取和确认。三份 Auth Boot JAR 在本机回环使用测试凭据，禁用独立文件监听和远程注册。验证首个接收响应延迟、持有进程退出后的租约接管与旧 fence 拒绝 |
| 连接池保护 | Druid 与 Hikari 两项测试通过。另在三节点 GR 主库上使用带 stat 和 wall 的 Druid 双连接池，先占用 1 个连接，清理事务签出第 2 个后停删，1 条过期记录仍在。释放后使用新作业复核并成功清理 |
| GR 切主 | 临时三成员单主 MySQL 8.4，ONLINE、ABORT_SERVER。旧主首轮删除 1 条后计划切主，旧主下一批停止，接管主删除其余 2 条。重复执行和切回后只剩 1 条活跃记录。另跑三项 GR 事务屏障测试 |
| 恢复 | 独立测试库插入 5 条过期及 1 条活跃凭据，单事务逻辑备份。observe 留 6，enforce 后仅活跃 1 条，重跑不变。备份导入脱离服务的另一个空库，全部 6 条通过原账本解密核对。IAM 039 存量 1 条迁移后和恢复后均 1 条，确认列仍空 |

真实连接池、切主与备份为一次性隔离演练。切主使用测试专用连接并在两次批次之间切换，未模拟机房级故障。恢复未接入任何应用实例。以上样本保护误删为 0，不能据此推导目标环境峰值吞吐。

## 索引与交付

隔离 MySQL 上应用 001–005。反向索引先在空表检查，再对 binding、outbox、signing_key 各补入 900 条纯执行计划样本并 ANALYZE。空表上优化器可能选用其他索引并排序，补样后两条反向引用均为 ref。样本仅用于计划检查，不参与密文清理。

| 查询 | 实测选用 |
| --- | --- |
| token、session、context、binding、operation 的到期页 | 002 对应 `ix_*_retention`，range |
| 已完成任务和变更确认领取 | ix_outbox_done_channel、ix_operation_confirmation，range |
| 任务归属、当前绑定反查 | ix_outbox_operation、ix_binding_context，ref |
| 退役验签 | ix_signing_status，range，继续核对实例和指针 |
| IAM 双方确认与待锁引用 | ix_mutation_confirmed，range。idx_pending_auto_lock，ref |

## 复验与边界

沿用 [P1 隔离变量](./01-acceptance.md#测试环境和复验)及 [P3 回归配置](./03-acceptance.md)。使用 JDK 21 和仓库 Wrapper 的 offline 测试。Auth 定向覆盖 LedgerRetentionIntegrationTest、LedgerMutationFencesIntegrationTest、LedgerClusterClaimsIntegrationTest 和 JwtKeyDirectIntegrationTest。IAM 覆盖 IamSecurityMutationsIntegrationTest 与 IamStorageWiringTest，公共框架覆盖 SecurityMutationTransportHttpTest。使用新构建的 Auth Boot JAR 设置 LEDGER_TEST_AUTH_JAR，另行用独立三成员测试集群设置 LEDGER_GR_JDBC_URL、LEDGER_GR_JDBC_USER、LEDGER_GR_JDBC_PASSWORD。不可指向已有业务库。

- 25 个模块 test 任务按最终 XML 统计 2626 项，2613 通过、12 条件跳过、1 失败。包含 Gradle 增量复用结果，data-redis 无独立用例。P4 定向功能、真实三成员 GR 事务与三进程 Auth 故障转移通过。最后一轮旧响应迟到和进程退出两例，均由另一实例接管，租约过期到 DONE 分别为 206 ms 和 69 ms。数值仅为本次隔离观测。Auth、IAM、Gateway、BFF、Member 五个可执行包构建成功。
- 条件跳过包括 IAM 浏览器和规模场景 5 项、Auth 集群领取和调度基准、容量及 Nacos 场景 5 项、独立文件资源隔离场景 2 项。临时池耗尽、切主与恢复演练另计，不计入 Gradle 常规用例总数。
- IAM 列注释 9 项、初装来源 6 项、包边界 10 项、服务初装 1 项、部署预检 19 项通过。三组配置默认值、Auth 005 双份脚本一致性、IAM 初始化与评审文件、六库发布校验及 Agent 指引检查通过。IAM 结构为 67 表、570 列。
- 沿用 P3 独立发布阻断。唯一失败为 `DeployedKeySetTest.threeEnvironmentsCarryDistinctSignedManifests`。仓库 DEV、TEST、PROD 的 h2 签名清单已过期，详见 [P3 实测](./03-acceptance.md)。未更新密钥、签名、时钟或放宽测试。保留目标环境消费者、存量容量、回退点、旧作业全部退出、投影排空、性能及发布门禁。现场先验收再按投影、普通安全、审计、会话链、双方终态逐项灰度。需要回退时先暂停物理回收，再核实兼容版本和恢复点。
