# P1 账号安全隔离验收

2026-12-25，基线与六个先行失败见 [P0](./00-baseline.md)。本阶段只涉及账号逻辑和兼容结构，未执行现场变更。代码、脚本与证据留在当前工作树，没有提交号。

## 改动与约束

| 位置 | 已实现 |
|---|---|
| [失败处理](../../../../../../ingot-framework/ingot-security/ingot-security-account/ingot-security-account-core/src/main/java/com/ingot/framework/security/account/domain/service/AccountFailureService.java) | 登录与二次确认共享窗口、串行计数与锁定条件。IAM 以账号版本行和锁状态行串行化，Member 在本地事务内完成。确认不通过时先提交记录，再返回业务错误。失败回调支持按用户名或手机找回账号 |
| [IAM 待锁处理](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/security/IamAutoLocks.java) | 达阈与 LOCK 意图同事务提交。事务外调用 Auth。按 ID、版本、代次、期限和引用核验，正式锁与终态同事务。每次补偿按到期租约与 ID 取至多 100 项，复用 1 秒调度、60 秒租约、120 秒硬截止。失败退避为 2、4、8、16、32 秒，受截止限制。过期先推进代次并回滚，再原子替换引用，保留原租户。超过两分钟告警 |
| [密码写入](../../../../../../ingot-framework/ingot-security/ingot-security-account/ingot-security-account-core/src/main/java/com/ingot/framework/security/account/domain/service/ChangePasswordUseCaseService.java) | 校验与编码在账号写锁外执行。新口令只编码一次，按校验时版本写回。重置先检查可见性与权限，随机候选遇到重复最多尝试三次，固定值直接拒绝。按同一策略快照写历史和过期状态 |
| [历史持久化](../../../../../../ingot-framework/ingot-security/ingot-security-credential-data/src/main/java/com/ingot/framework/security/credential/data/service/PasswordHistoryServiceImpl.java) | 当前值占一个名额，按版本和 ID 降序取最近 N。槽复用不依赖创建时间，缩容随成功写入完成。可带入变更前账号哈希。原双重编码行无法可靠还原，不做批量重编码 |
| [凭据检查](../../../../../../ingot-framework/ingot-security/ingot-security-credential/src/main/java/com/ingot/framework/security/credential/service/impl/DefaultCredentialSecurityService.java) | 准入和成功扣减使用当前策略、账号 UTC 改密时间，旧记录时间只作过渡兜底。截止等号即过期。关闭过期策略时登录不读旧表。0 天明确清空过期和预警时间。IAM 缺必需能力拒绝就绪，事实查询失败阻断认证并返回 503，不计密码错误 |
| 事务信号与投递 | 失败和锁定事件沿用现有事务发布器，锁信号只在正式锁提交后发送。数据库提交与事件最终送达仍存在独立边界。Auth 异步通知到达 IAM 前的丢失不自动重放。未调整 Redis 的键、TTL、保留期，也未新增清理作业 |

## A1、A2 证据

- [账号集成测试](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/infrastructure/security/AccountFailureIntegrationTest.java)使用真实 MySQL、Spring 事务代理、MyBatis 和 BCrypt。覆盖阈值前后、越窗、并发、成功清零、二次确认业务错误、HTTP 回调、意图插入回滚、同 ID 重试、策略变化、旧执行者迟到、租户保留与 Member 本地事务。对 IAM 入站处理、存储和协议边界分别断言。
- 两组子 JVM 分别在调用阻断前及确认阻断后本地事务提交前被强制终止。父进程只凭已提交记录重领并收敛，计数均为 5，最终一个阻断标识、一个正式锁、一个锁定事件调用和一个锁信号。子 JVM 使用独立连接的幂等阻断替身。真实 Auth 账本由 LedgerMutationFencesIntegrationTest 独立覆盖。未把分段测试视为两套线上服务联合断电演练。
- 口令用例覆盖注册、管理员重置、首次强制改密、普通改密、重复拒绝、旧格式、同秒槽复用、策略 N 大于和小于本地默认值、关闭再开启、非法 N、版本冲突和写后回滚。关闭策略时临时移走两张表验证不依赖它们。重新启用过期策略验证 UTC 截止、期限缩短和放宽、并发扣减不为负。
- **P2 边界**　P1 的成功通知仍在登录后异步到达。并发扣减不为负不能证明准入名额未超发。按登录操作去重、宽限预占与确认、失败释放，以及旧过期表退出均留到 P2。

## 部署与回退

按 [IAM 045 升级说明](../../../../../../databases/iam/migrations/README.md) 区分新装和存量，Member 只执行自己的兼容增量。已用旧版框架 DDL 和合成锁记录演练增量，剔除自增高水位后，IAM 三张表、Member 锁表与全新安装的 SHOW CREATE TABLE 一致。保留原锁、计数及所有用户数据。回退检查脚本只读，待处理引用不得清除。新旧读取方未完成切换时禁止启用新写入，未确认兼容回退版本时保持维护窗口。

## 测试环境和复验

使用 JDK 21、Gradle Wrapper 8.14.5、隔离 MySQL 8.4.13 和 Redis 8.2.0。测试连接仅指向本次临时容器。IAM 与 Auth 的账本测试使用专用 ingot_ledger_test 入口，并由测试创建随机库。IAM_MYSQL_HTTP_TEST 与 IAM_TENANT_LIVE_MYSQL_HTTP_TEST 打开隔离 HTTP 套件。真实时区、单机守卫与 Redis 校验使用同批容器。两个 IAM HTTP 套件连同其余测试在默认测试堆下曾内存不足，复验用临时 Gradle 初始化脚本将 IAM 测试堆上限设为 1792 MiB，Auth 为 1024 MiB。Gateway 的测试事件目录改指临时可写路径。以上均未写入运行配置。

## 2026-12-25 复验结论

**P1 隔离功能验收通过**。P0 的六个失败用例在修复后全部通过。对 14 个模块执行仓库 Wrapper 的 test 任务，最后一次构建成功。按各模块最终 JUnit XML 汇总，未重复计算局部重跑，未变更模块由 Gradle 复用已有通过结果。

| 范围 | 通过 | 跳过 | 失败 |
|---|---:|---:|---:|
| account-core、account-adapter、account-web-support、credential、credential-data | 101 | 0 | 0 |
| IAM Provider | 1629 | 5 | 0 |
| Auth Provider | 235 | 9 | 0 |
| Member Provider | 26 | 0 | 0 |
| authorization-server、security-common、recording、event-store-mysql | 231 | 2 | 0 |
| BFF、Gateway | 109 | 0 | 0 |
| 合计 | 2331 | 16 | 0 |

- IAM 中 AccountFailureIntegrationTest 25 项全通过，IamSecurityMutationsIntegrationTest 5 项全通过。角色与租户隔离 MySQL HTTP 用例分别通过 23 项和 14 项。DEV、TEST、PROD 两种存储模式的就绪装配与禁止测试配置覆盖的 7 个用例均通过。
- 跳过的条件用例包括 IAM 浏览器、压测与上下文基准 5 项，Auth 集群复制、独立进程切换、Nacos 和容量基准 9 项，security-common 的独立文件存储数据库与集群用例 2 项。没有连接现场，也没有宣称通过集群故障、浏览器、容量或发布验收。
- 工具测试共 33 项通过。涉及包边界 10 项、结构与注释 9 项、MySQL 注释 3 项、框架结构 6 项、MySQL 框架结构 5 项。后者含 [升级与回退保护用例](../../../../../../tools/iam/test_framework_schemas_mysql.py)。初始化脚本、结构快照、数据库评审、六库发布指纹、Agent 指引、规格链接和 Git 空白检查均通过。
- 复验方式为在隔离环境开启上述环境开关，运行 `./gradlew --offline --max-workers=4` 加表中各模块的完整测试任务。仅运行真实 MySQL 账号回归时选 `:ingot-service:ingot-iam:ingot-iam-provider:test --tests '*AccountFailureIntegrationTest'`。必须提供隔离测试库的 LEDGER_TEST_JDBC_URL 和 LEDGER_TEST_JDBC_PASSWORD，否则条件用例会跳过。重复跑同一套件且只改变环境变量时应强制该测试任务重跑并核对 XML 跳过数。
- 继续保留 [P0 现场待验项](../TASKS.md#p0)、P2–P5 和独立正式发布门禁。仓库内账号与凭据端口的新增方法已同步实际实现与消费者。若现场有仓库外自定义实现，升级前还需对照新增端口编译和联调。
