# Windows 与 IDEA 开发环境初始化设计

2026-12-04 · 用户已确认，适用 D21–D29。实施结果见[跨平台验证记录](./CROSS-PLATFORM-VALIDATION.md)。既有验收证据按原范围保留。

## 新同事的操作

先准备 [services-env/env.gradle](../../../../../services-env/env.gradle.example)。IDEA 在根项目 Tasks → ingot 运行 ingotSetupDev，Windows 调用 setup.bat，macOS 和 Linux 调用 setup.sh。三者只需选一个。无文件时创建私有模板并提示下一步。已有托管 DEV 自动迁移，无需重新录入。操作和示例见[首次使用手册](../../../../../services-env/README.md)。

## 设计选择

采用仓库内 [Gradle 环境插件](../../../../../ingot-plugin/ingot-environment-plugin/README.md)。通过独立 included build 随代码分发，无需先发布企业插件或安装 IDE 扩展。[IDEA 的 Gradle 任务窗口](https://www.jetbrains.com/help/idea/work-with-gradle-tasks.html)已支持该入口。默认生成 Spring Boot 调试配置，保留 Application 选项。仅在以后确实需要 IDE 表单、编辑器交互等能力时再评估专用 IDE 插件。

旧版 Python 存储实现依赖 Unix 的文件锁、所有者、权限位和目录刷盘。只新增批处理入口无法在原生 Windows 上运行。环境准备核心已迁到 JDK 21。开发机沿用项目 JDK、Git 和仓库 Gradle Wrapper，首次构建需能获取 Wrapper 与工具依赖或已有缓存。免去开发者单独安装 Python、PyYAML、OpenSSL 和 Windows Bash 环境。旧实现保留用于恢复早期事务与对照测试。

### 现行决策

D27–D29 修订了 D21–D26 中的交互、输入和 IDEA 输出。旧过程仅保留在历史验证记录中。2026-12-09 的 [D32](./DESIGN.md#d32-模式收敛为-new-和-import已批准) 进一步移除了 EXISTING、旧目录接管和旧版事务恢复，下面第 3 条和 D30 一节中的对应内容以 D32 为准。

1. 两个平台的脚本通过 Wrapper 构建 CLI。插件和脚本启动同一个独立 JVM，运行时用 Groovy 语法树读取声明，不执行本机脚本，不把输入放入任务参数、属性、缓存或日志。日常 Gradle 同步、编译和测试不会读取本机文件。
2. 首次显式选择 NEW 或 IMPORT。配置信息齐全时一次生成并复查，输出「已完成」。未完成返回非零，区分待填写、待确认和冲突。Check 只读核对本地文件，不探测远端。
3. 本机 dev/inputs.env 是生成文件。旧托管输入迁入 EXISTING，首次接管核对非空值。清单绑定模式、来源、源内容和生成输入摘要。后续来源内容变化需核实确认。模式、目录、实例或材料冲突时停止。禁止因缺失文件或重复执行自动轮换。保留历史密钥和事务恢复。
4. 保留七份运行文件、13 份快照和自建 IDEA 项。默认六个独立 Spring Boot 项，也可切换到 Application 或关闭生成。关闭时仅移除与清单完全匹配的托管项，纳入同一写入和恢复过程。用户在 Services 自行选择展示的类型。脚本不改 workspace.xml。
5. 本机准备仍与远端发布、数据库维护及服务启停分开。保留 TEST/PROD 显式参数与外部目录。Docker 编排、部署机的 Python 包装工具和独立预检入口继续可用，部署机无需为运行容器安装 JDK。用共同契约样例核对两端判断，避免部署预检出现分歧。
6. Windows 原生支持本地 NTFS，核对所有者与 ACL，处理重解析点、路径大小写、盘符、文件占用、并发锁、原子替换及中断恢复。Unix 保留私有权限和持久写入语义。不能保证私有存储或恢复时明确停止。统一 UTF-8，核对 CRLF、Git 忽略和 IDEA 路径。不得修改用户整个项目目录的权限。

## 实施顺序与验收

| 顺序 | 工作与通过条件 |
|---|---|
| 1 | 固定现有行为和合成样例，覆盖团队接入、独立新建、已有 DEV、三环境、失败恢复和回退。先确认新工具可读取原有数据，保留已经验证的材料 |
| 2 | 实现独立 JVM 工具和两个脚本入口。在 Windows 原生、macOS、Linux 上用干净检出验证。覆盖中文、空格、特殊字符、换行、只读检查、重复执行、冲突、并发、中断、权限与日志脱敏 |
| 3 | 接入 Gradle 插件。核对普通同步无副作用，IDEA 无交互终端时能完成准备，已有自建项保持原样。验证六项的模块、工作目录、环境及逐项 Run/Debug |
| 4 | 核对命令行和 IDE 结果一致，验证 TEST/PROD 预检、Compose、Swarm 及交付包。更新新人手册和验收记录。缺少真实 Windows 或 IDE 运行证据时单列待验 |

本机切换输入和运行项时保持已有稳定材料、Nacos、数据库、容器及服务启停状态。

## D30 环境与发版入口收口

2026-12-08 用户确认 `init`、`import`、`prepare` 文件命令和旧 dotenv 示例退役。三环境使用 `env.gradle` 和 Setup/Check。IMPORT 和完整旧目录接管均通过 Setup。已完成的旧目录保留只读检查路径。旧 Python 写入记录由专用 `recover` 恢复，沿用原路径、锁和事务格式。只读进程检查和部署预检继续支持。

IDE 使用现有 Gradle 任务。终端准备环境时，Shell/BAT 仍可独立构建并运行同一环境 CLI。打包、推送、组装交付使用仓库的 Gradle Wrapper，目标机操作使用交付包脚本。手册按入口列出配置文件、调用方式、产物和交接步骤。旧调用方迁移到 Setup。需要回退工具时使用对应版本和匹配的环境备份。
