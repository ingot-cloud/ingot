# 凭证安全策略配置指南

## 策略体系概述

Ingot Cloud 凭证安全模块提供了灵活的策略配置体系，支持三大核心策略：

| 策略类型 | 说明 | 作用阶段 | 优先级 |
|---------|------|---------|-------|
| **密码强度策略** | 控制密码的复杂度要求 | 设置/修改密码时 | 10 |
| **密码过期策略** | 管理密码的生命周期 | 登录时检查 | 20 |
| **密码历史策略** | 防止密码重复使用 | 修改密码时 | 30 |

### 策略配置方式

支持两种配置方式：

1. **数据库配置**（推荐）- 支持动态更新、租户级覆盖
2. **YAML 配置** - 用于开发环境快速测试

### 策略生效优先级

```
租户级策略 > 全局默认策略 > 系统内置策略
```

## 密码强度策略

### 策略说明

密码强度策略确保用户设置的密码满足基本的安全要求，防止使用弱密码。

### 配置参数

| 参数 | 类型 | 默认值 | 说明 |
|-----|------|-------|------|
| `minLength` | int | 8 | 最小长度 |
| `maxLength` | int | 32 | 最大长度 |
| `requireUppercase` | boolean | true | 是否要求大写字母 |
| `requireLowercase` | boolean | true | 是否要求小写字母 |
| `requireDigit` | boolean | true | 是否要求数字 |
| `requireSpecialChar` | boolean | true | 是否要求特殊字符 |
| `specialChars` | string | `!@#$%^&*` | 允许的特殊字符集 |
| `forbiddenPatterns` | array | `[]` | 禁止的模式列表 |
| `forbidUserAttributes` | boolean | true | 禁止包含用户属性（用户名、手机号等） |

### 数据库配置示例

#### 全局默认策略

```sql
INSERT INTO credential_policy_config
(tenant_id, policy_type, policy_config, priority, enabled) VALUES
(NULL, 'STRENGTH', '{
  "minLength": 8,
  "maxLength": 32,
  "requireUppercase": true,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": true,
  "specialChars": "!@#$%^&*()_+-=[]{}|;:,.<>?",
  "forbiddenPatterns": [
    "password",
    "123456",
    "admin",
    "qwerty",
    "abc123"
  ],
  "forbidUserAttributes": true
}', 10, true);
```

#### 租户级策略（更严格）

```sql
-- 租户ID为1的企业，要求更高的密码强度
INSERT INTO credential_policy_config
(tenant_id, policy_type, policy_config, priority, enabled) VALUES
(1, 'STRENGTH', '{
  "minLength": 12,
  "maxLength": 64,
  "requireUppercase": true,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": true,
  "specialChars": "!@#$%^&*()_+-=[]{}|;:,.<>?",
  "forbiddenPatterns": [
    "password",
    "123456",
    "admin",
    "qwerty",
    "abc123",
    "company",
    "welcome"
  ],
  "forbidUserAttributes": true,
  "minEntropyBits": 40
}', 10, true);
```

### YAML 配置示例

```yaml
ingot:
  security:
    credential:
      policy:
        strength:
          enabled: true
          min-length: 8
          max-length: 32
          require-uppercase: true
          require-lowercase: true
          require-digit: true
          require-special-char: true
          special-chars: "!@#$%^&*()_+-=[]{}|;:,.<>?"
          forbidden-patterns:
            - password
            - 123456
            - admin
            - qwerty
        forbid-user-attributes: true
```

### 使用场景

#### 场景 1：标准企业应用

**需求：** 中等强度密码，平衡安全性和用户体验

**配置：**
```json
{
  "minLength": 8,
  "requireUppercase": true,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": false,
  "forbiddenPatterns": ["password", "123456"],
  "forbidUserAttributes": true
}
```

#### 场景 2：高安全要求（金融、医疗）

**需求：** 高强度密码，严格的安全要求

**配置：**
```json
{
  "minLength": 12,
  "maxLength": 64,
  "requireUppercase": true,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": true,
  "specialChars": "!@#$%^&*()_+-=[]{}|;:,.<>?",
  "forbiddenPatterns": [
    "password", "123456", "admin", "qwerty",
    "welcome", "company", "letmein"
  ],
  "forbidUserAttributes": true,
  "minEntropyBits": 50
}
```

#### 场景 3：C端用户应用

**需求：** 较低强度，降低注册门槛

**配置：**
```json
{
  "minLength": 6,
  "maxLength": 20,
  "requireUppercase": false,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": false,
  "forbiddenPatterns": ["123456", "password"],
  "forbidUserAttributes": false
}
```

### 校验规则说明

```java
// 1. 长度检查
if (password.length() < minLength || password.length() > maxLength) {
    return fail("密码长度必须在 " + minLength + " 到 " + maxLength + " 之间");
}

// 2. 字符类型检查
if (requireUppercase && !containsUppercase(password)) {
    return fail("密码必须包含至少一个大写字母");
}

// 3. 禁止模式检查
for (String pattern : forbiddenPatterns) {
    if (password.toLowerCase().contains(pattern.toLowerCase())) {
        return fail("密码包含禁止使用的常见模式");
    }
}

// 4. 禁止用户属性
if (forbidUserAttributes) {
    if (password.contains(username) || password.contains(phone)) {
        return fail("密码不能包含用户名或手机号");
    }
}
```

## 密码过期策略

三组首装的 `in-security-policy.yml` 默认 `CREDENTIAL_MODE=local`。普通过期关闭，历史检查最近 5 次，初始密码有效期 72 小时。Security 初装库中的远端种子单独启用 90 天定期过期、提前 7 天提醒、3 次宽限。启用 `remote` 或更改有效策略前，按[存量核对流程](../../../tools/iam/password-grace.md)评估账号范围和管理员恢复路径。

使用 `ingot.security.credential.policy.expiration` 配置本地策略。默认值如下。

```yaml
expiration:
  enabled: false
  max-days: 90
  warningDaysBefore: 7
  graceLoginCount: 3
```

### 宽限期工作流程

1. 一个请求使用同一份生效策略和 UTC 时钟。强改账号达到初始密码截止即拒绝，普通宽限不能延长该截止。
2. 普通过期关闭或有效天数非正时跳过普通到期和宽限。启用后以改密时刻加有效天数计算，在提醒区间起点开始提示，到期时刻即按过期处理。缺失必要的改密事实时停止放行并核查数据。
3. 宽限上限为 0–32，需扣除同一密码周期已用与在途占用。进入宽限时 IAM 预占，Auth 按同一个操作提交激活结果或中止，再按确认结果完成或释放。重复确认不再占用，策略调整不重置已用次数。
4. 改密或管理员重置使用账号服务，事务内更新口令、时间、强改和历史并清空旧宽限。禁止单独改旧过期表来恢复登录。

## 密码历史策略

默认 `ingot.security.credential.policy.history.enabled=true`，`check-count=5`。当前口令占一个名额。实际验证结合当前口令和最近的历史，不能仅按槽号或创建时间取值。

- 新装由 IAM 保存 `fw_security_password_history`。每次写入锁定账号的历史，按版本和 ID 倒序使用，满额时覆盖最早槽位。若旧记录未保存当前口令且容量允许，改密时一并补入。
- 缩小时按版本保留最近的记录，下一次写入收缩槽位。增大 N 不会恢复已经淘汰的记录。不要按槽号截断或按时间批量删除。
- IAM 软删保留历史及锁定状态。最终销户按账号域独立批准，仍需保留审计、撤销代次与未决操作。

## 租户级策略配置

### 配置优先级

```
1. 租户级策略 (tenant_id = 具体值)
   ↓
2. 全局默认策略 (tenant_id = NULL)
   ↓
3. 系统内置策略 (硬编码)
```

### 配置示例

#### 全局默认（标准强度）

```sql
-- 适用于所有未配置策略的租户
INSERT INTO credential_policy_config VALUES
(NULL, 'STRENGTH', '{"minLength": 8, "requireUppercase": true, ...}', 10, true);
```

#### 租户1（金融，高安全）

```sql
-- 覆盖全局配置
INSERT INTO credential_policy_config VALUES
(1, 'STRENGTH', '{"minLength": 12, "requireSpecialChar": true, ...}', 10, true),
(1, 'EXPIRATION', '{"maxDays": 60, ...}', 20, true),
(1, 'HISTORY', '{"keepRecentCount": 10, ...}', 30, true);
```

#### 租户2（C端应用，宽松）

```sql
-- 覆盖全局配置
INSERT INTO credential_policy_config VALUES
(2, 'STRENGTH', '{"minLength": 6, "requireSpecialChar": false, ...}', 10, true),
(2, 'EXPIRATION', '{"enabled": false, ...}', 20, true),
(2, 'HISTORY', '{"keepRecentCount": 3, ...}', 30, true);
```

### 查询逻辑

```java
@Service
public class PolicyConfigService {

    @Cacheable(value = "credential:policy", key = "#tenantId + ':' + #policyType")
    public PolicyConfig getPolicy(Long tenantId, String policyType) {
        // 1. 优先查询租户级策略
        PolicyConfig tenantPolicy = policyRepository
            .findByTenantIdAndType(tenantId, policyType);

        if (tenantPolicy != null && tenantPolicy.isEnabled()) {
            return tenantPolicy;
        }

        // 2. 回退到全局默认策略
        PolicyConfig defaultPolicy = policyRepository
            .findByTenantIdAndType(null, policyType);

        if (defaultPolicy != null && defaultPolicy.isEnabled()) {
            return defaultPolicy;
        }

        // 3. 使用系统内置策略
        return getBuiltInPolicy(policyType);
    }
}
```

## 动态更新策略

### 通过 REST API 更新

```java
@RestController
@RequestMapping("/v1/credential/policy")
public class PolicyAPI {

    /**
     * 更新策略配置
     */
    @PutMapping("/{policyType}")
    @AdminOrHasAnyAuthority({"platform:credential:policy:update"})
    public R<Void> updatePolicy(
        @PathVariable String policyType,
        @RequestBody PolicyConfigDTO config
    ) {
        Long tenantId = SecurityContext.getTenantId();
        policyService.updatePolicy(tenantId, policyType, config);
        return R.ok();
    }
}
```

### 请求示例

```bash
curl -X PUT http://localhost:9090/v1/credential/policy/STRENGTH \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Content-Type: application/json" \
  -d '{
    "minLength": 10,
    "requireUppercase": true,
    "requireLowercase": true,
    "requireDigit": true,
    "requireSpecialChar": true,
    "forbiddenPatterns": ["password", "123456"]
  }'
```

### 缓存失效

```java
@Service
public class PolicyConfigService {

    @CacheEvict(value = "credential:policy", allEntries = true)
    public void updatePolicy(Long tenantId, String policyType, PolicyConfig config) {
        // 1. 更新数据库
        policyRepository.save(config);

        // 2. 发布事件通知其他节点
        eventPublisher.publishEvent(new PolicyUpdatedEvent(tenantId, policyType));

        // 3. 缓存自动失效（@CacheEvict）
    }
}

// 监听策略更新事件（集群环境）
@Component
public class PolicyUpdateListener {

    @EventListener
    public void onPolicyUpdated(PolicyUpdatedEvent event) {
        log.info("策略已更新: tenantId={}, policyType={}",
            event.getTenantId(), event.getPolicyType());

        // 通知前端刷新配置
        webSocketService.notifyPolicyUpdate(event);
    }
}
```

## 配置示例速查

### 标准企业配置

```sql
-- 适合大多数企业应用
INSERT INTO credential_policy_config VALUES
(NULL, 'STRENGTH', '{
  "minLength": 8,
  "requireUppercase": true,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": false
}', 10, true),
(NULL, 'EXPIRATION', '{
  "enabled": true,
  "maxDays": 90,
  "warningDaysBefore": 7,
  "graceLoginCount": 3
}', 20, true),
(NULL, 'HISTORY', '{
  "enabled": true,
  "keepRecentCount": 5
}', 30, true);
```

### 高安全配置

```sql
-- 金融、医疗等高安全行业
INSERT INTO credential_policy_config VALUES
(NULL, 'STRENGTH', '{
  "minLength": 12,
  "requireUppercase": true,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": true,
  "minEntropyBits": 50
}', 10, true),
(NULL, 'EXPIRATION', '{
  "enabled": true,
  "maxDays": 60,
  "warningDaysBefore": 14,
  "graceLoginCount": 1
}', 20, true),
(NULL, 'HISTORY', '{
  "enabled": true,
  "keepRecentCount": 10
}', 30, true);
```

### C端应用配置

```sql
-- 注重用户体验的C端应用
INSERT INTO credential_policy_config VALUES
(NULL, 'STRENGTH', '{
  "minLength": 6,
  "requireUppercase": false,
  "requireLowercase": true,
  "requireDigit": true,
  "requireSpecialChar": false
}', 10, true),
(NULL, 'EXPIRATION', '{
  "enabled": false
}', 20, true),
(NULL, 'HISTORY', '{
  "enabled": true,
  "keepRecentCount": 3
}', 30, true);
```

### 开发环境配置

```sql
-- 开发和测试环境，降低限制
INSERT INTO credential_policy_config VALUES
(NULL, 'STRENGTH', '{
  "minLength": 6,
  "requireUppercase": false,
  "requireLowercase": false,
  "requireDigit": false,
  "requireSpecialChar": false
}', 10, true),
(NULL, 'EXPIRATION', '{
  "enabled": false
}', 20, true),
(NULL, 'HISTORY', '{
  "enabled": false
}', 30, true);
```

## 最佳实践

### 1. 策略配置建议

| 场景 | 密码长度 | 复杂度要求 | 过期天数 | 历史记录 |
|-----|---------|-----------|---------|---------|
| 企业内部系统 | 8-16 | 中等 | 90 | 5 |
| 金融/医疗 | 12-32 | 高 | 60 | 10 |
| C端应用 | 6-20 | 低 | 不过期 | 3 |
| 管理后台 | 10-32 | 高 | 60 | 5 |

### 2. 分环境配置

```yaml
# application-dev.yml - 开发环境
ingot:
  security:
    credential:
      policy:
        strength:
          min-length: 6
          require-special-char: false
        expiration:
          enabled: false

# application-prod.yml - 生产环境
ingot:
  security:
    credential:
      policy:
        strength:
          min-length: 8
          require-special-char: true
        expiration:
          enabled: true
          max-days: 90
```

### 3. 策略迁移步骤

如果需要调整现有策略：

```sql
-- 1. 先更新配置（不启用）
UPDATE credential_policy_config
SET policy_config = '{"minLength": 10, ...}',
    enabled = false
WHERE policy_type = 'STRENGTH';

-- 2. 通知用户即将调整策略（提前7天）

-- 3. 启用新策略
UPDATE credential_policy_config
SET enabled = true
WHERE policy_type = 'STRENGTH';

-- 4. 设置过渡期（可选）
-- 允许现有密码继续使用，仅对新设置的密码生效
```

### 4. 监控告警

```java
// 监控密码过期情况
@Scheduled(cron = "0 0 1 * * ?")
public void checkPasswordExpiration() {
    // 统计即将过期的密码数量
    long expiringSoon = passwordExpirationService
        .countExpiringWithinDays(7);

    if (expiringSoon > 100) {
        alertService.sendAlert(
            "大量密码即将过期",
            String.format("有 %d 个用户的密码将在7天内过期", expiringSoon)
        );
    }
}

// 监控弱密码使用情况
@Scheduled(cron = "0 0 2 * * ?")
public void checkWeakPasswords() {
    // 扫描并标记弱密码用户
    List<User> weakPasswordUsers = userService.findWeakPasswordUsers();

    if (weakPasswordUsers.size() > 0) {
        // 发送邮件提醒用户修改密码
        notificationService.sendWeakPasswordWarning(weakPasswordUsers);
    }
}
```

### 5. 用户体验优化

```java
// 前端实时校验
@PostMapping("/validate")
public R<PasswordCheckResult> validatePassword(@RequestBody ValidatePasswordDTO dto) {
    // 提供实时反馈，无需等到提交
    PasswordCheckResult result = passwordValidator.validate(dto.getPassword());
    return R.ok(result);
}

// 密码强度指示器
{
  "score": 75,        // 0-100
  "level": "MEDIUM",  // WEAK, MEDIUM, STRONG, VERY_STRONG
  "suggestions": [
    "添加特殊字符可以提高强度",
    "长度达到12位会更安全"
  ]
}
```

## 总结

通过灵活的策略配置体系，Ingot Cloud 凭证安全模块可以适应不同场景的安全需求：

- ✅ **三大核心策略** - 强度、过期、历史，全面覆盖密码安全
- ✅ **多租户支持** - 每个租户可独立配置策略
- ✅ **动态更新** - 无需重启，实时生效
- ✅ **环形缓冲** - 自动维护历史记录，无需人工清理
- ✅ **降级友好** - 支持 YAML 配置，便于开发测试

根据实际需求选择合适的策略配置，在安全性和用户体验之间找到最佳平衡点。
