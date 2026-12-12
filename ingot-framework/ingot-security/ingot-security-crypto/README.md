# ingot-security-crypto

h2 传输加密。只保护标了 `@InCryptoHybridContext` 的接口，请求和响应都是整包加密。

线上正文是 `IV(12) || 密文 || tag(16)`，`Content-Type` 为 `application/vnd.ingot.crypto`。请求头只有 `In-Crypto-Md=h2`、`Kv`、`Sk`、`No`、`Ts`。不发送 `Al` 和 `En`。

## 运行时

`H2TransportFilter` 在进入控制器前完成：格式和大小、时间窗、解包 CEK、解密并确认正文是一个 JSON 值、然后占用 nonce。这一步之前的失败，以及 nonce 存储失败，写成明文 `R`，HTTP 500，不带 `In-Crypto-Md`。调用方把这种结果当成未知，不自动重发写请求。解密成功之后，成功、业务错误和异常都加密。

公钥清单是双签的紧凑 JWS。`GET /crypto/public-keys` 直接返回这份原文，`Content-Type: application/jose`，`Cache-Control: no-store`。启动时清单验签失败、活动 kid 对不上，或者公钥和私钥配不上，进程拒绝启动。`k-2026-07` 和 `k-2026-08` 不会加载。

三个服务共用 `in-security-crypto.yml`。网关前缀只写在各服务自己的配置里：BFF 为空，IAM 为 `/iam`，Member 为 `/member`。私钥用 `CRYPTO_HYBRID_PRIVATE_KEY_H2` 注入，不写进仓库。根私钥只留在签发清单的机器上。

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
