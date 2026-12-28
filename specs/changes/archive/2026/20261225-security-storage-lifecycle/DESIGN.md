# 总体设计

## 1. 现状与判断依据

依据仓库源代码、DDL、三套 Nacos 模板和已归档的本机证据。尚未读取现场覆盖配置、数据量和 Redis 键，以下基线不可替代 P0 盘点。所有目标值只在对应阶段获批、验证、启用后生效。

| 核对项 | 已有事实 | 计划变化 |
|---|---|---|
| 登录与 OAuth | [Auth 装配](../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/config/SecurityLedgerConfiguration.java)使用 JDBC 账本，框架保留 Redis 条件实现 | 明确当前消费者，移除无用路径。在线判定仍经 Auth |
| 密码和锁 | [IAM 初始化](../../../../../databases/init/iam.sql)含账号、锁、历史、过期和安全事件。普通过期默认关，初始 72 小时、历史 5 次 | 改密状态回归账号。单次判定使用同一生效策略，失败记录与业务拒绝分别提交 |
| 变更与事件 | [IAM 结果协议](../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/security/IamSecurityMutations.java)与 [Auth 阻断](../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/ledger/LedgerMutationFences.java)分库，安全事件可关闭并在提交后投递 | 业务结果可回查，双向确认后有限保留。事件不承担解锁证明 |
| 数据增长 | [现行保留作业](../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/ledger/LedgerRetention.java)每实例每表每轮 100 条，固定延迟 60 秒。部分终态无截止 | 先停止无效写入，再分类型预演清理，最后切换快照编码 |

## 2. 存储归属和表级取舍

下表 Auth 表名除首行外均带 `auth_security_` 前缀。基础结构见[客户端表](../../../../../databases/init/auth.sql)和[九表迁移](../../../../../databases/auth/migrations/001_security_ledger.sql)。

| Auth 表 | 唯一职责 | 取舍 |
|---|---|---|
| oauth2_registered_client | 客户端、密钥校验材料、授权和时长配置 | 保留。缓存需主动失效和有限 TTL |
| control | 结构版本、实例代号、执行模式、当前密钥指针 | 保留，不按业务到期清理 |
| binding | 浏览器槽位、重新登录代次、绑定的根上下文 | 保留。相同浏览器能发起多次登录，旧结果不得覆盖新槽位 |
| context | 原登录的 root、当前 sid、组织代次及绝对截止 | 保留。切换组织不延长原始期限 |
| session | 每个 sid 的 OAuth 授权和在线身份 | 保留。有效阶段完整授权的主副本 |
| token | AT、RT、授权码等摘要索引、状态、一次性消费和 BFF 定位 | 保留。一个 sid 可有多个仍有效 AT。BFF_COOKIE 改存最小关联 |
| operation | 原操作、来源、请求摘要、执行租约、结果与恢复证明 | 保留。区分普通操作、账号变更、密钥工单，分别回收 |
| scope | 账号凭据代次和正式撤销范围 | 保留。撤销后不重置代次，不用按时间过期的黑名单代替 |
| outbox | 可靠执行和重试，现有 SECURITY、AUDIT、PROJECTION 三通道 | 保留。停止新投影后排空存量，保留旧格式识别能力 |
| signing_key | 加密签名密钥和验签生命周期 | 保留。尊重实际验签截止、吊销与补钥工单 |

| 其他数据 | 权威与目标 |
|---|---|
| `iam_account` | 持有当前哈希、改密时间、强制改密及有限宽限状态。复用账号版本与行锁 |
| `fw_security_password_history` | IAM 只保存有限历史，按单调写入版本校验。维持框架 DDL 归属 |
| `fw_security_password_expiration` | 退出 IAM 读写和初始化结构。框架兼容实现独立保留到消费者核清 |
| `fw_security_account_lock_state` | IAM 与 Member 各自持久化账号失败计数和正式锁。Redis 信号丢失不解除锁 |
| `iam_security_mutation` | IAM 本地提交或回滚证明。无密码、令牌或业务正文，增加双方确认后的最早回收时刻与清理索引 |
| `fw_security_event` | IAM、Member 各自本地记录。Auth、Gateway、BFF 默认发往 Security。沿用唯一事件 ID、分类、优先级及投递约定 |
| `iam_authorization_audit`、归档表、`fw_audit_outbox`、`audit_event` | 服从独立业务审计模式。Auth 的 AUDIT 通道投递安全事件，不能用业务审计服务接收状态代替 |
| Security 策略表 | remote 模式以安全中心为准，local 以 Nacos 为准。缓存只保存可重取的策略。网关、锁定、凭证、并发和登录防护均沿用已有策略来源 |

## 3. 三条执行链

**密码登录。** 读取账号和锁定状态 → 取得凭据代次并重新读取身份 → 检查初始及普通期限 → 校验新鲜密码 → 确认必要的宽限名额 → Auth 校验原证明、正式范围、客户端及绝对截止并激活 → 成功后记录登录。选择组织、重试与重放使用固定操作身份。防护失败计数与登录成功后的遥测分开处理。

**账号安全变更。** IAM 登记 PREPARED → Auth 先提交凭据阻断、原范围撤销及可靠任务 → IAM 在同一业务事务内校验账号版本和执行代次，写业务和 COMMITTED，失败则在原结果确认后记 ROLLED_BACK → Auth 只采信固定操作的终态并解除临时阻断 → 双方确认结果已接收。原租户已完成撤销不因回滚而恢复。全局凭据代次阻止旧身份派生，其他租户已生效的普通 AT 仍按原范围判定。跨服务请求发生在本地锁外。

**管理员重置示例。** 当前口令、改密时间、强改与宽限随账号提交，历史按 P1 写入。安全事件记录“发生重置”，管理审计记录“操作人与目标”，mutation 证明“事务是否提交”，outbox 保证“后续动作完成”。沿用原操作 ID、eventId 和 traceId 各自语义，关联只传受控内部标识。跨服务重投使用相同事件 ID，不按时间或账号合并不同操作。严禁将凭据、指纹、完整请求或密文快照复制到审计。

## 4. 协议、故障与安全边界

- [账本](../../../../current/security/session-ledger/SPEC.md)、[会话安全](../../../../current/security/session-safety/SPEC.md)、[同源登录](../../../../current/security/same-origin-login/SPEC.md)和[切换](../../../../current/security/tenant-organization-switch/SPEC.md)仍是身份约束。JWT、Cookie、Redis、LKG 均不能独立放行。保留真实 AT 登记、sid、root、generation、scope、指纹、Origin/CSRF 与上下文检查。
- [客户端初始配置](../../../../../databases/init/auth.sql)中授权码 300 秒、AT 7200 秒、RT 604800 秒且不复用。BFF 默认会话上限 7200 秒、事务 600 秒、执行租约 30 秒、恢复 60 秒。各阶段取来源链更早截止，不按 RT 名义时长续长 BFF。业务有效期、操作恢复期、物理保留期分别计算。
- 不新增公开路由、浏览器参数、权限码或 JWT 声明。保留无效身份 401、上下文冲突 409、挑战 412、依赖不确定 503 的现有对应场景。密码错误继续使用原通用响应，明确过期沿用原分类。安全变更依赖异常沿用 `SECURITY_MUTATION_UNAVAILABLE`，不泄露账号、版本或内部错误。不自动重放业务写入。
- 新内部请求只对精确服务身份、方法和路径授权，复用既有签名时间窗、请求规范化、独立密钥与加密通道，不对网关公开。认证失败拒绝，超时只核对原操作。P2、P4 分别定义最小请求体。UTC 微秒时间，协议数字期限保持原单位。所有配置变动在三组模板和运行手册同名记录。
- 继续遵守 [IAM 即时授权](../../../../current/iam/tenant-live-authorization/SPEC.md)、[分层缓存](../../../../current/framework/layered-cache/SPEC.md)、[h2](../../../../current/security/transport-crypto/SPEC.md)、[密钥生命周期](../../../../current/security/secrets-lifecycle/SPEC.md)。部署模式保持 standalone 或 group-replication 的现有事务守卫。任何不确定性都不允许切换到旧 Redis 身份路径。

## 5. 发布、迁移与回退总则

1. 首装按[初始化序列](../../../../../databases/init/sequence.json)及[账本手册](../../../../../databases/auth/README.md)使用最终结构。存量走[版本化增量](../../../../../databases/iam/migrations/README.md)，先核对实际版本和指纹，不改已应用迁移，不将 `databases/ingot_iam.sql` 用作升级或恢复。
2. 先扩结构和双读能力，再让所有节点写兼容版本，验证回填与差异，切读，关旧写，最后另一个发布窗口收缩。新内部接口先部署接收端。P2 的宽限任务和 P4 的安全变更载荷各自带协议版本，新任务的处理器、维护工具和清理器必须先能双读。全节点兼容后才启用写入。P5 的 BFF v2 编码单独切换。确认旧节点、离线任务和回退包的最低兼容版本。任一能力缺失保持旧行为或拒绝启用该阶段。
3. 每个阶段分别保存脱敏计数、版本、备份引用、密钥可用性和恢复演练记录。破坏性步骤必须先出模拟报告并核对恢复点。清理仅暂停后续删除，已删数据只能在隔离库按证据恢复。不可把旧账本或旧 Redis 恢复成当前有效身份。
4. 测试覆盖 JDK 21 仓库 Wrapper 受影响模块、真实 MySQL 和 Redis、服务间契约、双端浏览器及多节点失效。阶段条件见[任务](./TASKS.md)。更改数据模型、接口或安全语义须先修订方案并确认。

## 第 22 轮复核范围

继续用原判据验证。组读写维持原 10 万成员、100 读加 5 写的对照，增加稀疏编号、分散部门来源、三名操作者分开改名和单节点接收八成读取的场景。每个写入者使用自己的目标与版本，逐页核对总数、顺序和改名前后的可见区间，核对各目标审计量及撤权。清理复测按真实每表批次和延迟计算，区分可删积压、从未取得证明的任务及关联保护，分别记录拒发、失败和未测项。测试参数不改变部署默认值。

### 已确认的首装配置

现行 Auth 和 IAM 初装均为 TARGET，IAM 初装不创建旧过期表。原模板仍生成会话投影，P4 投递证明关闭时新 DONE 也缺少回收证据。2026-12-27 用户确认 DEV、TEST、PROD 模板均为首装，批准采用以下配置。既有实例保留已生效的开关，不直接套用首装模板。

- 只调整新装模板，关闭新投影写入，保留旧任务投递能力。启用投递证明和 Auth、IAM 双方终态确认，复核同代实例配置，保持原 30/365 天保留期，不开启缩短期限、补扫或现场删除。
- 维持 v1/v2 双读，仍按应用验证后开启 v2。保留 SHADOW/MIRROR 供已有测试库使用，不在新装执行旧表、旧键迁移。旧表物理删除和旧包退役另行决定。
- 三组模板、交付包和两端实际绑定须测试一致，任一实例需要旧读者时停用简化方案。回退时停止新开关，保留证明和双读能力，已生成记录不得清除。

### 清理容量复核（已确认）

2026-12-28 用户批准仅为 Auth Outbox 增加可选分批清理并在隔离环境复测，正式站点仍需独立授权和容量验收。

三工作者固定 60 秒延迟，按每秒 5 条成熟回执到达测得前两轮分别删除 299、300 条。失去一个工作者后本轮删除 200 条、积压 101 条。原配置三工作者理论上限就是每秒 5 条。依 [P4 限流](./phases/04-retention.md)及 [LP04](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance) 在提速前评审以下调整。

- 仅为 Auth 的 outbox 增加可选 `ingot.security.retention.outbox-batches`，取值 1–10，代码和三组首装默认均为 1。超界不启动。IAM、其他账本表、调度间隔、保留期、清理类别及回执规则不变。
- 有满页时才继续。每批独立短事务、最多 100 行，复核暂停、主库、复制、连接池和在线负载，共用该表本轮最多 5 秒执行预算。预算用尽不开始新批次，事务内仍按整组完成或回滚。游标和统计按成功提交推进。未证实、未到期或有关联的记录继续保护。
- 用相同的真实调度间隔、三工作者与中途失去一个工作者、5–20 条每秒到期流量做隔离对照，核对受保护记录、活跃请求、失败中止和恢复。只在隔离库显式增批。现场提速需独立评审主库负载、复制和延迟。退回 1 仅影响后续吞吐，已删除数据仍依赖隔离恢复点。
