# 六服务部署入口

本页介绍如何用仓库的 Docker Compose 或 Swarm 编排直接部署。生成在线、离线或客户交付包的操作见[构建与交付指南](../release/README.md)。

TEST 和 PROD 可以直接使用带有[受保护配置](../release/README.md#受保护的客户配置)的客户包。独立 Compose 或 Swarm 入口自动安装本次服务的运行配置和字段密钥。仅需单独持有 age 解密凭据，Worker 无需接收任何字段密钥文件。需要由工具编排数据库、Nacos 或中间件安装时，选择包根的 `deploy.sh` 流程。

## 加密交付

### 前提和验包

1. 准备机完成目标环境 Setup 和 Check，在 `release.delivery` 设置 `includeEnvironment = true`，指定收件人或口令后执行 `ingotDeliverTest` 或 `ingotDeliverProd`。确认所选服务、架构、环境、客户、批次和 `environmentMaterial.fieldKeys`。首次六服务部署用全量包，后续可只交付 IAM 等选中服务。发布共享配置时一并选中受影响的服务。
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
| docker-compose.standalone.yml | 单机六服务，每服务默认一个实例 |
| docker-compose.yml | Swarm 六服务，包含每任务独立的 spool 路径模板 |
| env-templates/*.template → .env | Compose 插值：镜像版本、CPU/内存、副本、卷、公开端口、显式 IAM_DATABASE |
| 选定目录的 common.env 和六个服务文件 | 通用接入和各服务专属输入，由统一工具分发 |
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
| 服务进程环境 | `/srv/ingot/env/test/runtime/` 下的 common 和六份服务文件，受控交付 |
| Nacos 发布内容 | `/srv/ingot/env/test/nacos/TEST_GROUP/` 下经核对的 13 份 YAML。准备脚本只写文件，需另行发布到目标 Nacos 并读回核对 |
| Docker 编排 | 首次从本目录 `env-templates/` 选择一份复制为 `.env`，填入镜像、资源等，并设置 `INGOT_SERVICE_ENV_DIR=/srv/ingot/env/test/runtime` 和实际 `IAM_DATABASE`。已有文件先核对，避免覆盖 |

仓库模板和本地演示分组可能仍有账本实例占位及示例公钥。部署前核对实际实例、历史版本、公私钥、入口域名、回调和数据库拓扑。不要将 DEV 材料复制到其他环境。若在同一主机或集群规划多套部署，还要隔离端口、网络、卷和项目或堆栈名称。当前 Swarm 脚本使用固定堆栈名 `ingot`。

## 构建镜像

在仓库根使用 Wrapper、JDK 21 和支持所选平台的 Docker buildx。根任务默认覆盖六个服务，`-PingotServices` 接受逗号分隔的服务名。模块任务固定当前服务。两种入口都会装配所需 JAR，使用相同的镜像名和构建记录。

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

1. 构建并选择匹配 test/prod profile 的六服务制品。Security 镜像为 ingot/security，使用 SECURITY_VERSION；运行服务名是 ingot-security / in-service-security。
2. 按目标规格复制资源模板为 .env，填写真实镜像版本、资源、卷、Gateway 端口/域名和 IAM_DATABASE。BFF/Security 的 test/prod 默认初始堆为 128 MiB、最大堆为 512 MiB。Auth、Gateway、IAM、Member 的 PROD 镜像默认初始堆为 128 MiB、最大堆为容器内存限额的 50%。直接向容器注入 `JAVA_OPTS` 会替换镜像的整项默认值，须保留匹配的 profile 并核对实际 `*_MEMORY`。六服务资源总量和并发容量按目标规格验证。
3. 准备各服务实际环境文件；非秘密地址、issuer、origin、回调、Auth incarnation 和完整历史密钥映射在本环境的 Nacos 13 文件中核对。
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

单服务脚本可启动 auth/bff/gateway/iam/member/security；也可使用 standalone-deploy.sh start ingot-security。环境文件变更要重建容器，单独 restart 不会重新加载 env_file。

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

| 编排模板 | 每服务副本 | 六服务 CPU 预留合计 | 内存预留合计 |
| --- | ---: | ---: | ---: |
| `env.4c8g.template` | 1 | 3 核 | 6 GiB |
| `env.8c16g.template` | 1 | 5.25 核 | 9.5 GiB |
| `env.16c32g.template` | 2 | 10.5 核 | 19 GiB |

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

Auth 5100/6100、IAM 5200/6200、Member 5300/6300、BFF 5400/6400、Gateway 7980/8798、Security 5050/6050，分别为业务/管理默认端口。管理服务继续绑定容器回环；Auth/IAM 探针使用 readiness 检查账本/安全变更门禁。

单机同服务多实例必须分配独立 spool 父目录/卷。Swarm 新部署使用 service/task-slot 路径；已有部署应用新模板前，先保留原目录/可靠状态并协调迁移，不得直接换空目录。任务重调度还需能访问相应持久卷。BFF 自定义目录优先，亦须检查多实例隔离。

TEST/PROD 的内部认证通道使用 TLS 或等效加密，浏览器入口 HTTPS；证书信任、实际目标地址和两端秘密匹配由环境验收确认。

## 发布与恢复

同源入口见 [当前发布检查](./SAME-ORIGIN-LOGIN.md)，持久账本见 [Auth 运行手册](../../databases/auth/README.md)。应用/Nacos/环境/前端使用匹配版本；回退只使用已验收的账本兼容版本，不恢复已撤销身份或旧 Redis 权威。现有性能与目标发布专项的门禁独立保留。
