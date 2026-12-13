# 环境初始化：数据库、Nacos 与账本

> 状态：completed

## 元数据

- Change ID：`20261208-framework-environment-initialization`
- 领域：framework
- 负责人：环境与交付
- 创建日期：2026-12-08
- 目标发布日期：TBD

2026-12-08 用户确认整体方案：DEV 使用 Java 执行器；全新服务器实例用一次确认代替三份审批；中间件首批为 MySQL、Redis、MinIO、Nacos，XXL-JOB 后置。状态从确认直接进入 implementing。

## 目标

研发人员在填好连接信息后，可以按所选库、所选环境初始化数据库和 Nacos，并在空账本上完成启用。离线交付包对全新实例可以用一次确认连续完成中间件、四库、Nacos 和账本，而不改掉已有实例的逐步审批。

## 范围

包含：

- 打包与 DEV 共用的 `databases/init` 四份空库 SQL。
- `setup.sh init`、`ingotInitDev/Test/Prod`，以及 NEW 模式显式 `apply` 后由 Setup 接着执行。
- 按库选择、空库初装、结构一致跳过、其他情况拒绝且不删库。
- 发布所选环境已生成的 Nacos 快照；缺失则创建 namespace 和 Data ID，不一致默认拒绝。
- DEV 空账本执行 `initialize` 与 `promote`。平台口令仅 DEV 可缺省为 `11111111`，不创建租户账号。
- 服务器 `ledger apply`，以及全新实例 `--bootstrap` 一次确认。
- MySQL、Redis、MinIO、Nacos 组件包的编排、首次启动材料和打包脚本。

不包含：

- 把业务表放进 MySQL 官方首次启动目录。
- 自动删除或重建已有库、覆盖已有 Nacos 差异、收编已有账本。
- XXL-JOB 组件、Nacos 配置历史库 `databases/archive/exports/ingot_nacos_config.sql`、组织切换 `allow-switch`。
- 修改 `specs/current/`。当前 Nacos 治理变更仍独立验收。

## 工件

- [需求](./REQUIREMENTS.md)
- [设计](./DESIGN.md)
- [任务](./TASKS.md)
- [实例验收](./VALIDATION.md)

## 完成记录

- 完成日期：2026-12-13
- 关联提交或 PR：实现提交 `af34f7e7`。
- 更新的 current capability：[构建、交付与 Docker 部署](../../../../current/framework/release-delivery/SPEC.md)。
- 与原设计的差异：交付工作流已接替 D9 的导出脚本和旧目录参数。服务器先启动缺失的随包组件，再预检四库与 Nacos。仅本次全新安装的随包 MySQL 和 Nacos 可用独立交接的管理员凭据执行首次设置。复验记录详见[实例验收](./VALIDATION.md)。
