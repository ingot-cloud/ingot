---
name: in-iam
description: 在 Ingot 后端接入或审查 IAM 业务资源、平台角色版本、租户即时授权、对象范围、字段脱敏和编辑权限时使用。登录凭据与 BFF 会话见 in-security。
---

# IAM 授权与资源接入

先从可信身份确认管理域，用完整资源键和精确操作检查[当前授权模型](../../../specs/current/iam/identity-access-management/SPEC.md)。目录可见、前端按钮、JWT 角色和预览结果都不能单独授权。

| 涉及事项 | 必读参考 |
| --- | --- |
| 新资源、候选、独立服务、接口注解 | [资源接入](references/resource-extension.md) |
| 操作、角色、授权缓存、委派与超管 | [授权执行](references/authorization.md) |
| 租户、归属变更、列表与计数 | [租户及对象范围](references/tenant-isolation.md) |
| DTO、筛选、编辑、导出与脱敏 | [字段策略](references/field-policy.md) |

接入新资源需覆盖以上四项。测试至少包含相同编码跨应用隔离、不同租户、普通角色与特权例外、撤权或到期、远端故障和真实写入重验。SDK 改动运行 `./gradlew :ingot-framework:ingot-access-control:test`，并验证相关消费模块。
