# 环境与交付入口精简

> 状态：implementing

## 元数据

- Change ID：`20261208-framework-delivery-workflow`
- 领域：framework
- 负责人：环境与交付
- 创建日期：2026-12-08
- 目标发布日期：TBD

2026-12-08 用户确认方向：每个环境一个 `env.gradle`；TEST、PROD 默认放在仓库同级目录，根目录可改，其中的 `test`、`prod` 子目录名固定；DEV 保持原位；Build、Save 移出常用任务；中间件导出并入交付并按需执行；支持只交付中间件；中间件仓库地址保持现状。同日用户确认四份工件并要求开始实施，状态经 approved 进入 implementing。

## 目标

新开发者按一份手册，改一个文件，双击一个任务，就能完成本地环境准备或一次服务器交付。命令行和 IDEA 双击读取同一份配置。常用任务只保留环境准备、初始化、推送和交付。

## 范围

包含：

- 把 `local.gradle` 中按环境保存的打包和交付选项移入各环境的 `env.gradle`。
- TEST、PROD 环境目录改为"环境根目录 + 固定子目录"，根目录有默认值。
- 交付内容（服务、中间件、前端）在 `env.gradle` 中选择，支持只交付中间件或前端。
- 中间件组件导出由发布插件完成，跟随目标平台，已导出则跳过。
- `ingot` 任务分组只保留常用任务，删除带服务名的发布任务。
- 快速上手、端到端交付手册、任务依赖说明和配置参考，并归档过时文档。

不包含：

- 中间件镜像仓库地址和登录方式的配置化。登录继续由 Docker 管理。
- 自动识别变化的服务。
- 服务器端 `middleware apply`、`db apply`、`nacos apply` 的计划和审批规则。
- XXL-JOB 组件。
- 修改 `specs/current/`。

## 关联

- 依赖 [环境初始化](../../archive/2026/20261208-framework-environment-initialization/README.md)。其中的 `deploy/middleware/package-components.sh` 由本变更的插件任务取代，离线交付路径按本变更的手册一并验收。
- 调整 [构建、交付与 Docker 部署](../../archive/2026/20261205-framework-release-delivery/README.md) 的决策 D01-3：TEST、PROD 不再分别指定目录。

## 工件

- [需求](./REQUIREMENTS.md)
- [设计](./DESIGN.md)
- [任务](./TASKS.md)

## 完成记录

- 完成日期：
- 关联提交或 PR：
- 更新的 current capability：
- 与原设计的差异：
  - 需求写每个服务模块 4 个任务。IAM、Member、Security 模块原有代码生成插件的 `mybatisPlusGenerator`，仍在 `ingot` 分组，这三个模块显示 5 个。
  - 目录内的上游中间件镜像不做层内秘密扫描，只核对镜像 ID、平台、层摘要和归档结构。其他来源的镜像和本仓库构建的镜像照旧扫描。
  - CI 流水线只构建含服务的包，目标机的 CI 审批记录不接受 `components` 范围。只含中间件或前端的包由准备机生成后人工带入。
  - 历史文档没有搬入归档目录，在原位加了指向现行文档的说明。
- 取消原因：
