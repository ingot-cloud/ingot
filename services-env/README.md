# Ingot 环境准备与配置

涉及 File 时先核对业务库初始化选择。服务启动后还须按[文件中心部署与回退](../deploy/services/FILE-CENTER.md)验证来源、私有入口与双站代理，Setup 不会自动开放文件通道。

Setup 统一准备 IAM 与 Member 的[数据库字段密钥环](../docs/guides/deployment/FIELD-CRYPTO.md)。新库默认 SM4GCM，可选 AES256GCM。Init 先检查，开启自动备份后两份文件随环境一并加密归档。TEST、PROD 启用加密随包交付后，单机部署会自动安装并按服务只读挂载。

**有 IDEA 时，在右侧 Gradle 面板双击任务。只用终端时，从仓库根目录执行对应脚本。** 两种入口使用相同的环境配置和验证逻辑。每个环境只有一个配置文件：DEV 是 `services-env/env.gradle`，TEST、PROD 是[环境根目录](#test-和-prod)下的 `test/env.gradle` 和 `prod/env.gradle`。环境接入、初始化和镜像交付选项都写在这一个文件里。

| 入口 | 准备并校验 | 初始化所选目标 | 可选的只读检查 |
|---|---|---|---|
| IDEA 根项目 → Gradle → Tasks → ingot | `ingotSetupDev` | `ingotInitDev` | `ingotCheckDev`（在 Tasks → other） |
| macOS / Linux | `./services-env/setup.sh` | `./services-env/setup.sh init --env dev` | `./services-env/setup.sh check --env dev` |
| Windows CMD / PowerShell | `.\services-env\setup.bat` | `.\services-env\setup.bat init --env dev` | `.\services-env\setup.bat check --env dev` |

脚本会调用仓库的 Gradle Wrapper，独立构建并运行环境工具。可通过绝对路径从其他目录调用，业务工程暂时无法同步时也能使用。准备 JDK 21 和 Git，Unix 还需要 Bash，Windows 使用本地 NTFS。首次运行需能获取 Wrapper 和工具依赖或已有缓存。用 `./services-env/setup.sh --help` 或 `.\services-env\setup.bat --help` 查看命令。构建和维护者回归见[插件说明](../ingot-plugin/ingot-environment-plugin/README.md)。

## 选择与切换加密套件

自定义 h2 协议和数据库字段加密可以分别选择套件，无需修改业务代码。**新实例在首次 Setup 前选套件，已有实例通过密钥轮换切换。** 只改 `suite` 无法替换原密钥。

| 范围 | RSA 或 AES 套件 | 国密套件 | 新实例 | 已有实例 |
|---|---|---|---|---|
| h2 标记接口的请求和响应 | `RSA_AES256GCM`（模板默认） | `SM2_SM4GCM` | 在对应环境的 `in-security-crypto.yml` 配置[密钥对和活动 kid](#h2-双套件初装) | [预装新密钥并签发更高世代的清单](../docs/guides/deployment/SECRETS-LIFECYCLE.md#已有环境切换传输套件) |
| IAM、Member 的受保护字段 | `AES256GCM` | `SM4GCM`（新库默认） | 在该环境的 `env.gradle` 设置 [fieldCrypto.suite](#fieldcrypto) | [预装新版本，验证双读后切换写入](../docs/guides/deployment/FIELD-CRYPTO.md#密钥策略与轮换) |

例如，全新实例两处都选国密时，只需在默认模板上调整 h2，字段加密沿用默认值。h2 用 SM2 加密每次请求的内容密钥，用 SM4-GCM 加密请求和响应正文。字段加密直接用各服务独立的 SM4 密钥，不使用 h2 密钥。切换 h2 不会改写数据库。

先在准备机做[只读盘点](../docs/guides/deployment/SECRETS-INVENTORY.md#如何读报告)，对照 `h2` 的活动 kid 和套件、`fieldCrypto` 的两份密钥环。盘点只反映本机文件。受管站点还要核对签名策略，部署后分别验证实际请求和数据库新写入。

## 密钥日常操作

已有环境时，双击 **Tasks → ingot → `ingotSecretsDev`** 查看密钥版本、清单剩余时间和最近备份。TEST、PROD 分别用 `ingotSecretsTest`、`ingotSecretsProd`。这三个任务只读，每次 Setup 也会显示健康摘要。

从仓库根目录进入终端向导。Windows 用 `.\services-env\setup.bat secrets --env dev`。

```bash
./services-env/setup.sh secrets --env dev
```

1. **个人 DEV 首次配置**。选 `8`。只有自己独占的 NEW 环境才对自动续签回答 `y`。暂时没有 age 公钥时，对加密备份回答 `n` 也能启用续签。输入 `save dev` 保存。修改设置会替换上次选择。
2. **日常使用**。照常跑 `ingotSetupDev`。清单签发满 14 天或只剩 7 天时，已授权的 Setup 使用原根签发更高世代，保留原密钥。续签只更新本地快照。按原发布流程交付并复核 BFF、IAM、Member。Setup 仅在原有 `initialize.apply` 显式开启时继续初始化。
3. **备份与恢复**。按[备份手册](../docs/guides/deployment/SECRETS-RECOVERY.md)准备独立公钥和目录。在 `8` 中开启自动备份，或选 `2` 立即备份。选 `3` 只还原到全新隔离目录。签发根齐全但清单已过期时，个人 DEV 可选 `4` 手动续签，再运行 Setup。
4. **共享环境**。选 `1` 查看盘点，选 `5` 轮换、`6` 紧急吊销或 `7` 查看历史及续办。先完成[受管站点配置](../docs/guides/deployment/SECRETS-LIFECYCLE.md#向导与站点调度)。独立签名节点的 `7` 用于签署回执。选 `0` 退出。

无终端输入时默认只读。脚本明确加 `--report` 可固定报告模式，自动化读取 JSON 继续用 `inventory`。受控终端不能自动识别交互时可显式加 `--interactive`。清单、密钥和备份不随 Gradle 同步更新。

## 1. 准备本机配置

1. 运行上表的准备入口。空目录首次运行会创建私有 `env.gradle`，输出「待填写」及文件路径，Gradle 此时可能显示 `BUILD FAILED`。也可预先从[模板](./env.gradle.example)准备文件。macOS/Linux 可在确认目标不存在后用 `install -m 600 services-env/env.gradle.example services-env/env.gradle` 创建。Windows 建议让工具创建私有文件。
2. 按下表选择模式，填写同一个 `env.gradle`。
3. 重新运行原准备入口。看到「已完成」即表示生成材料和本地一致性检查通过，接着按[首次启动步骤](#3-核对发布与首次启动)核对真实依赖。

| 模式 | 适用场景 | Setup 如何取得实例密钥 |
|---|---|---|
| `NEW` | 这套环境第一次准备：自己的独立 DEV，或为 TEST/PROD 创建新实例 | 首次运行生成实例标识、整套密钥和快照，保存在 `secrets.json` 及 `field-keys/`。日常重跑复用原密钥。 |
| `IMPORT` | 这套环境已经在用，本机要接入它，例如团队共用的 DEV | 从环境目录之外的一份成套材料取得同一套实例标识和密钥，不生成新的。可在 `env.gradle` 补齐来源缺少的接入值。 |

模式只决定实例密钥的来源。地址、端口及账号凭据由文件里的分组填写，两种模式都可以随时修改后重跑 Setup。首次 Setup 成功后模式固定，改接入信息时保持原模式。

数据库和 Nacos 里已经有这套环境的账本数据和配置时，新生成的密钥与它们对不上，所以接入已在使用的环境一律用 `IMPORT`。服务器上的各个节点直接使用准备机交付的同一份 `runtime/`、Nacos 快照、`compose.env` 及本服务的字段密钥，不需要各自运行 Setup。

实际配置由 Git 忽略，请保持私有权限。若 IDEA 隐藏了文件，可用 Finder 或资源管理器定位。

### 接入团队环境或共用数据库

在 `ingotEnvironment` 内选择 IMPORT，指定受控导出目录。示例为一份基础配置，并按下方「DEV 文件入口」补齐 overrides。

```groovy
ingotEnvironment {
    mode = 'IMPORT'
    importDir = '/path/to/team-dev'
}
```

目录内要有 `runtime/common.env`、七份基础服务文件（CENTRAL 另含 audit.env）、`field-keys/iam.json`、`field-keys/member.json` 及 `nacos/DEV_GROUP/` 下的 14 份 YAML。请向环境负责人取得这些匹配材料，再运行 Setup。分开存放、来源确认及字段默认值见[高级配置与参数](#高级配置与参数)。

已有导出覆盖的接入值沿用导出内容。来源是更早部署留下的运行文件时，先按[旧配置迁移](../nacos/README.md#旧配置迁移)补齐变量。要为其他实例准备 DEV 时使用独立检出。

### 全新独立 DEV

确认数据库与应用实例独立且全新后，可用下面的基础配置，并按下方「DEV 文件入口」补齐 overrides。将 `CHANGE_ME` 替换为实际值。示例使用五个默认库名和本机单节点 Nacos，其他地址以你的基础设施为准。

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
| `minio` | `accessKey`、`secretKey` | `endpoint`，DEV 默认 `http://127.0.0.1:9000` |

库名字段写在 `mysql` 分组内。新建环境留空时使用下表的库名。已经准备过的环境留空时沿用上次的库名，IMPORT 取导入来源里的库名。

| 字段 | 新建环境默认库名 |
|---|---|
| `iamDatabase` | `ingot_iam` |
| `authDatabase` | `ingot_auth` |
| `memberDatabase` | `ingot_member` |
| `securityDatabase` | `ingot_security` |
| `fileDatabase` | `ingot_file` |
| `auditDatabase` | `ingot_audit`（仅 CENTRAL） |

### 可选审计服务

在当前环境 `env.gradle` 已有的 `overrides` 中设置 `AUDIT_MODE = 'CENTRAL'`。未填写时默认 `LOCAL`，关闭时填 `'OFF'`。保留公共 Nacos 模板中的 `${AUDIT_MODE:LOCAL}`。Setup、Check 与交付预检拒绝写死模式的快照和冲突的服务覆盖。IMPORT 未显式选择时继承已导入的公共模式。期限只维护在 [in-common.yml](../nacos/README.md#平台操作审计与文件日志)。

- **Setup 和 Check** 沿用原入口。首次集中部署自动生成两份来源密钥和独立数据库账号口令，随现有实例材料保存。IAM、File 各持自己的密钥，Audit 持两份，BFF 无密钥。导入时从同一套 runtime 核对配对关系。DEV 默认只监听回环。TEST、PROD 的集中交付默认使用容器内网 `http://ingot-audit:5600`，可用 `AUDIT_ENDPOINT` 指定可达地址。
- **初装** 时仅在 CENTRAL 下选择全部五个基础库会自动包含审计库。已有业务库升级请先按[增量步骤](../databases/README.md#审计升级与回退)准备，再用 `initialize.databases = ['audit']` 单独初始化中心库。自动建账号需要初始化账号具备建用户与对目标表授权的权限。生成账号只授予 `audit_event` 表的增删改查权限。
- **已有凭据** 在首次接管时可在私有 overrides 中成对填写 `AUDIT_IAM_KEY`、`AUDIT_FILE_KEY` 或 `AUDIT_DATABASE_USER`、`AUDIT_DATABASE_PASSWORD`。接管成功后移除这几行，运行 Check。已有账号仅验证连接和读取，不自动改密码或授权。
- **切换模式** 后重新 Setup、Check 并按[启停顺序](../ingot-service/ingot-audit/README.md)重启。OFF 和 LOCAL 不分发中心凭据，不生成审计运行项，保留原实例材料和库表。使用[交付包](../deploy/release/README.md#审计服务范围)时，切换模式用全量包，CENTRAL 自动加入审计中心。

例如，仓库单机编排默认把 MinIO API 暴露在 9000，此时在 `minio` 中填 `endpoint = 'http://localhost:9000'`。文件填好后重跑 Setup，再核对远端依赖。

### DEV 文件入口

基础读写、业务接入与平台管理默认启用。新系统准备独立的 `ingot_file` 库和 `ingot-private` 私有桶，存储凭据只给 File。现有本机先备份库、运行文件、IDEA 和 Nacos，核对原实例、密钥及结构，禁止重放初装脚本。既有六服务 DEV 仅支持完整且摘要匹配的本地清单补入 File 身份，仍须单独准备库表、目录权限与存储。

1. 使用 JDK 21、OpenSSL 3 或更新版、Python 3、Docker Desktop 和同级的 ingot-admin 仓库。确认 MinIO API 位于本机 9000，Docker 能访问 host.docker.internal，已备好带 njs 的 `nginx:stable-alpine` 镜像。
2. 在后端仓库执行 `python3 -B services-env/dev_file.py prepare`。只需一次，已有目录会拒绝覆盖。将 `~/.ingot/file-dev/overrides.gradle` 内容合入本机 `services-env/env.gradle` 的 overrides 分组，按需覆盖 `FILE__MYSQL_USERNAME`、`FILE__MYSQL_PASSWORD`。材料均留在本机，不提交、不复制到其他环境。
3. 执行下节 Setup 和 Check，依第 3 节核对所选库与 14 个 DEV_GROUP 配置，启动对应运行项。文件控制与数据监听分别为 5544、5545，独立接收端使用双向 TLS。仅 DEV 的签名内网调用使用回环 5500。服务端口只允许本机或受控开发网络访问。
4. 首次 Setup、切换实例或轮换清单根及最低世代后，在 `./gradlew ingotCheckDev` 通过后执行 `python3 -B services-env/dev_file.py trust`。该命令核对本机 DEV 快照，原子写入 `~/.ingot/file-dev/web/h2-public.txt`，只含 DEV 标记、当前清单世代和公开验签根。随后重启两个 Vite 服务。登录时清单验签失败应核对实例、快照与导出，禁止把服务端密钥文件交给前端。这一步不改变 HTTPS 证书或系统信任。
5. 在后端仓库执行 `python3 -B services-env/dev_file.py start`，先验配置再启动回环 5590。已有容器可用 `docker start ingot-dev-file-edge`，停用执行 `docker stop ingot-dev-file-edge`。更新代理模板时先核对容器归属，再重建此专用容器。
6. 前端使用 Node 22.17.0，打开 https://platform.localhost:5799 或 https://tenant.localhost:5798。开发站点证书位于 `~/.ingot/file-dev/web`。脚本不会修改系统信任。按本机策略核验并信任公开根证书 `~/.ingot/file-dev/edge/ca.crt`，或使用 `curl --cacert ~/.ingot/file-dev/edge/ca.crt https://platform.localhost:5799/api/file/v1/uploads` 确认未登录返回 401。证书到期前整套更新并重新执行 Setup。
7. 平台一级「文件中心」依据已授权子页显示，页面地址不变。分享、迁移、分片和自动清理独立控制。TEST、PROD 必须使用各自材料及[隔离拓扑](../deploy/services/FILE-CENTER.md)，仅更新本地模板不会发布到任何环境。

## 2. 运行一次并查看结果

运行上表任一准备入口。工具生成文件后自动执行本地一致性检查。看到「已完成」后不用再单独运行 Check。看到「待填写」「待确认」或其他错误时，按提示处理并重跑。只读检查可用于判断编辑后的配置是否已应用。Check 只读本机文件。Setup 默认只准备本地环境。仅当 NEW 显式设置 `initialize.apply = true` 时，Setup 才会接着初始化所选目标。也可以在准备完成后单独运行同一环境的 init。

默认生成七个独立 **Spring Boot** 运行项，CENTRAL 另外生成 `Ingot DEV audit`。刷新项目文件，在 IDEA 的 Services → Spring Boot 选择 `Ingot DEV …`。若分组未显示，在 Services 左上角选择 **+ → Run Configuration → Spring Boot**。同名主类的旧手工项仍保留，请使用带 Ingot DEV 前缀的项。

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
| dev/field-keys/ | iam.json 与 member.json 各自含独立数据密钥环和索引密钥，必须备份，丢失不能补造 |
| dev/runtime/ | 自动分发的 common.env 与启用的服务文件，可重建 |
| dev/nacos/DEV_GROUP/ | 14 份待比对的配置，保留注释和环境引用 |
| .idea/runConfigurations/Ingot_DEV_*.xml | 本地运行配置，含明文环境值，只在 DEV 生成 |
| dev/.manifest.json、.pending.json、.previous.json | 托管校验、未完成写入和上次变更前内容。后两者可能含秘密，不能用作长期备份 |

Unix 托管目录权限 700，私有文件 600。Windows 使用受保护的 NTFS 权限，只允许本人以及系统或管理员，拒绝重解析点和共享写入。使用仓库默认忽略位置或仓库外受控目录。不要打包整个工作树、IDE 配置、临时文件或备份。准备时先校验全套结果，持久化恢复记录后逐文件替换。**写入过程中不要启动或拷贝服务配置**。发生中断先重跑准备，恢复完成且检查通过后再使用。只读检查遇未完成写入会停止。

## 3. 核对发布与首次启动

1. 对照真实 namespace 和 Group，逐项比较生成的 14 个 Data ID。重点核对地址、issuer、回调、拓扑、Auth 实例、版本与 HYBRID 公钥。保留目标的其他条目。由有权限的负责人按发布流程更新并确认生效，已一致则跳过。不要直接发布仓库占位模板。
2. 按 [Nacos 数据库准备说明](../nacos/README.md)和 [Auth 账本手册](../databases/auth/README.md)核对实际库、迁移、持久性、UTC、时钟和控制状态。需要把所选空库、Nacos 快照和空账本一次做完时，在 `env.gradle` 填写 `initialize`，先 Setup，再运行 `./services-env/setup.sh init --env dev` 或 `ingotInitDev`。init 读取已经生成的运行文件和快照，执行 [databases/init](../databases/README.md) 里的空库 SQL。已有结构与权威指纹一致则跳过，不一致则停止且不删库。init 先核对本地运行文件及快照。它按服务合并公共变量和服务变量，再使用对应的地址、端口、库名和凭据。已有就绪库无需纳入 `initialize.databases`。三个环境均可显式选择 `standalone` 或 `group-replication`，主配置在 `in-database.yml`，Auth、IAM 可分别覆盖。字段见 [initialize](#initialize)。
3. 如需重新核对本地文件，可运行 `./services-env/setup.sh check --env dev`。**本地通过不能证明远端已发布、账本就绪或服务已启动**。
4. IDEA 刷新 Gradle 项目，选择以下运行项 Run。需要断点时选 Debug。每项使用对应模块目录、dev profile和显式进程环境，关闭继承父环境。自建调试参数请另存到自建配置。核对 IDE 本身附加的 VM 参数和实际进程 profile，避免覆盖。

| 运行项 | 主类 | 业务端口 / 管理端口 |
|---|---|---|
| Ingot DEV auth | InAuthApplication | 5100 / 6100 |
| Ingot DEV iam | InIamApplication | 5200 / 6200 |
| Ingot DEV member | InMemberApplication | 5300 / 6300 |
| Ingot DEV file | InFileApplication | 5500 / 6500 |
| Ingot DEV security | InSecurityApplication | 5050 / 6050 |
| Ingot DEV bff | InBffApplication | 5400 / 6400 |
| Ingot DEV gateway | InGatewayApplication | 7980 / 8798 |

检查 Auth 和 IAM 管理端口的 `/actuator/health/readiness`，其余服务检查 `/actuator/health`，确认 UP 后再进行实际业务验收。直接用 Gradle 时需在启动进程中加载 common 和该服务的最终变量，并选择 dev。不要用 Shell 执行 dotenv 文件。

纯终端启动的完整示例见[开发与离线发布操作手册](../docs/guides/deployment/ENV-INSTRUCTIONS.md#dev-初始化与首次启动)。

## 高级配置与参数

配置文件使用声明式 Groovy 语法，支持分组、字符串、整数、布尔字面量和注释。全部字段都写在 `ingotEnvironment { }` 内。建议用单引号，字符串反斜杠写成 `\\`，单引号写成 `\'`。空字符串等于不填，不会把空值写进运行文件。同一变量只填一次。未定义字段、函数、表达式和变量插值都会被拒绝。

### 顶层

| 字段 | 必填 | 说明 |
|---|---|---|
| `mode` | 是 | `NEW` 或 `IMPORT`。首次 Setup 成功后记入清单，之后不能改成另一种。 |
| `importDir` | IMPORT 时与下面两项二选一 | 导出根目录，里面要有 `runtime/`、`field-keys/` 和 `nacos/<环境>_GROUP/`。相对路径从 `env.gradle` 所在目录解析。 |
| `runtimeDir` | 与 `importDir` 二选一 | 只放运行文件的目录。填写时必须同时填 `configDir`。 |
| `configDir` | 与 `importDir` 二选一 | 直接指向某一组快照，例如 `DEV_GROUP`。NEW 只有在放入预制 `secrets.json` 时可以单独填它。 |
| `confirmSource` | 来源变化时 | 工具提示摘要后填入，再重跑 Setup。每次来源内容变化都要重新核对。 |

### fieldCrypto

分组可省略。全新库执行原来的 Setup 即可。已准备过的旧环境必须先取得原密钥，按[接管、备份与轮换](../docs/guides/deployment/FIELD-CRYPTO.md)操作。私钥和密钥内容不得放进此分组。

| 字段 | 说明 |
|---|---|
| `suite` | 首次生成默认 `SM4GCM`，可填 `AES256GCM`。已有材料时指定套件用于核对，单改此项不能换钥。 |
| `scope` | 默认 `环境:incarnation`。独立签发站点填其登记值，接管旧文件填实际原值，禁止事后改动。 |
| `sourceDir` | 私有来源目录，包含 iam.json 和 member.json。相对路径以 env.gradle 所在目录为准。NEW 一次性接管后移除此项。IMPORT 默认取 runtime 同级的 field-keys。 |
| `stageVersion` | NEW 显式预装数据密钥，例如填 `d2` 并指定 suite。保留当前写版本和所有旧数据密钥。 |
| `activeVersion` | 非受管 NEW 在已完成双读预装后另一步指定文件活动版本。受管站点按签名策略切换。 |

`ingotCheckDev` 和 `ingotInitDev` 及其 Test、Prod 入口会核对托管文件。DEV 的 IDEA 和服务运行文件仅包含本服务路径与作用域，不含字段密钥内容。索引 HMAC 固定，禁止普通轮换。向导选项 8 配置自动备份，选项 2 立即备份，选项 3 隔离恢复。

### nacos

| 字段 | 必填 | 留空时 |
|---|---|---|
| `serverAddr` | DEV 可空；TEST、PROD 须有实际地址 | DEV 写入 `localhost:8848,localhost:18848,localhost:28848`。单节点请写成 `localhost:8848`。init 发布时使用其中第一个地址。 |
| `namespace` | 否 | `ingot`。填 Nacos 的 namespace ID。 |
| `username` | 是，或由 IMPORT 来源提供 | 无默认值。 |
| `password` | 是，或由 IMPORT 来源提供 | 无默认值。 |

### mysql

| 字段 | 必填 | 留空时 |
|---|---|---|
| `host` | 否 | 不写入运行文件。DEV 服务模板默认 `localhost`，TEST、PROD 模板默认 `mysql-db`。init 读运行文件，文件里没有主机时按 `localhost` 连接。 |
| `port` | 否 | 服务模板默认 `3306`。init 在运行文件没有端口时也使用 `3306`。 |
| `username` | NEW 必填；IMPORT 可由来源提供 | 无默认值。init 未另填管理账号时使用这个账号，账号需要能建库。 |
| `password` | 与用户名成对 | 无默认值。 |
| `iamDatabase` | 否 | 新建环境为 `ingot_iam`。已经准备过的环境沿用上次的库名，IMPORT 取导入来源里的库名。写入 `IAM_DATABASE`。 |
| `authDatabase` | 否 | 新建环境为 `ingot_auth`。已有环境沿用原值。写入该服务的 `MYSQL_DATABASE`。 |
| `memberDatabase` | 否 | 新建环境为 `ingot_member`。已有环境沿用原值。 |
| `fileDatabase` | 否 | 新建环境默认为 `ingot_file`。 |
| `securityDatabase` | 否 | 新建环境为 `ingot_security`。已有环境沿用原值。 |
| `auditDatabase` | 否 | 独立审计库，默认 `ingot_audit`。CENTRAL 时写入审计进程的 `AUDIT_DATABASE`。 |

各库名都要在执行 init 前确定。留空的 Auth、Member、Security、File 会落到默认的 `ingot_*`，可能连上已经在用的库。

### redis

| 字段 | 必填 | 留空时 |
|---|---|---|
| `host` | 否 | DEV 模板默认 `localhost`，TEST、PROD 模板默认 `redis`。 |
| `port` | 否 | 模板默认 `6379`。 |
| `password` | 是，或由 IMPORT 来源提供 | 无默认值。 |

### minio

| 字段 | 必填 | 留空时 |
|---|---|---|
| `endpoint` | 否 | DEV 模板默认 `http://127.0.0.1:9000`，TEST、PROD 必填受管 HTTPS 地址。填 API 地址。仓库单机编排若把 API 暴露在 9000，这里写成 `http://localhost:9000`。 |
| `accessKey` | 是，或由 IMPORT 来源提供 | 无默认值。 |
| `secretKey` | 是，或由 IMPORT 来源提供 | 无默认值。 |

### idea

只对 DEV 生效。TEST、PROD 不生成 IDEA 运行项。

| 字段 | 必填 | 留空时 |
|---|---|---|
| `enabled` | 否 | `true`。`false` 移除未手改的托管运行项，保留自建配置。 |
| `configurationType` | 否 | `SPRING_BOOT`。没有 Spring 支持时填 `APPLICATION`。只接受这两个值。 |

### compose

只用于 TEST、PROD。DEV 文件里出现这个分组会被拒绝。默认规格 `4c8g`，也可选 `8c16g`、`16c32g`。示例和取值规则见 [编排资源](#编排资源)。

| 字段 | 说明 |
|---|---|
| `resourceProfile` | `4c8g`、`8c16g` 或 `16c32g`。决定未单独覆盖的 CPU、内存和副本。 |
| `GATEWAY_PORT` | 1–65535 的整数。 |
| `INGOT_FIELD_KEY_DIR` | 普通包首次安装和外置编排的字段密钥目录。加密部署自动选择实例私有路径，Swarm 使用 Docker Secret。外置目录默认 `/etc/ingot/field-keys`，只接受由字母、数字、点、下划线和短横线组成的规范 Linux 绝对路径。 |
| `<服务大写>_CPUS` | 正数。服务名为 `AUTH`、`IAM`、`MEMBER`、`SECURITY`、`BFF`、`GATEWAY`。 |
| `<服务大写>_MEMORY` | 正数加单位 `b`、`k`、`m` 或 `g`。 |
| `<服务大写>_REPLICAS` | 正整数。 |
| `<服务大写>_CPU_RESERVATION` | Swarm 单副本 CPU 预留，正数，不能高于 CPU 上限。 |
| `<服务大写>_MEMORY_RESERVATION` | Swarm 单副本内存预留，正数且带容量单位。 |

### release

镜像推送和交付读取的选项。Setup、Check 只校验这一组的写法，不把它写进运行文件，修改后也不需要重新 Setup。命令行的同名 `-P` 参数优先于文件，只影响单次调用。不写这一组时全部使用缺省值。路径相对于项目根目录。

```groovy
release {
    platform = 'linux/amd64'
    registry = 'registry.example.com'
    immutableTags = true
    delivery {
        services = ['iam']
        middleware = ['mysql']
        customer = 'customer-a'
    }
}
```

| 字段 | `-P` 参数 | 缺省 | 说明 |
|---|---|---|---|
| `platform` | `ingotPlatform` | `linux/amd64` | 服务器架构，可填 `linux/amd64` 或 `linux/arm64`。准备机的架构可以不同。 |
| `platforms { <服务> = … }` | `ingotPlatform.<服务>` | 无 | 个别服务使用另一种架构。 |
| `registry` | `ingotRegistry` | 模块配置的仓库 | 镜像仓库主机名，可带端口。 |
| `immutableTags` | `ingotImmutableTags` | 未声明 | 推送前确认仓库已开启标签不可变，再填 `true`。未声明时推送任务停止。 |
| `basePackage`、`basePackageSha256` | `ingotBasePackage`、`ingotBasePackageSha256` | 无 | 只在 `delivery.mode = 'REUSE'` 时成对填写。 |

`delivery` 只用于 TEST、PROD，DEV 文件里出现会被拒绝。

| 字段 | `-P` 参数 | 缺省 | 说明 |
|---|---|---|---|
| `services` | `ingotServices` | 当前模式全部服务 | 列表。只更新个别服务时列出，例如 `['iam']`。只交付中间件或前端时写 `[]`，命令行写 `-PingotServices=none`，关闭 `includeEnvironment` 并选择 OFFLINE 或 ONLINE。REUSE 省略此项时继承标准包范围。 |
| `middleware` | `ingotMiddleware` | 不带 | 本次随包带上的中间件：`mysql`、`redis`、`minio`、`nacos`、`xxl-job`。前四个由交付任务按 `platform` 自动导出，`xxl-job` 需要 `middlewareDir`。 |
| `mode` | `ingotDeliveryMode` | `OFFLINE` | `OFFLINE` 生成带镜像 TAR 的离线包。`ONLINE` 先推送再交付仓库摘要。`REUSE` 复用已有标准包。 |
| `customer`、`batch` | `ingotCustomer`、`ingotDeliveryBatch` | `generic`、随机 | 交付对象和批次，进入包名和输出路径。 |
| `platformDist`、`tenantDist`、`proxyDir` | `ingotPlatformDist`、`ingotTenantDist`、`ingotProxyDir` | 不带 | 前端构建目录和同源代理模板目录。带任一端前端时必须有 `proxyDir` 和 `frontendTrust`。 |
| `frontendTrust` | `ingotFrontendTrust` | 不带 | [目标前端构建](../deploy/release/README.md#目标前端构建)使用的独立策略 JSON，含环境、最低世代和公开根。 |
| `platformVersion`、`tenantVersion` | 同名加 `ingot` 前缀 | 取 dist 上级 `package.json` | 前端版本。 |
| `middlewareDir` | `ingotMiddlewareDir` | 自动导出 | 使用自行准备的组件目录。填写后不再自动导出。 |
| `includeEnvironment` | `ingotIncludeEnvironment` | `false` | 先完成该环境的 Setup。启用后连同所选 IAM、Member 的字段密钥一起用 age 加密，交付包内的 deploy.sh 自动安装。 |
| `encryptionMode`、`recipientFile`、`passphraseFile` | 同名加 `ingot` 前缀 | `PUBLIC_KEY` | 随包材料的加密方式和凭据文件。 |

各种交付场景的写法见[服务器交付手册](../docs/guides/deployment/SERVER-DELIVERY.md)。

### overrides

额外的已登记变量，名字必须是大写字母、数字和下划线，例如 `IAM__SERVER_PORT = 5200`。不能使用 `SETUP_` 前缀，也不能和上面分组已经表达的同一变量再写一次。变量用途和分发范围见 [Nacos 配置地图](../nacos/README.md)。

旧写法 `overrides { AUTH__MYSQL_DATABASE = '…' }` 仍可使用。改到 `mysql.authDatabase` 时，把旧值移过去并删除旧覆盖。

### initialize

不写这个分组时，Setup、Check 和 init 都不连接数据库或 Nacos。分组里的布尔值只接受 `true` 或 `false`，缺省为 `false`。init 按数据库、Nacos、账本的顺序处理已生成的运行文件；改完 `env.gradle` 后要先 Setup，再 init。

```groovy
initialize {
    databases = ['iam', 'auth', 'member', 'security', 'file']
    nacos = true
    ledger = true
    apply = false
    overwrite = false
    // adminUsername = 'root'
    // adminPassword = ''
    // platformPassword = ''
}
```

| 字段 | 说明 |
|---|---|
| `databases` | `iam`、`auth`、`member`、`security`，可写成列表或逗号分隔字符串，不能重复。空库执行 `databases/init/<库>.sql`，再执行该库仍在使用的 migrations。无库或无表则初装；表集合和权威指纹一致则跳过；其余停止且不删表。DEV 不写 `ingot_schema_history`。 |
| `nacos` | 把本次 Setup 生成的 14 个 Data ID 发布到运行文件里的 namespace，Group 固定为 `DEV_GROUP`、`TEST_GROUP` 或 `PROD_GROUP`。namespace 不存在时创建。内容相同则跳过，不同则停止。 |
| `ledger` | 处理 Auth 空账本。九张账本表都空时执行 initialize 再 promote；只有一条 PREPARE 控制记录时 promote；已经是 REQUIRED 则跳过。其他状态停止。账本表还没有时，先把 `auth` 放进 `databases`。 |
| `apply` | `true` 且模式为 NEW 时，Setup 成功后接着做上面选中的初始化。IMPORT 即使设为 `true`，也只提示再运行 init。 |
| `overwrite` | `true` 时允许覆盖已经不同的 Nacos Data ID。不影响数据库和账本。 |
| `adminUsername`、`adminPassword` | 建库账号。两个都空时使用运行文件里的 MySQL 账号。只填其中一个会被拒绝。 |
| `platformPassword` | 单行，UTF-8 不超过 72 字节。只在实际初装 IAM 时使用。DEV 留空则为 `11111111`。TEST、PROD 留空会停止。首次登录必须改密。文件和日志不保存这串口令。 |

Auth 的两个 OAuth 客户端取已生成快照 `in-bff-apps.yml` 里的平台和租户客户端、回调和 scope。

Setup 将 IAM 库名写入 `runtime/iam.env`，TEST、PROD 同时写入 `compose.env`。Auth、Member、Security、File 的自定义值进入各自的 `MYSQL_DATABASE`。

| 入口或参数 | 用途 |
|---|---|
| `setup --env <环境>`、`ingotSetupDev/Test/Prod` | 生成或更新对应环境的材料，并执行本地 Check。环境可选 `dev`、`test`、`prod`，脚本无参等同 `setup --env dev`。 |
| `init --env <环境>`、`ingotInitDev/Test/Prod` | 读取该环境已经生成的运行文件和快照，按 [initialize](#initialize) 初装所选空库、发布 Nacos 或启用空账本。 |
| `check --env <环境>`、`ingotCheckDev/Test/Prod` | 只读核对配置、已生成材料和清单。 |
| `secrets --env <环境>`、`ingotSecretsDev/Test/Prod` | [健康报告与终端向导](#密钥日常操作)。Gradle 始终只读。 |
| `inventory --env <环境>`、`ingotSecretsInventoryDev/Test/Prod` | 只读检查后输出[脱敏盘点清单](../docs/guides/deployment/SECRETS-INVENTORY.md)，不连接远端。 |
| `--env-root`、`-PingotEnvRoot` | 单次指定 TEST/PROD 的环境根目录，其下固定 `test`、`prod` 子目录。DEV 固定使用仓库内位置。 |
| `check --compose-env <文件>` | 额外检查指定 Compose 插值文件中的 IAM 库名、运行目录及字段密钥挂载。 |
| `check --process-env --service <服务> --config-dir <Group目录>` | 对照已加载的进程变量和给定快照检查一个服务。需同时传 `--env`，具体示例见 [TEST 和 PROD](#test-和-prod)。 |

## 备份与中断恢复

按[准备材料备份与恢复](../docs/guides/deployment/SECRETS-RECOVERY.md)成套备份 `env.gradle`、`secrets.json`、`field-keys/`、托管清单、输入、运行材料及快照，IMPORT 另外保留原始导出。恢复先核实独立吊销记录与备份，再在隔离目标按原路径还原并只读检查。丢失的原钥无法通过重新运行 NEW 找回。

- 准备中断后重跑原准备命令，工具按恢复记录补完未写完的文件。只读检查发现未完成记录会停止。不要手工删除 `.pending.json`。
- 提示「已有环境材料但本机配置丢失」「已有 secrets.json 但没有托管清单」或「缺少 secrets.json」时，目录里只剩一部分材料，工具不会在上面另起一套密钥。从同一次备份整套恢复。
- 确认放弃原实例时，删除环境目录里 Setup 生成的全部文件，保留 `env.gradle`，再用 NEW 重跑 Setup。新密钥读不了原账本和加密业务数据，Nacos 快照也要重新发布。DEV 仍带托管标记的 IDEA 运行项会被自动替换。

## TEST 和 PROD

TEST 和 PROD 放在仓库之外的**环境根目录**里，目录名固定为 `test` 和 `prod`，各自包含该环境的 `env.gradle` 和 Setup 生成的材料。放在仓库外是因为这里保存实例密钥，重新克隆或清理工作树不能把它带走。

```text
<环境根目录>/
├── test/
│   ├── env.gradle        ← 唯一需要手动维护的文件
│   ├── secrets.json、field-keys/、compose.env、runtime/、nacos/TEST_GROUP/   ← Setup 生成
└── prod/
    └── env.gradle …
```

环境根目录缺省是仓库的同级目录 `../ingot-env`，不需要任何配置。要放到别处时任选一种方式，优先级从高到低：

| 方式 | 写法 | 适用 |
|---|---|---|
| 单次参数 | 脚本 `--env-root <目录>`，Gradle `-PingotEnvRoot=<目录>` | 临时切换，例如换一个客户 |
| 环境变量 | `INGOT_ENV_ROOT=<目录>` | CI 或固定的构建机 |
| `local.gradle` | `ingotLocal { environmentRoot = '<目录>' }` | 本机长期使用，IDEA 双击任务也生效 |

相对路径以项目根为基准。环境根目录必须在仓库之外，也不能和发布输出目录重叠。`env.gradle` 里的导入来源相对于该文件所在目录。[local.gradle 模板](../local.gradle.example)只有两个可选项，不创建这个文件也能使用。

在 IDEA 的 **Gradle → Tasks → ingot** 双击 `ingotSetupTest`、`ingotInitTest`，PROD 使用对应的 `Prod` 任务。在终端按系统选择以下命令。

```bash
./services-env/setup.sh setup --env test
./services-env/setup.sh init --env test
./services-env/setup.sh check --env test
```

```powershell
.\services-env\setup.bat setup --env test
.\services-env\setup.bat init --env test
.\services-env\setup.bat check --env test
```

准备 PROD 时使用 `--env prod`。环境根目录不在缺省位置时加上 `--env-root`。也可直接从终端调用与 IDE 相同的任务。

```bash
./gradlew ingotSetupTest
./gradlew ingotInitTest
./gradlew ingotCheckProd "-PingotEnvRoot=/srv/ingot/customer A"
```

Windows 直接调用任务时使用 `.\gradlew.bat`。

**从旧写法迁移。** 按环境分别指定目录的写法已停用，工具遇到时会停止并给出提示。

| 旧写法 | 新写法 |
|---|---|
| `--env-dir /srv/ingot/env/test`、`-PingotEnvDir=…`、更早的 `--root /srv/ingot/env` | `--env-root /srv/ingot/env`、`-PingotEnvRoot=/srv/ingot/env` |
| `INGOT_TEST_ENV_DIR`、`INGOT_PROD_ENV_DIR` | `INGOT_ENV_ROOT` |
| `local.gradle` 的 `ingotRelease.environments.<环境>.directory` | `ingotLocal.environmentRoot` |
| `local.gradle` 的 `ingotRelease.environments.<环境>` 其余选项 | 该环境 `env.gradle` 的 [release](#release) 分组 |
| `local.gradle` 的 `ingotRelease.output.directory` | `ingotLocal.releaseOutput` |

原目录名不是 `test`、`prod`，或两个环境不在同一个父目录时，先备份，再把目录整体移动或改名到 `<环境根目录>/test`、`<环境根目录>/prod`，然后运行 Setup。位置变化会被当作来源变化，Setup 提示「待确认」并给出一行 `confirmSource = '…'`，把它填进该环境的 `env.gradle` 后重跑 Setup 即可。实例密钥和已生成材料保持不变。

Setup 首次在私有目录创建模式留空的模板，按[模式表](#1-准备本机配置)填写后重跑。TEST、PROD 要提供目标环境可达的 Nacos 地址，可由实际配置或 IMPORT 来源提供。准备成功后，在选定目录找到 `compose.env`、`runtime/` 与对应 Group 的 Nacos 快照。普通交付包将这三类材料另行受控交接，随包交付则使用[受保护配置](../deploy/release/README.md#受保护的客户配置)。加密交付从 `field-keys/` 自动选取所需文件，目标机只需提供已有的 age 解密凭据。[独立 Compose 和 Swarm](../deploy/services/README.md#加密交付) 也使用同一客户包，Worker 无需单独投递密钥。只有普通包初装和外置编排才需受控投递各服务文件。

### 编排资源

Swarm 使用 `4c8g` 时，Setup 从模板带出每个副本 0.5 核和 1 GiB 的预留。双副本生产模板须显式选择 `resourceProfile = '16c32g'`，环境名 PROD 不会自动切换规格。旧输入先核对差异并更新受控材料，避免只复制镜像版本而漏掉预留和副本数。容量、反代及加密路由网格见 [Swarm 部署](../deploy/services/README.md#linux-swarm-部署)。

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

准备完成后，按[服务器交付手册](../docs/guides/deployment/SERVER-DELIVERY.md)推送镜像或生成交付包。参数细节见[构建与发版手册](../deploy/release/README.md)。随包交付实际环境材料时，用同一目录的校验结果和受保护交付流程。

Auth、Gateway、IAM 和 Member 的 PROD 镜像默认以 128 MiB 初始堆启动，最大堆按容器内存上限的 50% 计算。平台向容器直接注入 `JAVA_OPTS` 时，整项会覆盖镜像默认值。请保留 `-Dspring.profiles.active=prod`，并核对堆大小与对应的 `*_MEMORY` 限额。

### 首装账本与确认目标

NEW 从三组首装模板生成快照时，把同一稳定实例号写入 Auth 的 `ingot.security.ledger.incarnation` 和 IAM 的 `ingot.security.retention.auth-incarnation`。只替换准确占位，已有显式值必须匹配。重复运行不换实例，不回写仓库。导入的旧快照尚未启用确认时可以保留原 IAM 占位，启用前先核实 Auth 控制记录并补齐。工具遇到不同实例、无效布尔开关或确认端未就绪时拒绝，不打印实例号。

生成材料前先核对 Auth 和 IAM 的同一口令存储模式。选择 `SHADOW`、`MIRROR` 或 `TARGET` 时，两端的快照必须都引用 `INGOT_PASSWORD_STORAGE` 才能统一用该变量覆盖。若直接写入快照，移除未引用的变量并核对两端最终值。单进程检查不能替代两端联合核对。

初装开关见 [Nacos 配置](../nacos/README.md#配置整理与数据库迁移的边界)。已有安装在确认配置来源变化前先核对原投影读者、兼容程序、回退包和当前确认状态。按实际版本保留历史开关，不直接用首装模板替换在线快照。

### 预制初装材料

环境负责人可预先将完整私有 `secrets.json` 放入全新实例目录，在 `env.gradle` 选 NEW 并填 `configDir` 指向配套初装快照。工具核对 `provision`、实例、各版本引用及公私钥后复用。仅限独立空库首装。没有原字段材料时生成首套密钥，已有预制字段密钥时须同时指定 `fieldCrypto.sourceDir` 和匹配作用域。

预制材料的字段结构如下。空串仅表示填写位置，版本映射取自对应环境的基础快照。

```json
{
  "env": "test",
  "incarnation": "",
  "provision": true,
  "ledger_versions": {"v1": "AUTH_LEDGER_ENCRYPTION_KEY_V1"},
  "hybrid_versions": {"k-h2-dev": "CRYPTO_HYBRID_PRIVATE_KEY_H2"},
  "keys": {
    "BFF_AUTHORITY_HMAC_KEY": "", "GATEWAY_AUTHORITY_HMAC_KEY": "",
    "IAM_AUTHORITY_HMAC_KEY": "", "MEMBER_AUTHORITY_HMAC_KEY": "", "SECURITY_AUTHORITY_HMAC_KEY": "",
    "FILE_AUTHORITY_HMAC_KEY": "",
    "AUTH_MUTATION_HMAC_KEY": "", "IAM_MUTATION_HMAC_KEY": "",
    "AUTH_LEDGER_ENCRYPTION_KEY_V1": "", "AUTH_LEDGER_INDEX_KEY": "",
    "CRYPTO_HYBRID_PRIVATE_KEY_H2": ""
  }
}
```

文件池启用时另按[独立文件入口](../nacos/README.md#新项目文件接入)配置 FILE_ENTRY_AUTHORITY_HMAC_KEY。它不属于上述常规密钥导入清单。

实例标识为 16–64 位字母、数字、下划线或连字符。六份常规调用方 HMAC 与两份变更 HMAC 各自独立，Base64 解码至少 32 字节。账本各版本和索引各为独立的 32 字节 Base64 材料。HYBRID 按 `key-pairs.<kid>.suite` 生成或核对材料。RSA 使用 2048 位 PKCS8 DER 私钥，SM2 使用 32 字节大端标量，环境变量均采用标准 Base64。初装时为生成的公钥签发清单，根私钥只保存在签发机受限目录的 `secrets.json` 的 `h2_roots` 中，不注入进程，不把该文件交付给服务。仅全新受控部署可设 provision 为 true，并在独立快照用 `REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION`、`REPLACE_WITH_PUBLIC_KEY` 标明待填位置。已有具体值必须匹配。既有环境沿用原实例和材料，禁止借此轮换。

### h2 双套件初装

DEV、TEST、PROD 的仓库模板默认使用 RSA。首次以 `NEW` 运行 Setup 前，在签发机的独立初装副本中找到对应环境的 [in-security-crypto.yml](../nacos/DEV_GROUP/in-security-crypto.yml)。把以下条目与现有 RSA 条目并列放在 `ingot.security.crypto.hybrid.key-pairs` 下。示例按 DEV 命名，其他环境使用独立的 `kid` 和材料。

```yaml
k-h2-dev-sm2:
  suite: SM2_SM4GCM
  public-key: REPLACE_WITH_PUBLIC_KEY
  private-key: ${CRYPTO_HYBRID_PRIVATE_KEY_H2_SM2}
```

将 `ingot.security.crypto.hybrid.active-kid` 设为 `k-h2-dev-sm2`，与 `key-pairs` 同级。首次 Setup 生成两套材料并签发清单，SM2 为唯一的 `active`，RSA 为 `accept`。传输私钥只传给 BFF、IAM 和 Member。清单使用 RSA 的 SPKI DER 或 SM2 的 65 字节未压缩点。签名、活动项、套件、密钥配对或有效期不符时检查失败。部署预检需要 Python cryptography 和支持所选套件的 OpenSSL。首次交付按[目标前端构建](../deploy/release/README.md#目标前端构建)核对信任根和最低世代。

重复准备默认复用已签清单。个人 DEV 可授权原根续签，共享站点由独立签发方续签。续签保留原套件。已有实例[切换套件](../docs/guides/deployment/SECRETS-LIFECYCLE.md#h2-签发端)时不能重跑初装来换钥。

### 外置配置与部署预检

选择外置模式时，在编排 .env 中指定 `INGOT_SERVICE_ENV_DIR=/srv/ingot/env/test/runtime` 与核实的 IAM_DATABASE。额外核对 `INGOT_FIELD_KEY_DIR` 与生成的 `compose.env` 一致。也可按[部署说明](../deploy/services/README.md#单独交付)在同一 Shell 从生成结果传入库名，避免重复填写。Shell 同名选择与文件冲突会失败。未指定目录才使用编排旁旧 services-env，禁止混读。

单独交付时用 `./deploy/services/package.sh /path/to/new-services.tar.gz` 打包脚本和模板，另行受控传递运行目录。Swarm 必须使用包装脚本转换引号并显式传递插值。环境变更后重建容器。PROD 改用 prod、PROD_GROUP、独立目录和材料。两者均须核对实际镜像内 profile、网络地址、证书、各实例持久目录和备份恢复能力。

平台直接注入时，在有 JDK 21、完整仓库和目标服务相同进程输入的受控环境执行以下只读检查，无需本地保存生产秘密。IAM 和 Member 需要对本服务私有字段密钥文件具有读权限。单进程无法核对另一端，另行核对双方配对。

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
| 误删 `dev` 目录后仍提示拒绝覆盖 IDEA 运行项 | 保留原库时先从同一次备份恢复完整环境和字段密钥，禁止对原库重新生成。仅放弃原实例并另建空库时，确认目录已清空后再运行 `ingotSetupDev`。它会生成新的实例密钥，并覆盖仍带托管标记的 `Ingot_DEV_*.xml`。去掉标记或自建的同名文件不会被覆盖，请先另存。密钥删除后无法回到原实例 |
| 提示配置丢失、没有托管清单或缺少 `secrets.json` | 环境目录只剩一部分材料。按[备份与中断恢复](#备份与中断恢复)整套恢复，或确认放弃原实例后清掉生成文件重新准备 |
| IDEA 看不到运行项 | 确认以仓库根为项目、Gradle 同步完成，刷新项目文件。自建或改掉托管标记的同名配置请先另存，再重新准备 |
| Windows 权限或占用错误 | 使用本地 NTFS，关闭占用目标的编辑器，核对托管文件及所在私有目录的所有者和访问权限。勿递归改整个项目权限 |
| Unix 已有 IDEA 目录权限过宽 | 核对所有者，确认是自己的本地私有目录后，将 `.idea/runConfigurations` 权限设为 700。生成文件应为 600。不要递归修改整个项目 |
| 预检通过却没有新配置 | 核对 Nacos 实际 namespace、Group、发布内容和镜像 profile，按需重建进程 |
| 账本未就绪 | Setup 不连接数据库。空账本在 `initialize.ledger = true` 后运行 init。已经是 REQUIRED 的账本不会被清空，按维护手册处理 |
| 目录冲突或上次中断 | 停止并发准备，检查权限和恢复记录，重跑原入口。检查通过前不要使用混合文件 |


## 受管站点的密钥操作

[轮换、紧急吊销与恢复手册](../docs/guides/deployment/SECRETS-LIFECYCLE.md)列出签发目录、策略公钥、节点回执和分发步骤。使用 setup.sh 或 setup.bat 的 bootstrap、plan、rotate、revoke、status、resume、retire、restore、publish 动作。每个动作只接收 --env。Gradle 任务遵循 ingotSecrets 加动作及环境，如 ingotSecretsStatusTest。准备、初始化和只读盘点维持原入口。
