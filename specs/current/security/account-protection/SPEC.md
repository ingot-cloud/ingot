# 账号保护 SPEC

> ADMIN 由 IAM 负责，APP 由 Member 负责。失败计数与锁定事实按账号保存在各自数据库。

## 1. 策略配置（`ingot.security.account`）

统一开关：`ingot.security.account.mode = local | remote`（默认 `local`）。

- `local`：每次即时读 Nacos `lockout.*`。
- `remote`：`L1 → L2 → Feign → LKG → Nacos 地板`；空列表视为远端不可用，不 fail-open。`mode=remote` 但 Loader 未装配时启动失败，不再静默回退 local。

| 配置分组 | 关键属性 | 说明 |
|---|---|---|
| `lockout.*` | `enabled` / `maxAttempts` / `lockDurationMinutes` / `attemptWindowMinutes` / `hintAfterAttempts` | local 生效源；remote 时作 Nacos 地板 |
| `policy.fallback.local-floor-enabled` | 默认 `true` | 无 LKG 时是否落地板 |
| `policy.cache.*` | L1 5min / L2 30min | 仅 remote 使用 |

默认值（代码 `@ConfigurationProperties`）：`enabled=true`、`maxAttempts=5`、`lockDurationMinutes=30`、`attemptWindowMinutes=15`、`hintAfterAttempts=3`。

**B/C 差异**：

- `mode=local`：仍由服务级 Nacos 表达。IAM 推荐 5 / 30 / 3（允许永久锁）；Member 推荐 5 / 15 / 3。现网 Member Nacos 地板仍可能为 30 分钟。
- `mode=remote`：安全中心 `account_lockout_policy_config` 按 `user_type` 两行。ADMIN 种子 5 / 30min / 15 / 3；APP 种子 5 / 15min / 15 / 3，管理面禁止 APP `lockDurationMinutes=0`。

旧前缀 `ingot.account.*` 已废弃，代码不再读取。

## 2. 策略加载

`AccountFailureService`、`AuthContextSupport` 等通过 `AccountLockoutPolicyLoader.getLockoutPolicy(UserTypeEnum)` 获取不可变的 `LockoutPolicy`。

- `LocalAccountLockoutPolicyLoader`：`mode=local` 每次调用即时从 `AccountDomainProperties` 映射，无进程内缓存；Nacos 经 `ConfigurationPropertiesRebinder` 重绑定后下次读取即生效。
- `CachedAccountLockoutPolicyLoader`（account-adapter）：`mode=remote` 走 `ingot-cache` 链，从全量快照按 `userType` 取行；缺行回落快照第一行（地板单元素）。
- 缓存名 `account-lockout-policy`；L2 `in:sec:account:policy:snapshot`；LKG `in:sec:account:policy:lkg`。失效域 `SecurityPolicyDomain.ACCOUNT_LOCKOUT`。Actuator `GET /actuator/accountlockoutpolicy`。
- 安全中心：表 `account_lockout_policy_config`（migration `018`）；Platform `/platform/security/account/lockout-policies`；Inner `/inner/security/account/lockout-policies`；前端契约见 change 内 `PLATFORM-API.md`。

分层缓存只保存锁定策略参数。每个账号的失败次数、锁定状态和待锁引用保存在 `fw_security_account_lock_state`，不进入策略缓存或最近成功快照。

## 3. 数据模型

锁定态表结构 ADMIN / Member **完全一致**，分库部署；安全事件写入各库的 `fw_security_event`：

| 库 | 锁定态表 | 事件表（权威） | `user_type` |
|---|---|---|---|
| `ingot_iam` | `fw_security_account_lock_state` | `fw_security_event` | `0`（ADMIN） |
| `ingot_member` | `fw_security_account_lock_state` | `fw_security_event` | `1`（APP） |

- `fw_security_account_lock_state`：`(user_id, user_type)` 联合唯一；`failed_login_count`、`locked`、`locked_until`、`lock_type`、`lock_reason_code` 等。
- `fw_security_event`：登录成功/失败、锁定/解锁等事件经 recording 写入；`event_category`（AUTH / ACCOUNT / CREDENTIAL）。
- legacy `account_security_event`：**已物理删除**（migration `013`）；历史 migration `009` 正文保留作档案。
- IAM 从锁定表读取状态，`iam_account` 不存锁定冗余列。Member 通过 `UserAccountPort.updateLockStatus` 同步 `member_user.locked`。

锁定和事件表分别由账号保护适配器和 MySQL 事件存储模块维护。IAM 与 Member 的完整初始化收录对应定义。历史 009、012、013 脚本按原版本归档。建表入口见[数据库脚本索引](../../../../databases/README.md)。

## 4. 登录事件与自动锁定

Auth 通过异步监听器向 IAM 或 Member 的内部登录记录入口发送事件。账号缺少直接标识时，接收端按本域支持的登录标识查找。回调的异步边界仍存在，通知到达账号服务前的丢失不由本地补偿重放。

登录失败与二次确认复用 `AccountFailureService`。可识别的账号在短事务内按账号域与账号 ID 锁定状态，启用策略时按 UTC 核对上次失败和窗口，达到窗口边界先清零再递增。已锁或已有待锁引用不再累计。失败事件可继续登记。二次确认失败先提交计数，再返回原业务错误。计数、事件或意图处理失败不得误报为密码错误。

- IAM 在同一事务登记失败和固定的 LOCK 意图，`fw_security_account_lock_state.pending_auto_lock_id` 引用 `iam_security_mutation`。待锁时阻断新认证。提交后在账号锁外调用 Auth，核对原操作、执行代次、账号版本、引用与截止，再同事务写正式锁、清引用和提交终态。按实际生效的时长从正式锁定时起算。后续提高阈值不能撤销已登记的意图。
- 执行中断时按原操作恢复。每次至多领取 100 项，租约 60 秒，执行硬截止 120 秒，重试延迟为 2、4、8、16、32 秒并受截止限制。逾期先隔离旧执行者，再按原租户接续意图。策略关闭或不可判定时保留待锁并告警。
- Member 使用本地事务，不需要 Auth 跨库意图。两库锁表均有待锁列，Member 不用它模拟远程确认。
- 登录成功在锁内重验状态，不能清除并发形成的正式锁或待锁引用。锁定信号只在正式锁提交后发布。

## 5. 解锁与失败计数清零

| 场景 | `failed_login_count` | 说明 |
|---|---|---|
| 登录成功 | 清零 | `RecordLoginUseCaseService.recordSuccess` |
| 手动解锁 | 清零 | `UnlockAccountUseCaseService.unlockManually` |
| 定时自动解锁 | 清零 | `UnlockAccountUseCaseService.doUnlockExpired`（`AccountLockTask` 每分钟扫描） |

## 6. 认证 meta（分级提示）

`AuthContextSupport` 在 LOGIN 阶段经 loader 读取 `maxAttempts` / `hintAfterAttempts`，结合 `LockStatePort` 的 `failedLoginCount` / `lockedUntil` 填充 meta，供 `DefaultUserCredentialChecker` 消费分级提示。

## 7. Member 持久化接入

`ingot-member-provider` 依赖 `ingot-security-account-adapter` 后：

- `LockStatePort` / `SecurityEventPort` 为真实 MyBatis 实现（非 NoOp）。
- `AccountLockTask` 自动注册，扫描 `ingot_member.fw_security_account_lock_state` 过期锁定。
- 手动锁定/解锁（`BizUserServiceImpl`）经既有 `LockAccountUseCase` / `UnlockAccountUseCase` 落库。

`lockout.enabled=false` 关闭新自动锁定。对可识别的未锁账号仍保留失败记账与事件。

## 8. 状态变更边沿事件

账号域 **A 类** DURABLE 事件仅在状态变化时 `publishEvent`（已是目标状态则 no-op）：

| 用例 | 边沿 |
|---|---|
| `lockManually` / `lockAutomatically` | 已 `locked=true` → 不发 `ACCOUNT_LOCKED`，不延长 `lockedUntil` |
| `unlockManually` / 过期自动解锁 | 已 `locked=false` → 不发 `ACCOUNT_UNLOCKED` |
| `enableAccount` / `disableAccount` | 目标状态与当前一致 → 不发 `ACCOUNT_ENABLED` / `ACCOUNT_DISABLED` |

`PASSWORD_*`、创建/删除等 **B 类** 仍靠用例单次动作，无额外短路。活动遥测（`LOGIN_FAILURE` / `LOGIN_SUCCESS`）为电平，不去重。

## 9. Redis 锁定信号与分层拦截

正式锁提交后写账号和名称两个快速拦截信号，解锁提交后删除，改名清理旧名称。临时信号到达 `lockedUntil` 失效，永久锁的信号默认 30 天。`in:sec:account:locked:uid:{userType}:{userId}` 和 `in:sec:account:locked:name:{userType}:{username}` 的缺失、过期或 Redis 失败均不能解除数据库锁。

BFF 和 Auth 可用名称信号提前拦截。Gateway 的 `AuthContextRelayFilter` 复用已验证的会话身份或按原令牌及 sid 查权威服务。`AccountLockFilter` 取得用户类型与账号后检查 UID 信号，命中返回 403 和 `ACCOUNT_LOCKED`。缺少锁提示时仍执行正常的账本和账号校验。身份不可确认不能靠 Redis 投影放行。

## 10. 运维边界

重复锁定不延长原锁期限。三组首装模板的策略来源与目标环境实际生效配置须分别核实。存量 IAM、Member 分别先按 [045](../../../../databases/iam/migrations/045_account_security.sql) 和 [001](../../../../databases/member/migrations/001_pending_auto_lock.sql) 扩展结构。存在待锁引用时不可回退到不识别该状态的旧包。
