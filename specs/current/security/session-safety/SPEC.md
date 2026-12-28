# 会话安全规格

## 1. 身份与权威

sid为OAuth2Authorization.id，JWT携带sid；普通refresh复用sid，组织切换新建sid。OnlineToken保存账号、成员身份上下文、角色码、部门及期限，业务权限码由请求期授权快照提供，不能以JWT或角色集合代替RBAC。

实际AT、当前sid/root/generation、未撤销正式scope及截止必须同时有效。Auth事务账本是权威，资源服务经受服务认证的session-authority校验；无sid、未登记AT、候选/已撤销/过期身份拒绝。权威不可用503，无Redis/LKG/JWT-only正向宽限，详见[持久账本](../session-ledger/SPEC.md)。

## 2. 存储与身份集合

Auth 在持久账本保存会话、实际凭据登记、上下文、绑定、操作和撤销代次。三组初装配置默认不产生新 Redis 会话投影。旧身份键、用户与 IP 集合、授权索引及遗留 Cookie 状态均不能证明身份有效。保留旧投影任务消费，未确认全部外部读者退出的存量站点先保持兼容。

部门列表、跨租户部门映射及嵌套集合以防御性复制和不可变读取保护当前身份；JSON字段和存储编码保持既有契约。API时间UTC ISO-8601，内部数据库和瞬时判断UTC，OAuth/JWT/TTL数字保留协议语义。

## 3. 校验与并发

JWT验签/issuer/有效期/client/domain与权威实际AT登记共同认证，服务端确定账号/租户/客户端。Gateway在Cookie转Bearer前核对租户请求创建时捕获的contextVersion，不匹配409且不转发。旧请求不因共享Cookie变化而改绑，新身份重验后旧响应也不能回填。

并发策略继续支持REJECT、KICK_OLDEST、KICK_ALL及客户端UNIQUE；有效会话统计来自账本。撤销唯一AT且无其他未过期有效AT/RT时，原子退休固定sid并仅条件关闭对应root，释放名额；其他合法AT/RT或新登录sid不受旧撤销影响。

## 4. 撤销、注销与恢复

管理员/账号范围撤销、BFF注销和标准OAuth撤销必须先持久提交，后确认成功；旧worker、旧RT、Redis回滚及重启不能写回已撤销身份。RT撤销固定族及全部该sid AT；AT撤销选定凭据，耗尽时退休sid。重复、未知token幂等，已知他客户端token拒绝，依赖不确定503。

BFF注销固定原contextVersion/Cookie证明；绑定错位仍须验证原归属，不能按当前新Cookie改写原意图。200不发送正式/绑定Cookie删除，旧Cookie自然到期，新登录覆盖；未知结果前端保持pending并暂停业务。登录和组织切换恢复统一严格RECOVER_SESSION，IAM后重验全局凭据代次与正式范围及当前结果，不允许普通READ_SESSION替代恢复。原组织成员失效与账号身份分离处理。

## 5. 模块结构与依赖方向

```text
ingot-service/ingot-auth/
├── ingot-auth-api/        # RemoteAuthTokenService（/oauth2/**）、RemoteAuthSessionService
└── ingot-auth-provider/   # InnerSessionAPI、会话执行
```

`@FeignClient(AUTH_SERVICE)` 只出现在 `ingot-auth-api`。BFF / 安全中心 / 账号域 → Auth；Auth通过受认证端口实时查询IAM资格/账号安全和安全变更结果；外呼不占长行锁。BFF状态由Auth账本执行，Redis残态不参与身份判定。

| 路径 | 调用方 | 网关 |
|---|---|---|
| `/inner/session/**` | 安全中心、账号域、BFF | 不注册 |
| `/oauth2/**` | BFF Feign | 不注册 |
| `/auth/client/**` | 管理前端（`DevClientAPI`） | **保留** |
| `/auth/token/**` | — | **已摘除**（`TokenEndpoint` 已删除，无兼容层） |

## 6. 接口

### 6.1 Auth Inner（`/inner/session`，`@Permit(INNER)`）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/page` | 分页；query：tenantId、clientId、userId?、ip?、current、size |
| GET | `/{sid}` | 详情；已撤销返回成功且 data 为空 |
| GET | `/user` | 用户会话列表 |
| DELETE | `/{sid}` | body：reason、actorId |
| DELETE | `/user` | body：userId、tenantId、clientId?、reason、actorId；clientId 空 = 该租户全部 Client |
| DELETE | `/tenant/{tenantId}` | **501** 预留；Feign 契约未暴露 |

无 Feign fallback。中心调用失败返回 5xx 给管理员，不影响登录主链路。

### 6.2 Platform 会话（`/platform/security/sessions`）

经网关为 `/api/security/platform/security/sessions`。

| 方法 | 路径 | 权限 |
|---|---|---|
| GET | `` | `platform-security:session:read` |
| GET | `/{sid}` | 同上 |
| DELETE | `/{sid}` | `platform-security:session:revoke` |
| DELETE | `/user` | 同上 |

下线参数走 query（避免 DELETE body 被丢弃）。`reason` 固定 `ADMIN_REVOKE`，`actorId` 取当前管理员，不接受前端传入。用户名 / 租户名由中心拼 PMS；PMS 失败时名称可空，sid 级字段仍返回。

查询必须提供 `clientId` 或 `userId`（或两者）；全租户全 Client 翻页拒绝。仅 `clientId` 时 `total` 是**在线用户数**。字段与错误码见归档 [PLATFORM-API.md](../../../changes/archive/2026/20260817-security-session-safety/PLATFORM-API.md)。

### 6.3 Platform 并发策略（`/platform/security/session/concurrency-policies`）

| 方法 | 权限 |
|---|---|
| GET 列表 / `/{id}` | `platform-security:session-concurrency-policy:read` |
| POST | `platform-security:session-concurrency-policy:create` |
| PUT `/{id}` | `platform-security:session-concurrency-policy:update` |
| DELETE `/{id}` | `platform-security:session-concurrency-policy:delete` |

PUT 为全量更新，未传可选字段会写成缺省值。GLOBAL 行禁止删除。

Auth 拉全量快照：`GET /inner/security/session/concurrency-policies`（含 `enabled=false`，以便 LKG 能表达「停用」）。

会话与并发策略分别使用 `PLATFORM / platform-security / session`、`session-concurrency-policy` 资源，支持 ALL，读取遵守授权 SDK 最长 30 秒热窗口，写入 fresh。页面入口为 `/security/sessions`，注册键 `security.sessions`，按两个资源的读取权限取 ANY，仅请求激活且授权的 Tab。完整管理面矩阵见 [平台能力基线](../../iam/platform-capabilities/SPEC.md)。

## 7. 账号联动与安全事件

IAM密码修改/重置、锁定、禁用及强制改密等变更通过持久安全变更协议执行：Auth先阻断派生能力并推进全局凭据代次，IAM本地事务保存结果，Auth按可信结果完成原租户正式撤销范围并可靠收敛。未知结果保持阻断，不以业务提交后吞错RPC替代可靠完成；普通另一租户已生效AT保持既有正式范围。详见[账本规格](../session-ledger/SPEC.md)。

| 原因 | 事件 |
|---|---|
| `USER_LOGOUT` | 既有 `LOGOUT` |
| 其它强制下线 | `SESSION_REVOKED` |
| 并发踢旧 | `SESSION_CONCURRENT_KICKOUT` |

审计事实与安全事务同持久提交；提交成功后投递失败重试，不撤回已提交的登出/下线。登记失败不能提前确认成功。

## 8. 并发策略

**表** `ingot_security.session_concurrency_policy`（migration `016`）。`client_id` / `user_type` 为 `NOT NULL DEFAULT ''`（空串而非 NULL，保证唯一索引）。`user_type` 存枚举值 `0` / `1`。

| 列 | 含义 |
|---|---|
| `scope` | `GLOBAL` / `CLIENT` / `USER_TYPE` |
| `max_sessions` | `0` = 无限；`1` = 单会话 |
| `dimension` | P0 仅 `USER_CLIENT`（tenantId + clientId + userId） |
| `overflow` | `REJECT` / `KICK_OLDEST` / `KICK_ALL` |
| `admin_forbid_concurrent` | true 时 ADMIN 强制 N=1，高于策略显式值 |
| `enabled` | 停用 |

唯一索引 `(scope, client_id, user_type)`。种子一行 GLOBAL `max_sessions=0`，不可删。

**匹配**：命中即止，`CLIENT` > `USER_TYPE` > `GLOBAL`，不做字段级合并。

**D15**：client `UNIQUE` 仅在策略为无限时缺省 N=1；策略表显式值优先。紧急回退：`ingot.security.session.concurrency.enabled=false` 只认 client `UNIQUE/STANDARD`。

登录成功写会话前，账本在同一事务内按dimension核对当前有效sid并应用overflow，策略解析在行锁外执行。踢旧走 `revokeBySid(..., CONCURRENT_KICKOUT)`。

**Auth 配置**（`in-service-auth.yml`，前缀 `ingot.security.session`）：

| 键 | 现行 |
|---|---|
| `store-unavailable-grace` | 账本权威路径不启用JWT-only宽限；依赖不确定503 |
| `mode` | DEV `local`；TEST / PROD `remote` |
| `concurrency.enabled` | `true` |
| `concurrency.max-sessions` | 地板；PROD 为 `0`（中心不可用时不误伤登录） |
| `concurrency.overflow` | `KICK_OLDEST` |
| `ip-set-max-members` | 仅既有派生索引配置，不决定权威在线身份 |

remote 缓存名 `session-concurrency-policy`：`LayeredCacheBuilder`（L1 → 失效通知 → L2 → Resilient(Feign → LKG → Nacos 地板)）。地板关闭且无 LKG → **拒绝新登录**。配置键归属 Auth，框架只收 `LayeredCacheSettings`。

失效域 `SecurityPolicyDomain.SESSION_CONCURRENCY`。订阅在 `SessionConcurrencyInvalidationAutoConfiguration`（不能放进经 `@EnableInAuthorizationServer` 导入的用户 `@Configuration`，否则 `@ConditionalOnBean(InvalidationBus)` 恒假）。

## 9. 运维与边界

旧的在线令牌空跑任务已移除。存量调度注册、未知键和第三方授权同意须先按[逐类盘点](../../../../tools/security-storage/README.md)核对。禁用新投影不等于回收旧键。可靠投递证明、分级保留和 BFF 恢复材料擦除分别控制，详见[账本基线](../session-ledger/SPEC.md)。

Auth九表、IAM安全变更结果表、部署实例、服务认证及密钥环须协调部署，见[运行手册](../../../../databases/auth/README.md)。只接受当前实例登记身份，不从旧Redis键/旧JWT导入；删除投影不能注销或恢复权威会话。回滚仅允许已验收且无已知安全缺陷的账本兼容包，不能恢复已撤销身份。

管理员与账号域撤销、BFF注销、标准OAuth RT/AT撤销均落到权威事实；当前AT-only无其他有效凭据时退休sid，单会话REJECT策略可重新登录，旧凭据撤销不扩展到新sid。可靠投递和有界保留作业的角色、截止及持久性门禁不能关闭。

设备维度、地点解析和交互式选择踢哪一个不在当前能力；管理面保留sid/jti/UA等授权可见字段。`/auth/client/**`继续沿既有管理接口；Inner租户级DELETE返回501，平台无“按租户踢光”入口。业务RBAC仍以授权快照为准，不以JWT或OnlineToken角色集合代替。
