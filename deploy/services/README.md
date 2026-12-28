# 服务部署入口

[交付包](../release/README.md#审计服务范围)按环境自动选择服务。CENTRAL 全量包会合入 `audit/` 下的编排，加载 `runtime/audit.env`。中心只接入内部网络，需要提前准备审计库。在 LOCAL 和 OFF 下沿用七个基础服务。

新装、升级或启用文件能力前先读[文件中心部署与回退](./FILE-CENTER.md)。三组 Nacos 默认开启文件读写、业务接入和管理。普通服务编排没有专用入口，完整安装须生成隔离拓扑。文件入口使用下方的接收端隔离清单，旧实例池仅供核对历史环境。

本页介绍如何用仓库的 Docker Compose 或 Swarm 编排直接部署。生成在线、离线或客户交付包的操作见[构建与交付指南](../release/README.md)。

TEST 和 PROD 可以直接使用带有[受保护配置](../release/README.md#受保护的客户配置)的客户包。独立 Compose 或 Swarm 入口自动安装本次服务的运行配置和字段密钥。仅需单独持有 age 解密凭据，Worker 无需接收任何字段密钥文件。需要由工具编排数据库、Nacos 或中间件安装时，选择包根的 `deploy.sh` 流程。

## IAM 口令生命周期

三组模板使用 `ingot.security.password-storage`，可通过 `INGOT_PASSWORD_STORAGE` 统一设置。新库使用 `TARGET`。存量先应用 046，Auth 与 IAM 均显式选择 `SHADOW`。按 [P2 操作手册](../../tools/iam/password-grace.md) 完成包检查、排空、回填与对账后统一切 `MIRROR`，通过观察窗口后才进入 `TARGET`。按节点重启生效。预检会拒绝两端模式不一致、未知模式和快照没有引用的 `INGOT_PASSWORD_STORAGE` 覆盖。包检查与本地配置预检都不能代替现场核验。

## 首装与存量确认

按[首装与迁移清单](../../nacos/README.md#配置整理与数据库迁移的边界)核对六份服务模板。生成快照后联合预检 Auth、IAM 及其运行环境，比较实际实例号。只检查一个服务不能完成跨端比对。两端的 `confirmation-enabled` 和 `proof-writes-enabled` 仅接受 `true` 或 `false`。启用发送前必须启用投递证明和 IAM 接收。已有部署先核对控制记录、旧读者和各副本覆盖，再决定是否停写投影。回退先停止 Auth 新确认，随后按兼容性调整 IAM，保留已生成的证明。

## 加密交付

### 前提和验包

1. 准备机完成目标环境 Setup 和 Check，在 `release.delivery` 设置 `includeEnvironment = true`，指定收件人或口令后执行 `ingotDeliverTest` 或 `ingotDeliverProd`。确认所选服务、架构、环境、客户、批次和 `environmentMaterial.fieldKeys`。首次部署及切换模式用全量包，后续可只交付 IAM 等选中服务。发布共享配置时一并选中受影响的服务。
2. 在 Linux 部署机或 Swarm Manager 上使用 Bash、Python 3.9+、PyYAML 和本机 Docker Engine，单机另需支持 `up --wait` 的 Compose 插件。部署前独立核验整包 SHA-256，保持解包目录原样。准备同架构的服务和工具，核实数据库、Nacos 快照、入口和持久卷已就绪。独立入口只部署服务，不执行 SQL、发布 Nacos 或安装其他组件。
3. 使用同一维护账号。解密文件须放在包外，权限 `0600`，禁止软硬链接。以下命令使用公钥加密的客户包。口令包把 `--identity` 换成 `--passphrase-file`，禁止把口令写在命令行。脚本可直接使用新包中的 `services/`，或用匹配版本的独立工具包。REUSE 的旧标准包缺少脚本时重新构建。

```bash
RELEASE_DIR=$(/opt/trusted/receive.sh "$ARCHIVE" "$TRUSTED_SHA256" /srv/incoming)
"$RELEASE_DIR/deploy.sh" prepare-tools
BIN="$RELEASE_DIR/services"
CREDENTIAL=/srv/credentials/test.agekey
```

逐步执行，任一步失败即停止。`check` 会启动一次性只读工具容器，在临时内存里解密和验证材料，不安装版本、不创建 Secret 或网络。`deploy` 重新检查后提交。初装与更新使用同一命令。以下两种方式任选其一。

### 独立 Compose

```bash
STATE=/srv/ingot-state/test-compose
ARGS=(--release-dir "$RELEASE_DIR" --identity "$CREDENTIAL" --state-dir "$STATE")
"$BIN/standalone-deploy.sh" check "${ARGS[@]}"
"$BIN/standalone-deploy.sh" deploy "${ARGS[@]}"
"$BIN/standalone-deploy.sh" status --state-dir "$STATE"
```

使用独立 Compose 项目和 `ingot-net` 桥接网络。在线按摘要拉取，离线校验并载入服务 TAR。私有目录下 `runtime/` 和 `field-keys/` 按摘要分版本，目录 `0700`、文件 `0600`。IAM 和 Member 各只读挂载自己的单个文件到 `/run/ingot/field-keys.json`。`start`、`stop`、`restart` 和 `status` 都要指定 `--state-dir`，可加 `--service iam`。只重启不会更换密钥。

### Linux Swarm 加密交付

先按下文建好集群及加密业务网络。在线使用仓库摘要，各节点须有相应拉取能力。离线时在所有候选 Worker 预载已校验的业务镜像，逐台核对清单中的 `reference` 和 `imageId`，禁止复用可变标签。离线服务使用清单中的镜像 ID 启动，Manager 无法代查 Worker 本地镜像。预建可用的业务卷目录。下面选择内网网关，需要加密业务网上的可信 HTTPS 反代。要发布端口则去掉两次命令共用的 `--internal-gateway` 并核实加密 ingress。

```bash
STATE=/srv/ingot-state/test-swarm
"$BIN/ingot-overlay.sh"
ARGS=(--release-dir "$RELEASE_DIR" --identity "$CREDENTIAL" --state-dir "$STATE" --internal-gateway)
"$BIN/swarm-deploy.sh" check "${ARGS[@]}"
"$BIN/swarm-deploy.sh" deploy "${ARGS[@]}"
"$BIN/swarm-deploy.sh" status
# 按容量需要调整当前副本
"$BIN/swarm-deploy.sh" scale ingot-iam 2
```

Manager 经标准输入创建独立的版本化 Docker Secret，仅给相应服务挂载 `/run/ingot/field-keys.json`，模式 `0400`。Worker 调度时由 Swarm 分发。扩容或滚动重启继续使用当前 Secret。下一次部署该服务会采用包中 `compose.env` 的副本数，长期扩容要同步修改准备机的 `compose.IAM_REPLICAS` 等配置。每个集群使用固定堆栈 `ingot`。部署状态由同一 Manager 上的维护账号保管，避免多处并发操作。

### 更新、换钥和恢复

- 保持部署目录与 Docker 目标稳定。省略 `--state-dir` 时默认使用 `~/.ingot/direct/compose` 或 `~/.ingot/direct/swarm`。状态目录须在包外且部署账号独占。数据卷默认分别为 `$STATE/data` 和各 Worker 的 `/ingot-data`。需定制时用独立工具目录，在脚本旁的 `.env` 设置 `DOCKER_VOLUME`、`VIRTUAL_HOST`。业务卷不得包含部署状态、密钥、交付包或解密凭据。资源、库名和端口来自加密包。字段密钥不进入环境变量、镜像、Nacos 或日志。原有的其他服务环境变量仍须限制 Docker 管理权限和检查输出。
- 新包重复验包与 `prepare-tools`，重新设置 `RELEASE_DIR`、`BIN` 和 `ARGS`。换钥分两次交付。先保留原写版本并预装新密钥，确认全部读者和副本就绪，再只切换写版本并重新交付。不能删历史版本、替换原版本或更改索引密钥。核对每个服务的只读挂载、版本、登录、历史密文读取和检索，不打印密钥。
- 部署中断时保留状态，核对已运行服务和失败原因后用原包和原参数再次 `deploy`。单服务镜像更新失败且运行输入不变时，可直接回退。涉及密钥或配置变化时先完成原包续办。已完成部署仅在确认上个镜像兼容当前配置、数据库和密钥后执行 `"$BIN/standalone-deploy.sh" rollback --state-dir "$STATE" --service iam`，Swarm 用 `"$BIN/swarm-deploy.sh" rollback --state-dir "$STATE" --service iam`。回退只切换应用镜像，保留当前配置和最新密钥。不要用旧包覆盖密钥或直接回滚整份 Swarm 服务规格。
- 保留受控的密钥备份、原包、镜像、私有状态和仍需恢复的旧版本。Swarm 的 `state.json` 保存摘要和 Secret ID，无法从中恢复密钥。状态丢失、Secret 身份变化、已有其他来源堆栈时停止并核实备份。未经核实不要删状态、删除 Secret 或执行移除堆栈的 `stop`。已有外置部署切换前先隔离演练，使用原密钥，单独安排切流。两个模式不互相接管。

## 外置运行文件

先按[首次使用和迁移手册](../../services-env/README.md)准备运行文件。未传入加密交付参数时，编排 .env 或 Shell 用 INGOT_SERVICE_ENV_DIR 指定绝对目录，未设置时仅使用本目录旁的 services-env。两处选择和 IAM_DATABASE 须一致。

外置模式需将准备机生成的 `field-keys/iam.json`、`field-keys/member.json` 分别投递到目标节点的 `INGOT_FIELD_KEY_DIR`。默认 `/etc/ingot/field-keys`，按实例隔离，须与准备机生成的 compose.env 一致。两个服务各只读挂载自身文件到 `/run/ingot/field-keys.json`。Swarm 所有候选节点先核对版本与权限。轮换后重建容器。

完整的配置归属、IDE 操作、三套环境变量及迁移清单统一维护在 [Nacos 配置使用手册](../../nacos/README.md)。本页只说明部署文件和命令，不再维护另一份密码/密钥清单。

## 文件职责

| 文件 | 用途 |
|---|---|
| docker-compose.standalone.yml | 单机服务，每服务默认一个实例 |
| docker-compose.yml | Swarm 服务，包含每任务独立的 spool 路径模板 |
| env-templates/*.template → .env | Compose 插值：镜像版本、CPU/内存、副本、卷、公开端口、显式 IAM_DATABASE |
| 选定目录的 common.env 和所选服务文件 | 通用接入和各服务专属输入，由统一工具分发 |
| runtime_env.py | 部署脚本共用的 Python 3 目录解析与插值工具。Swarm 通过该入口将 Compose 引号转换为临时字面量文件 |
| swarm-deploy.sh、ingot-overlay.sh、swarm_deploy.py、swarm_capacity.py | Linux Swarm 节点、加密网络、容量预检和堆栈操作，与 runtime_env.py 配套使用 |
| direct_delivery.py、direct_material.py | 加密交付的宿主机入口与只读工具容器入口。配合已验包的客户目录使用 |
| preflight.py | 只读环境/配置预检，不发布配置、不输出秘密 |

实际 .env 和 services-env/*.env 不提交；已有本地文件保留，不能复制示例覆盖在用秘密。模板中的 CHANGE_ME 值必须替换。环境文件的后项覆盖前项，Compose 的 environment 也会覆盖 env_file；请按手册查看实际来源。

## 单独交付

在仓库根目录运行 `./deploy/services/package.sh /path/to/new-services.tar.gz`。目标父目录须已存在，脚本拒绝覆盖同名文件。压缩包只包含列明的部署脚本、两份编排、三份资源模板、Python 工具和部署说明。解压到独立目录。加密模式另交已验客户包。外置模式下实际 .env、运行目录和目标快照通过受控渠道另行提供。包内指向上级目录的手册链接在完整仓库中查看。

部署机需要 Bash、Python 3.9+ 和对应 Docker CLI。Swarm 的 `check` 和 `deploy` 还需 PyYAML。默认编排相对脚本定位，显式传入的相对路径从调用目录解析。.env 和兼容目录均跟随选中的编排文件。Swarm 请使用包装脚本，它会显式传入插值，将内存预留限制在对应的 `*_MEMORY` 内，并在私有临时目录转换 env_file 引号。完整预检在交付前从仓库执行，另需 PyYAML、cryptography 和支持所选套件的 OpenSSL。不要将展开后的编排内容写入日志。

IAM 库名可沿用编排 .env 的显式值。若已在统一入口核实过，只需在同一个部署 Shell 中执行下面的命令，再运行预检和部署。仅从工具生成并检查过的 iam.env 提取库名，不执行文件。切换或回退时同步更新或取消两个导出值。

```bash
export INGOT_SERVICE_ENV_DIR=/srv/ingot/env/test/runtime
IAM_DATABASE=$(sed -n 's/^IAM_DATABASE=//p' "$INGOT_SERVICE_ENV_DIR/iam.env")
export IAM_DATABASE
```

## 外置模式下 TEST 和 PROD 从准备到启动

在有 JDK 21 和完整仓库的准备机上生成运行文件并预检，再在部署机使用本目录的脚本。容器部署和独立 Python 预检继续沿用原工具。每个环境使用独立部署目录、编排 `.env`、运行目录和 Nacos 分组。以下以 TEST 为例。PROD 将 `test`、`TEST_GROUP` 和镜像分别切换为 `prod`、`PROD_GROUP` 和对应构建。单机与 Swarm 均可用于任一环境。

| 阶段 | 入口或产物 |
|---|---|
| 准备运行材料 | 按 [TEST 和 PROD 环境准备](../../services-env/README.md#test-和-prod)配置目标环境的 `env.gradle`。从仓库根运行 `./services-env/setup.sh setup --env test`，或运行 `./gradlew ingotSetupTest`。环境根目录不在缺省的 `../ingot-env` 时加 `--env-root /srv/ingot/env` 或 `-PingotEnvRoot`，本页示例按 `/srv/ingot/env` 书写。PROD 使用 `--env prod`，或运行 `./gradlew ingotSetupProd`。准备完成时会自动检查生成结果 |
| 服务进程环境 | `/srv/ingot/env/test/runtime/` 下的 common 和各服务文件，受控交付 |
| Nacos 发布内容 | `/srv/ingot/env/test/nacos/TEST_GROUP/` 下经核对的 14 份 YAML。准备脚本只写文件，需另行发布到目标 Nacos 并读回核对 |
| Docker 编排 | 首次从本目录 `env-templates/` 选择一份复制为 `.env`，填入镜像、资源等，并设置 `INGOT_SERVICE_ENV_DIR=/srv/ingot/env/test/runtime` 和实际 `IAM_DATABASE`。已有文件先核对，避免覆盖 |

仓库模板和本地演示分组可能仍有账本实例占位及示例公钥。部署前核对实际实例、历史版本、公私钥、入口域名、回调和数据库拓扑。不要将 DEV 材料复制到其他环境。若在同一主机或集群规划多套部署，还要隔离端口、网络、卷和项目或堆栈名称。当前 Swarm 脚本使用固定堆栈名 `ingot`。

## 构建镜像

在仓库根使用 Wrapper、JDK 21 和支持所选平台的 Docker buildx。根任务默认覆盖当前模式的全部服务，`-PingotServices` 接受逗号分隔的服务名。模块任务固定当前服务。两种入口都会装配所需 JAR，使用相同的镜像名和构建记录。

```bash
# 单服务构建并导出 TAR
./gradlew ingotSaveTest -PingotServices=gateway -PingotPlatform.gateway=linux/arm64
# 模块入口，构建本机镜像
./gradlew :ingot-service:ingot-gateway:dockerBuildTest
# 在干净的检出中向已开启标签不可变保护的仓库发布
./gradlew ingotPushProd -PingotBuildId=ci7822 -PingotImmutableTags=true
```

省略构建编号会生成新的 UTC 时间加随机短码。服务标签采用 `<服务版本>-<环境>-<架构>-<编号>`。构建会输出批次记录路径，默认在 `output/releases/.work/<环境>/<编号>/`。从各服务的 `image.json` 读取 `plan.tag` 填入编排的 `*_VERSION`，`REGISTRY_URL` 取同一次构建的仓库。离线记录含 TAR 的 SHA-256，在线记录含核实后的 `repoDigest`。使用同一编号和参数重试时会核对已有制品。

仓库可在该环境 `env.gradle` 的 `release` 分组设置 `registry`、`immutableTags`，也可按次使用 `-PingotRegistry`。推送前为目标仓库开启不可变标签或提供等效的独占写入控制，再声明 `immutableTags = true`。使用 Docker 凭据存储登录目标仓库。团队默认仓库也支持执行推送时读取 Gradle 的 `JY_DOCKER_REGISTRY_USERNAME` 和 `JY_DOCKER_REGISTRY_PASSWORD`。

Security 新版使用 `ingot/security` 和 `ingot-security.tar`。升级前保存旧编排与 `ingot/credential` 的实际版本、摘要或离线 TAR；新版编排与新镜像同步切换。退回旧部署时使用其历史编排和镜像记录。

## 外置模式的准备和部署

1. 构建并选择匹配 test/prod profile 的服务制品。Security 镜像为 ingot/security，使用 SECURITY_VERSION；运行服务名是 ingot-security / in-service-security。File 使用 ingot/file、FILE_VERSION、ingot-file 和 in-service-file。
2. 按目标规格复制资源模板为 .env，填写真实镜像版本、资源、卷、Gateway 端口/域名和 IAM_DATABASE。BFF/Security/Audit 的 test/prod 默认初始堆为 128 MiB、最大堆为 512 MiB。Auth、Gateway、IAM、Member、File 的 PROD 镜像默认初始堆为 128 MiB、最大堆为容器内存限额的 50%。直接向容器注入 `JAVA_OPTS` 会替换镜像的整项默认值，须保留匹配的 profile 并核对实际 `*_MEMORY`。服务资源总量和并发容量按目标规格验证。
3. 准备各服务实际环境文件；非秘密地址、issuer、origin、回调、Auth incarnation 和完整历史密钥映射在本环境的 Nacos 14 份配置文件中核对。
4. 在本Group的in-database.yml显式设置ingot.security.ledger.storage-mode=standalone或group-replication，DEV/TEST/PROD均支持两者；编排的standalone/Swarm不决定数据库拓扑。核对Auth/IAM的表、控制实例、落盘/UTC/时钟与秘密；GR模式另核对集群条件。配置整理不执行迁移/初始化，既有增量脚本及独立维护步骤见Nacos总入口。
5. 用与待发布内容一致的 Nacos YAML 快照运行预检，再选择现有部署脚本执行。预检需要 Python 3、PyYAML、cryptography 和 OpenSSL。使用 SM2 时，PATH 中的 openssl 必须能从 SM2 私钥导出公钥，否则预检拒绝放行。预检不会证明远端服务已就绪。

```bash
# 在完整仓库根目录，使用与部署机一致的编排输入和运行目录
./services-env/setup.sh check --env test --env-root /srv/ingot/env \
  --compose-env deploy/services/.env
python3 deploy/services/preflight.py --group TEST_GROUP \
  --config-dir /srv/ingot/env/test/nacos/TEST_GROUP --compose-env deploy/services/.env

# 下列操作会启动服务，应在运行条件已核对后由部署者执行。
cd deploy/services
./standalone-deploy.sh deploy
./standalone-deploy.sh status
# 或按下节准备 Swarm 集群，再使用 Swarm 入口。
```

单服务脚本可启动 auth/bff/gateway/iam/member/security/file，CENTRAL 包还可启动 audit。也可使用 standalone-deploy.sh start ingot-security。环境文件变更要重建容器，单独 restart 不会重新加载 env_file。

## Linux Swarm 部署

### 节点和防火墙

先核对 Docker 上下文和节点角色。跨公网主机先接入私网或 VPN，集群端口只允许可信节点互通。Manager 需 TCP 2377，节点发现需 TCP/UDP 7946，默认数据端口为 UDP 4789，加密 Overlay 还需允许 IP 协议 50（ESP）。禁止向互联网开放 VXLAN，显式指定数据地址也不会替代防火墙。见 [Docker 节点通信要求](https://docs.docker.com/engine/swarm/swarm-tutorial/#open-protocols-and-ports-between-the-hosts)。

在各节点本机执行对应命令。下列地址仅作示例，末尾可追加该节点的数据 IP，默认沿用管理 IP。已有集群跳过初始化。

```bash
# 第一台 Manager
./swarm-deploy.sh init-manager 10.20.0.10

# 每台 Worker，按提示输入 Worker 令牌
./swarm-deploy.sh init-worker 10.20.0.10:2377 10.20.0.11
```

在受控 Manager 终端使用 `docker swarm join-token -q worker` 单独获取 Worker 令牌，通过受保护通道交接。避免终端录制和 CI 输出。自动化可将仅执行用户可读的令牌文件重定向至 `init-worker` 的标准输入。旧版整段 join 命令和命令行令牌不再接收。Docker CLI 子进程参数会短时包含令牌，仅在可信主机操作。令牌决定入群角色，误用 Manager 令牌后需人工核对成员和仲裁。

### Worker 容量与滚动策略

默认编排只调度 Ready、Active 的 Linux Worker。Manager 的资源不计入下表。选择模板后核对实际镜像、卷路径、权限、spool 和受管策略挂载。

| 编排模板 | 每服务副本 | 基础七服务 CPU 预留合计 | 内存预留合计 |
| --- | ---: | ---: | ---: |
| `env.4c8g.template` | 1 | 3.5 核 | 7 GiB |
| `env.8c16g.template` | 1 | 5.5 核 | 10 GiB |
| `env.16c32g.template` | 2 | 11 核 | 20 GiB |

表中仅计基础服务。CENTRAL 还需按审计模板的副本、CPU 和内存预留核算容量。

`*_CPU_RESERVATION` 和 `*_MEMORY_RESERVATION` 控制 Swarm 调度，`*_CPUS` 和 `*_MEMORY` 控制单容器上限。4 核模板用于低负载开发测试，所有上限之和可能超过主机容量。生产模板默认双副本，旧 .env 不会自动更新。升级时对照新模板合并预留和副本数，保留原目录及版本配置，按实际峰值和节点故障预留余量。

`check`、`deploy`、`update` 和 `scale` 逐台核算可用资源。脚本从节点总量扣除其他任务的预留，保留未变副本的位置，并按 CPU 和内存从大到小尝试放置目标副本。试排失败时先复核实际资源分布，再调整预留或增加 Worker。仅支持普通 replicated 服务及默认 Worker 约束。额外的节点约束或每节点副本上限会阻止提交。估算不覆盖瞬时负载、独立容器、系统开销和并发调度。两个副本仍可能在同一台机器上，节点容灾须另行设计并实测。

更新和回滚均采用 `parallelism: 1` 和 `order: stop-first`。旧任务先释放槽位的 spool 独占锁，避免新旧进程争用。单副本仍有中断窗口。多副本目录保留 `{{.Task.Slot}}`，包括 BFF 可选的 `BFF_SECURITY_SPOOL_DIRECTORY`。跨节点重调度前确认新节点可恢复该槽位的历史数据和消费位点。

### 业务网络与入口

先在 Manager 执行 `./ingot-overlay.sh`。脚本创建加密的 `ingot-overlay`，仅允许服务连接。Docker 默认分配子网。首次建网可指定 `--subnet 10.30.0.0/24`，先排除与节点、VPN 和现有地址池的冲突。按入口拓扑选用以下一种方式。

**入口一　反代通过加密业务网直连 Gateway**

在默认明文 ingress 集群中优先采用此方式。先让可信的 HTTPS 反代作为 Swarm 服务接入 `ingot-overlay`，使用 `http://ingot-gateway:7980` 作为上游。反代自身的公网入口和跨节点路径也要保护，避免把明文入口移到反代。以下命令不创建反代，也不发布 Gateway 宿主机端口。

```bash
./swarm-deploy.sh check --internal-gateway
./swarm-deploy.sh deploy --internal-gateway
./swarm-deploy.sh status
```

每次重新部署都要带相同参数，或在站点编排中移除 Gateway 的 `ports`。已发布的 Gateway 切换前先验证反代，安排入口切流。重新部署会撤下原端口。

**入口二　通过已加密的 Swarm 路由网格发布 Gateway**

只允许 Gateway 发布目标 `7980/tcp`，宿主机端口由 `GATEWAY_PORT` 指定。脚本根据真实 Ingress 标记识别网络，核对加密选项、Manager 本地端点和 Peers 数量。默认明文、端点缺失或成员不足会阻止发布。不要在生产集群直接删除入口网络。

```bash
./swarm-deploy.sh check
./swarm-deploy.sh deploy
./swarm-deploy.sh status
```

全局 ingress 由集群管理员维护。新集群可在首次发布任何端口之前按 [Docker 路由网格定制步骤](https://docs.docker.com/engine/swarm/networking/#customize-the-ingress-network) 准备网络。核对各节点引擎版本、维护窗口、其他堆栈、原有子网及回退方案。仅在管理员确认集群已无 ingress、没有依赖服务后，才可用 `docker network create --driver overlay --ingress --opt encrypted ingress` 创建。等各节点 `docker network inspect ingress` 中的端点及 Peers 收敛再发布，自定义名称时替换为实际网络名。成员数量只能作为预检，必须从每台入口节点实测转发到其他节点的 Gateway。

`check` 只读，缺少业务网时提示先建网。`deploy` 可在其他检查通过后创建缺失的业务网。两个命令可追加自定义编排路径，各服务只引用外部业务网络 `ingot-overlay`。受管站点先核对只读策略挂载和镜像摘要。不得将展开的敏感环境用于日志或发布模板。

脚本不会重建全局 ingress、配置 VPN 或修改防火墙。只向公网开放 HTTPS，Gateway 发布端口限可信反代访问。Overlay 加密只保护经过对应网络的跨节点传输，须分别保护同机、反代到入口、外部数据库及配置中心链路。上线前按 [Docker 加密说明](https://docs.docker.com/engine/swarm/networking/#configure-encryption-of-application-data) 实测跨主机连通、加密、MTU 和性能。

### 更新和恢复

- 版本或环境变化使用匹配的编排和入口参数重新 `deploy`。Swarm 按服务的更新策略执行，多个服务可能同时变更。`update` 按现有规格逐服务滚动重启，开始前要求副本齐全，前一服务完成后再动下一服务。
- `scale ingot-gateway 2` 调整当前副本，下次部署重新采用编排值。缩容前排空对应槽位并核对未消费记录。`update` 和 `scale` 都复核在役网络、端口、预留及滚动策略。
- Worker 失联后，`docker stack services ingot` 可能仍计入旧任务，实际缺少副本时显示 `2/2`，补齐后显示 `3/2`。两个入口均按服务 ID、目标副本数、任务槽位和节点状态核对。只有 Ready 节点上期望和实际状态均为 Running 的任务计入，重复槽位或仍在启动的任务会阻止放行。缩容时等待在线节点的旧任务退出。旧包内的脚本不会自动更新，可从新版独立工具目录执行，保留原验包目录和私有状态。
- 故障时先用 `docker node ls` 和 `docker service ps --filter desired-state=running ingot_ingot-iam ingot_ingot-member` 核对当前任务，再逐副本验证业务。离线部署在所有备用 Worker 上预载匹配镜像并准备持久卷。节点失联时先确认旧节点已隔离，Manager 看到的 Down 无法保证网络分区另一侧的进程已停止。所有在役副本都丢失时，新任务启动期间服务可能中断。不要为修正汇总数字删除密钥或重建堆栈。
- 脚本等待目标副本就绪，单次等待上限 15 分钟，逐服务重启分别计时。暂停、回滚、Docker 命令超时或副本长期不足会停止后续步骤，已提交的操作仍可能继续。用 `status` 核实任务状态和调度错误，然后验证实际入口、Auth 和 IAM readiness 及两端登录。仅在授权终端查看 `logs ingot-gateway`。
- 同名明文、类型错误、同名冲突、网络 ID 不一致或检查失败时停止。不要删除在用网络。先核对网络和使用者，保留原栈、已验镜像、配置、策略、持久账本和 spool。优先在隔离集群建加密网络并预演，按站点维护方案排空入口、协调状态和切流。失败时暂停切流，在已核验的安全通道上恢复匹配版本，禁止降级明文或回滚撤销事实。
- `stop` 经确认移除堆栈并保留网络。先排空 Worker，再在对应 Worker 上执行 `leave` 并确认。Manager 变更要单独评估仲裁，脚本不强制退群。

## 端口与目录

Auth 5100/6100、IAM 5200/6200、Member 5300/6300、BFF 5400/6400、File 5500/6500、Gateway 7980/8798、Security 5050/6050，分别为业务/管理默认端口。管理服务继续绑定容器回环；Auth/IAM 探针使用 readiness 检查账本/安全变更门禁。

单机同服务多实例必须分配独立 spool 父目录/卷。Swarm 新部署使用 service/task-slot 路径；已有部署应用新模板前，先保留原目录/可靠状态并协调迁移，不得直接换空目录。任务重调度还需能访问相应持久卷。BFF 自定义目录优先，亦须检查多实例隔离。

TEST/PROD 的内部认证通道使用 TLS 或等效加密，浏览器入口 HTTPS；证书信任、实际目标地址和两端秘密匹配由环境验收确认。

## 发布与恢复

同源入口见 [当前发布检查](./SAME-ORIGIN-LOGIN.md)，持久账本见 [Auth 运行手册](../../databases/auth/README.md)。应用/Nacos/环境/前端使用匹配版本；回退只使用已验收的账本兼容版本，不恢复已撤销身份或旧 Redis 权威。现有性能与目标发布专项的门禁独立保留。

### 旧 FC1 文件实例池（复核历史配置）

该模板使用旧来源端口，不能用于以下 P3-05 接收端隔离验收。

在独立交付目录执行已有 preflight.py，核验原服务配置、Nacos、数据库和密钥。启用文件池 Auth、File 的 FC1_ENABLED，业务 Gateway 和业务 Auth 关闭该开关，启用 File、IAM、Member 的 FC1_BUSINESS_ENABLED。业务 IAM 和 Member 将 FC1_FILE_ORIGIN 设为 https://ingot-file:5500。另在 Compose .env 提供独立的 FILE_MYSQL_HOST、FILE_MYSQL_PORT 和绝对路径 FILE_POOL_VOLUME。初始化独立 File 库，禁止复制 IAM 和 Auth 主库作为文件侧的授权数据源。需要 Python 3.10+、PyYAML 和 Docker Compose v2。

```sh
python3 file_pool.py compose.file.yml
python3 file_pool.py compose.file.yml --check
```

生成环境另需 FILE_ENTRY_AUTHORITY_HMAC_KEY（独立的账本 HMAC 密钥）、FC1_TLS_ROOT、FC1_AUTH_STORE_PASSWORD、FC1_FILE_STORE_PASSWORD、FC1_AUTH_PEER_SHA256 和 FC1_FILE_PEER_SHA256。证书目录中 auth 与 file 各自放 server.p12、trust.p12，别名须与访问主机一致。SHA-256 为对端叶证书的 64 位小写十六进制摘要，Auth 固定 File，File 固定私有代理。启用 App 时显式设置 FC1_APP_CLIENTS，缺省不接受 App。私有反代经 mTLS 访问 ingot-file 的 5544 控制和 5545 数据端口，File 访问 ingot-file-auth 的 5543。文件侧加载与业务 Gateway 相同的 in-security-gateway.yml，须含 file-entry-policy-version=fc1-v1。新库使用配套 file.sql。启用前核实两站点 HTTPS Origin、文件代理证明和三段 TLS。无可用入口时文件请求失败，禁止改指业务端口。

使用生成的完整模板，不能叠加到原模板。文件池内的 Auth、IAM、Member 和 File 使用静态服务发现，保留 Nacos 配置、主库和同一 Redis。每个实例有独立持久目录，生成前核对证书、字段密钥挂载及目录权限。与生产默认值一致，关闭文件池 Druid Web 按 URI 统计，避免将一次性票据路径计入高基数统计。保留 SQL 防火墙、低基数路由指标及审计。独立实例继承基础资源上限，现场按总容量及 CPU 拓扑规划。禁止公布文件池端口或把业务 Gateway 作为备用。配套使用前端 render_file_pool.py 和私有 mTLS 入口。

预检只检查 Compose 展开结果，不打印凭据。不能辨识 DNS 别名背后同一数据库、运行时配置覆盖或物理资源争用。上线前比较数据库实例 UUID、实际连接和发现地址，逐项核验业务与文件路由、授权计数、故障拒绝和双口径 P95。只在隔离环境暂停文件池验证无回退。此模板不适用于 Swarm。

### 文件独立池 CPU 放置

Linux 单机 Compose 可额外指定两组互斥的逻辑 CPU。按可用 CPU 和原有配额调整编号，生成与预检使用同一组参数。

```sh
python3 file_pool.py compose.pinned.yml --business-cpus 0,1,2 --file-cpus 4,5,6
python3 file_pool.py compose.pinned.yml --business-cpus 0,1,2 --file-cpus 4,5,6 --check
```

两组同时传入，仅接受逗号分隔的编号。业务池包含原有业务 Member，文件池包含专用 Member 和 File。保留模板原有 CPU 配额与内存上限。仅指定配额不能保证调度隔离。外置权威库与 Redis、独立文件库、MinIO、私有代理和施压端由运行环境分配。预检只覆盖生成的 Compose，启动后必须核对有效 cpuset、运行中的库和入口、内存与节流。详见 [第三阶段性能复验](../../tools/file-center/PERFORMANCE.md)。未传入分区参数的原有模板仍可用于功能部署。

文件池普通内部端口也启用 HTTPS。FC1_TLS_ROOT 下 auth、file、iam、member 各用独立 server.p12，SAN 分别包含 ingot-file-auth、ingot-file、ingot-file-iam、ingot-file-member。使用对应 FC1_AUTH_STORE_PASSWORD、FC1_FILE_STORE_PASSWORD、FC1_IAM_STORE_PASSWORD、FC1_MEMBER_STORE_PASSWORD。保留 Auth、File 专用监听 trust.p12 和对端指纹。ca/internal.jks 只放受信 CA 公钥证书（含必需的存储和中间服务 CA），以只读目录挂入文件实例及业务 IAM、Member。同目录 ca/internal.crt 放置用于 HTTPS 健康检查的 PEM CA 链。不要放私钥。健康检查用服务名和 --resolve 将请求固定在本实例 127.0.0.1，校验管理端口的证书。配置系统代理的主机需保证内部服务名直连。发布前分别验证普通 HTTPS、专用 mTLS、事件回调与错误主机名拒绝，业务进程原端口仍走原部署。

### FC1 接收端隔离和布局清单

按[文件中心交付顺序](../../specs/current/framework/file-center/SPEC.md#交付与回退)准备独立文件库、私有桶和受管别名。只给 File 分发存储凭据。部门及成员导入原件和错误报告由 IAM 加密后交 File 私有保存，初始密码文件保留 IAM 一次性领取。使用可丢弃工作簿验证成功行、错误报告和清理，分别核对下载中心导出。

在受控目录复制 [清单样例](./file-topology.example.json)，按[交付范围](./FILE-CENTER.md#核对拓扑并接入两站)填写实际镜像摘要和每个服务的连接池上限，按环境替换 group 和容量。缺少摘要的样例会拒绝生成。用 Python 3.10+、PyYAML 和 Compose v2，保留一份只读的原清单。命令不启动服务、不更新 Nacos、不接触数据库。

CENTRAL 复用单机审计模板。标准版和增强版把审计服务放在业务侧，独立版仅在 `business.yml` 中生成一份。`pools.audit` 计入业务 MySQL 总预算，不占 File 专用额度。独立版需配置两台主机均可达的审计内网地址。审计服务不发布宿主机端口。线上切换前核对来源投递和查询。

```sh
python3 file_topology.py plan.json staged
# 将受控 .env 和按服务拆分的 services-env 运行材料放入 staged 后核对。
python3 file_topology.py plan.json staged --check /path/to/snapshot/DEV_GROUP
```

隔离站点做接收端性能对照时，清单可指定 `"receiverLogging": "capacity"`。仅 DEV_GROUP 和 TEST_GROUP 支持。该档把 Auth、IAM 的通用日志级别对齐仓内 PROD_GROUP 默认值，显式覆盖开发组的 OAuth2 DEBUG，关闭两服务的 MyBatis SQL 打印。安全事件、业务审计、授权规则和其他服务保持原配置。默认省略或填 `group` 时沿用配置中心。生产组始终由站点管理日志。每次切换都重新生成、展开核对并重启相应隔离实例，检查实际日志级别和 SQL 打印是否生效。两档分组记录，不在同一对照序列中切换。恢复时使用原清单重新生成。

| layout | 生成文件与放置 | 额外核对 |
|---|---|---|
| standard | all.yml，单 File，共享业务接收服务和 MySQL 实例 | 去掉两组 Cpus 与独立库参数，fileReplicas 取 1。File 使用单独库名和账号 |
| enhanced | all.yml，同机分开两组 CPU，File 独立库实例，1 或 2 个 File | 接收端保留在业务组。按实际核数设置 businessCpus、fileCpus，另限文件库、存储、代理的 CPU、磁盘和网络 |
| independent | business.yml 与 file.yml 分机，文件代理、File、文件库和私有 MinIO 同属文件侧 | 去掉两组 Cpus。使用已验证的跨机私网 ingot-net 和私有 DNS，外层统一准入直接转文件侧。禁止经业务机转发字节 |

三种布局各有一组共享权威接收端，每项 slots 依次是 Q、R、H、每副本 F。接收端固定各一份，增加实例前须重新核算和验证。Tomcat 业务线程取 requests 的 R。文件监听线程取 F 加 2，最多 128，连接器等待队列 32，应用准入不排队。池上限按 pools 设置，mysqlOther 与 fileMysqlOther 计入定时作业、监控和管理占用，redisOther 含其他服务及全部 File 副本。新增副本前核实这些固定开销。总量只校验申报值，须用实际连接峰值、数据库实例与账号、Redis、宿主资源及业务基线复核。正常容量拒绝为 429，无法确认权威结果为 503。

在原单机插值参数之外，按服务提供 FC1_TLS_ROOT、FILE_POOL_VOLUME、FC1_{AUTH,IAM,MEMBER,FILE}_STORE_PASSWORD、FC1_{FILE,IAM,MEMBER,PROXY}_SHA256、FILE_ENTRY_AUTHORITY_HMAC_KEY、FC1_EDGE_SECRET。指纹为服务叶证书的 64 位小写十六进制 SHA-256。TLS 根目录下的 auth、iam、member、file 分别只挂入自己的 server.p12 和 trust.p12。ca 只含 internal.crt、internal.jks 公共信任材料。私钥不归档。各自的运行材料补齐对应 Nacos 引用的用途密钥，保持治理、自动清理和 App 客户端原开关。File 使用独立最小授权和 HTTPS 私有 MinIO。禁止把凭据放入 JSON 清单、日志或公开 Compose 展开结果。

先在未接流量的同版环境执行原 preflight 和本节检查。静态发现只替换服务定位，保留 Nacos 配置。服务证书匹配 ingot-服务名，两个 File 共同核验 ingot-file。业务 Auth、IAM、Member、File 使用 TLS 5100、5200、5300、5500。文件用途 mTLS 为 Auth 5543、IAM 5546、Member 5547、File 控制 5544、消费 5545。网关不发布文件入口。业务接收端、控制与数据端口限于私网并按调用方执行 ACL。代理按前端 render_file_pool.py 的 --replicas 生成，只有一个统一准入点和一个私有代理。外层两站点共享限制。

**静态发现与就绪顺序。** 使用 file_topology.py 生成的同机 Compose 和 `docker compose up -d --wait`。Gateway 等待 Auth、IAM、Member、BFF、Security 健康，File 的每个副本等待共享接收端及本清单启用的专池健康。Auth、IAM 需要本机 TLS readiness 和账本、安全变更检查通过。禁止用端口可连或固定等待秒数替代。独立清单之间按相同顺序人工核验。已有服务运行中掉线不触发 Compose 自动摘流，IAM 连接被拒时 Gateway 返回 503 S0001，文件授权拒绝为 503 AuthorizationUnavailable。恢复后用原会话分别回读成员和文件。

**双 File 的事件投递。** 启用前核实两个 File 共用的证书同时覆盖 `ingot-file` 和 `ingot-file-2`，先按轮换流程更新证书及接收端固定指纹。两个管理探针分别校验对应的主机名。私有代理对两者仍以 ingot-file 校验。仅给已登记的 IAM、Member 来源开放两个 5500 端口的必要内部路径，核对 TLS、请求签名、防重放和同库回执，再更新来源服务与清单。双副本清单在 SPRING_APPLICATION_JSON 注入 `ingot.file.source.event-replica=https://ingot-file-2:5500`。未确认事件沿用原号与 30 秒领取间隔，按已领取次数交替选择两个地址，每轮重新签名。业务请求、导出制品写入及上传 PUT 不随事件重试。核实来源发件箱及文件绑定水位，不能把 READY 当作 BOUND。退回单副本前先停新写、确认第一副本健康及未决事件，再用一份 File 的清单重建来源服务并排空第二副本。

上线前逐跳对照实际证书、DNS、时钟、主库 UUID、运行时连接、Nacos 快照和配额。不能用域名差异证明实例独立。没有共享额度时不允许复制代理。轮换或回退先关新准入、排空或取消在途流、核实许可过期和写入回执。成套切换证书与用途密钥，依次核实接收端、File 和代理，验证旧证书拒绝后才可恢复。缩容先移出上游并排空。无法核实就保持入口关闭，保留审计、引用、未决意图和清理锁。

#### 单机增强版的 IAM 专池验证

仅隔离的 DEV_GROUP / TEST_GROUP，在增强版清单顶层增加 `"iamFile":{"requests":5,"jdbc":5,"redis":12}`。三个数是额外进程的普通预留 R，需按站点核实。省略整个字段保留共享模式。原 IAM 各资源的文件额度 F 移入专池，业务预算保留 Q−F，专池另计 R+H+F。JDBC 预留至少覆盖默认 Druid 初始值与 min-idle 5。其他初始化值、作业并发或恢复要求更高时重新核算。Redis 计入在途额度，仍须核验实际连接池和其他客户端。命令同时输出按清单汇总的三个预算。不要用一段实测峰值代替上限。

- `ingot-iam-file` 复用 IAM 镜像摘要、配置组、字段密钥以及主库和实时权威依赖，使用文件 CPU 集和独立数据目录。单列内存和调度作业的容量。不得注册到业务发现。普通端口只绑定容器回环。业务实例停用文件专口，保留业务线程和普通池，原文件内网路径和带文件截止头的调用在业务实例拒绝。
- 为文件实例准备独立的 `FC1_TLS_ROOT/iam-file` 材料、匹配 ingot-iam-file 的服务证书、`FC1_IAM_FILE_STORE_PASSWORD` 和 `FC1_IAM_FILE_SHA256`。Auth 校验该专池证书。File 与 Member 的文件端点固定为 `https://ingot-iam-file:5546`。业务发现与 Auth 变更调用仍指向 ingot-iam。核对两个实例的实际证书、文件工作凭据及监听。专池失败时不得把文件请求发往业务 IAM。
- 切换前关闭入口并排空，按原顺序校验接收者和发送者。停掉专池核验授权不可用、业务可用、无跨池，再恢复并核对真实字节。回退也须先停流、排空，成套恢复共享清单、证书信任和来源地址。该选项仅供容量验证，不能据此切流。

### 增强版的 Auth 文件核验专池

仅供隔离的 DEV_GROUP 或 TEST_GROUP 验证。先核对 IAM 专池，在同一清单中加入 `"authFile":{"requests":5,"jdbc":5,"redis":12}`。未配置时沿用共享接收。每个独立进程分别预留普通额度 R 和开销 H，沿用文件配额 F。以 JDBC 为例，业务原上限 46 中将 F=6 转给新进程，保留 36+4，另计专池 5+4+6，合计 55。不能复用业务的 H。额外进程的定时任务、内存和 Redis 容量都要单独核对。

- 两个 Auth 实例使用相同制品、权威数据源与运行材料。业务实例承担服务发现和业务会话，关闭文件监听。文件实例普通端口只绑定回环，禁用注册，仅从专口接受受信来源。为其配置独立的 `FC1_TLS_ROOT/auth-file`、匹配 `ingot-auth-file` 的证书和 `FC1_AUTH_FILE_STORE_PASSWORD`。File、IAM 文件接收端和 Member 的文件调用改用该专口。原证书校验、实时查询及拒绝条件保持不变。
- 若给 Gateway 或 BFF 计零连接，必须将相应 `pools` 项设为 0，逐项在 `noJdbcJars` 中绑定实际 Boot JAR 的 SHA-256。生成和 `--check` 均传 `--jars DIR`，文件名为 `gateway.jar`、`bff.jar`。工具校验摘要、Boot 目录、嵌套驱动注册和常用客户端类。另行核实制品与镜像的对应关系及全程出站连接。引入驱动、外部加载数据库客户端或无法证明时恢复原连接预算，重新核算，不得只改摘要。
- 入口排空后按接收端、调用端顺序部署。核对健康、文件专口与普通入口的分端计数及故障拒绝，验证失败时保持入口关闭。回退须整套恢复共享清单、调用地址及信任材料。不得用于生产切流。

#### 物理连接的主库 CPU 分组实验

仅限独占的增强版双专池 DEV_GROUP / TEST_GROUP 实验。清单省略 `mysqlGroups` 时原配置不变。启用前先核实主库线程支持 CPU 亲和性，确认业务 CPU 0 与文件 CPU 1 在主库容器实际允许集合内。由实验库管理员预置已启用的 USER 资源组 FC3_B 和 FC3_F，分别绑定 0、1，使用具有切换到这两个资源组所需权限的实验账号。主库限制、线程模型或其他租户不能满足前提时停用此项。不得把实验库管理员账号配给服务。

- 在冻结清单增加 `"mysqlGroups":true`，核对实际 Nacos 各导入文档中的 Druid 初始化步骤与同组仓库版本一致。使用生成器和运行预检。保留原始初始化后，业务 Auth、IAM、Member、Security 进入 FC3_B，Auth 和 IAM 文件实例进入 FC3_F。Member 两个池要分别检查。Gateway、BFF 和 File 独立库不参加。
- Hikari 文件连接由 Connector/J 设置锁等待 1 秒和执行时限 1,000 毫秒，再由 Hikari 选择 FC3_F。禁止在 JDBC URL 中重复声明 sessionVariables，禁止启用多语句解决初始化顺序。任一步失败都不应放行未分组连接。
- 开流前实测文件路径，核对 performance_schema.threads、variables_by_thread 和操作系统对应线程的 Cpus_allowed_list。实验样例见 [重建和漂移验证](../../specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management/V3-CHAIN.md)。生成配置成功不代表底层支持或实际绑定成功。
- 先停止实验流量并排空，再移除开关，重新生成和部署原配置、重建连接池。核实旧连接全部退出后，才可移除专属实验组。不得修改其他租户的线程。此项没有扩大业务连接或文件配额。
