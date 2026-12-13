---
name: in-framework
description: 编写或审查 Ingot 后端 Java 业务代码时使用。覆盖模块归属、业务枚举、时间、OSS 图片、构造注入、Javadoc、常量、关联查询与批量导入导出。
---

# Ingot 后端编码规范

按本次改动读取下列参考，保留目标模块约定。只处理本次涉及的契约和依赖，避免顺带重构历史实现。

## 模块归属

先看同一用例的入口、事务和持久化测试。以 [IAM Provider](../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/) 为例，`interfaces` 适配 HTTP/RPC，`application` 编排用例和事务，`domain` 定义业务规则与状态，`infrastructure` 负责存储与外部适配。其他服务沿用各自组织。可复用框架能力进入对应框架模块，只有跨模块共享的契约才放进 `ingot-commons`。

## 索引

| 改动主题 | 阅读 |
| --- | --- |
| 时间字段、createdAt/updatedAt、定时或过期判断 | [references/time.md](references/time.md) |
| 业务枚举 | [references/enum.md](references/enum.md) |
| 魔法值、配置取值 | [references/literals.md](references/literals.md) |
| 头像、附件、OSS | [references/oss.md](references/oss.md) |
| Spring Bean 依赖 | [references/injection.md](references/injection.md) |
| 类型或对外 API 注释 | [references/javadoc.md](references/javadoc.md) |
| 自定义资源、多应用权限、对象范围、字段脱敏/编辑控制 | [in-iam](../in-iam/SKILL.md) |
| 关联对象列表、绑定查询、ids 回显 | [references/association-lists.md](references/association-lists.md) |
| 批量导入、导出、xlsx 模板、导入任务 | [references/batch-import-export.md](references/batch-import-export.md) |
| 远端策略、字典或配置缓存 | [layered-cache](../layered-cache/SKILL.md) |
| 传输加密、BFF、会话 | [in-security](../in-security/SKILL.md) |
| 环境、迁移、发版 | [in-deployment](../in-deployment/SKILL.md) |

## 示例

新增租户状态枚举时按 [业务枚举](references/enum.md) 用 `EnumUtils` 建索引，不要手写 `HashMap`。

接口返回 `createdAt` 时按 [接口时间](references/time.md) 输出 ISO-8601 UTC，前端本地格式化。到期判断用 `Instant` / UTC，日期、日内时间和 Cron 单独表达业务语义。
