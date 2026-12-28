# Ingot Security Credential Data

联邦式数据管理模块 - 提供密码历史和密码过期的 MyBatis-Plus 通用实现。

## 模块说明

本模块是 `ingot-security-credential` 的数据层扩展，提供了基于 MyBatis-Plus 的通用 Mapper 和 Service 实现。

### 核心特性

- **开箱即用** - 只需添加依赖，自动配置生效
- **零代码集成** - 无需编写 Mapper 和 Service 实现
- **环形缓冲** - 密码历史自动实现环形缓冲算法
- **完整功能** - 包含密码历史和密码过期的所有功能
- **自动覆盖** - 自动替换默认空实现（NoOp）

---

## 🚀 5 分钟快速开始

### 步骤 1：添加依赖

在需要联邦式数据管理的服务中（如 Member Service 或 IAM Service）：

```gradle
dependencies {
    // 只需要这一个依赖！
    implementation project(ingot.framework_security_credential_data)
}
```

**自动包含：**
- `ingot-security-credential` - 核心模块
- MyBatis-Plus - ORM 框架
- Service 实现（PasswordHistoryService、PasswordExpirationService）

---

### 步骤 2：执行数据库脚本

独立接入时，从仓库根目录执行模块的 [schema.sql](src/main/resources/sql/ingot-security-credential-data/schema.sql)，`your_service_db` 使用宿主数据源对应的库名。

```bash
mysql -u root -p --database=your_service_db < ingot-framework/ingot-security/ingot-security-credential-data/src/main/resources/sql/ingot-security-credential-data/schema.sql
```

IAM 首次部署的 [ingot_iam.sql](../../../databases/ingot_iam.sql) 仅包含历史表。独立旧消费者还需加载 [legacy-expiration.sql](src/main/resources/sql/ingot-security-credential-data/legacy-expiration.sql)。存量 IAM 按 [P2 操作手册](../../../tools/iam/password-grace.md) 扩展和对账。

**创建的表：**
- `fw_security_password_history` - 密码历史（环形缓冲）
- `fw_security_password_expiration` - 仅旧实现维护的密码过期信息

---

### 步骤 3　接入账号事务

注册、改密、重置走账号用例。[修改口令实现](../ingot-security-account/ingot-security-account-core/src/main/java/com/ingot/framework/security/account/domain/service/ChangePasswordUseCaseService.java)将校验与账号事务分开，复用同一份策略。接入时按以下顺序核对。

1. 读取账号版本和旧哈希，验证原凭证及复用限制，使用 `preparePassword(request, previousEncoded)` 准备本次变更。注册传空的旧哈希。
2. 对新口令编码一次。在账号事务内按原版本更新账号、改密时间及强改标志。并发变化使写入失败时回滚，重新验证。
3. 在同一事务内执行 `update.persist(userId, encoded, forceChange)`。历史写入失败应回滚账号修改。兼容方法 `savePasswordHistory` 接收待编码口令，不能传入已编码的账号哈希。
4. 登录时由生效策略计算截止，宽限按登录操作预占和确认。没有旧表的 IAM 使用 `TARGET`，切换与回退见[操作手册](../../../tools/iam/password-grace.md)。

---

## 📦 提供的功能

### 1. 密码历史服务

```java
public interface PasswordHistoryService {
    
    // 获取最近N条历史记录
    List<PasswordHistory> getRecentHistory(Long userId, int limit);
    
    // 保存密码历史（环形缓冲，自动覆盖最旧的）
    void saveHistory(Long userId, String password, int maxRecords);
    void saveEncodedHistory(Long userId, String encoded, String previousEncoded, int maxRecords);
    
    // 检查密码是否已使用
    boolean isPasswordUsed(Long userId, String password, int checkCount);
    
    // 删除用户所有历史
    void deleteByUserId(Long userId);
}
```

**环形缓冲实现：**
```
┌─────────────────────────────────┐
│ 密码历史表（最多 N 条）          │
├─────────────────────────────────┤
│ seq=1 │ hash1  │ 2024-01-01     │
│ seq=2 │ hash2  │ 2024-02-01     │
│ seq=3 │ hash3  │ 2024-03-01     │
│ seq=4 │ hash4  │ 2024-04-01     │
│ seq=5 │ hash5  │ 2024-05-01     │
└─────────────────────────────────┘
         ↓ 第6次修改密码
┌─────────────────────────────────┐
│ seq=1 │ hash6  │ 2024-06-01     │ ← 覆盖最旧的
│ seq=2 │ hash2  │ 2024-02-01     │
│ seq=3 │ hash3  │ 2024-03-01     │
│ seq=4 │ hash4  │ 2024-04-01     │
│ seq=5 │ hash5  │ 2024-05-01     │
└─────────────────────────────────┘
```

**唯一索引：** `uk_user_sequence (user_id, sequence_number)` 自动覆盖

---

### 2. 密码过期服务

```java
public interface PasswordExpirationService {
    
    // 获取过期信息
    PasswordExpiration getByUserId(Long userId);
    
    // 初始化过期信息
    void initExpiration(Long userId, int maxDays, boolean forceChange, int graceLogins);
    
    // 更新最后修改时间
    void updateLastChanged(Long userId, int maxDays);
    
    // 减少宽限登录次数
    int decrementGraceLogin(Long userId);
    
    // 检查是否过期
    boolean isExpired(Long userId);
    
    // 检查是否需要警告
    boolean needsWarning(Long userId, int warningDaysBefore);
    
    // 更新下次警告时间
    void updateNextWarning(Long userId);
    
    // 删除过期信息
    void deleteByUserId(Long userId);
}
```

---

## 🏗️ 技术实现

### 环形缓冲算法

[实际实现](src/main/java/com/ingot/framework/security/credential/data/service/PasswordHistoryServiceImpl.java)在事务内锁定该用户历史，以 `version DESC, id DESC` 排序。容量已满时复用最早槽位，空位从 1 起找可用序号。更新时递增版本，不能按槽号或更新时间判断新旧。缩容时先淘汰超出上限的较早版本。

`saveHistory` 接收待编码的口令。账号服务已经取得编码结果时调用 `saveEncodedHistory`，避免二次编码，并在必要且有容量时补入改密前的哈希。

### 自动配置

```java
@Configuration
@ComponentScan("com.ingot.framework.security.credential.data")
public class CredentialDataAutoConfiguration {
    
    // 自动扫描 Service 实现
    // 自动覆盖 NoOpPasswordHistoryService
    // 自动覆盖 NoOpPasswordExpirationService
}
```

**工作原理：**
```
1. 未引入 ingot-security-credential-data
   └─→ 使用 NoOpPasswordHistoryService（空实现）
   └─→ 使用 NoOpPasswordExpirationService（空实现）

2. 引入 ingot-security-credential-data
   └─→ 使用 PasswordHistoryServiceImpl（真实实现）
   └─→ 使用 PasswordExpirationServiceImpl（真实实现）
```

**透明切换，零配置！**

---

## 📊 数据库设计

### IAM 账号与历史

- [密码历史](src/main/resources/sql/ingot-security-credential-data/schema.sql)按用户和槽位唯一，哈希容量为 300。按版本选择最近 N 条，当前密码占一个名额。已编码的哈希直接进入历史。
- `iam_account` 保存唯一改密时刻和强改标志。仅过期且实际使用宽限时才写本密码周期的 `password_grace_state`。改密和重置在同一事务清空该列。
- [独立过期表](src/main/resources/sql/ingot-security-credential-data/legacy-expiration.sql)只供兼容接入。下面直接调用过期表服务的示例仅适用于加载了兼容 DDL 的旧消费者。

---

## 🎯 使用场景

### 场景 1：宿主服务独立接入

```gradle
// build.gradle
dependencies {
    implementation project(':ingot-framework:ingot-security:ingot-security-credential-data')
}
```

按快速开始的建表步骤，在宿主数据源对应库创建两张表。Member 当前使用默认空实现。

---

### 场景 2：IAM Service（权限管理系统）

```gradle
// build.gradle
dependencies {
    implementation project(':ingot-framework:ingot-security:ingot-security-credential-data')
}
```

IAM 在 [完整初始化](../../../databases/ingot_iam.sql) 中安装历史表，通过 PasswordAccountPort 读取账号事实和当前策略。

---

### 场景 3：Auth Service（认证服务）

Auth 在登录候选和激活流程中协调 IAM 宽限占用及终态确认，不直接访问 IAM 表。IAM 使用当前账号事实和历史表。独立旧消费者依赖过期表时另装兼容脚本。

## 策略与存储

三组模板默认本地策略。远端加载以 Security 的配置为源，配置读取方式与口令表切换阶段相互独立。见[切读、观察与回退](../../../tools/iam/password-grace.md)。

## 📈 性能指标

| 操作 | 延迟 | 说明 |
|-----|------|------|
| 保存密码历史 | 5-10ms | 单条 INSERT/UPDATE |
| 查询历史密码 | 3-5ms | 索引查询 |
| 检查密码重复 | 5-10ms | 查询 + 比对 |
| 更新过期时间 | 3-5ms | 单条 UPDATE |
| 检查是否过期 | 2-3ms | 单条查询 |

**优化建议：**
- ✅ 合理设置 `maxRecords`（推荐 5-10）
- 历史数量受当前策略约束，停用和长期未登录不解除防复用要求。
- ✅ 对 `user_id` 建立索引（已默认）

---

## 🔗 相关模块

### ingot-security-credential

核心策略模块：

```gradle
dependencies {
    implementation project(':ingot-framework:ingot-security:ingot-security-credential')
}
```

**功能：**
- 策略加载器（Local/Remote）
- 统一服务接口（CredentialSecurityService）
- 密码校验器（PasswordValidator）
- 默认空实现（NoOp）

**详见：** [ingot-security-credential/README.md](../ingot-security-credential/README.md)

---

## 📖 完整文档

| 文档 | 说明 |
|-----|------|
| [README](../../../docs/modules/credential-security/README.md) | 完整概述、快速开始、架构说明 |
| [策略加载器](../../../docs/modules/credential-security/POLICY-LOADER.md) | 策略加载器架构、模式切换、扩展指南 |
| [架构设计](../../../docs/modules/credential-security/ARCHITECTURE.md) | 完整架构设计、分层模型、核心组件 |
| [策略配置指南](../../../docs/modules/credential-security/POLICY-GUIDE.md) | 密码策略详细配置、多租户管理 |
| [API 参考](../../../docs/modules/credential-security/API-REFERENCE.md) | RPC/REST 接口、请求响应示例 |
| [常见问题](../../../docs/modules/credential-security/FAQ.md) | 功能、集成、性能、故障排查问题解答 |

---

## 💡 最佳实践

### 1. 合理设置历史记录数

```yaml
ingot:
  security:
    credential:
      policy:
        history:
          keep-recent-count: 5  # 推荐 5-10
```

- 太少：安全性不足
- 太多：占用空间大

### 2. 根据业务设置过期策略

```yaml
# 高安全场景
ingot:
  security:
    credential:
      policy:
        expiration:
          max-days: 60

# 普通场景
ingot:
  security:
    credential:
      policy:
        expiration:
          max-days: 90

# C端应用
ingot:
  security:
    credential:
      policy:
        expiration:
          enabled: false  # 不过期
```

### 3. 账号删除

IAM 软删除保留历史、宽限和锁定状态。最终销户经授权后按账号域清理，不级联删除审计、撤销代次或未决操作。

---

## 🚀 下一步

1. **查看核心模块** - [ingot-security-credential/README.md](../ingot-security-credential/README.md)
2. **了解完整架构** - [ARCHITECTURE.md](../../../docs/modules/credential-security/ARCHITECTURE.md)
3. **学习策略配置** - [POLICY-GUIDE.md](../../../docs/modules/credential-security/POLICY-GUIDE.md)

---

## 📄 许可证

Copyright © 2026 Ingot Cloud

---

**版本：** 0.1.0  
**最后更新：** 2026-01-30

## 数据库建表

模块脚本在消费服务的 DataSource 对应库执行。历史表和独立过期表的落库选择见[框架表归属](../../../databases/README.md)。完整服务初始化已包含的脚本无需重复执行。
