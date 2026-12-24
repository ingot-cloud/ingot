# 构建、推送与交付

先核对[发布契约](../../../../specs/current/framework/release-delivery/SPEC.md)和[发版手册](../../../../deploy/release/README.md)。确认实际目标、服务范围、架构、输入与输出目录。

| 意图 | 入口示例 | 影响 |
| --- | --- | --- |
| 仅推送镜像 | `ingotPushTest` | 构建并推送所选服务，可用 Dev、Test、Prod |
| 离线标准包 | `ingotPackageTest` | 镜像 TAR、工具与清单 |
| 在线标准包 | `ingotPublishTest` | 推送并回读镜像摘要 |
| 客户交付包 | `ingotDeliverTest` | 核对交付模式与附加内容 |

标准包和交付包适用于 Test、Prod。Deliver 的 OFFLINE 生成离线包，ONLINE 会触发 Publish，REUSE 核验已有标准包的独立可信摘要和目标环境。仅要求本地打包时不得隐式推送。

首次或切换模式时省略服务选择并核对[审计服务范围](../../../../deploy/release/README.md#审计服务范围)。CENTRAL 全量为八服务六库，显式只选七项仍是局部包。LOCAL 和 OFF 全量为七服务五库。文件隔离入口按[全量包样例](../../../../deploy/services/FILE-CENTER.md#核对拓扑并接入两站)核对审计镜像、连接池、业务侧部署与实际运行模式。

启用 `includeEnvironment` 时，核对 age 接收权限、所选服务对应的 `environmentMaterial.fieldKeys`、部署工具 `versions.fieldKeys = 1` 和实际只读挂载。已接管的实例升级、回退须保留字段密钥历史和固定索引。[独立部署](../../../../deploy/services/README.md#加密交付)沿用已验包目录，检查两个独立脚本、工具容器和 Manager 的 Secret 归属，禁止向 Worker 分发身份文件。Swarm 失联演练要核对节点就绪、期望运行任务和每个替补副本的业务回读，堆栈汇总可能包含旧任务。详见[字段密钥手册](../../../../docs/guides/deployment/FIELD-CRYPTO.md#test-和-prod-加密交付)。

交付任一前端时，按[目标前端构建](../../../../deploy/release/README.md#目标前端构建)核对独立的 `frontendTrust`、实际 dist 与代理模板。仅含组件时选择 OFFLINE 或 ONLINE，关闭受保护配置并核对目标已验基线。接入 GitLab 后，按 [CI 实机核验清单](../../../../deploy/release/ci/README.md#实机核验清单)核对实际 Runner 的权限、工具来源及受保护组装结果。

按[服务器交付手册](../../../../docs/guides/deployment/SERVER-DELIVERY.md)核验服务、架构、镜像身份、摘要、配置保护和接收方。区分制品生成、外部交接与实际部署。正式发布前检查性能及目标环境门禁，不从归档状态推断放行。
