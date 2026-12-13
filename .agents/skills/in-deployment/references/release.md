# 构建、推送与交付

先核对[发布契约](../../../../specs/current/framework/release-delivery/SPEC.md)和[发版手册](../../../../deploy/release/README.md)。确认实际目标、服务范围、架构、输入与输出目录。

| 意图 | 入口示例 | 影响 |
| --- | --- | --- |
| 仅推送镜像 | `ingotPushTest` | 构建并推送所选服务，可用 Dev、Test、Prod |
| 离线标准包 | `ingotPackageTest` | 镜像 TAR、工具与清单 |
| 在线标准包 | `ingotPublishTest` | 推送并回读镜像摘要 |
| 客户交付包 | `ingotDeliverTest` | 核对交付模式与附加内容 |

标准包和交付包适用于 Test、Prod。Deliver 的 OFFLINE 生成离线包，ONLINE 会触发 Publish，REUSE 核验已有标准包的独立可信摘要和目标环境。仅要求本地打包时不得隐式推送。

交付任一前端时，按[目标前端构建](../../../../deploy/release/README.md#目标前端构建)核对独立的 `frontendTrust`、实际 dist 与代理模板。仅含组件时选择 OFFLINE 或 ONLINE，关闭受保护配置并核对目标已验基线。接入 GitLab 后，按 [CI 实机核验清单](../../../../deploy/release/ci/README.md#实机核验清单)核对实际 Runner 的权限、工具来源及受保护组装结果。

按[服务器交付手册](../../../../docs/guides/deployment/SERVER-DELIVERY.md)核验服务、架构、镜像身份、摘要、配置保护和接收方。区分制品生成、外部交接与实际部署。正式发布前检查性能及目标环境门禁，不从归档状态推断放行。
