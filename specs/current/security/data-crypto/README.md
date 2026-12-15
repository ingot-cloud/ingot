# 数据库敏感字段加密

IAM 和 Member 使用独立的字段密钥环保护数据库中的指定原值和文件。服务端按授权读取，浏览器和数据库不保管字段密钥。适用于新库首次部署。

框架维护者负责密码套件和 MyBatis 适配，业务服务维护者负责字段归属、检索和访问控制，环境与交付维护者负责实例材料、投递和恢复。

- [字段、索引和接入规则](./SPEC.md)
- [密码模块](../../../../ingot-framework/ingot-security/ingot-security-data-crypto) · [MyBatis 适配](../../../../ingot-framework/ingot-data/ingot-data-mybatis/src/main/java/com/ingot/framework/data/mybatis/crypto)
- [配置和运维手册](../../../../docs/guides/deployment/FIELD-CRYPTO.md) · [密钥生命周期](../secrets-lifecycle/SPEC.md) · [交付与回退](../../framework/release-delivery/SPEC.md)
- [20261214-security-data-crypto](../../../changes/archive/2026/20261214-security-data-crypto/README.md) 于 2026-12-15 按首次部署的开发基线验收。[目标环境验收](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#data-crypto)独立跟踪。
