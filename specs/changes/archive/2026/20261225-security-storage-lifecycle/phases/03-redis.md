# P3 Redis 键、过期和退出策略

**进入条件**　P0 完成按环境、服务和版本的生产者与消费者核对。范围仅含本次认证、凭证、入口保护和授权缓存。表中尖括号是变量，期限取有效配置，数值为仓库默认或明确标出的新提案。模板不代表目标站点实际值。

本轮改动、隔离实测、操作步骤和现场门禁见 [P3 验收记录](./03-acceptance.md)。

## 1. 临时状态，全部需要 TTL

| 键族 | 写入与读取 | 目标期限与续期 | 故障或丢失 |
|---|---|---|---|
| `replay:crypto:<nonce>` | h2 接收服务 | 原子首次占用，2 × clock-skew，默认 10 分钟，禁止续期 | 无法确认唯一性拒绝执行业务 |
| `replay:<namespace>:<nonce>` | 其他防重放消费者 | 时间戳模式使用 `max(window, timestamp + clockSkew - now + 1ms)`，默认 window 为 5 分钟。显式占用按调用方窗口，禁止续期，h2 单独匹配 | 同上，重复按原协议拒绝 |
| `vc_details:code:<type>:<key>`、图形验证码组件自有键 | 验证码服务 | SMS 默认 300 秒、邮件 600 秒，图形使用组件传入的正秒数，成功消费后失效 | 无法确认校验或消费则拒绝 |
| `vc_details:sms:<kind>:<digest>`、`vc_details:email:<digest>`、`vc_details:captcha:<digest>` | 验证码预检 | 发送间隔默认 60 秒，检查计数首写 60 秒，SMS 四类日计数沿用每次成功计入后 24 小时。检查与更新原子化，不因竞争生成无期限键 | 无法确认额度不发送，避免重复消费 |
| `in:gw:vc:pass:<scope>:<token>` | Gateway 挑战签发和消费 | 登录模板 300 秒、1 次。按生效策略，原子递减，耗尽即删，消费不续期 | 无效或不可确认沿用挑战拒绝语义 |
| `in:sec:lf:ip:<ip>`、`dv:<device>`、`cl:<client>`、`ui-ip:<type>:<account>:<ip>`，后 3 项共用前缀 `in:sec:lf:` | Auth 入口失败计数 | 首次递增设置策略窗口，默认仅 IP 启用，1 分钟。成功按命中维度复位，不误删同前缀策略 | 记录降级，IAM 持久锁和失败计数照常执行 |
| `in:gw:violation:<type>:<value>:<rule>` | Gateway 违规计数 | 首次递增设置窗口，模板 60 秒，后续不延长 | 沿用现有入口降级并告警 |
| `in:gw:bl:tmp:<type>:<value>` | Auth、Gateway 写，Gateway 读 | 登录失败封禁默认 3600 秒，违规升级默认 900 秒。首次封禁才发边沿事件，再次触发只允许延长至较晚截止，不被较短策略缩短 | 不据此构造正式账号状态 |
| `in:sec:account:locked:uid:<type>:<id>`、`in:sec:account:locked:name:<type>:<name>` | IAM、Member 写，入口快速拦截 | 临时锁到 lockedUntil，向上取整后按绝对时间复核。永久锁信号 30 天。锁定提交后写，解锁提交后删，改名清旧键 | 缺失或过期仍查账号域，永久锁保持。禁止凭缓存缺失解锁 |

键名与配置见 [RedisKeyConstants](../../../../../../ingot-framework/ingot-commons/src/main/java/com/ingot/framework/commons/constants/RedisKeyConstants.java)、[VCConstants](../../../../../../ingot-framework/ingot-verification-code/src/main/java/com/ingot/framework/vc/common/VCConstants.java)、[防护模板](../../../../../../nacos/PROD_GROUP/in-security-gateway.yml)、[挑战契约](../../../../../current/security/challenge-verification/SPEC.md)。首写到期的计数器是固定窗口，区别于每次命中续期。现有键可能含身份标识或一次性值，报告只输出模板与聚合，不打印样例实键。

## 2. 策略热缓存与常驻白名单

以下五组默认 L1 5 分钟、L2 30 分钟，以各策略的有效配置为准。local 消费者直接使用配置，不为本地配置额外创建常驻副本。仅右列五个**精确键**允许作为本次安全策略缓存无 TTL 长存。

| 策略与主要消费者 | L2 热键 | 最近成功快照 LKG |
|---|---|---|
| 凭证，IAM、Member | `in:credential:configs:all` | `in:credential:policy:lkg` |
| 锁定，IAM、Member | `in:sec:account:policy:snapshot` | `in:sec:account:policy:lkg` |
| 网关共享策略，Gateway | `in:sec:policy:snapshot` | `in:sec:policy:lkg:snapshot` |
| 登录失败，Auth | `in:sec:lf:policy:snapshot` | `in:sec:lf:policy:lkg` |
| 并发会话，Auth | `in:sec:session:concurrency` | `in:sec:session:concurrency:lkg` |

复用 [LayeredCacheBuilder 契约](../../../../../current/framework/layered-cache/SPEC.md)。提交后本地清除再广播。LKG 只由有效远端成功结果覆盖，合法空遵守各域约定，失效通知不清 LKG。远端失败按该域允许的 LKG、配置地板或拒绝顺序执行。版本、最后成功时间和来源通过现有观测通道输出，不额外增加永久元数据键。持续使用兜底告警，超过 24 小时升级告警。策略快照不能含明文固定口令或可复用密钥，发现此类字段须改为受控引用或禁用该快照直至安全处理。

| 其他键 | 目标规则 |
|---|---|
| `in:client_details:<id或clientId>`、`in:client_details:list` | 当前未见明确 TTL。提议配置独立 300 秒写入 TTL，读不续期。客户端修改、禁用、删除、密钥重置提交后同时清旧新 ID、clientId 和列表。认证读取故障回 MySQL，不能重用过期凭据。密钥或禁用状态变更须保证立即生效，不能只等 TTL。认证热路径若无法确保失效则跳过详情缓存，列表缓存保持有限期限 |
| `in:iam:fields-v3:*`、`in:iam:authorization:*`、`in:auth:snapshot:*` | 区分授权决策与字段元数据。可缓存平台决策最多 30 秒，取源端截止较早值。租户决策不跨请求，写操作实时重验。字段元数据沿用有界缓存，禁止 LKG 代替授权 |
| `oauth2:consent:<registeredClientId>:<principal>` | 现有实现无 TTL，两个内部客户端初始化均关闭同意。从热缓存和 LKG 白名单中排除。若发现有效同意关系，按有主的持久授权数据保护，另案迁移 MySQL 或完成合法撤销。本次不新增表、不批量过期、不擅自关闭既有第三方流程 |

## 3. 退出顺序

1. [BFF 投影](../../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/ledger/LedgerProjections.java) 的键为 `in:bff:v2:{<appId>}:projection:<incarnation>:<contextVersion>`。旧写入保持 PXAT = min(session,root) 的原截止。核对所有服务、脚本、看板及外部消费记录，覆盖一次登录、切换、刷新、撤销和完整的最长配置会话周期。无读者才停新 enqueue，保留旧任务处理器直至 PENDING/RUNNING 为零。已有键自然到期，P4 清理 DONE。旧处理器可识别存量任务，不删 003/004 索引或改变通道含义。
2. 下线仅返回 0 的 `CleanAllExpiredOnlineUsers` 任务及调度注册。隔离旧 Redis OAuth、在线用户、预授权、BFF 脚本和 JWK 存储实现。检查制品依赖、Bean 装配与第三方使用，仍属框架公共契约的保留兼容或显式选择。Auth 缺少账本时拒绝启动，禁止条件装配回退 Redis。
3. 旧族包括 `oauth2:auth:*`、`oauth2:token:*`、`token:sid:*`、`token:jti:*`、`token:user:*`、`online:user:*`、`session:ip:*`、`session:online:registry`、`in:security_context:*`、旧 `in:bff:v2:{<appId>}` 下 binding、binding-current、tx、session、active、delivered、cleanup、cleanup-due 和 cleanup-lease。只在明确归属的环境盘点。遗留 cleanup、cleanup-due、cleanup-lease 先逐项核对未决撤销，旧 `in:security:jwk:*` 走独立密钥退役流程。禁止导入账本或按总前缀删除。
4. 可重建旧客户端缓存先改写入策略，再精确失效旧常驻项。对其他存量先停写，观察最长有效期和回退窗口，短期键自然消失。无归属、仍有访问、无安全终态或不能证明旧节点退出的键只报告。回退可恢复兼容投影生产者，继续使用原截止，不恢复旧身份源。

## 4. 运行与验证

- 区分不可提前淘汰的防重放、一次性校验与可重建缓存。优先分实例或使用可验证的等效容量隔离，不同逻辑 DB 共享实例内存。关键实例使用 noeviction，写拒绝按上表处理。重启丢失防重放状态时，无法证明完整窗口覆盖则停止受影响入口直至旧窗口结束。配置变更和现场资源独立核准。
- 只读盘点按实例和分片低速游标扫描，统计类型、数量、内存估算、PTTL 分位数。-2 为已消失，-1 为无期限。识别精确白名单和受保护例外，其余缺 TTL 告警。拒绝全库阻塞扫描和批量清库。清理清单复核归属、当前版本与剩余时间后小批处理，冲突跳过。
- A4 要求真实 Redis 验证首写、重复读写、消费并发、续期、TTL 边界、丢通知、故障、回源和恢复。停写后按通道统计投影新增为零，既有身份校验与撤销不受影响。对比同负载 Redis 写次数和 outbox 新增行数。
