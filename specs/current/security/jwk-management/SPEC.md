# JWK 密钥管理 SPEC

## 当前 Auth 的持久签名

`LedgerSigningKeys` 在控制记录中选择活动密钥，私有 JWK 只进入账本 AEAD。签发使用 RS256，在编码前记录令牌验签保留上界，并在交付前按实际 kid 复核。手动轮换与到期轮换共用控制行锁。重复目标返回相同 kid，源版本冲突需要重新规划。泄露版本标为 REVOKED，立即从定向和完整 JWKS 排除。历史 VERIFY 版本只在有效保留期内发布。

组织切换和资源服务限制 RS256，资源 JWT 验证器在命中缓存后仍复核实际 kid。网关只用未验签头提前拒绝，用户身份仍由 Auth 验签及在线会话核对。受管站点的授权、独立检查点和租期见[生命周期规则](../secrets-lifecycle/SPEC.md)。

## 版本准备与切换

Auth 首次需要签名时在空账本生成 RSA 密钥。已引用的活动密钥缺失或密文损坏时，签发失败。默认签名期为 90 天，验签宽限为 2 小时，并按实际已签令牌的有效期延长保留。

- 默认提前 7 天准备一个 `PREPARED` 版本。启动约一分钟后开始检查，以后每小时检查。候选生成后在控制行锁内核对来源。备用版本加密保存，不参与签发或公开 JWKS，启用后才起算签名期。
- 首次到期签发或主动轮换在锁内切换。匹配的备用密钥可直接启用，没有备用时现场生成。原密钥转为 `VERIFY`，保留旧令牌验签。设 `ingot.security.jwk.prepare-before=0s` 只关闭预生成。
- 紧急吊销当前密钥时同时废弃关联备用密钥，另生成全新密钥。直接执行先提交吊销及审计，再独立补钥。中断时原版本保持禁用，后续签发可完成原工单。单独吊销历史版本不改变当前密钥。

## 签发成本与集群

JVM 只保留最近使用的密钥 ID，写入后 5 分钟过期。稳定命中时，选钥与保留上界检查合并，签名计算在事务外完成，交付前独立复核。两次短事务均核对账本。数据库时间、签名策略和真实密钥状态始终参与判定，私钥不跨请求缓存。

`ingot.security.jwk.cluster-enabled` 默认为 `false`。开启后在事务提交时清除本地提示，并通过 Redis 事件总线通知同一账本的节点。消息只携带实例标识。漏收、重复、失效通知故障都不能授权旧密钥。集群各节点使用相同的账本和生命周期配置。

## 平台权限与工单

平台安全中心资源 `platform-security:jwt-key` 仅接受全局范围。查询须有 `read` 权限。变更把 `read` 与 `rotate` 或 `revoke` 合并为同一次实时 IAM 求值，分别验证两个范围。接口只返回版本与工单元数据。操作者身份、来源、原因、版本、结果和完成时间写入加密账本。

| 站点 | 行为 |
| --- | --- |
| 普通部署 | 默认直接执行，必须提供原因、原版本状态及动作对应的确认文字 |
| 已接入受管策略 | 始终独立签批。登记后在 24 小时申请窗口内核对签发端授权、实例、工单、动作与目标版本 |
| 强制签批且尚未接入 | 设置 `ingot.security.jwk.require-approval=true` 后仅允许查询，不能通过客户端切换为直接执行 |

工单号绑定操作者与原始操作。相同操作重试复用结果，改变意图或提交过时版本会发生冲突。待补钥记录在完成前不由常规过期清理删除。列表最多显示最近 20 项，结果未知按原编号查回。本站执行完成后，仍需独立核验其他节点和外部消费者。

详见[平台接口](../../../changes/archive/2026/20261215-security-jwt-key-lifecycle/API.md)、[当前配置](../../../../docs/modules/authorization-server/JWK-CONFIGURATION.md)及[签批与恢复](../../../../docs/guides/deployment/SECRETS-LIFECYCLE.md#平台-jwt-工单)。

## 框架旧 Redis 装配的适用范围

下文仅描述显式采用旧框架装配的应用。当前 Auth 与使用其账本的服务不依赖以下 Redis 私钥键和旧轮换任务。

### 1. Redis 键结构

| 键 | 说明 |
|---|---|
| `in:security:jwk:current-key-id` | 当前用于签名的密钥 ID |
| `in:security:jwk:key-ids` | 活跃密钥 ID 集合 |
| `in:security:jwk:key:{keyId}:pub` | 公钥（十六进制编码） |
| `in:security:jwk:key:{keyId}:pri` | 私钥（可加密存储） |
| `in:security:jwk:key:{keyId}:encrypted` | 私钥是否加密（`true`/`false`） |
| `in:security:jwk:key:{keyId}:created` | 创建时间戳（毫秒） |

### 2. 配置（`ingot.security.jwk`）

| 属性 | 默认值 | 说明 |
|---|---|---|
| `master-key` | — | 私钥加密主密钥，建议 `${AUTH_JWK_MASTER_KEY}` |
| `enable-encryption` | `true` | 是否加密 Redis 私钥 |
| `key-lifetime` | `90d` | 密钥生命周期，到期触发轮换 |
| `key-grace-period` | `2h` | 旧密钥保留宽限期 |
| `max-active-keys` | `3` | 最大活跃密钥数 |
| `cache-refresh-interval` | `5m` | 资源服务器公钥缓存刷新间隔 |

### 3. 签名与验签职责

| 路径 | 组件 | 密钥 | 选择策略 |
|---|---|---|---|
| JWT 签发 | `NimbusJwtEncoder` + `JwkSelector` | 1 把私钥 | `AuthServerJwkSupplier.getCurrentSigningKey()`，对应 `current-key-id` |
| JWT 验签 | `JWSVerificationKeySelector` | N 把公钥 | JWT header `kid` 匹配 |
| JWKS 暴露 | `JwksEndpoint` | N 把公钥 | `jwkSupplier.get().toPublicJWKSet()` |

约束：

- 授权服务器 `authServerJwkSupplier` bean 类型为 `AuthServerJwkSupplier`（非 `JwkSupplier` 接口），bean 名 `authServerJwkSupplier`。
- `AuthServerJwtEncoderConfiguration` 通过 `@EnableInAuthorizationServer` 加载；`JwtEncoder` bean 使用 `@ConditionalOnBean(name = "authServerJwkSupplier")` 仅在授权服务器生效。
- `ResourceServerJwkSupplier` 不修改，多公钥验签是预期行为。

### 4. 密钥轮换

触发：`AuthServerJwkSupplier.get()` 检测到 `current-key-id` 对应密钥超过 `key-lifetime`。

行为：

1. 生成新密钥并写入 Redis，更新 `current-key-id`。
2. 旧密钥保留在 `key-ids` 集合中，供验签历史 JWT。
3. 超过 `key-lifetime + key-grace-period` 且超出 `max-active-keys` 的旧密钥被清理。

轮换后签发：新 JWT 的 `kid` 必须等于新的 `current-key-id`。

### 5. 公开端点

- `GET /.well-known/jwks.json`：返回所有活跃公钥，无需认证。

### 6. 已知限制

- `rotateKey()` 使用 JVM 内 `synchronized`，多授权服务器节点并发轮换可能产生额外密钥；签名选择器按 `current-key-id` 选取，不影响签发正确性。
