# Ingot 开发环境插件

根项目通过 `pluginManagement.includeBuild` 从本目录加载 `com.ingot.plugin.environment`。插件随仓库源码构建，无需发布到 Maven，也无需安装 IDEA 扩展。开发机需要 JDK 21 和 Git，首次构建需能获取 Gradle Wrapper 和工具依赖。

## 在 IDEA 中使用

同步根项目的 Gradle 工程，打开 **Tasks → ingot**。Check、Inventory 和独立签发操作在 **Tasks → other**，也可按原任务名调用。

| 任务 | 使用时机 |
|---|---|
| `ingotSetupDev` | 读取 services-env/env.gradle，生成并核对运行文件。默认生成七个独立 Spring Boot 配置，按[审计模式](../../services-env/README.md#可选审计服务)增补 Audit |
| `ingotInitDev` | 按 `initialize` 初装所选空库、发布 DEV 快照或启用空账本。先完成 Setup |
| `ingotSecretsDev`、`ingotSecretsTest`、`ingotSecretsProd` | 只读健康报告。需设置或操作时按报告提示打开[终端向导](../../services-env/README.md#密钥日常操作) |
| `ingotSecretsInventoryDev`、`ingotSecretsInventoryTest`、`ingotSecretsInventoryProd` | 在只读检查后输出[密钥和凭据清单](../../docs/guides/deployment/SECRETS-INVENTORY.md)，CLI 用 `inventory --env dev` |
| `ingotCheckDev` | 已有 DEV 时只读核对本机输入和生成文件 |
| `ingotSetupTest`、`ingotSetupProd` | 从环境根目录的 `test`、`prod` 子目录读取 env.gradle，生成运行文件、编排输入、分组快照并自检。环境根目录缺省是仓库同级的 `../ingot-env` |
| `ingotInitTest`、`ingotInitProd` | 对已经 Setup 的 TEST 或 PROD 目录执行同一套初始化。TEST、PROD 初装 IAM 必须填写 `platformPassword` |
| `ingotCheckTest`、`ingotCheckProd` | 只读核对已选环境，缺件或发现中断时提示恢复 |


没有 IDE 时，运行 `./services-env/setup.sh` 或 `.\services-env\setup.bat` 准备 DEV。指定环境用 `setup --env test|prod`，环境根目录不在缺省位置时加 `--env-root <目录>`，初始化用 `init --env dev|test|prod`，只读复查用 `check --env dev|test|prod`。Setup 只写本机文件。`initialize.apply = true` 且模式为 NEW 时，Setup 结束后继续初始化；IMPORT 运行 init。首次缺配置时会创建私有模板并以待填写状态退出。普通 Gradle 同步不会读取配置。字段见[环境手册](../../services-env/README.md#高级配置与参数)，交付到服务器见[服务器交付手册](../../docs/guides/deployment/SERVER-DELIVERY.md)，全部任务和依赖见[任务说明](../README.md#任务一览)。

三个环境共用 [fieldCrypto 配置](../../services-env/README.md#fieldcrypto)。Setup 生成或导入独立的 IAM、Member 字段密钥，Check 和 Init 校验原材料。健康、盘点与 age 灾备包含两份密钥环。ProtectedExport 在同一只读锁内按服务将密钥写入 age 加密流。投递、预装和签名切换按[数据库字段加密手册](../../docs/guides/deployment/FIELD-CRYPTO.md)执行。

## 维护与验证

- [插件入口](./src/main/java/com/ingot/plugin/environment/EnvironmentPlugin.java)注册任务，执行时启动独立 JVM。声明解析器使用 Wrapper 附带的 Groovy 读取语法树，只接受定义的分组和字面量。不要在根工程用 apply from 加载本机配置。
- [CLI 子项目](./cli/)负责读取、生成和校验环境文件。[Shell](../../services-env/setup.sh) 和 [BAT](../../services-env/setup.bat) 也通过 Wrapper 单独构建并调用同一个 CLI。
- [跨平台演练](./integration-tests/SetupSmoke.java)在临时工程中验证真实脚本和 Gradle 任务，使用合成输入。

从仓库根目录执行以下命令。Windows 将 `./gradlew` 换成 `.\gradlew.bat`。

```bash
./gradlew -p ingot-plugin/ingot-environment-plugin validatePlugins :cli:test
java ingot-plugin/ingot-environment-plugin/integration-tests/SetupSmoke.java
```

需要单独调用组合构建中的维护任务时，使用 `:ingot-environment-plugin:` 前缀，例如 `./gradlew :ingot-environment-plugin:validatePlugins`。

### 完整回归

[verify.sh](./integration-tests/verify.sh) 由维护者显式运行。普通插件构建和 IDEA 同步不会触发它。脚本根据自身位置找到仓库根目录，也可从其他目录用绝对路径调用。

```bash
./ingot-plugin/ingot-environment-plugin/integration-tests/verify.sh
```

脚本会构建含可选 Audit 在内的八个后端制品并运行定向测试。[环境测试](../../services-env/test_setup.py)调用 [Spring 绑定检查](./integration-tests/SpringConfigCheck.java)验证三个环境的 CENTRAL 配置与实际 JAR 绑定。使用带 Java 和 Spring Boot 支持的 IDEA 并设置 `IDEA_HOME` 后，还会调用 [IDEA 配置检查](./integration-tests/IdeaConfigCheck.java)读取默认模式的七个运行项。macOS 可将该变量设为 IDEA 应用包的 `Contents` 目录。

完整覆盖需要 Bash、已缓存的 Gradle 依赖、Python 3.9+、PyYAML、cryptography、支持 SM2 的 OpenSSL、Docker CLI 和 Compose 插件。隔离加密备份回归还需要 PATH 中有 `ingot-age`，并在测试虚拟环境安装 `pyrage` 生成合成身份。核对测试输出中的跳过项。原生 Windows 使用上面的跨平台演练和插件单测。

## 受管站点

[密钥生命周期运维手册](../../docs/guides/deployment/SECRETS-LIFECYCLE.md)列出 Bootstrap、Plan、Rotate、Revoke、Status、Resume、Retire、Restore、Publish 的授权和签发条件。每项注册 Dev、Test、Prod 三个 Gradle 任务，如 `ingotSecretsStatusTest`。运行环境提供 Python 和 cryptography，签发私钥不进入 Gradle 参数或普通交付包。
