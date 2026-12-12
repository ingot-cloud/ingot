# 凭证安全 SPEC

> 记录当前已验收并在线生效的系统事实。

## 1. 策略配置（`ingot.security.credential`）

统一开关：`ingot.security.credential.policy.mode = local | remote`。`local` → Nacos 本地配置；`remote` → 安全中心策略。

| 配置分组 | 关键属性 | 说明 |
|---|---|---|
| `policy.strength.*` | `minLength` / `requireUppercase` / `requireLowercase` / `requireDigit` / `requireSpecialChar` / `forbidUserAttributes` / `forbiddenPatterns` | 密码强度规则 |
| `policy.history.*` | `enabled` / `checkCount` | 历史密码去重，改密时校验最近 N 条 |
| `policy.expiration.*` | `enabled` / `maxDays` / `warningDaysBefore` / `graceLoginCount` | 密码过期与宽限登录次数 |
| `policy.initial-password.*` | `generation`(RANDOM/FIXED) / `length` / `fixedPassword` / `validHours` / `oneTime` / `forceChangeOnFirstLogin` | 初始密码生成与有效期 |

初始密码默认值（兼容现状）：`generation=RANDOM`、`length=10`、`fixedPassword=Ingot@123456`、`validHours=72`、`oneTime=true`、`forceChangeOnFirstLogin=true`。

四类策略统一映射为 `CredentialPolicyType`（`STRENGTH` / `HISTORY` / `EXPIRATION` / `INITIAL_PASSWORD`），均可经安全中心下发或 Nacos 兜底（见 §7）。

## 2. 数据模型

- `fw_security_password_history`：保留自增id主键、`UNIQUE(user_id,sequence_number)`及`idx_created_at`，按用户查询可使用联合唯一键左前缀，不维护独立`idx_user_id`。环形槽位覆盖、version递增、历史校验和按用户删除行为保留；最近历史仍按created_at倒序及limit读取。框架权威DDL由`ingot-security-credential-data`维护，IAM共库结构与其一致，见[持久化契约](../../iam/database-persistence/SPEC.md)。
- `fw_security_password_expiration`（`ingot_iam`）：`user_id`、`last_changed_at`、`expires_at`、`force_change TINYINT(1)`、`grace_login_remaining INT`、`next_warning_at`。
  - 两张凭证表的权威 DDL 由凭证数据模块发布，IAM 初始化收录其建表定义。见[数据库脚本索引](../../../../databases/README.md)。
- `iam_account` 记录 `must_change_password` 和 `password_changed_at`，`member_user` 记录 `must_change_pwd` 和 `password_changed_at`。
- `expires_at` 为空时视为「永不过期」（`maxDays<=0`），`next_warning_at` 亦为空，判定不抛 NPE。

## 3. 宽限期扣减（登录成功链路）

```
登录 → AuthContextSupport(LOGIN 只读判定)
  - 硬过期(宽限耗尽) → credentialsNonExpired=false → CredentialsExpiredException
  - 软过期(宽限内)   → 放行
→ 认证成功 → RecordLoginUseCaseService.recordSuccess()
→ CredentialSecurityService.consumeGraceLoginOnSuccess(userId)
```

`consumeGraceLoginOnSuccess` 判定顺序（任一不满足返回 `-1`，不扣减）：

1. `userId != null`；
2. 已加载 `PasswordExpirationPolicy`（过期策略启用）；
3. `passwordExpirationService.isExpired(userId) == true`（确处于过期 / 宽限）。

满足时执行 `decrementGraceLogin`，剩余次数 `Math.max(0, n-1)`（幂等）。扣减异常仅告警，不阻断登录。

## 4. force_change / mustChangePwd 对齐

| 场景 | `must_change_pwd`(账号域) | `force_change`(凭证域) |
|---|---|---|
| 注册 / 管理员创建（含初始密码，且要求首登改密） | `true` | `1`（`markForceChange(true)`） |
| 管理员重置密码（`resetPassword`） | `true` | `1` |
| 用户改密成功 | `false` | `0`（`updateLastChanged` 内清除） |

`updateForceChange` 在记录不存在时静默跳过，不新建记录。

## 5. 初始密码（`DefaultInitialPasswordService`）

初始密码配置**不再直连降级源**，统一经 `CredentialPolicyLoader.getInitialPasswordConfig()` 取生效值（`INITIAL_PASSWORD` 策略类型），因此与 strength/history/expiration 共享同一「远程优先 + 兜底」降级阶梯（见 §7）。

- `generate()`：`RANDOM` 生成长度 = `length`（保证含大写与数字，下限 6）；`FIXED` 返回 `fixedPassword`。ADMIN / Member 创建用户均改用此入口（替换原 `RandomUtil` / `randomPwd()`）。
- `isExpired(issuedAt)`：`validHours<=0` 或 `issuedAt` 为空 → `false`；否则 UTC `now >= issuedAt + validHours` → `true`，到达截止时刻即失效。
- `isForceChangeOnFirstLogin()`：读取生效配置的 `forceChangeOnFirstLogin`。

接线：

- `RegisterUserUseCaseService` 的 `ADMIN_CREATE` 由 `isForceChangeOnFirstLogin()` 决定 `mustChangePwd`（命令显式值优先）；`SELF_REGISTER` 保持默认 `true`。
- 登录期初始密码 `validHours` 硬超期拦截落点为 `AuthContextSupport`（账号域单点）：`mustChangePwd` 且已到达 `passwordChangedAt + validHours` 时置 `credentialsNonExpired=false` 阻断并引导重置；可选依赖（`InitialPasswordService` / `UserAccountPort`）缺失时降级跳过。仅登录而不改密不延长有效期；创建与重置共用这个场景。

## 6. 强制改密与安全变更

新鲜凭据登录可进入受限改密流程。IAM强制改密账号只允许公开入口及精确GET/PUT `/v1/me/password`；业务、仅登录和SYSTEM分支不能绕过，账号状态不可取得时拒绝。改密接口沿用HYBRID整包和当前密码策略；成功后按撤销范围重新登录，不靠权限刷新解除旧凭据限制。

IAM账号安全变更通过[持久账本](../session-ledger/SPEC.md)的跨库结果协议执行。全局凭据代次阻断旧授权码、RT、切换、候选交付与恢复；原租户正式会话撤销范围独立，其他租户已生效普通AT不被误加全局派生门禁。未知业务结果保持阻断并可靠收敛，不能在行锁内调用Auth或吞掉撤销失败。

登录及组织切换恢复都在IAM实时账号检查后最终重验凭据证明。初始受限登录豁免只由固定原操作种类和未变化的凭据代次决定，浏览器不能指定；跨租户改密后的旧结果不能恢复。组织切换不计密码登录、不扣宽限登录次数。

框架明确生成的密码过期原因可使用当前配置的纯文本提示；其他认证异常或内部消息仍使用安全通用文案，未知配置不能改变认证阻断。

## 7. 策略来源、缓存与弹性降级

统一入口 `CredentialPolicyLoader`（`loadPolicies()` + `getInitialPasswordConfig()`），两条加载路径**同源同节奏**：均经 `CredentialPolicyConfigService.getAll()` 取原始配置后即时编译，**不再有无 TTL 的进程内编译缓存**（`LocalCompiledPolicyCache` 已移除）。稳态新鲜度上界 = L1 TTL。

### 7.1 `remote` 模式降级阶梯

`getAll()` 由内到外的委托链（`ingot-cache` 装饰器）：

```
L1 Caffeine(TTL) → L2 Redis(TTL) → ResilientCacheLayer
                                        remote(新鲜) → LKG(最近成功快照) → Nacos 地板
```

- 远端 delegate（`RemoteCredentialPolicyConfigService`）**区分失败与合法空**：调用异常 / 连接失败 / 非成功码统一抛 `CredentialRemoteUnavailableException`（继承框架 `RemoteUnavailableException`）；成功（含空）返回真实数据。
- Resilient 层：远程成功 → 刷新 LKG 并返回（成功空 = 合法无策略，直接接受，不兜底）；远程失败 → 回退 LKG；LKG 缺失 → 回退 Nacos 地板；**永不 fail-open 到「无策略」**。
- 失败态返回的是**有效兜底值**（非失败空），L1/L2 本就不缓存空；远程恢复后随 L1/L2 短 TTL 过期自动回到新鲜值。
- `ingot-security-provider` 的本地 Mapper delegate **不包裹** Resilient（无远程失败语义）；L1/L2 仍叠加其上。

### 7.2 LKG（Last-Known-Good）

- 存储：Redis 独立命名空间 key `in:credential:policy:lkg`，长存 / 不过期，仅在**远程成功**时刷新（含成功空）。
- 与 L1/L2 热缓存**分离**：`InvalidationBus` / 失效事件**不清** LKG。
- **Redis 为唯一 LKG 源**（无进程内 `AtomicReference` 副本）：Redis 不可用 / 缺失 / 读异常时 `load()` 返回 `null` → 全集群统一落 Nacos 地板，避免负载均衡下热/冷节点在 LKG 与地板间分叉。

### 7.3 Nacos 地板（`LocalFloorSupplier`）

- 由本地属性（`ingot.security.credential.policy.*`）映射为 `List<CredentialPolicyConfigVO>`：strength/history/expiration 按启用纳入，初始密码始终纳入。
- 必须维护**安全基线**：全部校验类关闭时补最小强度基线，**永不返回空**（否则 D-B 合法空语义会退回 fail-open）。
- 默认开关 `ingot.security.credential.policy.fallback.local-floor-enabled = true`（可用性优先）。

### 7.4 `local` 模式与 Nacos 动态刷新

- `mode=local`：仅走 Nacos 本地配置，**无远程调用**。凭证策略字段全部可降级（strength / history / expiration / initial-password）。
- dataId：`in-security-policy.yml`（常量 `NacosConstants.IN_SECURITY_POLICY`）。**仅** PMS / Member / Security（及因 replay/signal 而 import 的 BFF）加载；Auth / Gateway 不 import。
- 刷新机制：`CredentialSecurityProperties` 为 `@ConfigurationProperties`，Nacos 变更经 `ConfigurationPropertiesRebinder` 重绑定；因加载器每次即时编译，下次 `loadPolicies()` / `getInitialPasswordConfig()` 即读到最新值。**不使用 `@RefreshScope`**，也不再监听 `NacosConfigRefreshEvent`。
- 「用后失效」依赖 DB 执行状态，属执行数据而非策略配置，不随 Nacos 刷新。

### 7.5 缓存 TTL 配置

- `CredentialCacheProperties.l1Ttl` / `l2Ttl` 为 `Duration`，标注 `@DurationUnit(ChronoUnit.MINUTES)`：无单位裸数值按**分钟**解析，避免被 Spring Boot 默认按毫秒绑定导致「写入即过期」的缓存假性未命中。

## 8. 可观测（降级来源）

- `CacheSourceHolder` 记录当前生效来源（`REMOTE` / `LAST_KNOWN_GOOD` / `LOCAL_FLOOR`）、LKG/地板降级计数与最近降级时间；走兜底时打 WARN 日志。
- Actuator 端点 `credentialpolicy` 暴露上述状态（`@ConditionalOnClass` 守护，缺 actuator 依赖时不注册）；框架另提供汇总端点 `layeredcache`。

## 9. 密码过期阻断登录提示

### 9.1 原因与准入

`AuthContextSupport` 将共享枚举 `CredentialExpirationReason` 的稳定字符串写入内部 `meta.credentialExpirationReason`：

| 原因 | 判定 |
| --- | --- |
| `INITIAL_PASSWORD_EXPIRED` | 强制改密状态下初始／重置密码超过有效期 |
| `PASSWORD_EXPIRED` | 普通凭证校验返回 `CredentialErrorCode.EXPIRED`，已无宽限登录机会 |
| `UNKNOWN` | 凭证已过期，但没有可识别原因 |

- 普通过期分类依据错误码，不匹配错误文案；两类同时命中时初始／重置原因优先。
- 原有锁定信息与其他 meta 保留，并合并本次原因；原因经 RPC JSON 传递，不写入 JWT。
- `credentialsNonExpired` 仍决定凭证过期阻断，原因仅选择提示。缺失、未知字面量或格式异常回退通用提示，不能解除已有阻断。
- Auth 保留启用、账号有效期、凭证有效期、锁定的检查顺序及已有自定义 `UserDetailsChecker` 扩展入口。默认场景化 checker 仅在授权服务装配且没有自定义 checker 时注册。
- 密码有效期、宽限次数、登录准入及强制改密流程使用现有策略；HTTP 状态、错误码与 `code/message` 响应结构沿用原契约，BFF 与前端透传提示。

### 9.2 独立文案配置

DEV、TEST、PROD Group 分别使用 `in-security-messages.yml`（`NacosConstants.IN_SECURITY_MESSAGES`）。平台与租户登录共用 Auth 配置；密码有效期等安全规则仍归属 `in-security-policy.yml`。

配置前缀为 `ingot.security.login.messages`，三项相互独立，默认值如下：

| 配置键 | 场景 | 内置默认 |
| --- | --- | --- |
| `initial-password-expired` | 初始／重置密码过期 | 初始密码或重置后的密码已过期，请联系管理员重置密码后再登录。 |
| `password-expired` | 普通密码硬过期 | 密码已过期，当前无法登录，请联系管理员重置密码后再登录。 |
| `credentials-expired` | 未知原因过期 | 登录密码已过期，请联系管理员重置密码后再登录。 |

Auth 各环境使用 `optional:nacos:in-security-messages.yml?refreshEnabled=true` 导入。文件缺失时允许启动；缺项、空白或删除配置后使用对应内置默认。

过期失败时从当前 `Environment` 新绑定 `LoginFailureMessageProperties`，不持有启动字段快照；Nacos 刷新完成后的登录读取最新配置。自定义文案按纯文本返回，`${...}`、`{0}` 等不执行替换。绑定失败使用默认文案，不改变认证准入。

该文件集中管理面向用户的认证与安全提示，当前接入三类密码过期消息；其他服务仅在实际成为文案消费者时按需导入。

## 10. 账号或密码错误提示

平台与租户密码登录时，账号不存在和密码不匹配共用“账号或密码不正确，请重新输入”。Auth 返回 HTTP 400、错误码 `S0400`，沿用 `code/message` 结构。BFF 透传提示，登录页直接展示。

这两种失败由 `InvalidLoginCredentialsException` 标记。失败处理器使用固定文案，不公开内部诊断信息或剩余尝试次数。其他认证错误、账号状态和凭证过期提示保持各自的处理逻辑。失败计数、锁定及验证码策略不变。

## 11. 已知限制 / 后续跟踪

1. Member 完整凭证持久化未落地：Member provider 未依赖 `ingot-security-credential-data`，`ingot_member` 未建 `fw_security_password_history` / `fw_security_password_expiration`；当前 Member 为域级对齐 + NoOp 持久化。
2. 安全中心 `INITIAL_PASSWORD` 本期仅**预留类型 + 远程可读**，可视化管理台后续 change。
3. 远程调用熔断（Sentinel）为 P2 可选增强，本期未接入；以「每次远程失败即兜底 + 不缓存失败」保证正确性。
