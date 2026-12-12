# 传输加密与防重放

> 能力域：`security` / `transport-crypto`

BFF、IAM 和 Member 对标记接口使用 h2 双向整包认证加密。调用方通过签名清单选择活动公钥，服务端先验证请求再占用 nonce。HTTPS 和内部链路保护仍由部署侧负责。

## 当前契约

- [接口范围、报文与运行约束](./SPEC.md)
- [h2 字节协议](../../../changes/archive/2026/20261211-security-transport-crypto-h2/PROTOCOL.md)
- [加密模块使用说明](../../../../ingot-framework/ingot-security/ingot-security-crypto/README.md)
- [环境与密钥准备](../../../../services-env/README.md)

## 变更记录

- 2026-12-12 验收 [20261211-security-transport-crypto-h2](../../../changes/archive/2026/20261211-security-transport-crypto-h2/README.md)。[两端验证记录](../../../changes/archive/2026/20261211-security-transport-crypto-h2/VALIDATION.md)包括套件互操作、同源链路与换钥演练。
- 旧协议历史见 `20260707-security-crypto-hybrid` 和 `20260716-security-crypto-protocol-headers`。现行调用只接受 h2。
