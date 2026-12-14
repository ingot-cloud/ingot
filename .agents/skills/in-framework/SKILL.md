---
name: in-framework
description: 编写或审查 Ingot 后端 Java 业务代码、公共契约与框架模块，判断代码归属和工程写法。
---

# Ingot 后端编码规范

按同一用例的入口、事务和持久化测试确定归属。[IAM Provider](../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/) 中 `interfaces` 适配 HTTP/RPC，`application` 编排用例和事务，`domain` 定义业务规则与状态，`infrastructure` 负责存储与外部适配。其他服务沿用各自组织。框架能力放对应模块，只有跨模块共享契约才进 `ingot-commons`。

| 本次涉及 | 规则与参考 |
| --- | --- |
| 类型、对外方法和字段 | 同步写[中文 Javadoc](references/javadoc.md) |
| Spring Bean 依赖 | 默认 final 字段与 `@RequiredArgsConstructor` [构造注入](references/injection.md)，保留限定与延迟语义，不新增字段或 Setter 注入 |
| 业务字面量、配置取值 | 提取[命名常量](references/literals.md)，封闭取值用[枚举](references/enum.md)，参照 `MemberStatus` 使用稳定字面量和 `EnumUtils` |
| API 时间点、到期判断、调度 | 按[时间契约](references/time.md)接收带偏移的 ISO 时间点，拒绝无时区或旧格式，返回 UTC `Z`，按 UTC 存储和判断。新服务见[接入指南](../../../docs/guides/TIME-CONTRACT.md) |
| 头像、附件、OSS | 按[对象契约](references/oss.md)仅存 `bucket/objectName`，响应由 `@OssUrl` 签发，IAM 与 Member 新图走一次性上传凭证 |
| 绑定查询、ids 回显 | [关联列表](references/association-lists.md) |
| xlsx 模板、导入任务、导出 | [批量导入导出](references/batch-import-export.md) |

涉及权限决策、会话与 h2、远端参考数据缓存或部署时，按[仓库入口](../../../AGENTS.md#按任务读技能)补充对应专项。保留无关历史实现。
