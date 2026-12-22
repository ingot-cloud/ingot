---
name: in-deployment
description: 核查或变更 Ingot 站点环境、数据库与 Nacos，管理密钥、构建镜像或交付制品。普通 Java 测试无需准备站点。
---

# 环境与交付

按目标环境、实例和已授权的操作选择入口。用[插件任务表](../../../ingot-plugin/README.md)核实命令及连带操作，首次启动或离线安装查[端到端手册](../../../docs/guides/deployment/ENV-INSTRUCTIONS.md)。

| 用户意图 | 参考与边界 |
| --- | --- |
| 文件中心与独立传输入口 | 先读[部署与回退](../../../deploy/services/FILE-CENTER.md)，核对[文件池](../../../deploy/services/README.md#fc1-接收端隔离和布局清单)、[配置开关](../../../nacos/README.md)及[交付顺序](../../../specs/current/framework/file-center/SPEC.md)。正式发布需另验。 |
| 复查配置、准备材料或初始化 Nacos | [环境](references/environment.md)。只读用 Check，缺件不自动转 Setup 或 Init。 |
| 空库、账本初始化、存量迁移或重建 | [数据库](references/database.md)。区分空库与存量库，重建须明确授权清空目标库。 |
| 健康报告、盘点、轮换、吊销或恢复 | [密钥](references/secrets.md)。终端只读报告显式加 `--report`。 |
| 镜像构建、推送、打包、交付或部署 | [发布](references/release.md)。本地打包不得触发推送。 |

真实数据变更、覆盖、外发或站点操作前核实授权与显式配置。实例冲突、校验失败或缺少批准时暂停受影响的操作，保留脱敏证据和可恢复状态。结果未知先查原操作状态，避免重复写入。
