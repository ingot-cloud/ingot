# 跨平台初始化验证

下文按验证批次保留 D21–D32、T18–T29 和 A21–A30 的结果。2026-12-13 用户确认原生 Windows 免验，各批次跳过数不变。操作步骤见[首次使用手册](../../../../../services-env/README.md)，最终结果见[统一验收清单](./MANUAL-ACCEPTANCE.md#prod-handoff)。

## 模式收敛为 NEW 和 IMPORT · D32 / V19

- 2026-12-09 macOS JDK 21。插件校验和 CLI 单测 20 项通过，3 项 Windows 专项跳过。真实 Wrapper 的跨平台演练通过，覆盖三环境的 NEW、IMPORT、重复准备和已停用参数提示。
- 环境测试 27 项通过，2 项按条件跳过（IDEA 解析器、六服务 bootJar 的 Spring 绑定）。新增覆盖：重复准备密钥不变；只缺清单时拒绝且密钥原样保留；`dev` 目录清空后 NEW 生成新密钥并替换带标记的运行项；只剩 `secrets.json` 时拒绝；非本工具格式的未完成记录拒绝且不动现场；`mode = 'EXISTING'` 被拒绝。TEST、PROD 的预制材料流程改为先 Setup 再做编排检查。部署预检 8 项通过。
- 本机已有 DEV（记录模式 NEW）用新版工具执行只读 Check 通过，未写入任何文件。
- 本轮未运行完整 `verify.sh`，后端定向测试、六服务 bootJar、Spring 绑定和 IDEA 解析器沿用 V18 结果。未连接真实数据库或 Nacos。原生 Windows 未执行。

## 四服务库名配置 · D31 / V18

- 2026-12-08 macOS 上的 JDK 21、Gradle Wrapper 和 Shell 隔离演练通过。DEV、TEST 的新环境采用默认库名。DEV、PROD 的自定义库名按服务分发，TEST、PROD 的 IAM 库名同步进入 `compose.env`。已托管 DEV 省略字段后保留原库名，IMPORT 读取配套导出，IAM 库名无法确定时停止并提示。
- 完整回归 165 项通过，3 项 Windows 专项跳过。六服务 bootJar、Spring 配置绑定和 IDEA 运行项解析通过。本机已有 DEV 使用新版工具执行只读 Check 通过。测试使用隔离目录，无真实数据库或 Nacos 发布操作。

## 环境命令与发版入口收口 · D30 / V17

- 2026-12-08 macOS JDK 21 完整回归通过。110 项后端、13 项 CLI、8 项部署预检、6 项命名检查和 28 项环境测试，共 165 项通过，另有 3 项 Windows 专项跳过。六项 bootJar 构建和 Spring 配置绑定通过。IDEA 配置解析器和真实 Wrapper 的三环境演练通过。
- 合成旧 DEV 和 TEST/PROD 目录的只读检查及接管通过。旧 Unix 事务覆盖中断写入、暂存文件及链接恢复。额外用标准库 Python 恢复仓库外 TEST 目录，确认不存在的目标目录不会被创建。
- Gradle 任务列表核对了根和模块的 TEST/PROD 任务。Package、Publish 的全量 dry-run 各解析出六个服务的镜像任务。Deliver 的 OFFLINE、ONLINE 和 REUSE 任务图通过。使用 P3 记录的 TEST 在线标准包及其独立摘要实际组装两份 REUSE 客户包，前置校验和 CI 交接回归通过。
- 本机 Docker 守护进程不可用，实际镜像构建、推送和 Linux 目标机安装本轮未执行。原生 Windows 仅静态检查 BAT 帮助与 CRLF。

## 统一配置与 Spring Boot · D27–D29

本节及后续批次保留当时的输入方式和验证范围。当前操作以[开发手册](../../../../../services-env/README.md)为准。

- macOS 本机先通过原 DEV 的只读检查，再执行根项目 Setup 迁移。已生成私有 env.gradle，权限为 600。Gradle 和 Shell 均已复查通过。逐文件比对确认稳定材料、七份运行文件和十三份本机快照字节不变。未发布 Nacos、未操作数据库、未启动业务服务。
- 六份托管 XML 现为 Spring Boot，使用 dev。真实 IDEA 的两种配置解析器均在隔离工程校验了主类、模块、工作目录、profile 和环境。未改动手工配置或 Services 的显示偏好。窗口内的实际 Run/Debug 仍按统一清单验收。
- 隔离验证覆盖首次待填写、填好一次准备、旧输入迁移、团队导入、重新确认、模式冲突、只读发现变更、保护手改、切换运行类型及关闭生成。普通 Gradle 调用即使遇到无效的本机文件仍能完成。

本轮 macOS 完整回归 **159 项通过、0 项失败、3 项原生 Windows 专项跳过**。通过项包括 110 项后端、10 项 CLI、8 项部署预检、6 项命名和 25 项环境测试。六个 bootJar 构建通过。整理来源检查逻辑和首次检查提示后，在 macOS 与隔离 Linux JDK 21 容器再次运行插件校验、单测和真实 Wrapper 演练。最终版另复跑迁移、来源变化、配置只读检查和 IDEA 解析四项，均通过。本机无参数 Shell 准备后再运行 Gradle Check，配置、运行项和材料的内容及修改时间均未变化。Linux 使用公开模板和构建缓存，无 Git 元数据。未运行原生 BAT 和实际 IDE 窗口调试。下方历史批次不累计。

## 集成测试迁移复验 · D26 / V16

三个 Java 检查工具与 [verify.sh](../../../../../ingot-plugin/ingot-environment-plugin/integration-tests/verify.sh) 已集中到环境插件。旧目录和转发入口均未保留。脚本从自身位置定位仓库。单独运行插件的 `build :cli:test`，任务清单只包含插件和 CLI 的构建、校验及单测。

首次从仓库外运行完整回归时，干净检出用例失败。Git 忽略了测试夹具提前建在构建目录里的 CLI 链接。改为每份隔离检出第一次调用时建立链接，单独复测通过。

2026-12-04 从仓库外重新执行完整脚本，退出码为 0。macOS 上 154 项通过、0 项失败、3 项 Windows 专项跳过。包括后端 110 项、插件 CLI 6 项、部署预检 8 项、命名检查 6 项、环境测试 24 项。真实 Wrapper 演练、六个 bootJar、IDEA 配置解析、Spring 绑定和隔离部署回退均通过。与下方早期记录覆盖范围重叠，不累计。仍需原生 Windows 和实际 IDE 调试验收。

## 插件迁移复验 · D25 / V15

[环境插件](../../../../../ingot-plugin/ingot-environment-plugin/README.md)和 CLI 已一起迁入 ingot-plugin。根项目通过 `com.ingot.plugin.environment` 加载，维护任务前缀为 `:ingot-environment-plugin:`。日常任务、脚本名称和 DEV 文件位置保持不变。

2026-12-04 在 macOS 上移开旧目录的构建产物后完成以下复验。

- 独立构建、插件校验、CLI 安装和根项目加载通过。核对了插件 JAR 中的 ID、实现类和任务列表。两个既有插件的构建任务通过 Gradle dry-run 解析，未发布制品。
- 根项目 `ingotCheckDev` 和 Shell 检查均通过，现有 DEV 无需重新准备。临时工程的真实 Wrapper、脚本、预览、导入、重复执行及冲突演练通过。
- 6 项通用单测和 7 项定向集成测试通过，含旧环境复用、交互恢复和 IDEA 两轮读取六个运行项。3 项 Windows 专项跳过。已静态检查 BAT 路径和 CRLF。
- 下方 154 项及 Linux 结果属于迁移前批次。本次复验单独记录，原生 Windows 和实际 IDEA 调试继续按 V14 验收。

## 已实现

- 根项目通过 [included build](../../../../../ingot-plugin/ingot-environment-plugin/settings.gradle) 接入插件。只新增 `ingotSetupDev`、`ingotCheckDev` 两个显式任务。Gradle 只传递仓库路径和命令，执行时启动独立 JVM。任务不复用执行状态或配置缓存。
- [Java 工具](../../../../../ingot-plugin/ingot-environment-plugin/cli/src/main/java/com/ingot/env/)供插件、[Unix 脚本](../../../../../services-env/setup.sh)和 [Windows 脚本](../../../../../services-env/setup.bat)共用。脚本通过 Wrapper 独立构建工具，交互留在前台。默认不改远端、不启停服务。
- 团队导入支持一个父目录或两份独立来源。确认摘要绑定目标、来源、内容和输入。来源变化会提示重新确认。新建独立 DEV 需要显式选择。旧版中断记录交回原工具，禁止混用事务。
- 已确认本机根项目能列出两个任务，正式脚本检查和 Gradle 只读检查均能直接核对原 DEV。现有六个独立启动项保留。本轮未重新准备真实 DEV，未修改真实服务配置、密钥或数据库。

## 迁移前的自动验证范围

macOS 执行 `verify.sh` 成功，六个后端 bootJar 构建完成。按 JUnit 报告和 Python 测试结果统计，**154 项通过，3 项仅 Windows 运行的测试跳过，0 项失败**。通过项包括 110 项后端定向测试、6 项工具单测、8 项部署预检、6 项命名检查和 24 项环境测试。环境测试包含打包资源的 Spring 绑定验证和本机 IDEA 解析。下表按场景归纳，跨平台复跑和之前批次的结果均未重复计数。

最后调整了输入首行 BOM、非交互提示、帮助和 BAT 工作目录处理。macOS、Linux 均用最终入口重跑跨平台演练。根项目再次执行 DEV 检查、插件校验和 CLI 单测成功。旧版往返、分目录导入及覆盖保护两项也已用最终版本复跑通过。BAT 分支仍待原生 Windows。

| 检查 | 结果 |
|---|---|
| macOS 存储与格式 | 6 项通过。互斥、多字节中断恢复、冲突、独占写入与硬链接、重复键、注释及换行 |
| Windows 专项 | 3 项已编译。非 Windows 跳过。覆盖 NTFS 权限、目录联接和占用时保留原文件 |
| Gradle 与 CLI | macOS 和隔离的 Linux ARM64 JDK 21 均通过插件验证与真实 Wrapper 演练。Linux 额外复跑同一套 6 项通用测试 |
| IDEA | 真实解析器两次读取六份 Application 配置，核对模块、路径、主类、profile 和变量。IDE 窗口中的实际 Run/Debug 留待人工操作 |
| 迁移与部署 | 合成旧版 DEV 可直接检查，重复准备逐字节及修改时间不变。更新普通输入后旧版仍可校验。覆盖历史版本、来源冲突、三环境准备、Compose 与 Swarm 配置解析、独立交付及目录回退 |

[跨平台演练](../../../../../ingot-plugin/ingot-environment-plugin/integration-tests/SetupSmoke.java)只复制公开模板和构建文件，在中文、空格路径下建立临时工程。检查普通 Gradle 调用无准备副作用、首次模板、UTF-8 BOM 与 CRLF、独立新建、团队预览后来源变化、运行文件及六份 XML 一致、重复运行和自建配置保护。macOS 同时检查 Git 忽略，Linux 容器无 Git，使用无 Git 元数据的目录。两端都使用真实脚本和 Wrapper。

首轮部署回归发现编排文件留空 `IAM_DATABASE` 时，Java 误拒绝 Shell 提供的实际值。已对齐部署工具，文件中非空且与 Shell 不同时才报冲突。单独重跑旧版往返及部署回退均通过。

## 复跑

从仓库根目录执行。前两条只需要 JDK 21、Git 和可用的 Wrapper 依赖。Windows 命令见统一验收清单。

```bash
./gradlew -p ingot-plugin/ingot-environment-plugin validatePlugins :cli:test
java ingot-plugin/ingot-environment-plugin/integration-tests/SetupSmoke.java
IDEA_HOME='/Applications/IntelliJ IDEA.app/Contents' ./ingot-plugin/ingot-environment-plugin/integration-tests/verify.sh
```

第三条是维护者的全套回归，需预先缓存业务依赖，并提供 Python、PyYAML、OpenSSL、Docker CLI 和 Compose 插件。它构建六个 bootJar，使用合成材料和隔离目录。旧 Python 文件继续提供旧事务恢复和兼容性对照。部署包装和 Python 独立预检保持原入口。

## 迁移前批次的待验边界（历史）

未取得原生 Windows 运行环境。BAT 的实际终端交互、NTFS 行为和 Windows 下的 IDEA 操作需在目标机器确认。未进行真实 TEST/PROD 发布、业务服务重启、数据库操作或 GR 演练。配置验收通过后再更新 current 并归档。
