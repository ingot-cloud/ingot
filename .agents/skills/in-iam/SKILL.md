---
name: in-iam
description: 接入或审查 Ingot 后端 IAM 资源、角色授权、租户隔离、对象范围与字段权限。
---

# IAM 授权与资源接入

从可信身份确定管理域，按完整资源键和精确操作核对[授权模型](../../../specs/current/iam/identity-access-management/SPEC.md)。目录可见、前端按钮、JWT 角色和预览结果均不能单独授权。租户授权按请求求值，故障不得借用旧授权放行。

| 需要判断的问题 | 参考 |
| --- | --- |
| 如何注册资源、声明候选、接入独立服务或接口注解 | [资源接入](references/resource-extension.md) |
| 角色版本、委派、超管、撤权或授权缓存何时生效 | [授权执行](references/authorization.md) |
| 谁能看哪些对象，列表、计数和归属变更如何保持一致 | [租户及对象范围](references/tenant-isolation.md) |
| 哪些字段可读、筛选、编辑或导出，何时脱敏 | [字段策略](references/field-policy.md) |

新资源覆盖四项。授权变更至少验证跨应用同码、不同租户、普通角色与特权例外、撤权或到期、远端故障和真实写入重验。SDK 改动运行 `./gradlew :ingot-framework:ingot-access-control:test` 并验证相关消费者。
