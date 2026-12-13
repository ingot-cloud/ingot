# Ingot 后端工作流

先检查分支、工作区和任务范围。只做分析、解释或审查时保持只读。纯文档、技能和检查工具维护按实际影响验证。凡影响业务行为、数据模型、公共接口或部署兼容性，必须遵循 [SDD 工作流](./specs/README.md)。

## 规格与实施

1. 代码变更前读工作流，检索 [current](./specs/current/) 和 [active](./specs/changes/active/) 实际目录。先查相关 change 的 README、TASKS、阶段记录和已有批准范围，再核对代码及测试。索引只作导航。
2. 新需求在 Plan 模式对齐范围、设计、兼容与迁移、测试及验收标准后再创建 active change。仅生成规格时停在 `draft` 或 `review`。
3. 首次开工必须为 `approved`，TASKS 决策完整，验收条件明确，迁移或破坏性操作有回滚方案。开工转 `implementing`。续做按已批准范围和未完成任务推进，遵守已记录的暂停条件。
4. 同步维护任务和阶段状态。偏离设计时先更新 Spec 并重新确认。实现完成转 `validating`，按验收条件验证和修复，不提前改 current。
5. 验收后检查本次变更是否影响 AGENTS、技能、示例和操作手册。更新 current 后标记 `completed` 并按年份归档。未完成项先拆分，取消或被替代的变更记录原因后按 `cancelled` 归档，不删除。独立发布门禁继续生效。

## 按任务读技能

| 任务 | 必读入口 |
| --- | --- |
| Java 业务代码、公共契约与模块归属 | [in-framework](./.agents/skills/in-framework/SKILL.md) |
| IAM 资源、角色、对象范围、字段权限、租户隔离 | [in-iam](./.agents/skills/in-iam/SKILL.md) |
| h2、登录、会话账本、组织切换 | [in-security](./.agents/skills/in-security/SKILL.md) |
| 远端参考数据缓存接入或审查 | [layered-cache](./.agents/skills/layered-cache/SKILL.md) |
| 环境、数据库、密钥、镜像与交付 | [in-deployment](./.agents/skills/in-deployment/SKILL.md) · [操作手册](./docs/guides/deployment/ENV-INSTRUCTIONS.md) |
| 起草、创建或改写提交信息 | [conventional-commits](./.agents/skills/conventional-commits/SKILL.md) |

业务代码同时遵守通用和相关专项技能。已验收契约查 current，本次改动查批准的 change，技能说明具体写法。发现差异先对照适用域、代码和测试，不照抄旧示例。未明确要求提交时不创建 commit。

## 编码门禁

- 业务枚举按 `MemberStatus` 使用稳定字面量和 `EnumUtils`。业务字面量提取命名常量，封闭取值用枚举。Spring Bean 默认 final 字段和 `@RequiredArgsConstructor` 构造注入，保留限定与延迟语义，禁止新增字段或 Setter 注入。
- 类型、对外方法和对外字段同步写 [Javadoc](./docs/standards/Javadoc.md)。API 时间点按[时间契约](./docs/guides/TIME-CONTRACT.md)收带偏移 ISO，返回 UTC Z，无时区或旧格式拒绝，存储和判断用 UTC。
- OSS 对象入库只存 `bucket/objectName`，响应由 `@OssUrl` 签发。IAM 与 Member 新图片走一次性上传凭证。
- 读多写少的远端参考数据使用 `LayeredCacheBuilder`，禁止自建 L1/L2/降级链。租户授权按请求求值，禁止用旧授权降级放行。环境核查优先用只读 Check，初装、推送和密钥操作按各自授权范围执行。

## 验证与报告

- JDK 21，使用仓库 Wrapper，按 [settings.gradle](./settings.gradle) 选择受影响模块。例如 `./gradlew :ingot-framework:ingot-cache:test`。公共框架还要验证实际消费模块，接口覆盖序列化、校验、异常和调用方。
- IAM、登录、存储或交付变更同时执行专项技能中的相关验证。区分隔离测试、真实环境验收与发布，不能以模拟结果代替现场证据。
- 指引变更运行 `python3 tools/check_agent_docs.py`。完成前核对差异，报告已执行的检查、结果、未执行原因和待人工验收项。
