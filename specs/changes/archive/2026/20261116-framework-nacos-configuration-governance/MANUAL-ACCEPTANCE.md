# Nacos 配置治理统一人工验收

2026-12-13 用户确认按已完成的 DEV、IDEA、独立 amd64 TEST、回退、真实三节点 GR 和分批配置回归结果归档。原生 Windows 免验，实际 PROD 移交目标发布专项。[本机准备及首次运行](./DEV-RUN-20261204.md) · [最终范围与交接](#prod-handoff)

以下记录保留原测试日期、版本和适用范围。12 月 7 日的登录和回读结果早于 h2 和 Auth 登录页下线。后续隔离 TEST 的 h2 双端验证见[环境初始化实例记录](../20261208-framework-environment-initialization/VALIDATION.md)。

每项记录「通过 / 失败 / 缺条件」、日期、环境、构建版本、脱敏证据位置。缺条件时保留对应任务，写明缺什么。不要粘贴环境文件、展开后的编排、IDE XML、登录材料或含实际值的日志。本文中的命令从仓库根目录运行。实际发布、数据库维护、切主和成套回退由对应环境负责人按已批准流程安排，可直接引用匹配版本已有的演练记录。

## 本次新增的人工验收 · A21–A27

先看[跨平台验证记录](./CROSS-PLATFORM-VALIDATION.md)。插件已迁入 ingot-plugin，已有工程先刷新 Gradle。当前电脑已有可用的 DEV，直接做第一项即可开始日常调试。新人流程使用独立检出，避免改动在用环境。

- [x] **当前 IDEA**。刷新 Gradle 和项目文件，在 Services → Spring Boot 找到六个 Ingot DEV 项。未显示时通过 + → Run Configuration → Spring Boot 添加类型。任选一项 Debug 命中断点。执行 ingotSetupDev 后六项仍独立，自建项保留。完整结果记在第 2 节。
- [x] **新人体验**。按[首次使用手册](../../../../../services-env/README.md)填写 env.gradle。测试首次缺文件时明确待填写，配置齐全后一次完成。IMPORT 核对已有材料，NEW 仅用于全新独立库。交替使用脚本与 Gradle，核对结果一致。检查 APPLICATION 和关闭生成时自建项仍在。
- **原生 Windows（V14，免验）。** 用户于 2026-12-13 明确免验。原生 BAT、NTFS 和三个专项测试未执行。以下仅保留原用例供查阅。

原用例使用本地 NTFS 独立检出、JDK 21 和 Git。第一条应无需依赖即可显示帮助，第二条应运行全部存储测试（包括三个 Windows 专项），第三条用临时合成输入验证真实 BAT、Gradle、中文和空格路径、CRLF、来源变化、覆盖保护，结束显示 PASS。再从 cmd 或 PowerShell 无参数运行 BAT，核对 env.gradle、中文路径、私有权限和状态提示。记录系统版本和失败步骤。

```powershell
.\services-env\setup.bat --help
.\gradlew.bat -p ingot-plugin\ingot-environment-plugin validatePlugins :cli:test
java ingot-plugin\ingot-environment-plugin\integration-tests\SetupSmoke.java
```

## 1. DEV 首次使用和前置条件 · V04、V10、V12

- [x] 从[中文入口](../../../../../README.zh-CN.md)和[英文入口](../../../../../README.md)均能找到同一手册。在独立检出执行 `./services-env/setup.sh`，确认与 Gradle 使用相同配置。只填一份接入信息，无需逐服务复制材料。共用库选择接入。只有确认全新、独立的 DEV 才选择新建。保留已有实际文件和自建运行项。
- [x] 本机 ingot / DEV_GROUP 的 13 个 Data ID 已发布并逐一比对，保留其他条目。按[配置地图](../../../../../nacos/README.md)核对消费者。传统算法及可选功能仍按业务使用情况验收。
- [x] 本机四库和 IAM 库名已核对。已按[账本手册](../../../../../databases/auth/README.md)补表，首次启用单机账本，实例匹配，Auth/IAM 就绪。
- [x] 本地输入与文件一致，远端内容已核对，账本 REQUIRED，六个可执行 jar 曾全部启动并通过探针，现已停止。IDE 操作在下节单验。

## 2. IDEA 与业务 · V04、V10、V12

2026-12-06 完成本机 DEV 实测，涵盖全新 IDEA 项目、接入项修改与恢复，以及业务和配置补验。开始前已记录原项目运行项和 DEV 文件摘要。两种语言的仓库首页均能进入同一份首次使用手册。本机预检 8 项、CI 交付无凭据回归 6 项通过。

在全新项目和已有自建运行项的项目各核对一遍。Gradle 同步后，使用手册列出的六个 Ingot DEV 配置。逐项确认模块、主类、服务工作目录、dev、父环境不覆盖。首次 Run，停止后 Debug，再直接重启。在 env.gradle 中变更一个无敏感性的本地接入项，重新准备并刷新，确认新值生效、稳定材料和自建项保留。恢复验收前的接入选择。记录失败的具体服务。

2026-12-06 已在已有自建配置的 ingot 项目中验证下表。Gateway 命中 main 第 17 行断点，直接重启后六个 PID 全部更新，各服务探针通过。重复 Setup 后六份托管文件一致，32 项既有非临时配置均保留。全新项目六服务 Run、Debug、重启、断点、接入项修改和恢复均已实测通过。[新人实测明细](../20261205-framework-release-delivery/phases/P6.md#本机-idea-全新项目与接入项恢复) · [IDEA 实机记录](../20261205-framework-release-delivery/phases/P6.md#idea-实机验证记录)

| 服务 | Run / Debug / 再启动 | 默认本机管理端口与期望 |
|---|---|---|
| Auth | ✓ / ✓ / ✓ | 6100 readiness UP |
| IAM | ✓ / ✓ / ✓ | 6200 readiness UP |
| Member | ✓ / ✓ / ✓ | 6300 health UP |
| BFF | ✓ / ✓ / ✓ | 6400 health UP |
| Gateway | ✓ / ✓ / ✓ | 8798 health UP |
| Security | ✓ / ✓ / ✓ | 6050 health UP |

管理探针从服务本机检查，路径分别是 `/actuator/health/readiness` 和 `/actuator/health`。端口有覆盖时使用实际值。无需向外开放管理端口。

- [x] 本机 DEV 平台端和租户端按正常流程登录、访问受保护业务和退出。已验证租户页面文件上传下载、两端会话隔离、登录和注销事件入库；核对两份历史 HYBRID kid、账本版本及分服务持久目录。迁移前密码、会话和事件配置抽查明细见下表。
- [x] 独立 amd64 TEST 单机实例已验证独立安装目录、网络、数据卷和配置。升级、回退及重启后复核了历史密钥、账本实例、持久数据、会话与撤销状态，结果见第 4 节。
- [x] 引用五个调用方与 Auth 的集成结果，确认身份、角色和配对一致，拒绝场景符合既有契约，依赖不可用返回 503。区分模拟结果和真实环境记录。确认 BFF/Gateway 无需 MySQL 输入，Security 无需 Crypto 私钥。

### 2026-12-06 本机 DEV 补验

| 检查项 | 实测及复核结果 |
|---|---|
| 五个调用服务与 Auth | 本机配置的角色及成对材料引用核对 5/5。BFF、Gateway 运行文件无 MySQL 输入，Security 无 Crypto 私钥输入。复核安全模块 JUnit XML，18 项通过，覆盖本地 HTTP 的合法响应、拒绝和依赖不可用 503 |
| 迁移前策略 | 从 `3e5f7ed2` 读取七份 DEV 原版配置，七份均命中变更前登记的 SHA-256。逐字段对比实际 DEV 快照，抽取的 46 项密码、会话及事件配置中 45 项相同，唯一差异为已记录移除的未使用固定初始密码默认值。[原变更记录](./VALIDATION.md) |
| 登录、注销和事件投递 | 与 V06 双端业务记录对时，按 UTC 13:21–13:24 分库只读聚合，IAM 收到两条登录成功事件，Security 收到两条注销和一条并发会话撤销事件。双端账本记录及注销顺序见[实机记录](../20261205-framework-release-delivery/phases/P6.md#平台注销修复复验) |
| DEV 文件、存储与上传下载 | 运行材料和 env.gradle 权限 600，私有目录 700。环境插件 13 项、OSS 公共组件 5 项 JUnit 回归通过。本机 MinIO 实际写入并读回一次性对象，57 字节、SHA-256 一致，临时对象已删除。租户业务页面上传下载结果见下节 |

### 租户业务页面文件上传与下载

2026-12-06 22:39（北京时间），在新 IDEA 项目的六个 DEV 服务和租户前端上，以已登录的租户测试账号从「成员与部门 → 更多 → 批量导入/导出」进入。使用空白模板验证文件传输与导入任务处理。

| 操作 | 结果 |
|---|---|
| 点击「下载空白模板」 | 模板接口返回 HTTP 200，浏览器保存 `成员导入模板.xlsx`，大小 3,572 字节。XLSX 压缩包及工作表 XML 均可读，「成员」工作表含四行说明、一行表头、零行成员数据 |
| 选择下载原件并点击「导入」 | 上传和任务状态查询均返回 HTTP 200。页面显示「成功 0 人，失败 0 人」，同一次任务在数据库中的终态为 `SUCCEEDED` |
| 比对浏览器文件与服务端接收内容 | 两份文件均为 3,572 字节，SHA-256 均为 `685039925e08637855a6b49473e29617ee7e7590ea9a89cfc17124acc0fb85de`。导入前后 DEV 租户成员表均为 2 条 |
| 退出并重访该业务页 | 租户注销返回 200，重访后会话查询返回 401，页面回到登录表单 |

本机脱敏证据位于 `output/p6-validation/idea-dev-local/tenant-workbook.json`。导入历史中保留了本次零数据行的测试任务。收尾时关闭临时 IDEA 项目和隔离浏览器配置，停止本轮六个后端和租户前端，13 个端口全部释放。原 IDEA 工程仍打开，31 个文件和 24 个具名工作区运行项复核一致。

## 3. TEST 与 PROD 分别登记 · V05

本机两个同名分组已同步配置基线。目标机验收按实例登记。

- [x] **独立 amd64 TEST 单机实例。** 2026-12-07 使用 `v06-lan-amd64-01` 通过全量离线安装核验，回读 `TEST_GROUP` 的 13 个 Data ID，六服务健康，Auth/IAM 就绪。公钥重新登录问题修复后，候选 `v06-lan-amd64-02` 完成 HTTPS 双端登录、业务访问、公钥读取、退出和撤销状态复验。后续 IAM 修复及完整回退也在同一测试实例验收。[离线安装](../20261205-framework-release-delivery/phases/P6.md#独立-amd64-目标机离线包安装) · [双端业务复验](../20261205-framework-release-delivery/phases/P6.md#独立目标机双端业务复验)
- **实际 PROD（V05，已移交，现场待验）。** 见[发布专项](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)。配置和交付预检已复跑。按实际实例、版本和授权窗口登记配置与发现 Group、独立材料、六服务就绪、HTTPS、双端业务和兼容性结果。可以引用同一实例和版本的既有运行证据。若团队另设正式 TEST 环境，按下方检查表另行登记。

按[部署说明](../../../../../deploy/services/README.md)逐环境检查。在准备机使用以下只读检查，`--env-root` 指向 `test/`、`prod/` 的父目录。结果仅证明本地材料一致。PROD 改用 prod 和独立材料。平台直注按手册对每个服务的实际进程输入单独检查，并核对两端配对。

```bash
./services-env/setup.sh check --env test --env-root /srv/ingot/env --compose-env /srv/ingot/deploy/.env
```

核对实际镜像和 JVM profile、配置与发现 Group、IAM 插值、六个服务的网络可达性及探针、目录与卷、HTTPS、内部通道保护、CA 信任、issuer、origin 与回调。记录实际使用的编排或直注方式、重建后的就绪与业务结果。没有发布窗口时保持待验。性能和目标发布另有专项。

2026-12-07 Cursor 在当前提交上独立复跑 8 项预检与 TEST/PROD 交付用例，并核对仓库中两组的 13 个 Data ID。仓库两组 `in-bff-apps.yml` 的 origin 与回调目前相同，V05 要按目标机使用的实际解析结果核对。脱敏记录见 `output/nacos-governance-v05-v12-check-20261207-143147/REPORT.md`。

同日从干净提交 `a0738624b` 构建 Linux arm64 全量 PROD 离线包 `v05-prod-isolated-20261207`。独立接收端核对整包摘要、六镜像的 `prod` profile、`PROD_GROUP` 的 13 个导入，以及使用合成凭据的专用网络、四库与六服务 Nacos 输入预检。离线归档记录的是修改前的基线镜像。

基线的 Auth、Gateway、IAM 和 Member JVM 在 `4c8g` 的 1.5 GiB 限额下均以 `OOMKilled` 退出。四个 PROD Dockerfile 调整后，用同一批 JAR 重建本机镜像复验。六个镜像在各自 `4c8g` 限额下均能启动 JVM，四个调整服务的实际最大堆为 768 MiB。`8c16g` 的四个调整镜像及显式 `JAVA_OPTS` 覆盖通过 JVM 参数检查。

`services-env/test_setup.py` 增加了镜像默认堆与部署模板的回归检查，随原有环境测试执行。它对照六个 PROD Dockerfile 中固定的 `-Xms`、`-Xmx` 与各模板的容器限额。用 `a0738624b` 的文件运行该检查，能够复现 `4c8g` 中四个服务各两项不相容的默认值。当前修复和全套 27 项环境测试均通过，覆盖 IDEA 解析及六个 `bootJar` 的 Spring 配置绑定。按容器额度计算的实际堆大小由上述容器实测证明。日志见 `output/nacos-governance-v05-prod-isolated-20261207/` 下的 `env-oom-baseline.log` 和 `env-oom-regression.log`。

Swarm 包装脚本现会在预留高于实际 `*_MEMORY` 时按限额收敛预留。以 Docker 的 `stack config` 只读渲染三套模板及单次覆盖，旧脚本复现 18 处超额预留，修复后全部符合预期。`4c8g` 的四个服务各预留 1.5 GiB，`8c16g` 和 `16c32g` 仍各预留 2 GiB。支持旧 `.env` 和自定义限额，未限制内存时保留原预留。含 JVM 预算和 Swarm 渲染回归在内的 28 项环境测试全部通过。基线和测试输出见同目录 `swarm-memory-baseline.log` 与 `env-swarm-regression.log`。

收尾补强了 JVM 预算回归，核对默认初始堆、显式容器感知、四服务的 50% 最大堆，以及六服务在各资源模板下为已配置的堆外上限和 JVM 额外开销留出的空间。临时改动 Dockerfile 证实，调回 75%、移除比例上限、关闭容器感知、缺少初始堆或堆外预算超限均会触发测试失败。记录见 `output/nacos-governance-closeout-20261207/` 下的 `env-final-regression.log` 和 `jvm-regression-rejections.log`。

隔离实例通过交付工具初装四库、发布并回读 13 项 `PROD_GROUP` 配置。测试账本以显式 `standalone` 启用并进入 REQUIRED。六服务使用本地候选镜像在 `4c8g` 对应限额下就绪。两个合成域名通过 HTTPS 验证证书与同源请求，公钥返回 200，匿名会话返回 401，缺少同源证明返回 403。证据位于 `output/nacos-governance-v05-prod-isolated-20261207/`，包含 `package-evidence.json`、`prod-jvm-budget-fixed.json`、`isolated-initial-plans.json`、`isolated-candidate-health.json` 和 `isolated-https-probes.json`。实际 PROD 的版本、认证材料及双端登录和业务仍待核对。

收尾时从干净提交 `a03b97e99` 重建 Linux arm64 全量离线包 `v05-prod-heapfix-closeout-20261207`，独立接收端校验归档 SHA-256、清单和镜像后，通过 `deploy.sh` 初装四库、发布并读回 13 个 `PROD_GROUP` 配置。在专用内部网络和合成材料下，账本以 `standalone` 进入 REQUIRED。六个实际容器与包内镜像 ID 一致，按 `4c8g` 限额全部健康，两个合成域名的 HTTPS 公钥、匿名及同源拒绝检查通过。部署停在 `pending-acceptance`，等待业务验收。记录见 `output/nacos-governance-closeout-20261207/` 下的 `package-evidence.json`、`isolated-package-install.json` 和 `isolated-https-probes.json`。

### 2026-12-07 局域网 amd64 PROD 演练

从提交 `66dd4687d` 构建全量离线包 `v05-prod-lan-20261207-amd64-r2`，归档 SHA-256 为 `68250fdca26e55be555b4beaf43631e028e669bac58eb23986ac5feb2923b692`。初次打包发现三个模块沿用 arm64 默认值，重打包时逐服务指定 amd64，目标机接收校验通过。演练使用 Docker Compose、专用网络和合成材料。首次预检因临时 Redis 无法读取挂载的只读配置失败，修正该文件所有者并重建临时 Redis 后通过。

通过 `deploy.sh` 初装四库，发布并回读 13 个 `PROD_GROUP` Data ID，账本以 `standalone` 进入 REQUIRED。六服务均与包内镜像 ID 一致，按 `4c8g` 限额全部健康。平台端和租户端的 HTTPS 首页及公钥返回 200，匿名会话返回 401，缺少同源证明返回 403。

用户选择在 `pending-acceptance` 阶段清理演练，带账号的双端登录、受保护业务与注销留待实际 PROD 验收。本轮创建的容器、卷、网络和导入镜像，以及上传包、测试数据和凭据目录均已清理。对照演练前清单，已有容器 ID 均保留，原 TEST 的六个服务仍健康。本机脱敏证据见 `output/nacos-governance-v05-lan-20261207/` 下的 `report-v05-lan-42faebac495d.json` 和 `cleanup.json`。

## 4. 拓扑和回退 · V07、V06

- [x] **真实单机账本。** 本机 DEV 和独立 amd64 TEST 的 Auth/IAM 使用 `standalone`。真实单机守卫、账本启用和 REQUIRED 状态已有证据；双端登录、业务访问和注销后复核了实际会话及撤销记录。[单机守卫](./STORAGE-MODE-VALIDATION.md) · [双端业务与账本](../20261205-framework-release-delivery/phases/P6.md#独立目标机双端业务复验)
- [x] **真实 Group Replication。** 2026-12-07 在独立的 MySQL 8.4.13 三成员单主集群中，Auth/IAM 均显式使用 `group-replication`。两服务的真实事务在计划切主前后及故障恢复后通过。旧主仍能响应 SQL 时两服务拒绝事务，主节点暂停后多数派自动重新选主；被驱逐的节点按 `ABORT_SERVER` 退出，恢复后重新加入。实际就绪组件及三节点数据读回通过。[三节点实测](./STORAGE-MODE-VALIDATION.md#2026-12-07-真实三节点-gr-验收)
- [x] **独立 amd64 TEST 单机回退。** 2026-12-07 实测升级触发健康失败后按同一计划续办、IAM 单服务回退及整套回退。整套回退恢复六服务原运行组合与历史材料，双端登录、业务读取和注销通过。重启后六服务健康，账本保持 REQUIRED，13 个 Nacos Data ID、四个数据卷和七条既有撤销记录复核一致。跨客户使用原实例目录的请求被账本身份检查拒绝。[升级、回退与留存](../20261205-framework-release-delivery/phases/P6.md#现有-amd64-目标机最终补验)

## 5. 一次汇总结论

2026-12-07 在 `a03b97e99` 重跑非 Windows 回归，环境插件与相关模块 123 项 Java 通过，3 项原生 Windows 测试跳过。预检、IAM 命名及环境工具 42 项 Python 通过，包含 IDEA 解析及六个 `bootJar` 的 Spring 配置绑定。Linux 隔离环境另通过 12 项交付、部署计划、归档接收和 Nacos 恢复测试。记录见 `output/nacos-governance-closeout-20261207/` 下的 `non-windows-regression.log`、`junit-counts.txt`、`release-config-regression.log` 和 `receive-regression-linux.log`。

V06 审查核对了 F01–F13 与 B01–B06 的配置处置及绑定证据。DEV 对照原有密码、会话、事件等 46 项运行配置，45 项一致，唯一差异为按设计移除的固定密码默认值；实测事件入库和历史 kid 可读。独立 amd64 TEST 的升级、回退和重启后复核，以及真实 GR 故障恢复和读回，均已登记。各目标环境按 V05 记录实际材料和业务结果。[配置处置](./INVALID-CONFIGS.md#6-实施结果) · [兼容与回退](#4-拓扑和回退--v07v06)

V12 核对了中英文主 README 的统一入口，干净检出、私有文件权限及 Git 忽略、独立打包、旧目录迁入迁出、暂停续跑和接入项恢复均通过。首次准备及 IDEA 日常 Run/Debug 的实测见第 1–2 节。[首次使用手册](../../../../../services-env/README.md)

| 验收范围 | 对应标准 | 结果或缺少条件 |
|---|---|---|
| 跨平台初始化 | A21–A27 | 单文件配置在 macOS、Linux 演练通过。已迁移本机六个 Spring Boot 项。已有项目、新人流程及接入项修改恢复通过。原生 Windows 按用户确认免验 |
| 环境命令、库名、模式 | A28–A30 | [V17–V19](./CROSS-PLATFORM-VALIDATION.md) 分批通过。最终模式为 NEW、IMPORT，历史接管和旧事务恢复已退役 |
| DEV、IDEA、业务及手册 | A03、A09、A11、A17、A20 | 后端就绪、双端登录页、匿名与公钥链路通过。已有项目的 Run、Debug 和直接重启通过。[本机双端](../20261205-framework-release-delivery/phases/P6.md#本机-dev-双端业务验收)登录、受保护业务读取及两端注销通过。[平台退出后租户会话隔离](../20261205-framework-release-delivery/phases/P6.md#平台注销修复复验)已实测。全新项目、接入项修改恢复及[业务页面文件上传下载](#租户业务页面文件上传与下载)均通过 |
| TEST / PROD | A06、A09、A11 | 独立 amd64 TEST 部署、配置读回及双端业务通过。局域网 amd64 PROD 演练通过离线部署和双端 HTTPS 冒烟，演练资源已清理。实际 PROD 已移交，另设的正式 TEST 按环境登记 |
| 账本拓扑及回退 | A09、A11、A13、A20 | DEV 与独立 TEST 的单机事务通过，独立 TEST 单服务及整套回退通过。真实三节点 GR 的事务、计划切主、故障拒绝与自动选主、重新加入和数据复核通过 |
| 用户验收和归档 | A12、C01、C02 | 按确认范围同步五处 current、记录完成并归档 |

<a id="prod-handoff"></a>
## 6. 最终范围与交接

| 项目 | 2026-12-13 结论 |
|---|---|
| V05 实际 PROD | [目标环境发布验收 E00–E05](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)承接第 3 节未验的实例配置、入口、业务、兼容及恢复检查。局域网演练停在 `pending-acceptance`，没有生产通过记录 |
| 12 月 12 日 Auth 交接 | 三组仓库模板已移除 Thymeleaf、登录资源映射和旧静态放行项，保留退出和错误处理。目标 `in-service-auth.yml` 回读由 E04 核对，双端登录与退出由 E03 核对 |
| V14 原生 Windows | 用户明确免验。IDEA 实测结果按 V10 保留，其他平台的结果和跳过记录保持原样 |

[任务与基线更新](./TASKS.md#验收与归档)已完成。L01–L06 仅登记后续评审，正式发布仍须通过目标环境及性能验收。
