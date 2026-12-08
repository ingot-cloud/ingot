# Ingot 环境准备与配置

**有 IDEA 时，在右侧 Gradle 面板双击任务。只用终端时，从仓库根目录执行对应脚本。** 两种入口使用相同的环境配置和验证逻辑。DEV 的配置固定为 `services-env/env.gradle`，TEST、PROD 使用各自目录的 `env.gradle`。

| 入口 | 准备并校验 | 可选的只读检查 |
|---|---|---|
| IDEA 根项目 → Gradle → Tasks → ingot | `ingotSetupDev` | `ingotCheckDev` |
| macOS / Linux | `./services-env/setup.sh` | `./services-env/setup.sh check --env dev` |
| Windows CMD / PowerShell | `.\services-env\setup.bat` | `.\services-env\setup.bat check --env dev` |

脚本会调用仓库的 Gradle Wrapper，独立构建并运行环境工具。可通过绝对路径从其他目录调用，业务工程暂时无法同步时也能使用。准备 JDK 21 和 Git，Unix 还需要 Bash，Windows 使用本地 NTFS。首次运行需能获取 Wrapper 和工具依赖或已有缓存。用 `./services-env/setup.sh --help` 或 `.\services-env\setup.bat --help` 查看命令。构建和维护者回归见[插件说明](../ingot-plugin/ingot-environment-plugin/README.md)。

## 1. 准备本机配置

1. 运行上表的准备入口。空目录首次运行会创建私有 `env.gradle`，输出「待填写」及文件路径，Gradle 此时可能显示 `BUILD FAILED`。也可预先从[模板](./env.gradle.example)准备文件。macOS/Linux 可在确认目标不存在后用 `install -m 600 services-env/env.gradle.example services-env/env.gradle` 创建。Windows 建议让工具创建私有文件。
2. 按目标实例的实际情况选择下表的模式，填写同一个 `env.gradle`。已托管的目录沿用原配置中的模式。
3. 重新运行原准备入口。看到「已完成」即表示生成材料和本地一致性检查通过，接着按[首次启动步骤](#3-核对发布与首次启动)核对真实依赖。

| 模式 | 适用场景 | Setup 如何取得材料 |
|---|---|---|
| `NEW` | 自己准备全新、隔离的 DEV，或为 TEST/PROD 创建新实例 | 首次生成新的实例标识、密钥和快照。后续从同一目录复用材料。 |
| `IMPORT` | 开发者本机首次配置，但数据库、Nacos 或服务实例已经由团队准备 | 从匹配的团队导出接入，复用已有实例、公私钥和历史版本。可在 `env.gradle` 补齐来源缺少的接入值。 |
| `EXISTING` | 在原位置接管之前已经准备好的完整旧目录 | 缺少 `env.gradle` 时，工具用旧输入生成 `EXISTING`，沿用原实例、密钥和基础快照。若有旧事务未完成，先按[恢复步骤](#迁移和回退)处理。 |

三种模式都允许编辑 `env.gradle`。模式决定实例和密钥的来源，地址、端口及账号凭据由文件里的分组填写。连接现有团队环境时，即使本机文件是新建的，也应使用 `IMPORT`。实际配置由 Git 忽略，请保持私有权限。若 IDEA 隐藏了文件，可用 Finder 或资源管理器定位。

### 接入团队环境或共用数据库

在 `ingotEnvironment` 内选择 IMPORT，指定受控导出目录。示例为一份最小配置。

```groovy
ingotEnvironment {
    mode = 'IMPORT'
    importDir = '/path/to/team-dev'
}
```

目录内要有 `runtime/common.env`、六份服务文件及 `nacos/DEV_GROUP/` 下的 13 份 YAML。请向环境负责人取得这些匹配材料，再运行 Setup。分开存放、来源确认及字段默认值见[高级配置与参数](#高级配置与参数)。

已有导出覆盖的接入值沿用导出内容。要为其他实例准备 DEV 时使用独立检出。

### 全新独立 DEV

确认数据库与应用实例独立且全新后，可用下面的最小配置。将 `CHANGE_ME` 替换为实际值。示例使用四个默认库名和本机单节点 Nacos，其他地址以你的基础设施为准。

```groovy
ingotEnvironment {
    mode = 'NEW'
    nacos { serverAddr = 'localhost:8848'; username = 'CHANGE_ME'; password = 'CHANGE_ME' }
    mysql { username = 'CHANGE_ME'; password = 'CHANGE_ME' }
    redis { password = 'CHANGE_ME' }
    minio { accessKey = 'CHANGE_ME'; secretKey = 'CHANGE_ME' }
}
```

| 分组 | 需要填写 | 可选项 |
|---|---|---|
| `nacos` | `username`、`password` | `serverAddr`、`namespace`。默认 ingot 和本机 8848、18848、28848，单节点可填 `localhost:8848` |
| `mysql` | `username`、`password` | `host`、`port` 和下方库名字段 |
| `redis` | `password` | `host`、`port` |
| `minio` | `accessKey`、`secretKey` | `endpoint`，DEV 默认 `http://localhost:9090` |

四个库名字段写在 `mysql` 分组内。新建环境留空时使用下表的库名。已有环境查找对应字段、导入来源或原运行材料里的实际库名。

| 字段 | 新建环境默认库名 |
|---|---|
| `iamDatabase` | `ingot_iam` |
| `authDatabase` | `ingot_auth` |
| `memberDatabase` | `ingot_member` |
| `securityDatabase` | `ingot_security` |

例如，仓库单机编排默认把 MinIO API 暴露在 9000，此时在 `minio` 中填 `endpoint = 'http://localhost:9000'`。文件填好后重跑 Setup，再核对远端依赖。

## 2. 运行一次并查看结果

运行上表任一准备入口。工具生成文件后自动执行本地一致性检查。看到「已完成」后不用再单独运行 Check。看到「待填写」「待确认」或其他错误时，按提示处理并重跑。只读检查可用于判断编辑后的配置是否已应用。两者都不会发布 Nacos、改数据库或启动服务。

默认生成六个独立 **Spring Boot** 运行项。刷新项目文件，在 IDEA 的 Services → Spring Boot 选择 `Ingot DEV …`。若分组未显示，在 Services 左上角选择 **+ → Run Configuration → Spring Boot**。同名主类的旧手工项仍保留，请使用带 Ingot DEV 前缀的项。

需要调整时，在 `ingotEnvironment` 内修改以下分组并重新准备。

```groovy
idea {
    enabled = true
    configurationType = 'SPRING_BOOT'
}
```

没有 Spring 支持时改为 `APPLICATION`，在 Services 添加 Application 类型。设置 `enabled = false` 会移除未手改的托管运行项，保留自建配置和命令行运行文件。修改接入值后重新准备、刷新并重启受影响服务。

| 本地文件 | 维护方式 |
|---|---|
| env.gradle | 唯一需要手动维护的本机 DEV 配置，受控备份 |
| dev/inputs.env | 自动生成，勿手改 |
| dev/secrets.json、原始配套导出 | 稳定实例、历史版本和来源，必须成套受控备份 |
| dev/runtime/ | 自动分发的 common.env 与六份服务文件，可重建 |
| dev/nacos/DEV_GROUP/ | 13 份待比对的配置，保留注释和环境引用 |
| .idea/runConfigurations/Ingot_DEV_*.xml | 本地运行配置，含明文环境值，只在 DEV 生成 |
| dev/.manifest.json、.pending.json、.previous.json | 托管校验、未完成写入和上次变更前内容。后两者可能含秘密，不能用作长期备份 |

Unix 托管目录权限 700，私有文件 600。Windows 使用受保护的 NTFS 权限，只允许本人以及系统或管理员，拒绝重解析点和共享写入。使用仓库默认忽略位置或仓库外受控目录。不要打包整个工作树、IDE 配置、临时文件或备份。准备时先校验全套结果，持久化恢复记录后逐文件替换。**写入过程中不要启动或拷贝服务配置**。发生中断先重跑准备，恢复完成且检查通过后再使用。只读检查遇未完成写入会停止。

## 3. 核对发布与首次启动

1. 对照真实 namespace 和 Group，逐项比较生成的 13 个 Data ID。重点核对地址、issuer、回调、拓扑、Auth 实例、版本与 HYBRID 公钥。保留目标的其他条目。由有权限的负责人按发布流程更新并确认生效，已一致则跳过。不要直接发布仓库占位模板。
2. 按 [Nacos 数据库准备说明](../nacos/README.md)和 [Auth 账本手册](../databases/auth/README.md)核对实际库、迁移、持久性、UTC、时钟和控制状态。新库首次启用由独立维护流程完成，须使用与快照匹配的实例和材料。已有就绪库跳过初始化。三个环境均可显式选择 standalone 或 group-replication，主配置在 in-database.yml，Auth/IAM 可分别覆盖。
3. 如需重新核对本地文件，可运行 `./services-env/setup.sh check --env dev`。**本地通过不能证明远端已发布、账本就绪或服务已启动**。
4. IDEA 刷新 Gradle 项目，选择以下运行项 Run。需要断点时选 Debug。每项使用对应模块目录、dev profile和显式进程环境，关闭继承父环境。自建调试参数请另存到自建配置。核对 IDE 本身附加的 VM 参数和实际进程 profile，避免覆盖。

| 运行项 | 主类 | 业务端口 / 管理端口 |
|---|---|---|
| Ingot DEV auth | InAuthApplication | 5100 / 6100 |
| Ingot DEV iam | InIamApplication | 5200 / 6200 |
| Ingot DEV member | InMemberApplication | 5300 / 6300 |
| Ingot DEV security | InSecurityApplication | 5050 / 6050 |
| Ingot DEV bff | InBffApplication | 5400 / 6400 |
| Ingot DEV gateway | InGatewayApplication | 7980 / 8798 |

检查 Auth 和 IAM 管理端口的 `/actuator/health/readiness`，其余服务检查 `/actuator/health`，确认 UP 后再进行实际业务验收。直接用 Gradle 时需在启动进程中加载 common 和该服务的最终变量，并选择 dev。不要用 Shell 执行 dotenv 文件。

纯终端启动的完整示例见[开发与离线发布操作手册](../docs/guides/deployment/ENV-INSTRUCTIONS.md#dev-初始化与首次启动)。

## 高级配置与参数

配置文件使用声明式 Groovy 语法，支持分组、字符串、整数、布尔字面量和注释。建议用单引号，字符串反斜杠写成 `\\`，单引号写成 `\'`。同一变量只填一次，函数、表达式和变量插值会被拒绝。

| `env.gradle` 字段 | 用途与默认规则 |
|---|---|
| `mode` | 必填。选择 NEW、IMPORT 或按旧目录迁移为 EXISTING。已托管实例的模式受清单约束。 |
| `importDir` / `runtimeDir`、`configDir` | IMPORT 使用导出根，或分别使用运行目录与具体的 Group 快照目录。二者择一。相对路径从 `env.gradle` 所在目录解析，Windows 可写 `C:/Ingot/team-dev`。NEW 仅在预制初装时允许单独的 `configDir`。 |
| `confirmSource` | 保留导入来源供后续核对。来源变更时，先核对新快照和对应实例，再填工具提示的摘要并重跑原 Setup。每次内容变化需重新核对。 |
| `nacos.serverAddr`、`nacos.namespace` | DEV 地址省略时使用本机 8848、18848、28848。单节点请显式指定地址。目标 namespace 填实际 ID，默认 `ingot`。TEST/PROD 的实际地址须从配置或导入来源取得。 |
| `mysql.host`、`mysql.port`、`redis.host`、`redis.port`、`minio.endpoint` | 填写实际连接地址或端口，仅在目标与快照默认值不同时覆盖。MinIO 使用 API 地址。 |
| `mysql.iamDatabase`、`mysql.authDatabase`、`mysql.memberDatabase`、`mysql.securityDatabase` | 分别配置四个服务的库名。接管或导入已有实例时优先沿用已核实的库名。旧导出无法确定 IAM 库名时，用 `mysql.iamDatabase` 填写实际库名。 |
| `idea.enabled`、`idea.configurationType` | DEV 默认 `true`、`SPRING_BOOT`。可选 `APPLICATION`，也可关闭托管 IDEA 运行项。 |
| `overrides` | 额外的已登记变量，例如 `IAM__SERVER_PORT = 5200`。其他变量、用途和分发范围见 [Nacos 配置地图](../nacos/README.md)。 |
| `compose` | TEST/PROD 的编排资源及网关端口。默认规格 `4c8g`，也可选 `8c16g` 或 `16c32g`。字段见 [TEST 和 PROD](#test-和-prod)。 |

此前使用 `overrides { AUTH__MYSQL_DATABASE = '…' }` 等专属覆盖仍可继续使用。要改用 `mysql.authDatabase` 等字段，将旧值移到对应字段后删除旧覆盖。Setup 将 IAM 库名写入 `runtime/iam.env`，TEST、PROD 同时写入 `compose.env`。Auth、Member、Security 的自定义值进入各自的 `MYSQL_DATABASE`。

| 入口或参数 | 用途 |
|---|---|
| `setup --env <环境>`、`ingotSetupDev/Test/Prod` | 生成或更新对应环境的材料，并执行本地 Check。环境可选 `dev`、`test`、`prod`，脚本无参等同 `setup --env dev`。 |
| `check --env <环境>`、`ingotCheckDev/Test/Prod` | 只读核对配置、已生成材料和清单。 |
| `--env-dir`、`-PingotEnvDir` | 只给 TEST/PROD 指定目标环境目录。DEV 固定使用仓库内位置。 |
| `check --compose-env <文件>` | 额外检查指定 Compose 插值文件中的 IAM 库名和运行目录。 |
| `check --process-env --service <服务> --config-dir <Group目录>` | 对照已加载的进程变量和给定快照检查一个服务。需同时传 `--env`，具体示例见 [TEST 和 PROD](#test-和-prod)。 |

## 迁移和回退

升级前成套备份原运行材料、稳定材料、基础快照、托管清单及 IDEA 文件。已完成的旧版准备可以直接检查。新工具保持原文件路径、摘要和运行契约，重复准备时跳过相同文件。不要同时使用两个版本写入。

- 新版中断后重跑原准备命令。只读检查发现未完成记录会停止，禁止手工删除恢复文件。
- 若明确提示**旧版写入未完成**，回到原 Unix 机器和原路径，做好私有备份后，用 Python 3.9 或更高版本执行 `python3 -B services-env/manage.py recover --env dev`。原目录使用过 `--root` 时带上原父目录。TEST、PROD 例如 `python3 -B services-env/manage.py recover --env test --root /srv/ingot/env`，对应 `/srv/ingot/env/test`。恢复完成后运行对应环境的 Setup 接管并检查。
- 回退时先停止准备，恢复原工具与同一次备份，核对实例、材料、目标和清单后再启动。不要用旧版工具继续新版未完成的事务。

旧版分步环境命令已退役。新建环境在 `env.gradle` 选择 NEW，导入已有部署在同一文件选择 IMPORT，然后运行 Setup。已有其他部署的导出可参照[旧项迁移表](../nacos/README.md)补齐。完整旧托管目录可以在原位置由 Setup 接管。回退时整套恢复匹配的输入、清单、配置、IDE 文件及版本。

## TEST 和 PROD

在项目根将 `local.gradle.example` 复制为 `local.gradle`，按需填写 TEST 或 PROD 的仓库外目录。每个目录直接包含该环境的 `env.gradle`，可位于不同磁盘。路径优先级为单次 `-PingotEnvDir` 或脚本 `--env-dir`、环境变量 `INGOT_TEST_ENV_DIR` 或 `INGOT_PROD_ENV_DIR`、最后是 `local.gradle`。相对环境路径以项目根为基准，导入来源相对于环境文件。切换客户时只覆盖本次调用。

在 IDEA 的 **Gradle → Tasks → ingot** 双击 `ingotSetupTest`、`ingotSetupProd` 或对应的 `ingotCheckTest`、`ingotCheckProd`。在终端按系统选择以下命令。

```bash
./services-env/setup.sh setup --env test --env-dir /srv/ingot/env/test
./services-env/setup.sh check --env test --env-dir /srv/ingot/env/test
```

```powershell
.\services-env\setup.bat setup --env test --env-dir "D:\Ingot Config\test"
.\services-env\setup.bat check --env test --env-dir "D:\Ingot Config\test"
```

已在 `local.gradle` 设定目录时可省略 `--env-dir`。准备 PROD 时使用 `--env prod` 和对应的 PROD 目录。也可直接从终端调用与 IDE 相同的任务。

```bash
./gradlew ingotSetupTest
./gradlew ingotCheckProd "-PingotEnvDir=/srv/ingot/env/customer A"
```

Windows 直接调用任务时使用 `.\gradlew.bat`。旧脚本的 `--root /srv/ingot/env` 对 TEST 改写为 `--env-dir /srv/ingot/env/test`。

Setup 首次在私有目录创建模式留空的模板，按[模式表](#1-准备本机配置)填写后重跑。TEST、PROD 要提供目标环境可达的 Nacos 地址，可由实际配置或 IMPORT 来源提供。准备成功后，在选定目录找到 `compose.env`、`runtime/` 与对应 Group 的 Nacos 快照。普通交付包将这三类材料另行受控交接，随包交付则使用[受保护配置](../deploy/release/README.md#受保护的客户配置)。

### 编排资源

Setup 自动检查运行文件、Nacos 快照和 `compose.env`。编排库名取实际 IAM 输入。资源和网关端口默认从仓库 `4c8g` 模板读取。以下示例放到 `ingotEnvironment` 块中。

```groovy
compose {
    resourceProfile = '8c16g'
    GATEWAY_PORT = 7980
    IAM_CPUS = '1.5'
    IAM_MEMORY = '3g'
    IAM_REPLICAS = 1
}
```

同样可覆盖其他服务的 `<服务大写>_CPUS`、`_MEMORY`、`_REPLICAS`。网关端口为 1–65535，CPU 为正数，内存值带 `b/k/m/g` 单位，副本数为正整数。镜像由发布清单指定，目标主机另外配置安装路径和网络。只读 Check 会报告缺件、手改或输入过期。

准备完成后，从[构建与发版手册](../deploy/release/README.md)选择打包、推送或组装客户交付包。随包交付实际环境材料时，用同一目录的校验结果和受保护交付流程。

Auth、Gateway、IAM 和 Member 的 PROD 镜像默认以 128 MiB 初始堆启动，最大堆按容器内存上限的 50% 计算。平台向容器直接注入 `JAVA_OPTS` 时，整项会覆盖镜像默认值。请保留 `-Dspring.profiles.active=prod`，并核对堆大小与对应的 `*_MEMORY` 限额。

### 预制初装材料

环境负责人可预先将完整私有 `secrets.json` 放入全新实例目录，在 `env.gradle` 选 NEW 并填 `configDir` 指向配套初装快照。工具核对 `provision`、实例、各版本引用及公私钥后复用。

预制材料的字段结构如下。空串仅表示填写位置，版本映射取自对应环境的基础快照。

```json
{
  "env": "test",
  "incarnation": "",
  "provision": true,
  "ledger_versions": {"v1": "AUTH_LEDGER_ENCRYPTION_KEY_V1"},
  "hybrid_versions": {"k-2026-07": "CRYPTO_HYBRID_PRIVATE_KEY_K202607", "k-2026-08": "CRYPTO_HYBRID_PRIVATE_KEY_K202608"},
  "keys": {
    "BFF_AUTHORITY_HMAC_KEY": "", "GATEWAY_AUTHORITY_HMAC_KEY": "",
    "IAM_AUTHORITY_HMAC_KEY": "", "MEMBER_AUTHORITY_HMAC_KEY": "", "SECURITY_AUTHORITY_HMAC_KEY": "",
    "AUTH_MUTATION_HMAC_KEY": "", "IAM_MUTATION_HMAC_KEY": "",
    "AUTH_LEDGER_ENCRYPTION_KEY_V1": "", "AUTH_LEDGER_INDEX_KEY": "",
    "CRYPTO_HYBRID_PRIVATE_KEY_K202607": "", "CRYPTO_HYBRID_PRIVATE_KEY_K202608": ""
  }
}
```

实例标识为 16–64 位字母、数字、下划线或连字符。七份 HMAC 各自独立，Base64 解码至少 32 字节。账本各版本和索引各为独立的 32 字节 Base64 材料。每个 HYBRID 版本提供匹配的 RSA PKCS8 DER Base64 私钥。仅全新受控部署可设 provision 为 true，并在独立快照用 `REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION`、`REPLACE_WITH_PUBLIC_KEY` 标明待填位置。已有具体值必须匹配。既有环境沿用原实例和材料，禁止借此轮换。

在编排 .env 中指定 `INGOT_SERVICE_ENV_DIR=/srv/ingot/env/test/runtime` 与核实的 IAM_DATABASE。也可按[部署说明](../deploy/services/README.md#单独交付)在同一 Shell 从生成结果传入库名，避免重复填写。Shell 同名选择与文件冲突会失败。未指定目录才使用编排旁旧 services-env，禁止混读。

单独交付时用 `./deploy/services/package.sh /path/to/new-services.tar.gz` 打包脚本和模板，另行受控传递运行目录。Swarm 必须使用包装脚本转换引号并显式传递插值。环境变更后重建容器。PROD 改用 prod、PROD_GROUP、独立目录和材料。两者均须核对实际镜像内 profile、网络地址、证书、各实例持久目录和备份恢复能力。

平台直接注入时，在有 JDK 21、完整仓库和目标服务相同进程输入的受控环境执行以下只读检查，无需本地保存生产秘密。单进程无法核对另一端，另行核对双方配对。

```bash
./services-env/setup.sh check --env prod --process-env --service gateway --config-dir /srv/controlled/PROD_GROUP
```

仅交付部署包的机器可在包内运行独立预检。准备 Python 3、PyYAML 和 OpenSSL，按实际环境指定 Group、快照目录和服务。

```bash
python3 preflight.py --process-env --service gateway --group PROD_GROUP --config-dir /srv/controlled/PROD_GROUP
```

## 常见问题

| 现象 | 处理 |
|---|---|
| IDEA 找不到 Gradle 任务 | 用 JDK 21 同步根项目，在 Execute Gradle Task 输入任务名。若业务工程依赖暂不可用，可先运行本平台脚本独立准备 |
| Permission denied 或依赖缺失 | 确认检出保留执行位，必要时 `chmod +x services-env/setup.sh`。检查 JDK 21、Git、Wrapper 和依赖下载。Unix 另检查 Bash |
| 缺项、未知变量或空值 | 按文件名和变量名检查 env.gradle、源副本及对应 Group，确认服务前缀和 IAM 目标库 |
| 配对、版本或来源冲突 | 暂停切换，向环境负责人核对原材料和快照。移动配套来源后核对本次确认摘要；实例或历史密钥冲突时恢复成套备份 |
| 重新准备独立 DEV 后无法登录 | 先刷新页面加载新版管理端，再主动登录。新版每次提交都会重新获取当前公钥。旧版可能在原标签页保留同名旧公钥，可用独立新标签页核对。若仍失败，核对实际下发公钥、Nacos 快照和各实例加载的配套材料。不要重新初始化账本 |
| IDEA 看不到运行项 | 确认以仓库根为项目、Gradle 同步完成，刷新项目文件。遇同名或手改时先备份并另存自建配置，再重新准备 |
| Windows 权限或占用错误 | 使用本地 NTFS，关闭占用目标的编辑器，核对托管文件及所在私有目录的所有者和访问权限。勿递归改整个项目权限 |
| Unix 已有 IDEA 目录权限过宽 | 核对所有者，确认是自己的本地私有目录后，将 `.idea/runConfigurations` 权限设为 700。生成文件应为 600。不要递归修改整个项目 |
| 预检通过却没有新配置 | 核对 Nacos 实际 namespace、Group、发布内容和镜像 profile，按需重建进程 |
| 账本未就绪 | 核对迁移、控制状态、拓扑、持久性和实例配对，按维护手册处理。准备工具不会执行 SQL |
| 目录冲突或上次中断 | 停止并发准备，检查权限和恢复记录，重跑原入口。检查通过前不要使用混合文件 |
