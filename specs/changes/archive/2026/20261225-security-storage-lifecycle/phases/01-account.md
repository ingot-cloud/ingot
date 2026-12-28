# P1 账号安全逻辑

**进入条件**　P0 已用合成账号记录真实调用链。优先用独立失败测试锁定现象。若当前版本已修复某项，保留回归证据并取消重复改造。

2026-12-25 已完成本阶段开发。下列问题描述对应改造前的 [P0 基线](./00-baseline.md)，测试结果与限制见 [P1 验收记录](./01-acceptance.md)。

## 1. 失败计数与自动锁定

[登录失败](../../../../../../ingot-framework/ingot-security/ingot-security-account/ingot-security-account-core/src/main/java/com/ingot/framework/security/account/domain/service/RecordLoginUseCaseService.java)和[二次确认](../../../../../../ingot-framework/ingot-security/ingot-security-account/ingot-security-account-core/src/main/java/com/ingot/framework/security/account/domain/service/ConfirmPasswordUseCaseService.java)在事务内发起自动锁定。[IAM 变更入口](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/security/IamSecurityMutations.java)拒绝未登记的已有事务。二次确认抛出的运行时异常还可能回滚未达阈值的计数。现有 Mock 测试无法证明跨模块提交结果。

### 事务划分

1. 在敏感业务持锁前完成口令确认。两个入口复用失败处理用例。编排层无业务事务，短事务锁定 `(user_type,user_id)` 的锁状态行，按 UTC 处理计数窗口、原子递增、登记失败事件。确认失败在计数提交后向外返回原业务错误。已锁账号不重复计数或发锁定事件。登录成功重置计数不得抹掉待锁定或正式锁。
2. IAM 达阈时在**同一短事务**复用 `iam_security_mutation` 的字段和摘要规则登记固定 LOCK 意图。此处仅做本地插入，与计数共用同一事务管理器和连接，不调用当前会新建事务或发 RPC 的入口。该意图保留账号、来源租户、请求摘要、版本与截止。新增 `fw_security_account_lock_state.pending_auto_lock_id VARCHAR(64) ASCII NULL` 和索引 `(pending_auto_lock_id)`，只引用该意图，不另建任务表。待处理状态由该列表示，`locked=true` 仍只代表已完成锁定。锁行串行判定，同一轮只有一个请求能登记意图。手工锁定、解锁和其他同账号写入遇到待处理返回可重试的安全状态不可用，不抢占意图。Member 保持本地原子计数和锁定，兼容列始终为空。
3. 提交后立即在事务外以原 ID 调 Auth block。原执行者与补偿者共用租约和 fence。Auth 阻断成功后，按既有 mutation → 账号 → 锁状态顺序重验版本、意图和期限，写入正式锁、清空待处理引用、提交 COMMITTED 并登记一次锁定事件。自动锁时长按最终应用时生效的对应账号域策略确定，从正式锁定时起算。已达阈的意图不得因后来调高阈值而静默取消，策略禁用或不可解析时保留并告警。
4. 待处理期间，身份加载、二次确认、组织切换、结果恢复、登录成功清零都检查该引用。禁止新的通过决定，依赖不明按 503 处理。授权用到锁定态的直接 SQL 同步检查。原会话撤销仍以 Auth 提交为界，不宣称异步失败通知发出即完成撤销。提交后才发正式锁信号。不得让 Redis 信号承担阻断证明。
5. 复用 IAM 定时收敛入口，每秒按索引最多取 100 个待处理 ID，按租约到期和 ID 公平推进。RPC 在锁外。Auth 返回不明先核对同一操作，期限内只能幂等继续原意图。过期 PREPARED 必须先锁行、确认未提交、推进 fence 并持久回滚，原锁引用继续保护。补偿创建新意图并原子替换引用，沿用原租户，重取账号版本。若 Auth 仍阻断，等待其核对旧终态后再推进。使用退避和超龄告警，不靠删行解锁。迟到的执行者不能更新新的引用。
6. 记录登录结果由 Auth 异步通知的既有边界单独验证。对本次改造产生的重试沿用稳定操作 ID，不自动重放不可判定的原始失败通知。新设计保障 IAM 已受理的计数和待锁定意图，不宣称能恢复到达 IAM 以前丢失的通知。

**迁移**　框架锁状态权威 DDL、IAM 与 Member 初始化副本及独立增量同步维护。先加空列和索引，原有锁和失败计数不动。所有消费者认识待处理状态后才能开启拆分。预检既有超阈未锁数据，逐条核对窗口与操作来源，不补造租户。回退先停新登记，完成或受控处理已有意图，保持认识待锁状态的版本运行。不得以普通 afterCommit 回调代替待处理记录。

## 2. 密码历史

[注册](../../../../../../ingot-framework/ingot-security/ingot-security-account/ingot-security-account-core/src/main/java/com/ingot/framework/security/account/domain/service/RegisterUserUseCaseService.java)将已编码值传入[再次编码的历史服务](../../../../../../ingot-framework/ingot-security/ingot-security-credential-data/src/main/java/com/ingot/framework/security/credential/data/service/PasswordHistoryServiceImpl.java)。现有环形槽复用时不重置 created_at，按创建时间取最近 N 有歧义。读历史取本地属性而写入取加载策略，remote 切换时 N 可能不同。

| 操作 | 目标规则 |
|---|---|
| 策略取值 | 每次校验固定一份生效策略，强度、历史和过期共用。锁外加载，提交时重验版本，发生改变重新判定。关闭历史不查询、不写入，开启时 N 必须为正，拒绝无效配置 |
| 注册、管理员重置 | 账号口令编码一次，历史端口显式接收已编码值，禁止再次编码。生成临时密码沿用原强度来源，启用历史时检查重复，重复则重新生成或拒绝固定值 |
| 普通及强制改密 | 先验证现有证明，比较候选原始输入与当前和历史哈希。按账号版本条件更新账号并写历史，在同一事务提交。失败不增加历史。接口和日志不携带哈希 |
| 最近 N 次 | 与当前包含新值的环形口径一致，N 包含当前密码。当前哈希始终直接校验，历史若首条已是当前值则去重。保留 `UNIQUE(user_id,sequence_number)`，按 `version DESC,id DESC` 取最近，替换最老槽，写入版本单调递增。N 下调时随下一次成功写入修剪超额，增大不补造旧值 |
| 历史遗留 | 无法从旧哈希可靠识别所有双重编码行。禁止反算、重新编码存量或宣称已恢复。对当前哈希缺失的历史，在下一次成功变更时带入旧账号哈希再写新值，按 N 裁剪。记录历史覆盖缺口 |

## 3. 过期检查与依赖故障

- 临时兼容期内修复 [DDL](../../../../../../ingot-framework/ingot-security/ingot-security-credential-data/src/main/resources/sql/ingot-security-credential-data/schema.sql) 中 expires_at 不可空与永不过期语义冲突。仍使用旧表的升级库先允许 NULL，更新显式清空 expires_at 和 next_warning_at，防止 ORM 忽略空值。直接进入最终结构的空库无需这一步。
- 过渡版本已统一准入和扣减的时间函数，读取同一权威改密时间与策略。进入 P2 后停止依赖旧表。[AuthContextSupport](../../../../../../ingot-framework/ingot-security/ingot-security-account/ingot-security-account-web-support/src/main/java/com/ingot/framework/security/account/web/support/AuthContextSupport.java) 区分能力未启用、受支持的策略兜底和必需事实获取失败。IAM 必需端口缺失拒绝就绪，必需状态查询异常拒绝放行，不能记成密码错误或消耗失败次数。保留 Member 已声明的 NoOp 边界。

## 4. 退出与回退

- 通过 A1，至少覆盖 N−1、N、N+1、越窗、并发、成功清零竞争、二次确认业务回滚、重复触发、Auth 阻断前后断进程、旧 worker、账号跨租户和 Member。验证真实失败响应、持久计数、单一锁定边沿、审计与锁信号。
- 通过注册、首改、重置、口令轮回、远程 N 大于或小于本地、关闭再开、同秒槽覆盖、MySQL 空日期和依赖故障回归。保留旧格式读取能力，不回退到二次编码、检查异常放行或已知会丢失计数的包。
