# JWK 密钥管理与 JWT 签名

> 能力域：`security` / `jwk-management`

## 摘要

当前 Auth 在持久安全账本中加密保存 RSA JWK，控制行只引用一个签名版本，历史版本按已签令牌截止保留验签职责。资源服务缓存公钥后仍检查实际 kid。框架旧 Redis 模式只适用于明确使用该装配的应用。

## 边界

- 提前准备备用版本。JVM 只缓存密钥 ID，集群可通过 Redis 通知失效。平台操作支持直接执行和独立签批。
- 主动换钥与到期换钥在同一控制行串行处理。历史公钥不会取得签发权限。
- 按 kid 吊销后 JWKS 与验签路径均拒绝。外部缓存需取得处置证明。
- [受管站点的部署和离线约束](../secrets-lifecycle/SPEC.md)适用于接入策略的应用。

## 所有者

- 模块：`ingot-security-common`、`ingot-security-authorization-server`、`ingot-auth`
- 配置文档：`docs/modules/authorization-server/JWK-CONFIGURATION.md`

## 关联模块

| 职责 | 路径 |
|---|---|
| 旧框架密钥供应（私钥、轮换） | `ingot-security-common/.../AuthServerJwkSupplier.java` |
| 资源服务器密钥供应（公钥、缓存） | `ingot-security-common/.../ResourceServerJwkSupplier.java` |
| 授权服务器 JWK/JwtEncoder 装配 | `ingot-auth/.../AuthServerJwkConfiguration.java` |
| 平台管理 | [PlatformJwtKeyAPI](../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/web/PlatformJwtKeyAPI.java) 和 [JwtKeyOperations](../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/ledger/JwtKeyOperations.java) |
| 签名提示与通知 | [SigningKeyHints](../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/ledger/SigningKeyHints.java) |
| 持久签名密钥 | `ingot-auth/.../LedgerSigningKeys.java` |
| JWKS 端点 | `ingot-auth/.../JwksEndpoint.java` |
| 资源服务器 JwtDecoder | `ingot-security-common/.../CustomOAuth2ResourceServerJwtConfiguration.java` |

## 文档索引

- [SPEC](./SPEC.md)：账本签发、历史公钥、吊销与旧装配边界
- 运维配置：[JWK-CONFIGURATION.md](../../../../docs/modules/authorization-server/JWK-CONFIGURATION.md)
- [JWT 签名密钥生命周期及平台管理归档](../../../changes/archive/2026/20261215-security-jwt-key-lifecycle/README.md) · [平台页面](../../../../../ingot-admin/specs/current/security/jwt-key-management/spec.md)
- 来源变更：`specs/changes/archive/2026/20260713-security-jwk-signing-selector/`
