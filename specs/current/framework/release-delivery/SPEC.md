# 发布和部署契约

## 环境与构建

DEV、TEST、PROD 分别准备配置。NEW 用于独立新库，IMPORT 沿用已交接的实例和历史材料，已准备的环境按原记录复用。DEV 的 IDEA 运行配置对应 Auth、IAM、Member、Security、BFF 和 Gateway。重复准备时保留自建配置。入口和实际输入见[环境准备手册](../../../../services-env/README.md)。

DEV 读取 `services-env/env.gradle`。TEST、PROD 使用仓库外环境根下固定的 `test/env.gradle`、`prod/env.gradle`。根目录依次采用单次参数、`INGOT_ENV_ROOT`、`ingotLocal.environmentRoot`、默认的 `../ingot-env`，与输出目录相互独立。旧分环境路径和 `ingotRelease` 入口拒绝执行。环境文件的 `release` 分组集中管理架构、仓库和交付内容，单次参数可覆盖对应字段。只改发布选项无需重新 Setup。

TEST 与 PROD 可以构建全部六个服务，按 `delivery.services` 或 `-PingotServices` 选择范围。交付使用根任务，模块入口保留装配与推送。默认平台为 linux/amd64，服务专属设置优先于通用平台。标准包记录实际服务、版本、架构、来源及镜像身份。在线发布使用镜像仓库摘要，离线交付携带对应平台的镜像 TAR 和部署工具。入口与参数见[交付手册](../../../../deploy/release/README.md)。

## 环境初始化

`setup.sh init --env <环境>` 和 `ingotInitDev/Test/Prod` 先校验已生成的环境文件和配置快照，再处理 `initialize` 选择的目标。NEW 显式设置 `apply = true` 后可由 Setup 接续执行。IMPORT 必须另行调用 init。单库初始化不连接未选服务或 Nacos。

- 按服务合并公共与专属连接变量。空库使用与全量包相同的四份 [初装 SQL](../../../../databases/init/) 和对应增量。表集合和最终结构指纹一致则跳过，未知结构拒绝执行。环境 CLI 不登记交付历史。
- IAM 仅创建要求改密的平台账号，只有 DEV 可使用缺省口令。Auth 注册本环境的两端 BFF 客户端，Member 保留内置角色，Security 写入正式策略。
- 发布对应 Group 的已校验快照。创建缺失的业务 namespace 和 Data ID，相同内容跳过。环境 CLI 需要显式 overwrite 才可覆盖差异。签名清单与密钥引用属于公开配置，匹配的传输私钥只进入 BFF、IAM 和 Member 的运行环境。
- Auth 九张账本表全空时先初始化再提升。只有 PREPARE 控制行时续办提升，REQUIRED 跳过，其他未识别状态拒绝自动接管。账本维护与 Auth 使用相同的存储模式。

## 交付物

六服务全量标准包在准备公共材料时比对四库契约中每个 SQL 来源的 SHA-256，并核验配套迁移。初装种子变化也会触发检查。来源摘要不符时停止组装，按[数据库维护说明](../../../../databases/iam/README.md#新建库脚本001007)在隔离库重新生成并复核契约。

| 入口 | 交接契约 |
|---|---|
| Package | 生成离线标准包，同时提供独立核验用的 SHA-256 |
| Publish | 推送并回读固定镜像摘要，生成在线标准包 |
| Deliver | 默认按 OFFLINE 构建；ONLINE 依赖 Publish；REUSE 接收已有标准包的路径和独立可信摘要，沿用其服务、平台和版本 |

客户包记录客户、批次、原应用及清单摘要，可以选择平台或租户前端、同源代理、指定中间件和受保护配置。配置使用收件人公钥或独立口令进行 age 加密。解密后核对应用摘要、客户、批次、配置版本、实例标识和逐文件摘要。证书私钥和解密材料经独立渠道交接。CI 与本地共用 Gradle 入口，归档、SSH 部署及环境审批按[运维交接](../../../../deploy/release/ci/README.md)执行。

交付在首次镜像操作前显示配置来源、服务、平台、中间件和前端选择。未指定独立组件目录时，按实际平台集合导出所选组件，复核源版本、平台、TAR 和仓库清单摘要后可复用。构建记录保留本机标签身份，交付清单的 `imageId` 为镜像配置摘要。

服务列表留空数组或 `-PingotServices=none` 表示只带组件。OFFLINE 和 ONLINE 要求至少一个中间件或前端，不携带服务镜像和环境材料。REUSE 省略服务范围时继承原包，显式空范围会被拒绝。CI 交接面向含服务的包。

选择任一前端须提供同源代理模板和独立核验的 `frontendTrust`。按[目标前端构建](../../../../deploy/release/README.md#目标前端构建)把目标环境、最低世代及一至两把根公钥写入构建输入。逐端检查实际产物，记录公开指纹和最低世代。含受保护配置时，同时核对环境快照的根集合和已签名清单世代。

### 受保护配置的构建和兼容性

CI 客户配置使用绝对路径 `envRoot`，受保护组装显式开启 `includeEnvironment`，登记并复核实际加密工具的 SHA-256。准备机或 CI 用 `ingot-age` 加密，目标机使用标准包内对应架构的工具解密。支持 X25519 收件人和独立口令两种模式，保持 age v1 文件格式及原凭据兼容。构建时从 [Go 模块](../../../../deploy/release/tool/age/go.mod)和校验文件解析依赖，最低 Go 1.26.0。部署工具的[构建镜像](../../../../deploy/release/tool/Dockerfile)按多平台摘要固定 Go 1.27.5，目标机不依赖 Go。

工具更新时同时核对准备机可执行文件和 linux/amd64、linux/arm64 镜像中实际使用的版本。REUSE 继承原包的工具，更新解密程序需要以新构建编号重新生成标准包。参见[构建步骤及凭据格式](../../../../deploy/release/README.md#受保护的客户配置)。

## Linux Swarm 直接部署

六服务使用固定堆栈 `ingot`。独立部署包和标准包同时携带`ingot-overlay.sh`、`swarm-deploy.sh`、`runtime_env.py`、`swarm_deploy.py` 和 `swarm_capacity.py`。`swarm-deploy.sh` 按所选编排定位运行材料，用同一份私有临时快照渲染和提交，避免在日志中展开配置。节点初始化须显式指定地址，Worker 令牌只从隐藏输入或受保护的标准输入读取。

- `ingot-overlay.sh` 和 `deploy` 可创建缺失的加密业务网。`check` 只读。按名称和 ID 核实唯一的 `ingot-overlay` 为已加密的外部 Swarm overlay。歧义、明文或核验失败时停止并保留原网。维护前检查堆栈中各服务实际绑定的网络和端口。
- 仅 Gateway 可经加密 ingress 发布 `7980/tcp`，须核实路由网格标记、Manager 本地端点和成员数量。采用内网反代时，`check` 和 `deploy` 均指定 `--internal-gateway`，Gateway 仅在加密业务网内提供服务。TLS 反代、节点防火墙及外部依赖链路由站点负责。
- `check`、`deploy`、`update` 和 `scale` 先按 Ready、Active 的 Linux Worker 逐节点试排 CPU 与内存预留，扣除其他负载并避免重复计算已有目标副本。容量不足或约束无法判断时停止。预检仅反映检查时的可调度资源。
- 更新和回滚采用 `parallelism: 1`、`order: stop-first`，按服务和任务槽位隔离 spool。`update` 按在役规格逐服务重启，等待上一服务更新完成且副本齐全。镜像和环境变更使用 `deploy`。提交后检查收敛，暂停、回滚或超时时停止后续操作。

| 资源模板 | 每服务副本数 | 六服务 CPU 预留 | 六服务内存预留 |
|---|---:|---:|---:|
| `4c8g` | 1 | 3 核 | 6 GiB |
| `8c16g` | 1 | 5.25 核 | 9.5 GiB |
| `16c32g` | 2 | 10.5 核 | 19 GiB |

Setup 依据 `compose.resourceProfile` 选择模板，默认 `4c8g`，生产双副本须明确选择 `16c32g`。允许按服务覆盖预留，既有编排输入保留原值。双副本可能位于同一节点。迁移和回退须保留历史卷、消费位点与账本状态，禁止降级至明文网络。操作见[直接部署手册](../../../../deploy/services/README.md#linux-swarm-部署)。

[隔离集群验证](../../../changes/archive/2026/20261214-framework-swarm-deployment/VALIDATION.md)使用轻量 HTTP 镜像。真实 Java 服务、入口连通、负载、节点故障和卷恢复按[目标环境清单](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#swarm-deployment)单独验收。

## 目标机生命周期

1. 使用独立取得的摘要接收归档，检查文件清单、镜像身份、平台、目标实例和私有文件权限。每个实例有自己的安装根、网络、数据与可追溯的发布记录。
2. 初装使用全量包。DB、Nacos 和中间件分别生成计划。全新实例可通过 `install --bootstrap` 一次确认缺失的随包组件、逐库初装及其增量、缺失的 Nacos 配置和空账本。先等组件就绪，再预检数据库和配置。复读迁移历史、配置与本次计划回执后才能续办。存量变更须按计划另行授权。组织切换仍单独授权。
3. 升级保留数据和历史密钥。仅组件交付须有已验证的实例基线，沿用服务记录与配置，拒绝配置与解密参数。中间件发生变化后仍需按维护计划审批。单服务更新核验服务间凭据、共享配置、迁移和未选服务身份。健康或外部维护失败时保留计划及现场，恢复条件后从安装根续办。
4. 历史回退可选择整套或单一服务。先预览来源、范围、目标与在用组合，再对具体计划授权。REQUIRED 账本保留原实例、历史密钥和撤销状态，并先协调 stop-switch。
5. 六服务健康及本次要求的业务检查通过后，由部署入口更新 current。回退也生成独立的已验收记录。保留、显式清理和灾备操作见[目标机手册](../../../../deploy/release/TARGET.md)。

## 验收边界

已验证 arm64 准备机上的 amd64 离线交付、隔离仓库在线交付、受保护组装和 MySQL 单组件升级。见[交付复查](../../../changes/archive/2026/20261208-framework-delivery-workflow/VALIDATION.md)。实际 GitLab Runner 尚未核验。接入后，各环境首次通过 Runner 进行受保护发布前，须完成 [CI 手册中的实机核验](../../../../deploy/release/ci/README.md#实机核验清单)。

环境初始化已使用本机隔离 Linux arm64 TEST 完成冷启动、单服务升级和整套回退，详见[实例验收记录](../../../changes/archive/2026/20261208-framework-environment-initialization/VALIDATION.md)。

原发布流程以 macOS DEV、已有的本机隔离证据及保留主机网络和缓存的独立 Linux amd64 测试服务器为验收依据。GitLab 与 Registry 相关待验项、要求干净 VM 或专用空机的场景、独立 arm64 目标机和原生 Windows 按用户确认免验。各阶段的测试条件及实测结果见[最终验收矩阵](../../../changes/archive/2026/20261205-framework-release-delivery/phases/P6.md)。

## 受管站点的密钥策略

受管站点在业务包外独立核验签名检查点、受信镜像摘要及各用途能力。Compose 和 Swarm 使用经核对的只读目录覆盖文件。回退、扩容和重新接流均需当前投递件及业务回执。见[密钥生命周期](../../security/secrets-lifecycle/SPEC.md)。
