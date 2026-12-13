# h2 标记接口

以[当前协议、标记端点及线格式](../../../../specs/current/security/transport-crypto/SPEC.md)为准。核对网关路径、HTTP 方法、浏览器同源 `/api` 前缀和调用端是否同时启用。

- MVC 控制器或方法用 `@InCryptoHybridContext`，保留业务 DTO。请求与响应整包认证加密，不新增字段级配置。未标记接口拒绝加密协议头，上传、下载、multipart 和流式端点不标记。
- 标记 GET 无正文，保留原始查询串并认证空明文。查询串仍可见，不放秘密。其他标记方法走二进制信封。绑定实际网关路径、原始查询和上下文版本。认证通过后再占用 nonce 和执行业务。
- 主动登录每次刷新并验签清单。响应无法认证时结果未知，不自动重放写入。仅 GET 遇到 `crypto_kid_unknown` 可刷新后重新封装一次。[412 挑战](../../../../specs/current/security/challenge-verification/SPEC.md)通过后在原身份仍有效时重新封装。
- 检查双套件、标记与未标记、空 GET、查询编码、重放、清单换根与过期、认证失败、业务错误和挑战重发。传输加密不能替代 HTTPS、登录及资源授权。清单和传输密钥按[生命周期规则](../../../../specs/current/security/secrets-lifecycle/SPEC.md)分别管理。
