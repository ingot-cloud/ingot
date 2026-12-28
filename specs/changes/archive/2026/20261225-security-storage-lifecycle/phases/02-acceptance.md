# P2 IAM 密码状态与升级验收

2026-12-25 完成 [A2、A3](../REQUIREMENTS.md#验收标准) 的隔离功能验收。[任务清单](../TASKS.md#p2)保留现场门禁。本轮仅变更后端工作树，未提交，未更新 current，未进入 P3。

## 交付与边界

| 范围 | 实现与核对 |
|---|---|
| 新装 | [IAM 账号](../../../../../../databases/iam/001_identity.sql)新增可空 JSON，无新索引。历史哈希从 255 扩至 300。普通截止和提醒均按 UTC 改密时刻计算，初始平台账号仅在新建时写入改密时刻 |
| 存量 | [046 增量](../../../../../../databases/iam/migrations/046_account_grace.sql)只扩结构。保留旧表和独立 [兼容 DDL](../../../../../../ingot-framework/ingot-security/ingot-security-credential-data/src/main/resources/sql/ingot-security-credential-data/legacy-expiration.sql)。[操作手册](../../../../../../tools/iam/password-grace.md)列明包检查、证据格式、游标、隔离、切读、停写与回退 |
| 账号 | [时间函数](../../../../../../ingot-framework/ingot-security/ingot-security-credential/src/main/java/com/ingot/framework/security/credential/service/PasswordWindow.java)从单份本地或 remote 配置构造不可变快照。[IAM 实现](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/persistence/PasswordGraceRepository.java)按账号行锁和实际密码时刻限制本周期额度。账号资料更新不能写口令，软删保留恢复所需的历史与锁状态 |
| 登录 | [Auth 任务](../../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/ledger/LedgerPasswordGrace.java)复用 SECURITY 通道和加密载荷。v1 任务同时固定原操作、账号、代次、策略、截止和候选绑定。普通密码授权正式保存或 BFF LOGIN 提交时确认。预授权、切换、刷新和恢复不会创建新占用 |
| 恢复 | 先提交待确认任务再锁外预占。正式激活同事务写 ACTIVATED，未知结果到期由 Auth 在任务行锁内写 ABORTED。操作最长 30 秒，受候选和初始期限约束。放弃后再等待原截止与签名窗口均过去。未决任务保护原操作、会话和上下文。IAM 不靠单方超时释放 |
| 切换 | DEV、TEST、PROD 均支持 SHADOW、MIRROR、TARGET。首装默认 TARGET。存量必须先显式指定 SHADOW，兼容接收端先上线。切换前排空跨版本在途请求并核实旧清理器已经退出。无新增 Redis Key、TTL 或线上数据清理 |

## A2 口令周期与故障

- 固定时间验证 72 小时等号、初始优先、非正初始期限、普通期限关闭及 maxDays 为 0、90 天改 30 天、提醒下界、额度 0、1、3、32 与越界。已用数在关闭、重启和策略调整后保留。缺改密时刻、未知状态和策略漂移拒绝放行。
- [IAM MySQL 用例](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/infrastructure/security/AccountFailureIntegrationTest.java)共 32 项通过。两个操作并发争抢最后一次仅一个获准。同请求重试不多扣，确认后移除定位符。锁定和资料版本变动不恢复额度，改密或重置的版本冲突及事务回滚保留原额度。旧周期确认只能在证明实际改密后终结。
- 在无旧过期表的隔离数据库验证新准入、预占、确认、改密和软删。关闭普通期限的判定测试还移除了宽限查询所依赖的测试表，Auth 端断言宽限客户端零调用。SHADOW 保留原回调，MIRROR 在预占和释放时更新镜像，TARGET 无异步扣减。
- 本机回环 HTTP 把真实签名客户端接到 IAM MockMvc 和 MySQL。验证两个端点的 DTO、摘要、路径重放、内容篡改和依赖异常。Auth 账本集成测试以可注入故障的对端模拟首次预占和确认响应丢失、激活后重建服务、任务重试、超时认领和迟到激活。预授权重载不采信浏览器同名参数。BFF 提交、重复交付、恢复、切换和直接授权刷新没有重复扣减。
- 原有注册、历史 N 调整、跨租户撤销范围、重置、锁定、Member 及受限入口回归通过。未运行跨主机网络故障、真实断电和浏览器全链路验收。

## A3 结构与升级演练

| 步骤 | 隔离结果 |
|---|---|
| 首装与扩展 | 实际 P1 初装快照 68 表，P2 初装 67 表、569 列。对存量连跑两次 046，账号与历史表按仓库 DDL 规范化后与新装一致。原 255 字符值无损，300 字符写入成功 |
| 异常隔离 | 原 P1 平台种子无改密时刻且无证明，工具返回隔离并产生零写入。另测强改冲突、时间冲突、未知额度、负数、越界和未决状态。并发改密导致旧批次应用数为零，重新读后再判 |
| 回填与复扫 | 合成证据对应同次改密，账号微秒 654321 保留。原额度 3、剩余 1，折算 priorUsed 为 2。初次应用 1 行，复扫无变更。版本和最后登录时间保持不变。另测仅旧时刻有证据的修复和从未启用且无旧记录的账号 |
| 切读和停写模拟 | 固定同一评估时刻，90 天改为 30 天后合成账号立即到期，仍有 1 次宽限，平台管理员可用候选 1。隔离样本无孤儿、无未解释差异。镜像阶段和无旧表阶段分别验证，未执行站点切换 |
| 回退 | 用当前事实重建镜像并复扫，剩余仍为 1，旧表到期时间与 30 天策略一致。新 Auth、IAM 可执行包通过离线能力检查，分别混用工作区原有旧 Auth 包、旧 IAM 包均被拒绝。此项未验证实际运行实例已退出 |

## 测试与复验

JDK 21、仓库 Gradle Wrapper 8.14.5、隔离 MySQL 8.4.13 和 Redis 8.2.0。沿用 [P1 的测试设置](./01-acceptance.md#测试环境和复验)，启用两个 IAM MySQL HTTP 套件、UTC、单机存储守卫及 Redis 测试。Auth 和 IAM 的 bootJar 构建成功。以下按 14 个模块的最终 JUnit XML 汇总，不重复计算局部重跑，未变更任务允许 Gradle 复用结果。

| Java 范围 | 通过 | 跳过 | 失败 |
|---|---:|---:|---:|
| credential、credential-data、account-core、adapter、web-support | 104 | 0 | 0 |
| IAM Provider | 1643 | 5 | 0 |
| Auth Provider | 241 | 9 | 0 |
| Member Provider | 26 | 0 | 0 |
| authorization-server、security-common、recording、event-store-mysql | 231 | 2 | 0 |
| BFF、Gateway | 109 | 0 | 0 |
| 合计 | 2354 | 16 | 0 |

- 跳过项来自 TenantLiveMySqlHttpTest 的 5 项条件场景，Auth 的集群认领、组复制、容量、Nacos、故障转移与调度专项 9 项，以及文件隔离和分组 2 项。均未计入通过数。
- Python 94 项通过。IAM 包边界 10、源清单 6、框架结构 6、框架 MySQL 5、注释 9、注释 MySQL 3、P2 升级 MySQL 4、冷启动与种子 32、服务预检 19。另核对三组模板三种模式及不一致拒绝、六库交付结构指纹、生成器复现、指引检查与差异空白。
- 必须在现场另行核对业务账号与管理员、回退包、旧节点和离线作业，完成排空、对账和切读。连续观察至少 7 天并覆盖一次策略变化，确认无未决差异及回退通过后方可停旧写。物理移除旧表留给后续独立版本。性能、正式发布和 P3–P5 保持原门禁。
