# Ingot 构建、发版与交付

第一次发布可先按本页步骤构建一个 TEST 全量离线包。开发到部署的完整路径见[开发与离线发布操作手册](../../docs/guides/deployment/ENV-INSTRUCTIONS.md)。

GitLab 发布人和目标机运维人员可按[CI 发布与运维交接](./ci/README.md)配置 Runner、交接制品、单独补传或续办 SSH 部署。

## 1. 准备构建机和本机配置

1. 安装 JDK 21、Git、Docker CLI 和 Buildx，确认 Docker 守护进程可用且构建器支持要交付的平台。用 `docker info` 和 `docker buildx ls` 检查。PROD 从干净的 Git 检出构建。
2. 选定 TEST 或 PROD、目标架构、服务范围与交付方式。需要保存常用设置时，将 [local.gradle.example](../../local.gradle.example) 复制为仓库根的私有 `local.gradle`，在 `ingotRelease.environments.test` 或 `prod` 下填写平台、仓库和交付选项。单次调用可用 `-P` 传参，常用参数有 `ingotPlatform`、`ingotServices`、`ingotBuildId` 和 `ingotOutputDir`。逐服务指定架构可用 `-PingotPlatform.gateway=linux/arm64`。
3. 普通标准包可以直接构建。需要随包交付实际环境材料时，按[环境手册](../../services-env/README.md#test-和-prod)配置相应的 `env.gradle`，运行同一环境的 Setup。在线发布前用 Docker 登录目标仓库，确认标签已受不可变策略保护，再填 `registry` 和 `immutableTags = true`。Registry 登录凭据由 Docker 管理。

## 2. 选择任务并执行

有 IDEA 时，同步根 Gradle 工程，在右侧 **Gradle → Tasks → ingot** 双击所需任务。根任务默认选择六个服务。只发布单个服务时，在该子项目下双击带服务名的任务，例如 Gateway 的 `ingotPackageGatewayTest`。单次参数可在 Gradle 运行配置中传入。

只用终端时，在仓库根调用 Wrapper 执行同一个任务。macOS/Linux 用 `./gradlew`，Windows PowerShell 或 CMD 用 `.\gradlew.bat`。可先运行 `./gradlew tasks --group ingot` 查看任务，自动化和 CI 也可直接使用这些命令。

| 目的 | TEST 任务 | PROD 任务 | 结果 |
|---|---|---|---|
| 离线打包 | `ingotPackageTest` | `ingotPackageProd` | 构建并导出服务和工具镜像，生成带镜像 TAR 的标准包 |
| 在线发布 | `ingotPublishTest` | `ingotPublishProd` | 推送镜像并回读仓库摘要，生成在线标准包 |
| 组装客户交付 | `ingotDeliverTest` | `ingotDeliverProd` | 生成可包含前端、中间件、受保护配置的客户包。OFFLINE 调用 Package，ONLINE 调用 Publish，REUSE 复用已核验标准包 |

### 最小离线发布

1. 确认目标 TEST 主机的架构。下面用 Linux amd64 举例，ARM64 目标使用 `linux/arm64`。保持全量范围供首次安装。
2. 从仓库根运行以下命令。在 IDEA 里也可双击 `ingotPackageTest`，通过运行配置传入相同参数。

```bash
./gradlew ingotPackageTest -PingotPlatform=linux/amd64 -PingotBuildId=test-offline-001
```

3. 命令成功后，从输出的 `制品` 和 `SHA-256` 行取件，或到 `output/releases/test/<版本>/test-offline-001/amd64/offline/full/standard/` 查看归档和 `result.json`。
4. 将原归档、配套的目标环境材料和独立登记的摘要交接给运维。运维按[目标机步骤](./TARGET.md)验包，解包后从根目录的 `README.md` 进入包内操作说明。

### 单服务、客户包与在线发布

以下命令对应独立场景，按本次目标选择执行。

```sh
./gradlew ingotPackageTest -PingotServices=gateway -PingotPlatform=linux/amd64
./gradlew ingotPublishTest -PingotServices=gateway -PingotRegistry=registry.example.com -PingotImmutableTags=true
./gradlew ingotDeliverTest -PingotDeliveryMode=OFFLINE -PingotCustomer=alpha
./gradlew ingotDeliverTest -PingotDeliveryMode=ONLINE -PingotRegistry=registry.example.com -PingotImmutableTags=true -PingotCustomer=alpha
./gradlew ingotDeliverProd -PingotDeliveryMode=REUSE \
  -PingotBasePackage=/data/releases/standard.tar.gz "-PingotBasePackageSha256=$TRUSTED_PACKAGE_SHA256" \
  -PingotCustomer=alpha -PingotDeliveryBatch=d001
```

Windows PowerShell 示例。需要多个服务时给逗号分隔的参数加引号。

```powershell
.\gradlew.bat ingotPackageTest "-PingotServices=auth,gateway" "-PingotPlatform=linux/amd64"
```

以上仓库名、客户名和路径需替换为实际值。单服务模块也可从终端指定完整任务路径，例如 `:ingot-service:ingot-gateway:ingotPackageGatewayTest`。执行前可加 `--dry-run` 查看 Gradle 任务依赖。

## 3. 取件和部署

默认从 `output/releases/` 取件，用 `-PingotOutputDir` 可调整输出根。产物在 `<环境>/<整包版本>/<构建编号>/<平台标识>/<offline 或 online>/<范围>/` 下。标准包位于 `standard/`，客户包位于 `deliveries/<客户>/<批次>/`。一次成功的对应目录含 `tar.gz` 和 `result.json`。把整包 SHA-256、环境、版本、范围和批次登记到独立受控记录，供接收方取得并核对。

首次安装使用全量包。将包与独立摘要交给目标机运维，普通包另交与实例匹配的 `compose.env`、`runtime/` 和 `nacos/<GROUP>/`，受保护包独立交接解密凭据。基础设施缺失时，确认目标的中间件由谁准备，或按下节组装配套组件。

可部署的标准包和客户包内都有 `README.md`、`docs/operations.md` 和 `docs/target.md`，完整交付包还包含 `docs/maintenance.md` 和 `docs/ledger.md`。运维无需检出源码。解包前先按[接收步骤](./TARGET.md#1-接收并验证归档)使用可信接收脚本或 Linux 校验工具核对整包。交接时请把原包和独立摘要发给运维，并注明先验包，再阅读包内 `README.md`。

`manifest.json` 记录逐服务版本、实际平台、镜像 ID、JAR 和 Dockerfile 摘要。离线包记录 TAR 校验值，在线包附仓库原始 manifest，可从 `repoDigest` 校验到镜像 ID。每种实际平台各附一个工具镜像或固定引用。客户包内 `provenance/` 保存来源记录。文件清单和 `SHA256SUMS` 只使用包内相对路径。完整发布结果用原子目录移动公布。同一目标已有不同内容时须改用新批次。

## 发布配置与高级参数

频繁使用的参数可写入根目录的私有 [local.gradle](../../local.gradle.example)，在 `ingotRelease.environments.test` 或 `prod` 下配置对应值。单次值通过 `-P` 传入。任务执行前可用 `--dry-run` 核对服务范围、项目任务和平台选择。

| Gradle 参数 | `local.gradle` 字段 | 作用 |
|---|---|---|
| `-PingotServices=gateway,iam` | — | 根任务选择服务。首次安装省略以使用全量范围。模块任务已经指定单一服务。 |
| `-PingotPlatform=linux/arm64`、`-PingotPlatform.gateway=linux/arm64` | `platform`、`platforms.gateway` | 前者作为本次默认平台，后者针对指定服务覆盖。服务的专属设置优先于通用平台。单台目标机上的服务应采用同一原生架构。 |
| `-PingotBuildId=test-offline-001`、`-PingotOutputDir=/data/releases` | —、`ingotRelease.output.directory` | 固定源码构建编号与输出根。编号缺省时自动生成，输出默认 `output/releases/`。REUSE 继承原构建编号。 |
| `-PingotRegistry=registry.example.com`、`-PingotImmutableTags=true` | `registry`、`immutableTags` | 设置镜像引用的仓库主机名和标签保护声明。只有仓库已实施不可变标签或独占写入策略时才为推送开启。 |
| `-PingotDeliveryMode=OFFLINE`、`-PingotCustomer=alpha`、`-PingotDeliveryBatch=d001` | `delivery.mode`、`delivery.customer`、`delivery.batch` | Deliver 默认 OFFLINE。ONLINE 走推送。REUSE 按原标准包的运输方式组装。客户默认 `generic`，批次缺省时自动分配。 |
| `-PingotBasePackage`、`-PingotBasePackageSha256` | `basePackage`、`basePackageSha256` | REUSE 需要同时提供标准包原件与独立登记的完整摘要。选择同一环境任务，省略服务范围时沿用原包。 |
| `-PingotEnvDir`、`-PingotIncludeEnvironment=true` | `directory`、`delivery.includeEnvironment` | 选择准备机对应环境、启用受保护材料。先运行该环境 Setup。加密参数与示例见[受保护的客户配置](#受保护的客户配置)。 |
| `-PingotPlatformDist`、`-PingotTenantDist`、`-PingotProxyDir`、`-PingotMiddleware`、`-PingotMiddlewareDir` | `delivery` 下的同名字段，如 `platformDist` | 选配前端发布目录、同源代理模板和已核验中间件。见下节。 |
| `-PingotToolImage.arm64`、`-PingotToolImage.amd64` | — | 选用已核实的工具镜像 ID 或固定仓库摘要。默认由构建机按实际平台构建。 |

## 附加组件

从 [local.gradle.example](../../local.gradle.example) 复制所需选项，也可以通过同名的 Gradle 属性覆盖，例如 `-PingotTenantDist`、`-PingotProxyDir` 和 `-PingotMiddleware=mysql,redis`。填入一端或两端 dist，并提供同源代理模板目录。版本取 dist 旁的 `package.json` 或显式的 `-PingotPlatformVersion`、`-PingotTenantVersion`。带源映射的公开制品同样接受内容扫描。证书私钥由目标机提供。

每个自带中间件使用 `<middlewareDir>/<组件>/component.json`，默认目录为输出根下的 `components/`。由组件提供方先生成固定版本镜像、导出文件及已验证的编排、配置或初始化材料。下面是 Redis 单架构输入的字段示例，摘要需替换为实际值。

```json
{
  "name": "redis",
  "version": "8.2.0",
  "source": "redis:8.2.0-alpine",
  "compose": "compose.yml",
  "persistence": "redis-data:/data",
  "dependencies": [],
  "files": {"compose.yml": "<SHA-256>"},
  "images": [{
    "platform": "linux/arm64",
    "reference": "registry.example.com/ingot/redis:8.2.0-arm64",
    "imageId": "sha256:<config SHA-256>",
    "tar": "redis-arm64.tar",
    "sha256": "<TAR SHA-256>",
    "repoDigest": "registry.example.com/ingot/redis@sha256:<仓库 manifest SHA-256>",
    "manifest": "registry-arm64.json"
  }]
}
```

`files` 显式列出所有公共配置和 SQL。镜像放在 `images` 中，按包所需平台各提供一项。编排内单个服务默认以组件名命名，`service` 可覆盖。其 `image` 使用已声明的引用或 `${INGOT_COMPONENT_IMAGE}`。在线交付也需要可供本地扫描的 TAR，并额外提供仓库原始单架构 manifest。组装器核对其字节摘要及 config ID。只有离线归档携带 TAR。目标端按组件依赖启动，长期数据目录、逐项授权和备份要求见[完整交付手册](./MAINTENANCE.md)。

### 随包数据库与配置中心的首次准备

1. 组件供方在清单中登记镜像版本、平台、编排、初始化文件及依赖。Nacos 使用 MySQL 存储时，将 MySQL 列为前置组件。让 Nacos 数据源地址与 MySQL 的网络别名一致。环境负责人按该批次模板在目标机填写组件凭据，并核对长期数据目录。
2. DBA 为 Nacos 准备独立配置库，使用与所选 Nacos 镜像同版本的官方表结构及该库的专用账号。XXL-JOB 同样使用其版本配套的独立调度库。空机可将对应的公开 SQL 作为 MySQL 组件的只读初始化材料，交付前核对摘要。已有数据目录应先备份并由 DBA 核对当前位点。业务服务的运行账号由 DBA 按配置中的实际库名预授权。
3. Nacos 健康后，配置管理员通过实例内管理入口完成首次管理员初始化，核对 namespace ID、Group 和读写授权，保管首次凭据。配置平台可手工准备这些资源。随后从安装根重跑原命令，按新的 Nacos 差异计划发布业务 Data ID 并回读。
4. 若组件准备中断，先核对已就绪的组件、专用库位点和持久目录。修复依赖后重跑原命令，只对剩余差异审批。复用外置 MySQL 或 Nacos 时，由负责人提供同样的目标、授权和备份依据。

## 受保护的客户配置

先按 [环境手册](../../services-env/README.md#test-和-prod) 准备对应的 TEST 或 PROD 环境，确认变量、快照和 `compose.env` 已通过 Setup 检查。以下以 TEST、X25519 公钥和已核验的标准包为例。`TEST_ENV_DIR` 是包含 `env.gradle` 的仓库外目录。`RECIPIENT_FILE` 是接收方的公钥文件。准备机需要可执行的 `ingot-age`，可用 Go 1.22 或更高版本从锁定依赖构建。

```sh
./services-env/setup.sh setup --env test --env-dir "$TEST_ENV_DIR"
(cd deploy/release/tool/age && go build -trimpath -o /path/to/bin/ingot-age .)
./gradlew ingotDeliverTest -PingotDeliveryMode=REUSE \
  "-PingotBasePackage=$APPLICATION_PACKAGE" "-PingotBasePackageSha256=$TRUSTED_PACKAGE_SHA256" \
  -PingotIncludeEnvironment=true "-PingotEnvDir=$TEST_ENV_DIR" \
  "-PingotAgeTool=/path/to/bin/ingot-age" "-PingotRecipientFile=$RECIPIENT_FILE"
```

| 加密方式 | 构建机 | 目标机 |
|---|---|---|
| `PUBLIC_KEY`（默认） | `-PingotRecipientFile`，交付方只需要核对过的 age X25519 公钥 | `--identity` 指向接收方私钥 |
| `PASSPHRASE` | `-PingotEncryptionMode=PASSPHRASE` 与 `-PingotPassphraseFile`。口令文件位于检出和发布根以外，仅当前用户可读，使用单行 UTF-8，可带 LF 或 CRLF | `--passphrase-file` 指向独立交接的口令文件 |

组装器先执行只读 Check，在环境锁内将共同配置、所选服务运行文件、编排输入和对应 Nacos Data ID 流入 age。加密的私有清单关联实例、应用摘要、配置版本、客户和批次。客户归档中的 `protected/environment.tar.age` 是整份密文。普通包可在缺少客户运行材料和本机 age 时生成。

目标机断网时，REUSE 请选择离线标准包。从源码一步组装离线客户包时，将上例改为 `-PingotDeliveryMode=OFFLINE`，移除两个 `ingotBasePackage` 参数，并指定目标架构。

## 部署工具和续办

工具默认按平台从 [Dockerfile](./tool/Dockerfile) 构建。已有同版本工具时，可用前文的 `ingotToolImage` 参数指定。目标方核对整包摘要并解包，在冷机上先运行 `./deploy.sh prepare-tools`，再执行 `./deploy.sh check`。离线读取已校验的 TAR，在线按固定摘要拉取。工具运行于临时只读容器。

Linux 目标机入口支持首次安装、按服务升级、按计划回退及清理。安装根保存已验证的整套运行记录和离线恢复材料。外部核验与业务验收的续办见[目标机操作手册](./TARGET.md)。四库初装、增量、Nacos 发布、账本交接与双端前端的操作见[完整交付手册](./MAINTENANCE.md)。
