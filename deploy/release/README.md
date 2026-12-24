# Ingot 构建、发版与交付

全量包按 [AUDIT_MODE](../../services-env/README.md#可选审计服务) 自动选择服务和初装材料。使用 `-PingotServices=file` 或 CI 的 `INGOT_SERVICES=file` 仅生成 File 更新包。已有实例先核对来源基线。FC1 需要同版全量编排、私有入口与两宿主，参见[文件中心部署与回退](../services/FILE-CENTER.md)。

第一次交付请先看[服务器交付手册](../../docs/guides/deployment/SERVER-DELIVERY.md)，它按步骤覆盖从填写配置到服务器安装的全过程。本页是参数、包结构和高级用法的参考。开发到部署的完整路径见[开发与离线发布操作手册](../../docs/guides/deployment/ENV-INSTRUCTIONS.md)。

GitLab 发布人和目标机运维人员可按[CI 发布与运维交接](./ci/README.md)配置 Runner、交接制品、单独补传或续办 SSH 部署。

## 审计服务范围

只需在对应环境的 `env.gradle` 中配置 `overrides { AUDIT_MODE = 'CENTRAL' }`。省略 `release.delivery.services` 和 `-PingotServices` 即可生成全量包。标准包、客户包和目标机按同一模式核验。

| 模式 | 全量服务 | 初装数据库 |
| --- | --- | --- |
| `LOCAL`（默认）、`OFF` | 7 个基础服务 | 5 个业务库 |
| `CENTRAL` | 7 个基础服务和 `ingot-audit` | 5 个业务库和 `ingot_audit` |

- **首次安装或切换模式**须用全量包和同一实例重新执行 Setup、Check 得到的配置。切换前暂停写入，退出 CENTRAL 前确认 IAM、File 待发送记录已排空。保留旧库、历史记录及实例凭据，不自动搬迁历史数据。详见[目标机操作](TARGET.md)。
- **同模式升级**只更新指定服务。CENTRAL 下 `-PingotServices=iam` 仅更新 IAM，`-PingotServices=audit` 仅更新中心。显式列出七个基础服务仍属局部更新。仅中间件或前端的包沿用实例模式。
- **复用标准包**时核对来源包 `auditMode`。未标注模式的旧版包按 LOCAL 处理。模式不匹配时重新构建。已有业务库仍需按[审计升级与回退](../../databases/README.md#审计升级与回退)核对迁移和结构历史。

## 1. 准备构建机和本机配置

1. 安装 JDK 21、Git、Docker CLI 和 Buildx，确认 Docker 守护进程可用且构建器支持要交付的平台。用 `docker info` 和 `docker buildx ls` 检查。PROD 从干净的 Git 检出构建。
2. 选定 TEST 或 PROD，在该环境的 `env.gradle` 里填写 `release` 分组：目标架构、仓库、服务范围、中间件和交付方式。文件位置和全部字段见[配置参考](../../services-env/README.md#release)。不写这一组时使用缺省值。单次调用可用同名 `-P` 参数覆盖，常用的有 `ingotPlatform`、`ingotServices`、`ingotMiddleware`、`ingotBuildId` 和 `ingotOutputDir`。逐服务指定架构可用 `-PingotPlatform.gateway=linux/arm64`。
3. 普通包可以直接构建。需要随包交付实际环境材料时，先运行同一环境的 Setup。在线发布前用 Docker 登录目标仓库，确认标签已受不可变策略保护，再填 `registry` 和 `immutableTags = true`。Registry 登录凭据由 Docker 管理。

## 2. 选择任务并执行

有 IDEA 时，同步根 Gradle 工程，在右侧 **Gradle → Tasks → ingot** 双击 `ingotDeliverTest` 或 `ingotDeliverProd`。交付内容取自该环境的 `env.gradle`，不需要在运行配置里传参数。

只用终端时，在仓库根调用 Wrapper 执行同一个任务。macOS/Linux 用 `./gradlew`，Windows PowerShell 或 CMD 用 `.\gradlew.bat`。自动化和 CI 可以不建 `env.gradle`，全部用 `-P` 参数。

| 目的 | TEST 任务 | PROD 任务 | 结果 |
|---|---|---|---|
| 生成交付包 | `ingotDeliverTest` | `ingotDeliverProd` | 按 `release.delivery` 生成可部署的交付包，可包含服务、中间件、前端和受保护配置。OFFLINE 带上 Package，ONLINE 带上 Publish，REUSE 复用已核验标准包 |
| 只出离线标准包 | `ingotPackageTest` | `ingotPackageProd` | 构建并导出服务和工具镜像，生成带镜像 TAR 的标准包。不含中间件和前端 |
| 只出在线标准包 | `ingotPublishTest` | `ingotPublishProd` | 推送镜像并回读仓库摘要，生成在线标准包 |

后两个任务不在 `ingot` 分组里，IDEA 显示在 **Tasks → other**，主要给 CI 使用。任务之间的依赖见[任务说明](../../ingot-plugin/README.md#任务依赖)。

### 最小离线发布

1. 确认目标 TEST 主机的架构。下面用 Linux amd64 举例，ARM64 目标使用 `linux/arm64`。保持全量范围供首次安装。
2. 从仓库根运行以下命令。平台也可以写在 `env.gradle` 的 `release.platform`，之后在 IDEA 的 **Tasks → other** 双击 `ingotPackageTest`。

```bash
./gradlew ingotPackageTest -PingotPlatform=linux/amd64 -PingotBuildId=test-offline-001
```

3. 命令成功后，从输出的 `制品` 和 `SHA-256` 行取件，或到 `output/releases/test/<版本>/test-offline-001/amd64/offline/full/standard/` 查看归档和 `result.json`。
4. 将原归档、配套的目标环境材料和独立登记的摘要交接给运维。运维按[目标机步骤](./TARGET.md)验包，解包后从根目录的 `README.md` 进入包内操作说明。

### 单服务、只交付中间件、客户包与在线发布

以下命令对应独立场景，按本次目标选择执行。同样的选择也可以写进 `env.gradle` 的 `release.delivery`。

```sh
./gradlew ingotDeliverTest -PingotServices=iam
./gradlew ingotDeliverTest -PingotServices=iam -PingotMiddleware=mysql
./gradlew ingotDeliverTest -PingotServices=none -PingotMiddleware=mysql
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

以上仓库名、客户名和路径需替换为实际值。`-PingotServices=none` 表示不带任何服务，只交付所选的中间件或前端，包范围记为 `components`。这种包不含环境材料，服务器上用 `upgrade` 安装，且要求已有验证过的安装。执行前可加 `--dry-run` 查看 Gradle 任务依赖。

## 3. 取件和部署

默认从 `output/releases/` 取件。输出根可在 `local.gradle` 的 `ingotLocal.releaseOutput` 长期指定，或用 `-PingotOutputDir` 单次调整。产物在 `<环境>/<整包版本>/<构建编号>/<平台标识>/<offline 或 online>/<范围>/` 下。标准包位于 `standard/`，客户包位于 `deliveries/<客户>/<批次>/`。一次成功的对应目录含 `tar.gz` 和 `result.json`。把整包 SHA-256、环境、版本、范围和批次登记到独立受控记录，供接收方取得并核对。

使用 `ingotDeliverTest` 或 `ingotDeliverProd` 时，在 `release.delivery` 启用 `includeEnvironment = true`，按[加密随包说明](#受保护的客户配置)指定接收方。包内 `deploy.sh`、[独立 Compose 和 Swarm](../services/README.md#加密交付) 均可自动安装所选服务的数据库字段密钥。普通包首次部署 IAM 或 Member 时需另行交接本服务文件到 `INGOT_FIELD_KEY_DIR`。

首次安装使用全量包。将包与独立摘要交给目标机运维，普通包另交与实例匹配的 `compose.env`、`runtime/` 和 `nacos/<GROUP>/`，受保护包独立交接解密凭据。基础设施缺失时，确认目标的中间件由谁准备，或按下节组装配套组件。

可部署的标准包和客户包内都有 `README.md`、`docs/operations.md` 和 `docs/target.md`，完整交付包还包含 `docs/maintenance.md` 和 `docs/ledger.md`。运维无需检出源码。解包前先按[接收步骤](./TARGET.md#1-接收并验证归档)使用可信接收脚本或 Linux 校验工具核对整包。交接时请把原包和独立摘要发给运维，并注明先验包，再阅读包内 `README.md`。

`manifest.json` 记录逐服务版本、实际平台、镜像 ID、JAR 和 Dockerfile 摘要。离线包记录 TAR 校验值，在线包附仓库原始 manifest，可从 `repoDigest` 校验到镜像 ID。每种实际平台各附一个工具镜像或固定引用。客户包内 `provenance/` 保存来源记录。文件清单和 `SHA256SUMS` 只使用包内相对路径。完整发布结果用原子目录移动公布。同一目标已有不同内容时须改用新批次。

### Docker Desktop 上的镜像摘要

Docker Desktop 使用 containerd 镜像存储时，`docker image inspect` 返回的 `.Id` 可能是清单或多平台索引的摘要。用 `docker commit` 制作的工具镜像还可能缺少 `Descriptor.annotations["config.digest"]`。准备机可以保持现有存储设置。

| 标识 | 来源与用途 |
|---|---|
| `localId` | 准备机本地 ID，用于锁定本批次标签。用 `-PingotToolImage.arm64` 或 `-PingotToolImage.amd64` 选用本机预制工具时，传入对应的完整本机 ID。 |
| `imageId` | 配置文件原始字节的 SHA-256。交付清单、工具清单和在线仓库清单中的 `config.digest` 按此值核对。 |
| `repoDigest` | 在线发布后固定的仓库引用，绑定原始镜像清单。 |

打包时插件校验 `docker image save` 导出的归档。经典存储直接核对配置摘要。若本机 ID 指向清单或索引，插件核对归档根、对应清单和配置字节，索引中目标平台必须唯一。存在配置摘要注解时也要一致。离线 TAR 文件本身另有独立的 SHA-256。

若旧版在首次导出工具时报告“镜像配置摘要错误”，升级插件后可用原参数重试，前提是来源、构建输入、标签与本机镜像均未变化。仍有差异时先核实所选平台、工具来源和本地标签。输入变更后用新构建编号重新打包。保留已有记录和归档，勿手改 `imageId` 或跳过摘要检查。

## 发布配置与高级参数

常用选项写在该环境 `env.gradle` 的 `release` 分组，单次值通过 `-P` 传入并优先于文件。任务开头会打印本次读取的配置文件路径。执行前可用 `--dry-run` 核对服务范围、项目任务和平台选择。

| Gradle 参数 | `release` 字段 | 作用 |
|---|---|---|
| `-PingotServices=gateway,iam`、`-PingotServices=none` | `delivery.services` | 选择服务。首次安装省略以使用全量范围。`none` 或 `[]` 表示不带服务。 |
| `-PingotPlatform=linux/arm64`、`-PingotPlatform.gateway=linux/arm64` | `platform`、`platforms.gateway` | 前者作为本次默认平台，后者针对指定服务覆盖。服务的专属设置优先于通用平台。单台目标机上的服务应采用同一原生架构。 |
| `-PingotBuildId=test-offline-001`、`-PingotOutputDir=/data/releases` | —、`local.gradle` 的 `ingotLocal.releaseOutput` | 固定源码构建编号与输出根。编号缺省时自动生成，输出默认 `output/releases/`。REUSE 继承原构建编号。 |
| `-PingotRegistry=registry.example.com`、`-PingotImmutableTags=true` | `registry`、`immutableTags` | 设置镜像引用的仓库主机名和标签保护声明。只有仓库已实施不可变标签或独占写入策略时才为推送开启。 |
| `-PingotDeliveryMode=OFFLINE`、`-PingotCustomer=alpha`、`-PingotDeliveryBatch=d001` | `delivery.mode`、`delivery.customer`、`delivery.batch` | Deliver 默认 OFFLINE。ONLINE 走推送。REUSE 按原标准包的运输方式组装。客户默认 `generic`，批次缺省时自动分配。 |
| `-PingotBasePackage`、`-PingotBasePackageSha256` | `basePackage`、`basePackageSha256` | REUSE 需要同时提供标准包原件与独立登记的完整摘要。选择同一环境任务，省略服务范围时沿用原包。 |
| `-PingotEnvRoot`、`-PingotIncludeEnvironment=true` | —、`delivery.includeEnvironment` | 前者单次指定环境根目录，后者启用受保护材料。先运行该环境 Setup。加密参数与示例见[受保护的客户配置](#受保护的客户配置)。 |
| `-PingotMiddleware=mysql,redis`、`-PingotMiddlewareDir` | `delivery.middleware`、`delivery.middlewareDir` | 选择随包中间件。不填目录时自动导出，见下节。 |
| `-PingotPlatformDist`、`-PingotTenantDist`、`-PingotProxyDir`、`-PingotFrontendTrust` | `delivery` 下的同名字段，如 `platformDist` | 选配前端发布目录和同源代理模板。见下节。 |
| `-PingotToolImage.arm64`、`-PingotToolImage.amd64` | — | 选用已核实的工具镜像 ID 或固定仓库摘要。默认由构建机按实际平台构建。 |

## 附加组件

在 `release.delivery` 填写所需选项，也可以通过同名的 Gradle 属性覆盖，例如 `-PingotTenantDist`、`-PingotProxyDir` 和 `-PingotMiddleware=mysql,redis`。前端填入一端或两端 dist，并提供同源代理模板目录与 `frontendTrust` 策略文件。版本取 dist 旁的 `package.json` 或显式的 `-PingotPlatformVersion`、`-PingotTenantVersion`。带源映射的公开制品同样接受内容扫描。证书私钥由目标机提供。

### 目标前端构建

容器化交付先在 ingot-admin 选择站点并执行 `pnpm pack:test` 或 `pnpm pack:prod`，显式发布仓库使用 `pnpm web:push`。后端交付选择 `webBundle`、`webSha256`、`frontendTrust` 三项，去掉手工 dist、proxyDir 与分端版本。命令行示例只组装前端组件，需已有后端基线。首装整套服务时去掉 `-PingotServices=none` 并按本手册准备后端所需材料。

```bash
./gradlew ingotDeliverTest -PingotDeliveryMode=OFFLINE -PingotPlatform=linux/amd64 \
  -PingotServices=none -PingotWebBundle="${WEB_DIR:?}" \
  -PingotWebSha256="${WEB_SHA256:?}" -PingotFrontendTrust="${POLICY:?}"
```

文件中心启用时使用同版 Web 包，核对 `frontend/nginx/` 内的 file.h1.conf、file-entry.js、file.locations.conf、edge.inc、file.private.conf.template 与 tools 下的生成器和 site_profile.py。旧包不补拷本机文件，应使用匹配的整包和独立核准的摘要。文件代理证书和 proof.inc 由站点提供。

webBundle 指向含 web.json 的绝对目录，webSha256 来自独立核准渠道。OFFLINE 接受 pack，ONLINE 接受 push，目标架构须匹配。使用 ingot-admin 的第 3 版 web.json，入口脚本、镜像索引、运维镜像、样例和手册均由前端提供，按清单校验并组装到 frontend/。Gradle 不执行随包脚本。核验整包后按 `frontend/README.md` 操作，在该目录运行 `bash deploy.sh`。`components.proxy.web` 登记清单摘要 sha256 和入口摘要 launcherSha256。单独发布前端可直接使用其 pack，无需联合组装。入口独立启用和回退，原有后端部署不会自动替换客户的证书、代理或 Nacos。

以下步骤保留给独立 dist 交付，容器打包命令已自动在构建进程中注入同一公开策略。

1. 从独立的可信渠道核对目标环境、最低可接受清单世代及一至两把 P-256 根公钥的 SHA-256。把公钥按约定顺序写入独立 JSON 文件。下例占位符替换为标准 Base64 编码的 SPKI，禁止加入私钥。最低世代不得低于站点已确认的下限。
2. 在临时的前端检出内生成 `packages/shared/src/crypto/trust.ts`，对照独立记录核对命令输出的公钥指纹。先重建共享包与主题，再构建需要交付的应用。丢弃临时检出，不把客户输入提交到前端仓库。
3. 在后端 `release.delivery` 指定 `frontendTrust`、`proxyDir` 以及所需的 `platformDist` 或 `tenantDist`。交付预检从暂存副本逐端检查 JS 中的运行时常量、根集合、环境和世代。含受保护配置时，在同一个环境快照内复核根集合及签名清单世代。仅交付前端时，发布方需要另行核对在用后端清单。
4. 交接时对照 `manifest.json` 的 `components.<端>.h2` 与前端来源、目录摘要。目标环境仍需用全新站点存储验证签名、跨环境拒绝和最低世代，回退时沿用同一安全下限。静态检查不能替代目标环境验证。

```json
{
  "environment": "test",
  "minimumGeneration": 1,
  "roots": ["<目标根公钥的标准 Base64 SPKI>"]
}
```

在后端仓库根目录执行以下命令，`FRONTEND` 指向已安装锁定依赖的临时前端检出，`POLICY` 指向已核对的策略文件。

```bash
python3 deploy/release/frontend-trust.py "${POLICY:?}" > "${FRONTEND:?}/packages/shared/src/crypto/trust.ts" &&
(
  cd "$FRONTEND" &&
  pnpm build:packages && pnpm build:themes &&
  pnpm --filter @ingot/admin-app --filter @ingot/admin-platform-app build
)
```

### 随仓库提供的中间件

`mysql`、`redis`、`minio`、`nacos` 的版本和镜像登记在 [deploy/middleware/components.json](../middleware/components.json)，编排、变量模板和初始化文件在 [deploy/middleware](../middleware) 下的同名目录。在 `delivery.middleware` 里选中后，交付任务自动完成导出：

1. 按所选服务的实际平台集合拉取镜像。REUSE 沿用可信标准包内的平台，只交付组件时使用本次通用平台。准备机架构可以和目标不同。需要先 `docker login`。
2. 导出镜像 TAR，记录镜像 ID、TAR 摘要和仓库摘要，放到 `<发布输出>/components/<组件>/`。
3. 同一版本、同一平台已经导出且摘要一致时跳过，所以只有第一次和版本变化后会重新拉取。

升级某个中间件时，修改 `components.json` 里它的 `version` 和 `image` 并提交，下次交付会重新导出。想提前拉好镜像，可以单独运行 `ingotExportMiddlewareTest` 或 `ingotExportMiddlewareProd`。

清单内的镜像是上游发布的公共镜像，导出时核对镜像 ID、平台、各层摘要和归档结构，不做层内文件的秘密扫描。

### 自行准备的组件

`xxl-job`，或需要使用其他来源的中间件镜像时，把 `delivery.middlewareDir` 指向自行准备的目录，交付任务不再自动导出。每个组件使用 `<middlewareDir>/<组件>/component.json`。由组件提供方先生成固定版本镜像、导出文件及已验证的编排、配置或初始化材料。这类镜像会接受完整的内容扫描。下面是 Redis 单架构输入的字段示例，摘要需替换为实际值。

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
3. 全新随包 MySQL 和 Nacos 可按[初装手册](./MAINTENANCE.md)用 `--bootstrap` 和单独交接的管理员凭据完成首次设置。手工操作时，等 Nacos 健康后通过实例内管理入口完成首次管理员初始化，核对 namespace ID、Group 和读写授权，保管首次凭据。配置平台可手工准备这些资源。随后从安装根重跑原命令，按新的 Nacos 差异计划发布业务 Data ID 并回读。
4. 若组件准备中断，先核对已就绪的组件、专用库位点和持久目录。修复依赖后重跑原命令，只对剩余差异审批。复用外置 MySQL 或 Nacos 时，由负责人提供同样的目标、授权和备份依据。

## 受保护的客户配置

先按 [环境手册](../../services-env/README.md#test-和-prod) 准备对应的 TEST 或 PROD 环境，确认变量、快照和 `compose.env` 已通过 Setup 检查。以下以 TEST、X25519 公钥和已核验的标准包为例，环境位于缺省的环境根目录。`RECIPIENT_FILE` 是接收方的公钥文件。这些选项也可以写进 `release.delivery` 的 `includeEnvironment`、`recipientFile`。准备机需要可执行的 `ingot-age`，从仓库锁定的依赖构建，最低 Go 1.26.0。建议准备机和 CI 与部署工具镜像使用相同的 Go 1.27.5。目标机无需安装 Go。

接收方使用 age 1.4 创建新密钥时，执行 `age-keygen -pq=false -o identity.txt` 生成 X25519 身份，再执行 `age-keygen -y identity.txt > recipient.agepub` 导出公钥。交付方只接收并核对公钥。已有 X25519 身份可以继续使用。

更新工具时，同时替换准备机和 CI 指向的可执行文件。为每个目标架构用新的构建编号重建标准包。使用预制工具镜像时核对新镜像摘要。REUSE 会沿用原标准包中的工具，不能用它更新包内的解密程序。

```sh
./services-env/setup.sh setup --env test
(cd deploy/release/tool/age && go mod download && go mod verify && go build -mod=readonly -trimpath -o /path/to/bin/ingot-age .)
./gradlew ingotDeliverTest -PingotDeliveryMode=REUSE \
  "-PingotBasePackage=$APPLICATION_PACKAGE" "-PingotBasePackageSha256=$TRUSTED_PACKAGE_SHA256" \
  -PingotIncludeEnvironment=true \
  "-PingotAgeTool=/path/to/bin/ingot-age" "-PingotRecipientFile=$RECIPIENT_FILE"
```

| 加密方式 | 构建机 | 目标机 |
|---|---|---|
| `PUBLIC_KEY`（默认） | `-PingotRecipientFile`，交付方只需要核对过的 age X25519 公钥 | `--identity` 指向接收方私钥 |
| `PASSPHRASE` | `-PingotEncryptionMode=PASSPHRASE` 与 `-PingotPassphraseFile`。口令文件位于检出和发布根以外，仅当前用户可读，使用单行 UTF-8，可带 LF 或 CRLF | `--passphrase-file` 指向独立交接的口令文件 |

组装器先执行只读 Check，在环境锁内将共同配置、所选服务运行文件、编排输入、对应 Nacos Data ID 和字段密钥直接写入 age 加密流。加密的私有清单关联实例、应用摘要、配置版本、客户和批次。客户归档中的 `protected/environment.tar.age` 是整份密文。普通包可在缺少客户运行材料和本机 age 时生成。

| 本次选中的服务 | 密文内的字段密钥 |
|---|---|
| 全量或同时选择 IAM 和 Member | `field-keys/iam.json` 和 `field-keys/member.json` |
| 只含其中一个，其他服务任意 | 仅该服务的 JSON |
| 其他服务 | 无 |

公开清单 `environmentMaterial.fieldKeys` 仅列服务名。每份文件的摘要参与密文内的配置版本校验。交付方要确认收件人有权读取全部所选服务的字段密钥。只授权单个服务时分包交付，解密身份与归档分开保管。密文不包含准备机 `secrets.json` 或全量备份。仅交付中间件或前端时关闭 `includeEnvironment`。

使用支持 `versions.fieldKeys = 1` 的部署工具。REUSE 遇到不支持该能力的旧工具时，用新版源码和新的构建编号重建标准包，再生成客户包。已接管字段密钥的实例后续更新也要使用新版工具。使用单机 `deploy.sh` 首次从外置挂载切换时先按原件交付，两者比对通过后再单独轮换。详见[目标机操作](./TARGET.md#2-准备本实例配置)。

目标机断网时，REUSE 请选择离线标准包。从源码一步组装离线客户包时，将上例改为 `-PingotDeliveryMode=OFFLINE`，移除两个 `ingotBasePackage` 参数，并指定目标架构。

## 独立部署入口

同一份受保护客户包可用于单机安装流程，或用于已有数据库和 Nacos 的[独立部署](../services/README.md#加密交付)。验包并执行 `./deploy.sh prepare-tools` 后，选择 `services/standalone-deploy.sh` 或 Manager 上的 `services/swarm-deploy.sh`，先 `check` 再 `deploy`，两次传入 `--release-dir`、`--state-dir` 和解密文件。Compose 保存分服务私有文件，Swarm 使用版本化 Docker Secret。两者均只读挂载本服务的密钥。不要对同一套服务混用多个入口。复用标准包时核对是否含有 `services/direct_delivery.py`、`services/direct_material.py` 和配套脚本，缺失时重建标准包。

## 部署工具和续办

工具默认按平台从 [Dockerfile](./tool/Dockerfile) 构建。已有同版本工具时，可用前文的 `ingotToolImage` 参数指定。目标方核对整包摘要并解包，在冷机上先运行 `./deploy.sh prepare-tools`，再执行 `./deploy.sh check`。离线读取已校验的 TAR，在线按固定摘要拉取。工具运行于临时只读容器。

Linux 目标机入口支持首次安装、按服务升级、按计划回退及清理。安装根保存已验证的整套运行记录和离线恢复材料。外部核验与业务验收的续办见[目标机操作手册](./TARGET.md)。数据库初装、增量、Nacos 发布、账本交接、空实例 `--bootstrap` 与双端前端的操作见[完整交付手册](./MAINTENANCE.md)。
