# Ingot 后端工作流

在本仓库用 `git status --short --branch` 核对分支和改动，保留用户工作。分析、解释或审查保持只读。纯文档、技能和检查工具维护按影响直接验证。未明确要求提交时不创建 commit。

## 规格与实施

影响业务行为、数据模型、公共接口或部署兼容性时遵循 [SDD 工作流](./specs/README.md)。改代码前查工作流、[current](./specs/current/) 已验收基线与 [active](./specs/changes/active/) 实际目录，索引只作导航。按相关 change 的 README、TASKS 和最新阶段记录确认批准范围、状态和暂停条件，再核对源码与测试。例子与契约有出入时先核实适用范围。

| 当前任务 | 可推进的范围 |
| --- | --- |
| 新需求或仅写规格 | Plan 模式对齐范围、设计、兼容与迁移、测试和验收标准。方案确认后才建 change。仅写规格停在 `draft` 或 `review`。 |
| 首次实施 | 须为 `approved`，TASKS 决策完整、验收明确，迁移或破坏性操作有回滚方案。开工转 `implementing`。 |
| 续做与验证 | 遵守暂停条件，按批准范围继续未完成项，更新设计、任务和阶段记录。偏离设计先更新 Spec 并重新确认。实现完成转 `validating`，按验收条件验证和修复。 |
| 验收与归档 | 按工作流核对 AGENTS、技能、示例与手册，记录结论。未完成项先拆分，验收后才更新 current，转 `completed` 按年份归档。取消或被替代的变更记明原因按 `cancelled` 归档，不删除。 |

## 按任务读技能

Java 业务代码使用通用技能，再按涉及的契约选专项。只展开匹配的参考。

| 任务 | 入口 |
| --- | --- |
| Java 模块归属、公共契约、编码与审查，含时间、OSS 和批量导入导出 | [in-framework](./.agents/skills/in-framework/SKILL.md) |
| IAM 资源、角色、对象范围、字段权限与租户隔离 | [in-iam](./.agents/skills/in-iam/SKILL.md) |
| h2、登录、组织切换与会话账本 | [in-security](./.agents/skills/in-security/SKILL.md) |
| 远端参考数据接入分层缓存或审查失效、降级 | [layered-cache](./.agents/skills/layered-cache/SKILL.md) |
| 环境核查、初始化、迁移、密钥、镜像与交付 | [in-deployment](./.agents/skills/in-deployment/SKILL.md) |
| 起草、改写提交信息或按要求提交 | [conventional-commits](./.agents/skills/conventional-commits/SKILL.md) |

## 验证与报告

- 指引改动运行 `python3 tools/check_agent_docs.py`。Java 用 JDK 21 和仓库 Wrapper，按 [settings.gradle](./settings.gradle) 选受影响模块，例如 `./gradlew :ingot-framework:ingot-cache:test`。公共框架还要验证实际消费者，接口覆盖序列化、校验、异常和调用方。
- 变更任务可直接运行相关隔离测试，修复本次引入的问题并复验。IAM、登录、存储、交付按专项补验。环境核查优先只读 Check，初装、推送和密钥操作各按授权执行。
- 受阻时换用范围内可行的方法，继续不受影响的任务。核对差异，报告实测结果、未测原因和待验项。隔离测试、现场验收和发布分别取证，归档不解除性能或目标环境门禁。
