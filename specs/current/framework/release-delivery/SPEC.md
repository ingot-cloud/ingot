# 发布和部署契约

## 环境与构建

DEV、TEST、PROD 分别准备配置。NEW 用于独立新库，IMPORT 沿用已交接的实例和历史材料，已准备的环境按原记录复用。DEV 的 IDEA 运行配置对应 Auth、IAM、Member、Security、BFF、Gateway 和 File。重复准备时保留自建配置。入口和实际输入见[环境准备手册](../../../../services-env/README.md)。

DEV 读取 `services-env/env.gradle`。TEST、PROD 使用仓库外环境根下固定的 `test/env.gradle`、`prod/env.gradle`。根目录依次采用单次参数、`INGOT_ENV_ROOT`、`ingotLocal.environmentRoot`、默认的 `../ingot-env`，与输出目录相互独立。旧分环境路径和 `ingotRelease` 入口拒绝执行。环境文件的 `release` 分组集中管理架构、仓库和交付内容，单次参数可覆盖对应字段。只改发布选项无需重新 Setup。

TEST 与 PROD 可以构建全部七个服务，按 `delivery.services` 或 `-PingotServices` 选择范围。交付使用根任务，模块入口保留装配与推送。默认平台为 linux/amd64，服务专属设置优先于通用平台。标准包记录实际服务、版本、架构、来源及镜像身份。在线发布使用镜像仓库摘要，离线交付携带对应平台的镜像 TAR 和部署工具。入口与参数见[交付手册](../../../../deploy/release/README.md)。

## 环境初始化

`setup.sh init --env <环境>` 和 `ingotInitDev/Test/Prod` 先校验已生成的环境文件和配置快照，再处理 `initialize` 选择的目标。NEW 显式设置 `apply = true` 后可由 Setup 接续执行。IMPORT 必须另行调用 init。单库初始化不连接未选服务或 Nacos。

- 按服务合并公共与专属连接变量。空库使用与全量包相同的五份 [初装 SQL](../../../../databases/init/) 和对应增量。表集合和最终结构指纹一致则跳过，未知结构拒绝执行。环境 CLI 不登记交付历史。
- IAM 仅创建要求改密的平台账号，只有 DEV 可使用缺省口令。Auth 注册本环境的两端 BFF 客户端，Member 保留内置角色，Security 写入正式策略。File 初始化独立文件库，文件通道另按[部署手册](../../../../deploy/services/FILE-CENTER.md)接入。
- 发布对应 Group 的已校验快照。创建缺失的业务 namespace 和 Data ID，相同内容跳过。环境 CLI 需要显式 overwrite 才可覆盖差异。签名清单与密钥引用属于公开配置，匹配的传输私钥只进入 BFF、IAM 和 Member 的运行环境。
- Auth 九张账本表全空时先初始化再提升。只有 PREPARE 控制行时续办提升，REQUIRED 跳过，其他未识别状态拒绝自动接管。账本维护与 Auth 使用相同的存储模式。

### 初装存储校验

安装工具把 Auth 的实例标识同时写入 IAM 的确认配置。初始化、检查及部署预检均复核密码存储模式和双端确认配置。启动确认需要真实且一致的实例标识，Auth 发送依赖投递证明和已启用的 IAM 接收端。关闭确认的存量配置保留兼容路径。安装工具不替换已有实例的身份或清理历史数据。

三组新装模板使用 [IAM 账号状态](../../security/credential-security/SPEC.md)和[持久会话账本](../../security/session-ledger/SPEC.md)。现场升级先核验迁移、实例、旧消费者及回退包，仅支持 TARGET 与关闭新投影。预检拒绝旧模式和越界的 IAM 检索并发，历史数据清理需独立授权。签发端和恢复材料单独按[密钥生命周期](../../security/secrets-lifecycle/SPEC.md)交接。

## 交付物

七服务全量标准包在准备公共材料时比对五库契约中每个 SQL 来源的 SHA-256，并核验配套迁移。初装种子变化也会触发检查。来源摘要不符时停止组装，按[数据库维护说明](../../../../databases/iam/README.md#新建库脚本001007)在隔离库重新生成并复核契约。

| 入口 | 交接契约 |
|---|---|
| Package | 生成离线标准包，同时提供独立核验用的 SHA-256 |
| Publish | 推送并回读固定镜像摘要，生成在线标准包 |
| Deliver | 默认按 OFFLINE 构建；ONLINE 依赖 Publish；REUSE 接收已有标准包的路径和独立可信摘要，沿用其服务、平台和版本 |

客户包记录客户、批次、原应用及清单摘要，可以选择平台或租户前端、同源代理、指定中间件和受保护配置。配置使用收件人公钥或独立口令进行 age 加密。解密后核对应用摘要、客户、批次、配置版本、实例标识和逐文件摘要。证书私钥和解密材料经独立渠道交接。CI 与本地共用 Gradle 入口，归档、SSH 部署及环境审批按[运维交接](../../../../deploy/release/ci/README.md)执行。

交付在首次镜像操作前显示配置来源、服务、平台、中间件和前端选择。未指定独立组件目录时，按实际平台集合导出所选组件，复核源版本、平台、TAR 和仓库清单摘要后可复用。构建记录保留本机标签身份，交付清单的 `imageId` 为镜像配置摘要。

服务列表留空数组或 `-PingotServices=none` 表示只带组件。OFFLINE 和 ONLINE 要求至少一个中间件或前端，不携带服务镜像和环境材料。REUSE 省略服务范围时继承原包，显式空范围会被拒绝。CI 交接面向含服务的包。

选择任一前端须提供独立核验的 `frontendTrust`。按[目标前端构建](../../../../deploy/release/README.md#目标前端构建)把目标环境、最低世代及一至两把根公钥写入构建输入。逐端检查实际产物，记录公开指纹和最低世代。含受保护配置时，同时核对环境快照的根集合和已签名清单世代。

### 前端容器与 HTTPS 入口

平台与租户可从 ingot-admin 独立交付。需要联合交付时，选择下列一种输入。

- 原有静态目录搭配 `proxyDir` 和分端版本。
- `webBundle` 搭配独立核准的 `webSha256`。第 3 版 `web.json` 登记所选应用、代理模板、站点工具和镜像。OFFLINE 接收 pack，ONLINE 接收 push。组装时核对环境、架构、h2、文件摘要、镜像索引和镜像身份，在线包保留仓库摘要并移除镜像 TAR。

启用 FC1 时使用同版 Web 包。文件准入脚本与规则、私有代理模板、离线生成器及其依赖受 nginx 目录摘要约束。旧版普通同源模板不启用文件通道。

Gradle 将核验后的前端包放入 `frontend/`，在 `components.proxy.web` 记录清单和入口脚本摘要。站点核验后单独运行 `frontend/deploy.sh`。证书与入口状态由前端部署工具管理，后端交付不会自动执行前端脚本或发布入口注册。

两个 HTTPS 地址须与 [Gateway 和 BFF 注册](../../security/same-origin-login/SPEC.md#入口与职责)一致。切换或回退地址时同步恢复对应的注册与代理配置。受管部署创建或升级 Gateway 时识别本次或沿用的容器入口，移除直连端口和自动代理环境变量。直接部署可用 `--internal-gateway`，同时移除 Swarm 的 Traefik 路由标签。仅更新前端时须另行核对现有 Gateway 的暴露范围。

原容器交付验收覆盖当时的六服务联调和离线组装。工具容器化后的独立部署复验使用模拟 Gateway。详见[阶段记录](../../../changes/archive/2026/20261215-framework-web-delivery/TASKS.md)与[现场待验项](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#web-delivery)。

### 受保护配置的构建和兼容性

CI 客户配置使用绝对路径 `envRoot`，受保护组装显式开启 `includeEnvironment`，登记并复核实际加密工具的 SHA-256。准备机或 CI 用 `ingot-age` 加密，目标机使用标准包内对应架构的工具解密。支持 X25519 收件人和独立口令两种模式，保持 age v1 文件格式及原凭据兼容。构建时从 [Go 模块](../../../../deploy/release/tool/age/go.mod)和校验文件解析依赖，最低 Go 1.26.0。部署工具的[构建镜像](../../../../deploy/release/tool/Dockerfile)按多平台摘要固定 Go 1.27.5，目标机不依赖 Go。

工具更新时同时核对准备机可执行文件和 linux/amd64、linux/arm64 镜像中实际使用的版本。REUSE 继承原包的工具，更新解密程序需要以新构建编号重新生成标准包。参见[构建步骤及凭据格式](../../../../deploy/release/README.md#受保护的客户配置)。

### 镜像身份校验

服务与工具通过 `localId` 固定构建机上的标签身份。交付的 `imageId` 始终为实际配置字节的 SHA-256。经典存储直接核对本机 ID。containerd 返回清单或索引 ID 时，导出校验从 OCI 根核对内容摘要，在索引中选择唯一匹配平台，再核对配置、层和适用的业务 JAR。已有配置摘要注解必须匹配。无注解时通过导出完成核验，仓库和 REUSE 继续核对配置摘要。见[准备机说明](../../../../deploy/release/README.md#docker-desktop-上的镜像摘要)。

### 字段密钥交付

受保护交付仅在选择 IAM 时封装 `field-keys/iam.json`，选择 Member 时封装 `field-keys/member.json`。两份文件均通过 age 加密交付。私有清单绑定文件摘要和配置版本，公开的 `environmentMaterial.fieldKeys` 只列服务名。工具须声明 `versions.fieldKeys = 1`。普通包首次部署时通过外置目录提供原件。Nacos 和镜像中不得写入密钥，服务运行变量只引用文件路径和实例作用域。

- 单机和独立 Compose 按服务保留私有版本，分别只读挂载到 `/run/ingot/field-keys.json`。单机账本和宿主共用运行文件解析规则，带引号的连接凭据按字面量解读。
- 独立 Compose 与 Swarm 接受验包目录及独立解密凭据。Swarm 由 Manager 创建按服务和内容摘要区分的 Secret，调度时向任务提供本服务文件。独立入口不接管数据库和 Nacos 初始化。
- 升级前核实实例、服务归属、历史可读性与稳定索引。单服务交付不得覆盖其他服务的材料。回滚应用镜像时保留当前密钥环，旧应用必须能读取已写数据。见[字段密钥运维](../../security/secrets-lifecycle/SPEC.md#业务字段密钥)和[独立部署](../../../../deploy/services/README.md#加密交付)。

## Linux Swarm 直接部署

七服务使用固定堆栈 `ingot`。独立部署包和标准包同时携带`ingot-overlay.sh`、`swarm-deploy.sh`、`runtime_env.py`、`swarm_deploy.py` 和 `swarm_capacity.py`。`swarm-deploy.sh` 按所选编排定位运行材料，用同一份私有临时快照渲染和提交，避免在日志中展开配置。节点初始化须显式指定地址，Worker 令牌只从隐藏输入或受保护的标准输入读取。

- `ingot-overlay.sh` 和 `deploy` 可创建缺失的加密业务网。`check` 只读。按名称和 ID 核实唯一的 `ingot-overlay` 为已加密的外部 Swarm overlay。歧义、明文或核验失败时停止并保留原网。维护前检查堆栈中各服务实际绑定的网络和端口。
- 仅 Gateway 可经加密 ingress 发布 `7980/tcp`，须核实路由网格标记、Manager 本地端点和成员数量。采用内网反代时，`check` 和 `deploy` 均指定 `--internal-gateway`，Gateway 仅在加密业务网内提供服务。TLS 反代、节点防火墙及外部依赖链路由站点负责。
- `check`、`deploy`、`update` 和 `scale` 先按 Ready、Active 的 Linux Worker 逐节点试排 CPU 与内存预留，扣除其他负载并避免重复计算已有目标副本。容量不足或约束无法判断时停止。预检仅反映检查时的可调度资源。
- 更新和回滚采用 `parallelism: 1`、`order: stop-first`，按服务和任务槽位隔离 spool。`update` 按在役规格逐服务重启，等待上一服务更新完成且副本齐全。镜像和环境变更使用 `deploy`。提交后检查收敛，暂停、回滚或超时时停止后续操作。

就绪检查按服务 ID、期望副本和任务槽位核对实际运行状态及节点 Ready 状态。失联节点上已要求关停的旧任务不占用副本数，就绪节点上的旧任务须退出，目标为零时同样核实。保留更新暂停、回滚和超时保护。不能仅凭堆栈汇总数判定成功。

| 资源模板 | 每服务副本数 | 七服务 CPU 预留 | 七服务内存预留 |
|---|---:|---:|---:|
| `4c8g` | 1 | 3.5 核 | 7 GiB |
| `8c16g` | 1 | 5.5 核 | 10 GiB |
| `16c32g` | 2 | 11 核 | 20 GiB |

Setup 依据 `compose.resourceProfile` 选择模板，默认 `4c8g`，生产双副本须明确选择 `16c32g`。允许按服务覆盖预留，既有编排输入保留原值。双副本可能位于同一节点。迁移和回退须保留历史卷、消费位点与账本状态，禁止降级至明文网络。操作见[直接部署手册](../../../../deploy/services/README.md#linux-swarm-部署)。

[基础编排验证](../../../changes/archive/2026/20261214-framework-swarm-deployment/VALIDATION.md)和 [IAM、Member 多 Worker 验证](../../../changes/archive/2026/20261214-security-data-crypto/phases/VALIDATION.md)覆盖隔离部署和故障后业务解密。站点入口、实际负载、节点故障和卷恢复按[目标环境清单](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#swarm-deployment)单独验收。

## 目标机生命周期

1. 使用独立取得的摘要接收归档，检查文件清单、镜像身份、平台、目标实例和私有文件权限。每个实例有自己的安装根、网络、数据与可追溯的发布记录。
2. 初装使用全量包。DB、Nacos 和中间件分别生成计划。全新实例可通过 `install --bootstrap` 一次确认缺失的随包组件、逐库初装及其增量、缺失的 Nacos 配置和空账本。先等组件就绪，再预检数据库和配置。复读迁移历史、配置与本次计划回执后才能续办。存量变更须按计划另行授权。组织切换仍单独授权。
3. 升级保留数据和历史密钥。仅组件交付须有已验证的实例基线，沿用服务记录与配置，拒绝配置与解密参数。中间件发生变化后仍需按维护计划审批。单服务更新核验服务间凭据、共享配置、迁移和未选服务身份。健康或外部维护失败时保留计划及现场，恢复条件后从安装根续办。
4. 历史回退可选择整套或单一服务。先预览来源、范围、目标与在用组合，再对具体计划授权。REQUIRED 账本保留原实例、历史密钥和撤销状态，并先协调 stop-switch。
5. 七服务健康及本次要求的业务检查通过后，由部署入口更新 current。回退也生成独立的已验收记录。保留、显式清理和灾备操作见[目标机手册](../../../../deploy/release/TARGET.md)。

## 验收边界

已验证 arm64 准备机上的 amd64 离线交付、隔离仓库在线交付、受保护组装和 MySQL 单组件升级。见[交付复查](../../../changes/archive/2026/20261208-framework-delivery-workflow/VALIDATION.md)。实际 GitLab Runner 尚未核验。接入后，各环境首次通过 Runner 进行受保护发布前，须完成 [CI 手册中的实机核验](../../../../deploy/release/ci/README.md#实机核验清单)。

环境初始化已使用本机隔离 Linux arm64 TEST 完成冷启动、单服务升级和整套回退，详见[实例验收记录](../../../changes/archive/2026/20261208-framework-environment-initialization/VALIDATION.md)。

原发布流程以 macOS DEV、已有的本机隔离证据及保留主机网络和缓存的独立 Linux amd64 测试服务器为验收依据。GitLab 与 Registry 相关待验项、要求干净 VM 或专用空机的场景、独立 arm64 目标机和原生 Windows 按用户确认免验。各阶段的测试条件及实测结果见[最终验收矩阵](../../../changes/archive/2026/20261205-framework-release-delivery/phases/P6.md)。

## 受管站点的密钥策略

受管站点在业务包外独立核验签名检查点、受信镜像摘要及各用途能力。Compose 和 Swarm 使用经核对的只读目录覆盖文件。回退、扩容和重新接流均需当前投递件及业务回执。见[密钥生命周期](../../security/secrets-lifecycle/SPEC.md)。

## 文件服务与独立入口

新系统默认启用[文件中心](../file-center/SPEC.md)，须单独准备 File 库、私有桶、授权资源、文件池与受信代理。常规服务健康检查之外还须核验文件池。按[服务部署手册](../../../../deploy/services/README.md#fc1-接收端隔离和布局清单)核对实例与池、证书和 ACL。先更新服务、代理，再上线管理台。扩展开关按站点逐项启用。部署与回退实测见[独立发布验收](../../../changes/active/20261222-framework-file-release-acceptance/TASKS.md)。
