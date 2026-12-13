# 任务

按顺序实施。前一项的配置形态定下来，后一项才开始。

| 状态 | 任务 | 验收 |
|---|---|---|
| 完成 | T1 环境根目录 | `EnvironmentDirectories` 按 D2 解析；缺省 `../ingot-env`；根目录在仓库内或与发布输出重叠时停止；旧的目录指定方式停止并提示新写法。单元测试覆盖缺省、三种指定方式和拒绝情形。 **结果**：已实现。CLI 单元测试覆盖缺省、三种指定方式、仓库内和与发布输出重叠的拒绝、旧写法提示。`SetupSmoke.java` 用真实脚本和 Gradle 任务在两个环境根目录下跑通 NEW 和 IMPORT。 |
| 完成 | T2 `release` 分组 | `env.gradle` 接受 `release` 及其 `platforms`、`delivery` 子分组，DEV 拒绝 `delivery`；发布插件和镜像会话从该环境文件读取，`-P` 优先；环境文件不存在时按缺省值执行；修改 `release` 后 Check 仍通过。`local.gradle` 只接受 `ingotLocal`。模板 `env.gradle.example`、`local.gradle.example` 同步。 **结果**：已实现。`verify-images.py` 覆盖环境文件驱动、`-P` 覆盖、缺省值、未知字段、旧 `ingotRelease` 和 `-PingotEnvDir` 的提示。`SetupSmoke.java` 确认修改 `release` 后 Check 仍通过。两份模板已同步。 |
| 完成 | T3 中间件导出 | 组件源文件提交到 `deploy/middleware/<组件>/`，版本只在 `components.json`；`ingotExportMiddlewareTest/Prod` 按 `release.platform` 导出到发布输出；已导出则跳过；交付任务按 D9 依赖它；删除 `package-components.sh` 和仓库内生成的 `components/`。在 arm64 准备机上导出 amd64 组件并通过 TAR 核验。 **结果**：已实现。在 arm64 Mac 上向真实仓库导出 MySQL、Redis、MinIO、Nacos 的 amd64 镜像并通过 TAR 核验；第二次执行全部跳过；本机原有的 arm64 同名标签保持不变。目录内上游镜像只核对身份和结构，不做层内秘密扫描，原因见设计的实施记录。复查已验证 Redis 离线、在线与缓存复用。 |
| 完成 | T4 空服务范围 | 打包端接受 `services = []` 和 `-PingotServices=none`，范围名 `components`，至少含一项中间件或前端；目标机 `upgrade` 接受该范围并保持服务行不变，`install` 拒绝。打包端和 `instance.py` 各有单元测试。 **结果**：已实现。打包端由 `verify-mixed.py` 覆盖只含中间件的包和各拒绝情形；目标端 `test_components_scope.py` 7 项通过。真实仓库下生成过一个只含 Redis 的包并通过包内 `verify.py`。复查已用仅 MySQL 的包完成 Linux 目标机 `upgrade`。 |
| 完成 | T5 任务精简 | `ingot` 分组在根工程为 11 个、每个服务模块为 4 个；其余任务按 D10 取消分组或删除；CI 使用的 `ingotPublishTest`、`ingotDeliverTest` 可用；交付预检打印配置来源和本次内容。用 `gradlew tasks --group ingot` 的输出核对。 **结果**：已实现。`gradlew tasks --group ingot` 核对：根工程 11 个；Gateway 模块 4 个。IAM、Member、Security 模块另有代码生成插件的 `mybatisPlusGenerator`，显示 5 个，本变更未调整。CI 使用的 `ingotPackage*`、`ingotPublish*`、`ingotDeliver*` 及其 `-P` 参数保持可用，`test_ci_delivery.py` 通过。已补跑隔离 CI 作业，远端发布核验另列。 |
| 完成 | T6 文档 | 按设计的文档表完成。新手册、快速上手、配置参考和任务说明互相链接；过时文档已归档。全仓库不再出现旧的任务名和旧配置写法（归档目录除外）。 **结果**：已完成。新增服务器交付手册；改写任务说明、配置参考、两份模板、发版手册、根 README 中英文、环境插件 README、操作手册和六服务部署指南；三篇历史文档加了指向和现行任务说明。已改文档的相对链接和锚点经脚本检查无断链。旧写法只剩迁移说明和拒绝提示。历史文档未搬入归档目录，保留原位并注明以现行插件为准。 |
| 完成 | T7 离线交付演练 | 2026-12-13 使用用户指定的本机隔离 Linux arm64 实例。全新 TEST 安装六服务、四中间件和双端前端，完成仅 IAM 升级及双端业务复验。其他九个容器身份及启动时间不变。见[实例验收与限制](../20261208-framework-environment-initialization/VALIDATION.md)。 |

补充结果见[最终验证记录](./VALIDATION.md)。T7 同时作为 [环境初始化](../20261208-framework-environment-initialization/README.md) 中服务器路径的验收依据。

## 2026-12-12 传输加密 h2 交接

- [x] T7 交付前按目标环境准备平台和租户前端。将经独立核对的 P-256 清单根公钥和最低世代写入构建输入，校验两个实际产物都仅含该环境允许的根。禁止将仓库多环境示例根集直接交付，禁止打入签名私钥或运行私钥。
- [x] 留存制品标识、公开根指纹、最低世代、目标清单世代和活动 `kid`。全新站点存储下验证本环境清单通过、其他环境或低世代清单被拒。安装、单服务升级与成套回退都要核对兼容性，不能为回退降低最低世代或恢复已吊销材料。

前端契约见 `20261211-packages-transport-crypto-h2`，签名与套件契约见 `20261211-security-transport-crypto-h2`。目标制品选择、自动检查和离线交付演练由这里承接。

## 2026-12-12 交付工具升级交接

- [x] T7 准备受保护配置时，按[交付手册](../../../../../deploy/release/README.md#受保护的客户配置)核对准备机和 CI 实际使用的 `ingot-age`。已核对本地准备机可执行文件和新构建标准包中的 linux/arm64 工具。REUSE 复用该标准包，版本、构建编号和摘要见实例验收记录。2026-12-13 隔离 CI 脚本及目标工具已核对。远端 Runner 按用户决定拆为独立的[发布前待验项](../../../active/20261213-framework-delivery-runner-verification/TASKS.md)。
- [x] 在离线目标机用接收方原有凭据解密配置并验证摘要，确认安装和单服务升级均可继续。只记录版本、摘要和结果，不归档凭据或明文。

## 2026-12-13 验收复查

用户要求完成剩余工作并清理测试资源，确认以隔离环境执行实际 CI 脚本，远端 Runner 核验单列为发布前待验项。下列复查结论优先于首轮结果。

- [x] 修复 Runner 环境根、PROD 默认平台与预检顺序，验证配置覆盖和失败路径。
- [x] 在交付插件对实际两端前端执行 h2 目标检查，覆盖错根、混入示例、最低世代及误带私钥。
- [x] 在 arm64 上制作 amd64 服务和中间件交付物，复核缓存复用，在隔离仓库验证 ONLINE。
- [x] 在隔离 Linux 实例进行仅 MySQL 的 upgrade，核对服务容器身份、启动时间及数据保留。
- [x] 运行受保护配置 CI 组装和交接，记录实际工具摘要，拆分远端发布核验。
- [x] 检查文档、任务分组和依赖，清理临时资源，按最终实现同步基线与归档。
