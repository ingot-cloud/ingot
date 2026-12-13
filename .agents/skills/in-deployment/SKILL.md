---
name: in-deployment
description: 在 Ingot 中准备或核查 DEV、TEST、PROD 环境，处理数据库与 Nacos 初始化、密钥管理、镜像发布和离线交付时使用。普通 Java 编译测试无需准备站点。
---

# 环境与交付

先明确目标环境、实例、需求是检查还是变更，以及允许影响的范围。只读请求不生成材料、不接续初装、不推送。命令入口按[插件任务表](../../../ingot-plugin/README.md)和[端到端手册](../../../docs/guides/deployment/ENV-INSTRUCTIONS.md)核对。

| 任务 | 必读参考 |
| --- | --- |
| 配置检查、接入已有环境、生成材料、初始化 Nacos | [环境](references/environment.md) |
| 初始化数据库或账本、存量迁移、重建 | [数据库](references/database.md) |
| 密钥报告、盘点、轮换、吊销、恢复 | [密钥](references/secrets.md) |
| 构建镜像、推送、打包、交付与部署 | [发布](references/release.md) |

跨场景同时核对相关参考。操作前核对既有授权、目标和显式配置，涉及真实数据变更、覆盖、外发或站点操作时不得扩大用户授权范围。遇到实例冲突、校验失败或缺少必要批准时停止受影响的操作，保留脱敏证据和可恢复状态。
