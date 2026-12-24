# Ingot 开发与离线发布操作手册

首次 Setup 前先[选择传输与数据库加密套件](../../../services-env/README.md#选择与切换加密套件)。h2 传输模板默认使用 RSA + AES，IAM 与 Member 的[数据库字段加密](./FIELD-CRYPTO.md)默认使用 SM4。已有环境按同一入口分别查阅轮换步骤。

Setup 统一准备两个服务的字段密钥环。Init 先检查，开启自动备份后两份文件随环境一并加密归档。TEST、PROD 启用加密随包交付后，单机部署会自动安装并按服务只读挂载。

- [DEV 初始化与首次启动](#dev-初始化与首次启动)
- [构建离线包](#构建离线包)
- [找到产物并交接](#找到产物并交接)
- [在离线目标机安装](#在离线目标机安装)

## DEV 初始化与首次启动

### 1. 选择环境并生成配置

准备 JDK 21 和 Git。有 IDEA 时导入仓库根 Gradle 工程，在右侧 **Gradle → Tasks → ingot** 双击任务。终端命令从仓库根运行。

| 操作 | IDEA / Gradle 任务 | macOS / Linux | Windows PowerShell |
|---|---|---|---|
| 生成或更新运行材料，完成后自动校验 | `ingotSetupDev` | `./services-env/setup.sh` | `.\services-env\setup.bat` |
| 按 `initialize` 初装空库、发布 Nacos 或启用空账本 | `ingotInitDev` | `./services-env/setup.sh init --env dev` | `.\services-env\setup.bat init --env dev` |
| [密钥健康报告与终端向导](../../../services-env/README.md#密钥日常操作) | `ingotSecretsDev`（只读） | `./services-env/setup.sh secrets --env dev` | `.\services-env\setup.bat secrets --env dev` |
| [盘点密钥与凭据](./SECRETS-INVENTORY.md) | `ingotSecretsInventoryDev`（在 Tasks → other） | `./services-env/setup.sh inventory --env dev` | `.\services-env\setup.bat inventory --env dev` |
| 只读复查当前配置与生成材料 | `ingotCheckDev`（在 Tasks → other） | `./services-env/setup.sh check --env dev` | `.\services-env\setup.bat check --env dev` |

首次运行 Setup 会创建私有的 `services-env/env.gradle` 并显示「待填写」，IDEA 此时可能显示 `BUILD FAILED`。在 [env.gradle 模板](../../../services-env/env.gradle.example) 里核对字段，编辑实际配置后重跑原入口，直到显示「已完成」。之后只有接入信息变化时才需要改 `env.gradle` 并重跑，模式保持不变，实例密钥也不变。

| 参数 | 什么时候填 |
|---|---|
| `mode = 'IMPORT'` | 接入团队或已有环境。向环境负责人取得匹配的运行文件、字段密钥和 Nacos 导出。 |
| `importDir` | 同时含 `runtime/`、`field-keys/` 和 `nacos/DEV_GROUP/` 的导出根。材料分开时改填 `runtimeDir` 与 `configDir`，后者直接指向 `DEV_GROUP`。这些相对路径以 `env.gradle` 所在目录为基准。 |
| `mode = 'NEW'` | 准备全新、独立的 DEV 和数据库。先确认 MySQL、Redis、Nacos 与 MinIO 的地址和凭据。仓库的 [单机中间件编排](../../../deploy/middleware/standalone/docker-compose.standalone.yml) 可供本地准备时参考。 |
| `nacos` | `serverAddr` 填实际可达的地址，例如单节点的 `localhost:8848`。`namespace` 使用实际 namespace ID。`username`、`password` 使用获授权的账号。 |
| `mysql`、`redis`、`minio` | NEW 填 MySQL 用户名和密码、Redis 密码，以及 MinIO 的 `accessKey` 和 `secretKey`。IMPORT 按需补齐来源缺项。连接地址或端口与模板不同时显式填写。比如单机编排的 MinIO API 默认暴露 9000，此时填 `endpoint = 'http://localhost:9000'`。 |
| `mysql.iamDatabase`、`authDatabase`、`memberDatabase`、`securityDatabase`、`fileDatabase` | 分别设置各服务的库名。NEW 省略字段时使用 `ingot_iam`、`ingot_auth`、`ingot_member`、`ingot_security`、`ingot_file`。已有环境省略时沿用原库名。 |
| `idea`、`overrides` | 默认生成 Spring Boot 运行项，可切为 `APPLICATION` 或置 `enabled = false`。允许的额外变量放入 `overrides`，例如 `IAM__SERVER_PORT = 5200`。 |
| `confirmSource` | 仅在 Setup 提示已导入来源变化时，核对新来源后填入提示的摘要，再运行 Setup。 |
| `fieldCrypto` | [可选配置](../../../services-env/README.md#fieldcrypto)。已有独立密钥时用原 scope 和 sourceDir 接管，重复执行不会换钥。 |
| `initialize` | 可选。选择要初装的库、是否发布 Nacos、是否启用空账本。不写这一组时不连接数据库或 Nacos。改完配置先 Setup，再运行 init。全部字段见[环境参数说明](../../../services-env/README.md#initialize)。 |

自己创建 `env.gradle` 时也按实际实例选择模式。全新独立的本机 DEV 用 NEW，向已在使用的团队环境接入用 IMPORT。详细字段及预制材料见[环境参数说明](../../../services-env/README.md#高级配置与参数)。

接入团队环境时，若导出材料已包含全部接入值，只需在 `services-env/env.gradle` 填写以下配置，再重跑 Setup。

```groovy
ingotEnvironment {
    mode = 'IMPORT'
    importDir = '/path/to/team-dev'
}
```

生成结果位于 `services-env/dev/`。`field-keys/` 是两个服务的私有文件。IDEA 已注入各自路径。`runtime/common.env` 和对应服务的 `runtime/<服务>.env` 供启动进程使用。`nacos/DEV_GROUP/` 是待核对的快照。`inputs.env` 由工具生成，配置变更编辑 `env.gradle` 后重新 Setup。实际配置、运行文件、IDEA 运行项与稳定密钥均含私有信息。按环境手册备份并保留成套来源。 [详细环境手册](../../../services-env/README.md)

### 2. 核对依赖并启动

1. **接入团队环境**时，向负责人确认实际 Nacos namespace、`DEV_GROUP`、数据库、Redis、MinIO 和账本已准备。已有环境直接使用已就绪的设施。
2. **全新独立 DEV** 先运行 Setup 生成快照和运行文件，再按 `initialize` 执行 `ingotInitDev`。它读取已生成的运行文件，初装所选空库、发布缺失或相同的 Nacos Data ID，并对空账本执行 initialize 和 promote。结构或配置不一致时停止，不删除已有库。账本拓扑读取 `in-database.yml` 的 `storage-mode`，三个环境都可以选择 `standalone` 或 `group-replication`。TEST 和 PROD 初装 IAM 必须填写 `initialize.platformPassword`。空库脚本位于 `databases/init/`。不要手工执行会删除重建的 `ingot_iam.sql`。 [数据库初始化](../../../databases/README.md) · [环境参数](../../../services-env/README.md#initialize) · [Nacos 配置](../../../nacos/README.md) · [Auth 账本](../../../databases/auth/README.md)
3. 在 IDEA 刷新项目，进入 **Services → Spring Boot**，选择生成的 `Ingot DEV auth`、`iam`、`member`、`security`、`file`、`bff` 和 `gateway`，按需 Run 或 Debug。若选择了 `APPLICATION`，在 Services 中使用 Application 分组。

终端也可以启动单个服务。以下示例在 macOS/Linux 从仓库根执行，需要 Python 3，用项目的 dotenv 解析器读取 common 和 gateway 文件。按[审计模式](../../../services-env/README.md#可选审计服务)联调时为每个服务传入对应的服务名和 `bootRun` 任务全路径，分别启动。Gateway、BFF 和可选的 Audit 的任务位于各自项目（CENTRAL 先运行 `:ingot-service:ingot-audit:bootRun`），Auth、IAM、Member、Security、File 位于各自的 `ingot-<服务>-provider` 子项目。

```bash
python3 - gateway :ingot-service:ingot-gateway:bootRun <<'PY'
import os
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path("deploy/services").resolve()))
from runtime_env import read_env

service, task = sys.argv[1:]
runtime = Path("services-env/dev/runtime")
env = {**os.environ, **read_env(runtime / "common.env"), **read_env(runtime / f"{service}.env")}
wrapper = Path("gradlew.bat" if os.name == "nt" else "gradlew").resolve()
raise SystemExit(subprocess.call([str(wrapper), task, "--args=--spring.profiles.active=dev"], env=env))
PY
```

Windows 用 Git Bash 可运行同一示例。dotenv 文件按字面量读取，请勿用 `source` 执行。

联调时先确认健康检查为 `UP`，再走实际业务入口验证。业务网关默认地址是 `http://localhost:7980`。使用管理端口检查下表，端口覆盖后以实际配置为准。

| 服务 | 默认业务端口 | 默认管理端口及探针 |
|---|---:|---|
| Auth | 5100 | 6100 `/actuator/health/readiness` |
| IAM | 5200 | 6200 `/actuator/health/readiness` |
| Member | 5300 | 6300 `/actuator/health` |
| Security | 5050 | 6050 `/actuator/health` |
| File | 5500 | 6500 `/actuator/health` |
| BFF | 5400 | 6400 `/actuator/health` |
| Gateway | 7980 | 8798 `/actuator/health` |

File 进程健康后仍须按[文件中心部署与回退](../../../deploy/services/FILE-CENTER.md)配置私有文件通道。使用默认端口时，运行 `curl -fsS http://localhost:8798/actuator/health` 可检查 Gateway。

## 构建离线包

以下使用 **TEST、Linux amd64、首次安装的全量包** 演示。在有 JDK 21、Git、Docker 和 Buildx 的构建机打包，再把归档带入隔离网。构建机本身断网时，要提前准备 Wrapper、Gradle 依赖缓存以及所需基础镜像。目标机为 ARM64 时选择 `linux/arm64`。PROD 构建使用干净 Git 检出，按实际目标选择 `Prod` 任务。

### 1. 选择任务

| 任务 | 用途 |
|---|---|
| `ingotSetupTest` / `ingotCheckTest` | 准备或只读检查 TEST 运行配置。普通离线标准包可以先构建。实际部署前仍须备好目标环境的配置。PROD 使用对应的 `Prod` 任务。 |
| `ingotPackageTest` | 生成离线标准包，包含[当前模式全部服务](../../../deploy/release/README.md#审计服务范围)或所选服务及部署工具的镜像 TAR、清单和部署脚本。首次安装使用全量包。 |
| `ingotDeliverTest` | 生成交付包，内容取 TEST `env.gradle` 的 `release.delivery`。`OFFLINE` 在本次构建标准包后组装。`REUSE` 从已核验的标准包组装。可附加前端、中间件或受保护配置，也可以只交付个别服务或只交付中间件。 |
| `ingotPublishTest` | 推送到镜像仓库并生成在线标准包。离线目标选择 `Package` 或走离线标准包的 `Deliver`。 |

按步骤操作的说明见[服务器交付手册](./SERVER-DELIVERY.md)。在 IDEA 的 **Tasks → ingot** 双击 `ingotSetupTest`、`ingotDeliverTest`，`ingotCheckTest`、`ingotPackageTest` 和 `ingotPublishTest` 在 **Tasks → other**。目标架构、仓库和交付内容写在 TEST `env.gradle` 的 `release` 分组，字段见[配置参考](../../../services-env/README.md#release)。TEST、PROD 的 `env.gradle` 位于环境根目录的 `test`、`prod` 子目录，缺省是仓库同级的 `../ingot-env`，可在 [local.gradle](../../../local.gradle.example) 里改到别处。一次性参数用 `-P` 传入。无 IDEA 时用仓库的 Wrapper。Windows 将 `./gradlew` 换为 `.\gradlew.bat`。

```bash
./gradlew ingotPackageTest -PingotPlatform=linux/amd64 -PingotBuildId=test-offline-001
```

需要在同一次构建中组装客户包时，执行 `Deliver OFFLINE`。

```bash
./gradlew ingotDeliverTest -PingotDeliveryMode=OFFLINE -PingotPlatform=linux/amd64 \
  -PingotBuildId=test-offline-002 -PingotCustomer=customer-a -PingotDeliveryBatch=001
```

已有离线标准包时，设置 `STANDARD_PACKAGE` 为原归档路径，`STANDARD_SHA256` 为独立登记的摘要，再执行 `Deliver REUSE`。客户包继承原包的构建编号、架构和服务范围。 [客户包和受保护配置](../../../deploy/release/README.md#受保护的客户配置)

```bash
./gradlew ingotDeliverTest -PingotDeliveryMode=REUSE \
  "-PingotBasePackage=$STANDARD_PACKAGE" "-PingotBasePackageSha256=$STANDARD_SHA256" \
  -PingotCustomer=customer-a -PingotDeliveryBatch=002
```

### 2. 按需指定参数

| 参数或配置 | 用途 |
|---|---|
| `-PingotPlatform=linux/amd64` | 容器目标架构，与目标机和 Docker Engine 一致。也可用 `linux/arm64`。 |
| `-PingotServices=gateway,iam` | 指定更新的服务范围，对应 `release.delivery.services`。全量首次安装省略此参数。`-PingotServices=none` 表示只交付中间件或前端。 |
| `-PingotMiddleware=mysql,redis` | 随包带上的中间件，对应 `release.delivery.middleware`。交付任务按目标架构自动导出。 |
| `-PingotBuildId=test-offline-001` | 构建编号，可省略自动生成。新一轮源码构建使用新编号。 |
| `-PingotOutputDir=/srv/release-output` | 调整产物根目录。默认 `output/releases/`，相对路径以仓库根为准。 |
| `-PingotDeliveryMode=OFFLINE` 或 `REUSE` | 仅用于 Deliver。REUSE 同时提供 `-PingotBasePackage` 和 `-PingotBasePackageSha256`，并选择与标准包一致的 TEST 或 PROD 任务。 |
| `-PingotCustomer`、`-PingotDeliveryBatch` | 标识客户及本次交付批次。可选的前端和中间件参数见[交付手册](../../../deploy/release/README.md#附加组件)。 |
| `--env-root` 或 `-PingotEnvRoot` | 单次指定环境根目录，其下固定 `test`、`prod` 子目录。环境脚本用 `--env-root`，Gradle 任务用 `-PingotEnvRoot`。长期使用可在 `local.gradle` 填 `ingotLocal.environmentRoot`。 |

想先查看会执行哪些任务时，追加 Gradle 的 `--dry-run`。它只展示任务图。

## 找到产物并交接

打包成功后，终端会打印成品归档路径及 SHA-256，目录里的 `result.json` 同样有 `archive` 和 `sha256`。上面两个命令在默认产物目录下分别生成：

```text
output/releases/test/<版本>/test-offline-001/amd64/offline/full/standard/
output/releases/test/<版本>/test-offline-002/amd64/offline/full/deliveries/customer-a/001/
```

每个制品目录有一个 `.tar.gz` 和一个 `result.json`。交付时保留原归档并登记环境、版本、构建编号、范围和整包 SHA-256。接收方从独立可信渠道取得摘要，再核对收到的原包。客户交付任务使用 `deliveries/` 下的归档。

可部署产物自带根目录 `README.md`、`docs/target.md` 和其他运维说明。接收方验包后可以直接照包内说明操作。 [接收与验包](../../../deploy/release/TARGET.md#1-接收并验证归档)

- **字段密钥**随加密包按服务交付，单机安装和[独立 Compose](../../../deploy/services/README.md#加密交付)自动安装并只读挂载，Swarm Manager 创建分服务的 Docker Secret。普通包初装时将 `iam.json` 和 `member.json` 分别受控交接到 `INGOT_FIELD_KEY_DIR`。详见[字段密钥手册](./FIELD-CRYPTO.md#test-和-prod-加密交付)。
- **普通包**。在准备机上执行 `./services-env/setup.sh setup --env test`，按提示填写环境根目录下 `test/env.gradle` 后重跑。配置绑定目标机上的实际基础设施。将生成的 `compose.env`、`runtime/` 与 `nacos/TEST_GROUP/` 成套受控交接。PROD 改用 `--env prod` 和对应目录、Group。
- **受保护包**。在 Deliver 时启用 `-PingotIncludeEnvironment=true`，并按手册配置对应环境和 age 凭据。目标机通过独立渠道取得解密私钥或口令文件。
- **完全断网或空机**。先确认目标可访问该实例使用的 MySQL、Nacos、Redis、MinIO。需要将它们随包运入时，在 `release.delivery.middleware` 列出对应中间件，交付任务会自动导出并装入。前端也按需附入配套 dist 和代理模板。 [组件准备说明](../../../deploy/release/README.md#附加组件)

## 在离线目标机安装

以下是 **普通 TEST 全量包** 的首次安装。目标机使用与归档一致的 Linux amd64/arm64，提前备好 Bash、GNU 基础工具、Docker Engine 和 Compose v2。用同一维护账号操作。部署目录与接收目录独立。业务配置目录必须包含上一步交接的三类文件。需要设置实例名、管理凭据文件或 IAM 一次性初始口令时，先按 [deploy.env 示例](../../../deploy/release/deploy.env.example) 在安装根准备权限为 `0600` 的 `deploy.env`。

从可信渠道独立准备 [receive.sh](../../../deploy/release/receive.sh)。将下列变量替换成现场真实路径和交接摘要。接收目录应已存在。

```bash
ARCHIVE=/srv/incoming/ingot-test-release.tar.gz
TRUSTED_SHA256='替换为独立交接的完整 SHA-256'
INSTALL_DIR=/srv/ingot/test
CONFIG_DIR=/srv/config/ingot-test

RELEASE_DIR=$(/opt/trusted/receive.sh "$ARCHIVE" "$TRUSTED_SHA256" /srv/incoming) &&
cd "$RELEASE_DIR" &&
./deploy.sh prepare-tools &&
./deploy.sh check --install-dir "$INSTALL_DIR" --config-dir "$CONFIG_DIR" &&
./deploy.sh install --install-dir "$INSTALL_DIR" --config-dir "$CONFIG_DIR" \
  --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256"
```

`receive.sh` 先验原包摘要再解包，`prepare-tools` 从离线包载入匹配的工具镜像，`check` 检查制品与配置，`install` 发起首次安装。受保护包将两个部署命令里的 `--config-dir "$CONFIG_DIR"` 换成 `--identity /受控/私钥` 或 `--passphrase-file /受控/口令文件`。

全新空实例可以给 `install` 加上 `--bootstrap`。中间件、数据库或 Nacos 只要有一项不是全新现场，就会退回原来的分步审批。空账本在服务启动前处理；也可以之后单独运行 `ledger apply`。平台口令放在 `INITIAL_PLATFORM_PASSWORD_FILE`。步骤见 [安装维护手册](../../../deploy/release/MAINTENANCE.md)。

| 安装结果 | 下一步 |
|---|---|
| 退出码 `3`，`pending-external` | 先用安装根的 `deploy.sh status` 查看记录与计划。如果输出含维护动作，按实际计划完成中间件、SQL 或 Nacos 待办，重跑原安装命令。出现 `external.example.json` 时核对 DB 位点、Nacos 回读、账本和备份，按模板提交 `--evidence /受控/外部核验.json`。 |
| 退出码 `4`，`pending-acceptance` | 按对应记录的 `acceptance.example.json` 完成网关、登录、鉴权、注销和本次列出的检查，再提交 `--acceptance /受控/验收.json` 续办。 |
| 退出码 `0` | 验收完成。用 `"$INSTALL_DIR/deploy.sh" status` 查看当前记录、实际容器及健康状态。 |

升级时接收新包，从新包目录用 `deploy.sh upgrade`，指向同一安装根。已有环境的普通升级可复用已生效配置。部署续办、回退和恢复参见 [目标机手册](../../../deploy/release/TARGET.md) 与 [安装维护手册](../../../deploy/release/MAINTENANCE.md)。

## 配置与排障参考

- Nacos 保存非秘密业务规则、地址和默认调优。Java 进程使用实际消费服务的数据库、对象存储、Crypto 和 HMAC 秘密。[变量目录](../../../nacos/README.md)
- Compose `.env` 用于插值，`INGOT_SERVICE_ENV_DIR` 指向服务运行文件，省略时沿用编排旁的旧目录。进程环境变更后，重启本地 Java 进程或重建容器。普通容器 restart 不会重新读取 env_file。[直接使用 Compose 或 Swarm](../../../deploy/services/README.md)
- Auth 签名密钥保存在持久账本。旧 `AUTH_JWK_MASTER_KEY` 不替代账本 AEAD / 索引密钥。每组 `in-database.yml` 的 `ingot.security.ledger.storage-mode` 按实际 MySQL 拓扑选择 `standalone` 或 `group-replication`，Auth/IAM 可分别覆盖。离线维护单独指定同一拓扑的 `LEDGER_STORAGE_MODE`。[Auth 运行手册](../../../databases/auth/README.md)
- 只读预检可查看 `python3 deploy/services/preflight.py --help`。备份和中断恢复参见 [环境手册](../../../services-env/README.md#备份与中断恢复)。
