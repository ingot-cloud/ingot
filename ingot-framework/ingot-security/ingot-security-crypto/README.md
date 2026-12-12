# ingot-security-crypto

h2 传输加密。只保护标了 `@InCryptoHybridContext` 的接口，请求和响应都是整包加密。

非 GET 请求和所有加密响应的正文是 `IV(12) || 密文 || tag(16)`，`Content-Type` 为 `application/vnd.ingot.crypto`。通用请求头包括 `In-Crypto-Md=h2`、`Kv`、`Sk`、`No`、`Ts`。不发送 `Al` 和 `En`。

标记 GET 无正文，保留原始查询串。空明文的 IV 和认证标签合计 28 字节，编码为 38 个无填充 Base64url 字符，放入唯一的 `In-Crypto-Tag`。可以省略 Content-Type，AAD 仍绑定固定媒体类型。其他方法禁止携带该头。

## 运行时

`H2TransportFilter` 在进入控制器前完成：格式和大小、时间窗、解包 CEK、解密并确认明文为空或单个 JSON 值、然后占用 nonce。这一步之前的失败，以及 nonce 存储失败，写成明文 `R`，HTTP 500，不带 `In-Crypto-Md`。调用方把这种结果当成未知，不自动重发写请求。解密成功之后，成功、业务错误和异常都加密。

公钥清单支持一条紧凑 JWS，换根期间支持两条。服务端要求双签的内容逐字节一致，且签名分别由不同的可信根验证。`GET /crypto/public-keys` 直接返回这份原文，`Content-Type: application/jose`，`Cache-Control: no-store`。启动时清单验签失败、活动 kid 对不上，或者公钥和私钥配不上，进程拒绝启动。`k-2026-07` 和 `k-2026-08` 不会加载。

三个服务共用 `in-security-crypto.yml`。网关前缀只写在各服务自己的配置里：BFF 为空，IAM 为 `/iam`，Member 为 `/member`。私钥用 `CRYPTO_HYBRID_PRIVATE_KEY_H2` 注入，不写进仓库。根私钥只留在签发清单的机器上。

启动时按 MVC 映射检查标记方法与控制器，拒绝 multipart、下载和流式响应。清单在剩余 7 天、1 天及到期时分别记录告警。每次使用密钥时检查到期时间，过期返回 `crypto_unavailable`，公钥端点返回不可缓存的 503。已认证请求仍用原请求密钥完成响应。续签要提高世代。

## 配置

```yaml
ingot.security.crypto.hybrid:
  active-kid: k-h2-dev
  replay-namespace: crypto
  max-body-bytes: 1048576
  trusted-roots:
    - <P-256 SPKI，标准 Base64>
  key-set: "<两条 JWS，中间一个换行>"
  key-pairs:
    k-h2-dev:
      suite: RSA_AES256GCM
      public-key: <SPKI，标准 Base64>
      private-key: ${CRYPTO_HYBRID_PRIVATE_KEY_H2}
```

套件还有 `SM2_SM4GCM`。国密运算显式使用 BouncyCastle，不把它设成 JVM 默认提供者。

## 测试

```bash
./gradlew :ingot-framework:ingot-security:ingot-security-crypto:test --offline
```
