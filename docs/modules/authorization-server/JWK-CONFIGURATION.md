# JWK 密钥管理配置说明

> 当前 Auth 已改为持久账本签名，运行密钥与配置见 [账本手册](../../../databases/auth/README.md) 和 [Nacos 使用手册](../../../nacos/README.md)。下文为旧 Redis JWK 框架用法，不能作为当前 Auth 启动清单；AUTH_JWK_MASTER_KEY 不替代账本密钥。

## 当前 Auth 配置

在对应 Nacos 组的 `in-service-auth.yml` 下设置以下参数。各节点使用同一账本实例和相同的生命周期配置。

```yaml
ingot:
  security:
    jwk:
      key-lifetime: 90d
      key-grace-period: 2h
      prepare-before: 7d
      cluster-enabled: false
      require-approval: false
```

- 初始化提供账本加密材料。首次需要签名且账本没有活动版本时，Auth 生成 RSA 密钥。若已有活动指针却找不到对应密钥，签发会失败，需恢复正确的账本。
- Auth 启动约一分钟后首次检查预生成窗口，此后每小时检查一次。距签名截止不足七天时会预备一把加密密钥。待启用版本不出现在 JWKS 中，启用时才开始计算 90 天。设为 `0s` 可关掉自动预生成。
- 到期后的首次签发在数据库锁内确认并切换。没有可用备用版本时现场生成。正常轮换保留旧公钥，至少覆盖实际签发令牌的有效期及宽限。紧急吊销可能导致用户重新登录，参阅[受管站点手册](../../guides/deployment/SECRETS-LIFECYCLE.md#平台-jwt-工单)。
- 普通部署的 `require-approval` 默认为 `false`。拥有对应权限的平台管理员在「安全中心 → JWT 密钥管理 → 密钥版本」核对版本、填写原因并输入“确认轮换”或“确认吊销”，提交后立即执行。只有一把密钥也可以操作。操作记录见「最近申请」。
- 已接入独立签发端的站点始终走签批，不能用 `false` 绕过。若要求强制签批，所有 Auth 节点统一设为 `true`，未接入时仅允许查看。该配置不改变自动预生成、到期切换或 Redis 通知。
- JVM 仅保存最近实际使用的 kid，写入后五分钟过期。签发时用数据库时间、加密控制记录及签名记录共同判断，签名后仍复核吊销状态。常规签发无需向 Redis 读写密钥。
- 多节点可将 `cluster-enabled` 设为 `true`。启用前确认 Auth 可装配 Redis 事件总线，各节点使用相同的主题前缀和独立的消息来源标识。事务提交后通过 `auth.jwk.invalidate` 通知同一实例丢弃提示。离线操作、漏收或重复消息不改变数据库的最终判断。该开关与账本数据库拓扑、outbox 调度相互独立。

## 历史 Redis JWK 框架说明

本项目使用 Redis 存储 JWK（JSON Web Key）密钥，支持集群部署和密钥轮换。

- **授权服务器**：持有私钥，用于签发 JWT
- **资源服务器**：只持有公钥，用于验证 JWT
- **密钥加密**：Redis 中的私钥使用 AES-256-GCM 加密存储

## 配置说明

### 1. 环境变量配置

在启动授权服务器时，设置环境变量：

```bash
# 生成一个随机的 master key（首次部署时）
export AUTH_JWK_MASTER_KEY="your-random-base64-key-here"

# 启动授权服务器
java -jar ingot-service-auth.jar
```

**生成 Master Key 的方法**：

```java
// 在 Java 代码中生成（只需执行一次）
String masterKey = AESUtil.generateMasterKey();
System.out.println("Master Key: " + masterKey);
```

或使用命令行：

```bash
openssl rand -base64 32
```

### 2. 配置文件配置

在 `application.yml` 或 `application-dev.yml` 中：

```yaml
ingot:
  security:
    jwk:
      # 主密钥（用于加密 Redis 中的私钥）
      # 建议从环境变量读取，不要硬编码
      master-key: ${AUTH_JWK_MASTER_KEY}
      
      # 是否启用私钥加密（默认 true）
      enable-encryption: true
      
      # 密钥生命周期（默认 90 天）
      key-lifetime: 90d
      
      # 密钥轮换宽限期（默认 7 天）
      # 在此期间，旧密钥仍可用于验证 JWT
      key-grace-period: 7d
      
      # 最大活跃密钥数量（默认 3 个）
      max-active-keys: 3
      
      # 资源服务器 JWK 缓存刷新间隔（默认 5 分钟）
      cache-refresh-interval: 5m
```

### 3. 配置中心配置

如果使用 Nacos 等配置中心：

1. 在 Nacos 中创建配置 `ingot-auth-security.yml`
2. 添加敏感配置：

```yaml
ingot:
  security:
    jwk:
      master-key: ${AUTH_JWK_MASTER_KEY}  # 从环境变量读取
      enable-encryption: true
```

3. 在 `application.yml` 中引用：

```yaml
spring:
  config:
    import:
      - optional:nacos:ingot-auth-security.yml
```

## 集群部署说明

### 架构图

```
┌─────────────────────────────────────────────────────────┐
│                    Redis (共享存储)                      │
│  ┌──────────────────────────────────────────────────┐  │
│  │ Key: in:security:jwk:key:{keyId}:pub (公钥)      │  │
│  │ Key: in:security:jwk:key:{keyId}:pri (加密私钥)  │  │
│  │ Key: in:security:jwk:key:{keyId}:created         │  │
│  │ Key: in:security:jwk:key-ids (活跃密钥集合)      │  │
│  │ Key: in:security:jwk:current-key-id (当前密钥)   │  │
│  └──────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────┘
                          ▲
                          │
        ┌─────────────────┴──────────────────┐
        │                                    │
┌───────▼───────┐                   ┌────────▼────────┐
│  授权服务器-1  │                   │  授权服务器-2   │
│  (持有私钥)    │                   │  (持有私钥)     │
│  - 签发 JWT    │                   │  - 签发 JWT     │
│  - 密钥轮换    │                   │  - 密钥轮换     │
│  - JWKS 端点   │                   │  - JWKS 端点    │
└───────┬───────┘                   └────────┬────────┘
        │                                    │
        └─────────────────┬──────────────────┘
                          │
        ┌─────────────────┴──────────────────┐
        │                                    │
┌───────▼────────┐                  ┌───────▼────────┐
│ 资源服务器-1    │                  │ 资源服务器-2    │
│ (只持有公钥)    │                  │ (只持有公钥)    │
│ - 验证 JWT      │                  │ - 验证 JWT      │
│ - 定期刷新公钥  │                  │ - 定期刷新公钥  │
└────────────────┘                  └────────────────┘
```

### 集群部署步骤

1. **部署 Redis**
   ```bash
   # 使用 Redis Cluster 或 Redis Sentinel 保证高可用
   ```

2. **配置 Master Key**
   ```bash
   # 所有节点使用相同的 master key
   export AUTH_JWK_MASTER_KEY="your-master-key"
   ```

3. **启动授权服务器集群**
   ```bash
   # 节点 1
   java -jar ingot-auth.jar --server.port=8080
   
   # 节点 2
   java -jar ingot-auth.jar --server.port=8081
   ```
   
   - 第一个启动的节点会自动生成密钥
   - 后续节点会从 Redis 读取已有密钥
   - 密钥轮换由任一节点自动执行

4. **启动资源服务器**
   ```bash
   # 资源服务器不需要 master key（只读公钥）
   java -jar ingot-iam-provider.jar
   ```

## 端点说明

### JWKS 端点

**URL**: `http://授权服务器地址/.well-known/jwks.json`

**示例**:
```bash
curl http://localhost:8080/.well-known/jwks.json
```

**响应**:
```json
{
  "keys": [
    {
      "kty": "RSA",
      "e": "AQAB",
      "kid": "9c7a8f3e-1234-5678-9abc-def012345678",
      "n": "xGOt-qnS..."
    }
  ]
}
```

## 故障排查

### 常见问题

1. **资源服务器无法验证 JWT**
   - 检查 Redis 连接是否正常
   - 检查资源服务器是否能访问 Redis
   - 检查密钥是否存在：`redis-cli get in:security:jwk:current-key-id`

2. **授权服务器无法解密私钥**
   - 检查 master key 是否正确
   - 检查 master key 是否在所有节点保持一致
   - 查看日志中的解密错误信息

3. **集群节点密钥不一致**
   - 不应该出现这种情况（都从 Redis 读取）
   - 检查是否使用了不同的 Redis 实例
   - 检查 Redis 的主从同步是否正常

### 调试命令

```bash
# 查看 Redis 中的密钥信息
redis-cli

# 查看当前密钥 ID
GET in:security:jwk:current-key-id

# 查看所有活跃密钥 ID
SMEMBERS in:security:jwk:key-ids

# 查看某个密钥的公钥
GET in:security:jwk:key:{keyId}:pub

# 查看某个密钥的创建时间
GET in:security:jwk:key:{keyId}:created
```

## 技术细节

### 加密算法

- **对称加密**: AES-256-GCM
- **密钥派生**: SHA-256
- **IV 长度**: 12 字节（GCM 推荐）
- **认证标签**: 128 位

### 密钥格式

- **公钥**: Base64 编码的 X.509 格式
- **私钥**: Base64 编码的 PKCS#8 格式（加密后存储）

### 性能优化

- 资源服务器缓存公钥（默认 5 分钟刷新）
- 使用 Redis 管道减少网络往返
- 密钥轮换异步执行，不影响请求

## 参考资料

- [RFC 7517 - JSON Web Key (JWK)](https://tools.ietf.org/html/rfc7517)
- [RFC 7518 - JSON Web Algorithms (JWA)](https://tools.ietf.org/html/rfc7518)
- [OAuth 2.0 Authorization Server Metadata](https://tools.ietf.org/html/rfc8414)

