# ingot-plugin

Ingot 的 Gradle 插件集中在本目录。根项目从同一次检出加载环境、装配和发布三个插件，它们共同提供 IDEA **Tasks → ingot** 分组里的任务。

| 插件 | Plugin ID | 负责什么 | 接入方式 |
|---|---|---|---|
| [环境准备](./ingot-environment-plugin/README.md) | `com.ingot.plugin.environment` | Setup、Init、Check | 独立构建，随仓库分发 |
| [服务装配](./ingot-assemble-plugin/README.md) | `com.ingot.plugin.assemble` | JAR 装配、镜像构建、导出和推送 | 仓库内组合构建，也可独立发布至 Maven |
| 发布交付 | `com.ingot.plugin.release` | 标准包、交付包、中间件导出 | 仓库内组合构建 |
| MyBatis-Plus 代码生成 | `com.ingot.plugin.mybatis` | `mybatisPlusGenerator` | Maven |

使用方法不在这里：本机开发看[环境准备手册](../services-env/README.md)，交付到服务器看[服务器交付手册](../docs/guides/deployment/SERVER-DELIVERY.md)。本页说明有哪些任务、它们之间如何依赖、配置从哪里读。

环境、镜像和发布插件共用 [Workspace](shared/src/main/java/com/ingot/declarations/Workspace.java) 的模式校验与服务范围。只在[环境配置](../services-env/README.md#可选审计服务)选择 `AUDIT_MODE`，无需在 release 中重复声明。全量、局部和复用包按[交付范围](../deploy/release/README.md#审计服务范围)核验。

## 任务一览

`ingot` 分组只放日常入口。根项目有 14 个常用任务。

| 任务 | 作用 | 读取的配置 |
|---|---|---|
| `ingotSetupDev` / `Test` / `Prod` | 按 `env.gradle` 生成或接管环境材料及[字段密钥](../services-env/README.md#fieldcrypto)，完成本地检查 | 该环境的 `env.gradle` |
| `ingotSecretsDev` / `Test` / `Prod` | 只读健康摘要与操作建议 | [已准备环境](../services-env/README.md#密钥日常操作) |
| `ingotInitDev` / `Test` / `Prod` | 初始化所选空库、Nacos 配置和空账本 | 该环境 `env.gradle` 的 `initialize` 分组 |
| `ingotPushDev` / `Test` / `Prod` | 构建所选服务的镜像并推送到仓库 | 该环境 `env.gradle` 的 `release` 分组 |
| `ingotDeliverTest` / `Prod` | 生成可以拿到服务器部署的交付包 | 该环境 `env.gradle` 的 `release` 分组 |

每个服务模块 4 个：

| 任务 | 作用 |
|---|---|
| `ingotAssemble` | 装配当前模块的 JAR |
| `dockerPushDev` / `Test` / `Prod` | 只构建并推送当前这一个服务 |

模块下另有代码生成插件的 `mybatisPlusGenerator`，与交付无关。

其他任务按需运行，不占 `ingot` 分组。IDEA 把它们显示在 **Tasks → other**，终端可以照常按名字调用。

| 任务 | 作用 | 什么时候会单独用到 |
|---|---|---|
| `ingotSecretsInventoryDev` / `Test` / `Prod` | [只读盘点](../docs/guides/deployment/SECRETS-INVENTORY.md) | 需要材料版本和服务持有关系的 JSON 清单 |
| `ingotSecrets<动作><环境>` | [受管站点签发操作](../docs/guides/deployment/SECRETS-LIFECYCLE.md) | 按原流程独立调用 |
| `ingotCheckDev` / `Test` / `Prod` | 只读核对环境配置和已生成材料 | 想确认改动是否已生效，但不想写文件 |
| `ingotBuildDev` / `Test` / `Prod` | 构建所选服务的镜像，不导出不推送 | 只想验证镜像能否构建 |
| `ingotSaveDev` / `Test` / `Prod` | 构建并导出镜像 TAR | 只要镜像 TAR，不要交付包 |
| `ingotPackageTest` / `Prod` | 生成离线标准包，只含服务镜像和部署工具 | CI 先出标准包，之后用 REUSE 给多个客户组装 |
| `ingotPublishTest` / `Prod` | 推送镜像并生成在线标准包 | CI 的在线发布 |
| `ingotExportMiddlewareTest` / `Prod` | 按目标平台导出所选中间件 | 想提前拉好中间件镜像 |
| `ingotPrepareReleaseTest` / `Prod` | 交付输入检查 | 不单独使用 |
| `ingotPrepareDeliveryInputsTest` / `Prod` | 随包交付环境材料时构建环境工具 | 不单独使用 |
| 模块 `shiftDockerfile*`、`dockerBuild*`、`dockerVerify*`、`dockerSave*` | 单个服务的镜像步骤 | 排查某个服务的镜像问题 |
| 模块 `cleanAll` | 清理装配输出 | 需要彻底重新装配 |

## 任务依赖

箭头表示「先执行」。交付任务按配置决定带上哪些分支，没有选中的部分不会执行。

```text
ingotSetup<Env>                    （独立，只读写环境目录）
ingotSecrets<Env>                  （独立，只读报告）
ingotInit<Env>                     （独立，需要先 Setup）

ingotPush<Env>
└─ 每个所选服务：dockerPush<Env>
   └─ dockerVerify<Env> ─ dockerBuild<Env> ─ shiftDockerfile<Env> ─ ingotAssemble ─ assemble（bootJar）

ingotDeliver<Env>
├─ ingotPrepareDeliveryInputs<Env> includeEnvironment = true 时构建环境工具
├─ ingotPrepareRelease<Env>        确定服务和平台，检查前端和环境，早于镜像操作
├─ ingotExportMiddleware<Env>      选了 middleware 且没有填 middlewareDir 时，预检后按需导出
└─ 按 delivery.mode 三选一
   ├─ OFFLINE → ingotPackage<Env>
   │            └─ 每个所选服务：dockerSave<Env> ─ dockerBuild<Env> ─ …（同上）
   ├─ ONLINE  → ingotPublish<Env>
   │            └─ 每个所选服务：dockerPush<Env> ─ dockerVerify<Env> ─ …（同上）
   └─ REUSE   → 不构建镜像，直接使用 basePackage 指定的标准包
```

中间件导出后先验证组件，再准备工具与服务镜像。构建记录用 `localId` 核对本机标签。若 Docker 未提供配置摘要注解，构建阶段可暂缺 `imageId`，导出或推送前从已核验的 TAR 确定。服务和工具使用相同的校验逻辑。交付清单的 `imageId` 始终绑定配置摘要，REUSE 和在线仓库核对沿用此值。详见 [Docker Desktop 上的镜像摘要](../deploy/release/README.md#docker-desktop-上的镜像摘要)。

`services = []` 时不会有任何服务的构建任务入图。执行前加 `--dry-run` 可以看到本次实际的任务清单。

## 配置从哪里读

| 内容 | 位置 | 说明 |
|---|---|---|
| DEV 的全部配置 | `services-env/env.gradle` | 固定在仓库内，已被 Git 忽略 |
| TEST、PROD 的全部配置 | `<环境根目录>/test/env.gradle`、`<环境根目录>/prod/env.gradle` | 环境根目录缺省是仓库同级的 `../ingot-env` |
| 本机位置（可选） | 仓库根 `local.gradle` | 只有 `environmentRoot` 和 `releaseOutput` 两项，见[模板](../local.gradle.example) |
| 中间件的版本和镜像 | [deploy/middleware/components.json](../deploy/middleware/components.json) | 唯一维护处。编排和初始化文件在同级的 `<组件>/` 目录 |
| 模块的默认仓库和平台 | [config/docker-assemble.gradle](../config/docker-assemble.gradle) | 全部服务共用 |

同一个选项的取值顺序是：命令行 `-P` 参数、该环境 `env.gradle` 的 `release` 分组、模块配置、缺省值。IDEA 双击任务和终端执行读到的是同一份文件。字段说明见[配置参考](../services-env/README.md#release)。

环境根目录的取值顺序是：`-PingotEnvRoot`（脚本为 `--env-root`）、环境变量 `INGOT_ENV_ROOT`、`local.gradle` 的 `ingotLocal.environmentRoot`、缺省的 `../ingot-env`。

配置文件只接受字面量声明。脚本、函数调用和变量插值会被拒绝，报错信息不回显文件里的值。

## 中间件导出

`ingotExportMiddleware<Env>` 对所选的每个组件做这些事：

1. 从 `components.json` 读版本和镜像，从 `deploy/middleware/<组件>/` 读编排、变量模板和初始化文件。
2. 读取仓库清单，找到目标平台对应的镜像摘要并按摘要拉取。准备机架构和目标平台可以不同。
3. 导出镜像 TAR，核对镜像 ID、平台、各层摘要和归档结构。导出期间临时占用的本机同名标签在结束后恢复原样。
4. 把结果写到 `<发布输出>/components/<组件>/`，包括 `component.json`、配置文件、`images/<架构>.tar` 和 `references/<架构>.json`。

同一版本、同一平台已经导出且摘要一致时直接跳过。`xxl-job` 不在清单内，需要用 `middlewareDir` 指向自行准备的组件目录。

清单内的上游镜像只核对身份和结构，不做层内文件的秘密扫描。它们不是本仓库的构建产物，内置的测试密钥会造成误报。本仓库构建的服务镜像、部署工具镜像，以及通过 `middlewareDir` 提供的其他来源镜像仍然全部扫描。

## 开发

```text
ingot-plugin/
├── shared/                         # 三个插件共用的声明解析和位置约定（com.ingot.declarations）
├── ingot-environment-plugin/       # 独立 Gradle 构建
│   ├── src/                        # 插件入口
│   ├── cli/                        # 脚本和 Gradle 共用的环境工具
│   └── integration-tests/          # 按需运行的跨模块验证
├── ingot-assemble-plugin/          # 镜像会话、服务镜像任务、归档核验
│   └── integration-tests/
├── ingot-release-plugin/           # 标准包、交付包、中间件导出、部署工具镜像
│   └── integration-tests/
└── ingot-mybatisplus-plugin/       # 代码生成
```

```bash
# 编译和单元测试
./gradlew -p ingot-plugin/ingot-environment-plugin build :cli:test :cli:installDist
./gradlew -p ingot-plugin/ingot-assemble-plugin compileGroovy
./gradlew -p ingot-plugin/ingot-release-plugin compileGroovy

# 查看任务分组
./gradlew tasks --group ingot
./gradlew :ingot-service:ingot-gateway:tasks --group ingot

# 集成验证，使用隔离的临时工程和真实 Docker，不推送到外部仓库
java ingot-plugin/ingot-environment-plugin/integration-tests/SetupSmoke.java
python3 ingot-plugin/ingot-assemble-plugin/integration-tests/verify-images.py
python3 ingot-plugin/ingot-release-plugin/integration-tests/verify-mixed.py

# 字段密钥加密交付。使用 Python 3.11+、PyYAML、cryptography、pyrage 和 PATH 中的 ingot-age。
# 先执行上面的 :cli:installDist。检查测试结果，工具缺失时集成用例会跳过。
python3 -B -m unittest discover -s deploy/release/tests -p test_field_delivery.py -v
```

装配和代码生成插件可以发布到本地 Maven 供外部项目使用：

```bash
./gradlew :ingot-assemble-plugin:publishToMavenLocal \
          :ingot-plugin:ingot-mybatisplus-plugin:publishToMavenLocal
```

## License

[LICENSE](../LICENSE)
