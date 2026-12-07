# Ingot 交付包组装

GitLab 发布人和目标机运维人员可按[CI 发布与运维交接](./ci/README.md)配置 Runner、交接制品、单独补传或续办 SSH 部署。

根目录的 Gradle Wrapper 从当前检出加载 Release、Assemble 和 Environment 插件。TEST、PROD 各有 Package、Publish、Deliver 三个入口。根任务默认选择六个服务。模块入口包含服务名，例如 `:ingot-service:ingot-gateway:ingotPackageGatewayTest`。也可以从根任务传入 `-PingotServices=auth,gateway`。

| 入口 | 镜像与产物 |
|---|---|
| `ingotPackageTest` | 校验并归集本批次服务与工具镜像 TAR，生成离线标准包 |
| `ingotPublishTest` | 推送到已启用不可变标签或独占写入的仓库，按摘要回读镜像 manifest，生成在线标准包 |
| `ingotDeliverTest` | 默认 OFFLINE，显式 ONLINE 时依赖 Publish。REUSE 从独立可信摘要核验已有标准包，继承其服务、版本、平台和交付方式，生成客户包 |

```sh
./gradlew ingotPackageTest -PingotServices=gateway
./gradlew :ingot-service:ingot-gateway:ingotDeliverGatewayTest -PingotCustomer=alpha
./gradlew ingotDeliverTest -PingotDeliveryMode=ONLINE -PingotRegistry=registry.example.com -PingotImmutableTags=true
./gradlew ingotDeliverProd -PingotDeliveryMode=REUSE \
  -PingotBasePackage=/data/releases/standard.tar.gz "-PingotBasePackageSha256=$TRUSTED_PACKAGE_SHA256" \
  -PingotCustomer=alpha -PingotDeliveryBatch=d001
```

用 `-PingotOutputDir` 调整输出根，用 `-PingotBuildId` 指定源码构建编号。目标在 `<环境>/<整包版本>/<构建编号>/<平台标识>/<offline 或 online>/<范围>/` 下。标准包位于 `standard/`，客户包位于 `deliveries/<客户>/<批次>/`。两个目录各含单个同名根的 `tar.gz` 和 `result.json`。把整包 SHA-256、环境、版本、范围和批次登记到独立受控记录，供接收方使用。

`manifest.json` 记录逐服务版本、实际平台、镜像 ID、JAR 和 Dockerfile 摘要。离线包记录 TAR 校验值，在线包附仓库原始 manifest，可从 `repoDigest` 校验到镜像 ID。每种实际平台各附一个工具镜像或固定引用。客户包内 `provenance/` 保存来源记录。文件清单和 `SHA256SUMS` 只使用包内相对路径。完整发布结果用原子目录移动公布。同一目标已有不同内容时须改用新批次。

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

先按 [环境手册](../../services-env/README.md) 准备目标环境。准备机需要可执行的 `ingot-age`。以 Go 1.22 或更高版本从锁定依赖构建，指定本机可执行文件的绝对路径。

```sh
(cd deploy/release/tool/age && go build -trimpath -o /path/to/bin/ingot-age .)
./gradlew ingotDeliverTest -PingotDeliveryMode=REUSE \
  "-PingotBasePackage=$APPLICATION_PACKAGE" "-PingotBasePackageSha256=$TRUSTED_PACKAGE_SHA256" \
  -PingotIncludeEnvironment=true "-PingotEnvDir=$TEST_ENV_DIR" \
  "-PingotAgeTool=/path/to/bin/ingot-age" "-PingotRecipientFile=$RECIPIENT_FILE"
```

PUBLIC_KEY 使用经核对的 age X25519 公钥。PASSPHRASE 使用 `-PingotEncryptionMode=PASSPHRASE` 和 `-PingotPassphraseFile`，文件位于检出和发布根以外，权限只授予当前用户。支持单行 UTF-8 及末尾 LF 或 CRLF。每客户单独交接口令或私钥。

组装器先执行 P1 只读 Check，在环境锁内将共同配置、所选服务运行文件、编排输入和对应 Nacos Data ID 流入 age。加密的私有清单关联实例、应用摘要、配置版本、客户和批次。客户归档中的 `protected/environment.tar.age` 是整份密文。普通包可在缺少客户运行材料和本机 age 时生成。

## 工具与阶段验证

工具默认按平台从 [Dockerfile](./tool/Dockerfile) 构建。也可通过 `-PingotToolImage.arm64` 或 `-PingotToolImage.amd64` 给出已核实的本地镜像 ID 或仓库摘要。工具需支持同一入口和文件接口。目标方先用可信本机工具验证整包摘要，解包后执行 `./deploy.sh check`。需准备工具时运行 `./deploy.sh prepare-tools`，离线读取已校验的 TAR，在线按固定摘要拉取。工具运行于临时只读容器。

P4 的 Linux 目标机入口支持在已备设施上安装六服务、按服务升级、按计划回退及清理。安装根保存已验证的整套运行记录和离线恢复材料。外部核验与业务验收的继续方式见[目标机操作手册](./TARGET.md)。四库初装、增量、Nacos 发布、账本交接与双端前端的操作见[完整交付手册](./MAINTENANCE.md)。
