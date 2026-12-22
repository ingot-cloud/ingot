# 数据库字段保护契约

## 适用范围

初装前准备与实例匹配的 IAM、Member 密钥环。新库初始化、后端和管理端须配套使用。现有明文库需要独立迁移方案，禁止直接套用初装脚本。数据库备份与密钥分开保管。登录密码沿用密码哈希。业务授权、接口脱敏、审计和已下载文件的保护分别执行。

| 表 | 受保护字段 | 检索列或约束 |
|---|---|---|
| `iam_account` | `username`、`phone`、`email` | `username_idx` 唯一，另有 `phone_idx`、`email_idx` |
| `iam_platform_member` | `phone`、`email` | 按平台成员读取 |
| `iam_tenant_member` | `phone`、`email` | `tenant_id` 分别与 `phone_idx`、`email_idx` 组合检索 |
| `iam_social_config` | `app_secret` | 管理端只读配置状态，授权内部调用按原契约取值 |
| `iam_member_workbook` | `workbook`、`error_report`、`password_file` | 前两列为加密的 File 私件标识，最后一列为加密的初始密码文件，仅可领取一次 |
| `member_user` | `username`、`phone`、`email` | `username_idx`、`phone_idx`、`phone_last4_idx`、`email_idx`，登录名唯一性沿用软删除规则 |
| `member_social_details` | `app_secret` | 自有表约束非空值采用密文格式，当前业务通过 IAM 获取渠道配置 |

IAM 唯一允许的待转换登录名是初装的 `id=900001`、`username=platform` 种子。首次启动时条件更新为密文并补齐唯一索引，重启复核。登录和身份查找按完整值查询，命中后复核解密值。用户名区分大小写，邮箱按 `Locale.ROOT` 转小写。会员列表允许完整 11 位手机号或 4 位尾号，尾号保留前导零，仅供筛选。账号列按原权限展示，手机号作为登录名时仍可能可见。

## 加密与检索

- 新环境默认 `SM4GCM`，使用 16 字节密钥。`AES256GCM` 使用 32 字节密钥。每次写入使用随机 12 字节 IV，认证标签为 16 字节。每个密钥版本的跨节点累计写入量须在 2^32 次之前轮换。
- `F1.<suite>.<kid>.` 后为 IV、密文和标签拼接后的无填充 Base64URL。认证附加数据按长度分隔，绑定头、实例作用域、服务域、物理表和列、租户或全局范围及主键。密钥缺失、版本或套件不匹配、吊销、认证失败均拒绝读取，禁止退回明文。
- 仅需要检索的字段维护索引。独立的 32 字节密钥对包含作用域、服务域、索引版本、表、列、租户和规范值的输入计算 HMAC-SHA256，保存 64 个十六进制字符。等值和尾号索引会暴露同一范围内的重复频次，禁止记录原值、密钥和索引。轮换数据密钥时保持索引密钥与作用域不变。

## 持久化接入

服务注册本域的 `FieldCryptoInterceptor`，实体字段用 `@EncryptedField` 声明。写入前须取得真实主键，按租户绑定时还需可信租户 ID。实体结果映射后还原原值。Wrapper 的条件和局部更新显式使用 `FieldBindings`，清空字段时同步清空索引。原生 SQL、别名和标量投影、自定义回调须单独处理认证上下文和访问范围。禁止开启输出实参的 SQL 日志。

[密钥准备与恢复](../secrets-lifecycle/SPEC.md#业务字段密钥)管理版本和实例范围。[交付规则](../../framework/release-delivery/SPEC.md#字段密钥交付)规定投递、服务隔离及回退。历史密文保留原版本，当前能力不自动重写历史行或重建索引。
