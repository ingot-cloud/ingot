# Nacos 配置归属、有效性与环境使用治理

> 状态：completed
> 创建日期：2026-11-16
> 更新日期：2026-12-13

## 验收结论

2026-12-13 用户确认按已完成范围归档，并明确原生 Windows 免验。S01–S07、T01–T29 已完成。V01–V19 按 [D33](./DESIGN.md) 核对，V05 的实际 PROD 和 Auth 配置回读移交[目标环境发布验收](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)，V14 未执行的 Windows 项不计作通过。实际 PROD 与性能门禁仍独立阻断正式发布。

[完成记录](#完成记录) · [任务与基线](./TASKS.md#验收与归档) · [验收证据与边界](./MANUAL-ACCEPTANCE.md#prod-handoff) · [当前配置地图](../../../../current/security/config-governance/SPEC.md)

## 12 月实施与验收记录（历史）

2026-12-09 用户确认 D32，环境模式只保留 NEW 和 IMPORT，移除 EXISTING、旧目录接管和旧版事务恢复。本项修订 D28、D30 中的对应内容，按 A30 登记 approved 后完成 T29、V19。验证范围见[模式收敛验证记录](./CROSS-PLATFORM-VALIDATION.md#模式收敛为-new-和-import--d32--v19)。

2026-12-08 用户确认 D31，四个服务的库名统一在环境文件配置，新环境使用默认库名，已有环境沿用已核实的库名。按 A29 登记 approved 后完成 T28、V18。验证范围见[库名配置验证记录](./CROSS-PLATFORM-VALIDATION.md#四服务库名配置--d31--v18)。

2026-12-08 用户确认退役环境文件命令和旧示例，保留旧事务恢复，并核对和补齐环境准备、打包、发布的 IDE 与终端指引。D30 按 approved、implementing、validating 推进。T27、V17 已完成，[自动验证记录](./CROSS-PLATFORM-VALIDATION.md#环境命令与发版入口收口--d30--v17)保留实测范围。当时另列实际 PROD 和原生 Windows。

2026-12-03 批准 D15–D20、T13–T17 和 A15–A20。2026-12-04 用户追加授权整理本机开发库、启动测试、同步本机 Nacos 三组并停止脚本进程。

2026-12-07 用户同意将三组 Nacos 配置、账本模式与环境准备代码作为已验收交付包的运行依赖提交。本机 DEV、IDEA 和独立 amd64 TEST 单机实例已验收。独立真实三节点 MySQL Group Replication 已通过事务、切主、故障拒绝与恢复演练。

兼容、回退和交付手册的审查已完成（V06、V12）。局域网 amd64 服务器已完成 PROD 离线包部署和双端 HTTPS 冒烟，演练资源已清理。当时保留 V05 和 V14，最终处置见 D33。[局域网演练](./MANUAL-ACCEPTANCE.md#2026-12-07-局域网-amd64-prod-演练) · [人工验收交接](./MANUAL-ACCEPTANCE.md#prod-handoff)

## 统一 DEV 配置与 Services

2026-12-04 用户确认单文件初始化和 Spring Boot 配置，补充脚本共用同一文件。按 D27–D29、A25–A27 和 T24–T26 登记批准。本次修订优先于下方历史说明。

当前入口见[开发者手册](../../../../../services-env/README.md)。已将本机配置迁移至私有 env.gradle，六个运行项切换为 Spring Boot。见[自动验证](./CROSS-PLATFORM-VALIDATION.md)和[统一人工验收](./MANUAL-ACCEPTANCE.md)。

## 插件目录调整

2026-12-04 用户确认将环境插件和 CLI 统一放入 ingot-plugin，保留独立构建。D25 按 approved、implementing、validating 推进。T22 和 V15 已完成，见[迁移复验](./CROSS-PLATFORM-VALIDATION.md)。此前人工验收项继续保留。

同日用户确认 D26。T23 和 V16 已完成。集成测试已随插件维护，旧目录已移除。完整回归通过，见[验证记录](./CROSS-PLATFORM-VALIDATION.md)。

## 跨平台开发环境

2026-12-04 用户确认[Windows 与 IDEA 初始化设计](./CROSS-PLATFORM-SETUP.md)，授权完成自动实施和验证，保留最后统一人工验收。D21–D24 修订 D20，下方旧记录按原范围保留。

本次先登记 approved，再进入 implementing。T18–T21 已实施。[跨平台验证记录](./CROSS-PLATFORM-VALIDATION.md)列出 154 项通过和 3 项 Windows 专项跳过。IDEA 实测已通过，原生 Windows 按 V14 免验。[统一验收清单](./MANUAL-ACCEPTANCE.md)

## 统一验收入口

12 月 4 日后续操作见[本机分组同步与停服](./DEV-RUN-20261204.md#本机分组同步与停服)。用户反馈已完成登录。脚本启动的六个后端和两个前端现已停止，后续按需使用 IDEA 独立启动项。本机 TEST/PROD 分组仅作配置基线。

T01–T29 已实施。[12 月 4 日本机实测](./DEV-RUN-20261204.md)已补齐开发库、启用单机账本、修复打包后的重复映射并启动六服务和两个管理端，209 项自动回归通过。12 月 6 日本机 DEV 双端登录、业务访问、注销隔离、事件入库和文件上传下载通过，新旧 IDEA 项目均完成调试、直接重启及接入验证。12 月 7 日独立 amd64 TEST 单机实例通过六服务部署、双端业务、升级失败续办及回退。[人工验收清单](./MANUAL-ACCEPTANCE.md) · [目标机验收](../20261205-framework-release-delivery/phases/P6.md#现有-amd64-目标机最终补验)

## 12 月修订（历史）

六服务共用的环境入口已移到仓库根目录 [services-env/](../../../../../services-env/README.md)。开发者只填一份本机接入信息，工具按服务生成环境文件和 IDEA 启动配置。镜像、资源和部署脚本继续由 `deploy/services/` 管理。每组仍用原有 13 个 Nacos 文件。

首次使用从中英文主 README 的本地运行章节进入 `services-env/README.md`。在仓库根目录执行 `./services-env/setup.sh`，脚本默认引导 DEV，自动检查依赖、提示填写输入、复用已有材料并生成 IDEA 配置。开发者日常直接在 IDEA 启动。本轮已交付 Shell 入口、手册和兼容接线，见[验证记录](./SERVICE-ENV-VALIDATION.md)。

1. 先看 [目录、三环境操作和迁移设计](./SERVICE-ENV.md)。实际命令见首次使用手册。
2. [需求及验收](./REQUIREMENTS.md) 与 [任务清单](./TASKS.md) 定义新增范围。T13–T17 已实施，旧部署在切换前继续使用原路径。
3. [账本容量与 Redis 评审计划](./LEDGER-STORAGE.md#ledger-review) 单独跟进，性能证据交给既有性能专项。

修订曾从 validating 回到 review，经批准后实施。下文 11 月记录描述当时的权限和结果，当前验收进度以[任务清单](./TASKS.md)为准。

## 初始范围及授权（历史）

- Change ID：`20261116-framework-nacos-configuration-governance`
- 领域：framework / security / deployment
- 负责人：jy
- 目标发布日期：TBD；不授权实际TEST/PROD发布，允许已确认本机的独立临时验证。
- 授权来源：用户确认“保留现有13个配置文件，密钥继续通过环境变量注入，无效配置也列入修复范围。先整理Spec和任务……我确认后再实施，先不要提交”。

## 初始目标（历史）

保留每个 Nacos Group 的 13 个 Data ID，建立“功能在哪配、谁消费、如何覆盖、何时生效”的固定地图；将服务身份与公共连接参数分离，密钥按消费服务通过环境变量注入；修复已确认的无效配置并补齐 DEV IDE、TEST 和 PROD 的使用说明与部署示例。

2026-11-16 用户已确认本目录详细 Spec，授权先更新为 approved 再按任务清单实施并同步验证；继续不创建 Git commit，不提前修改 current。真实服务/Nacos 验证先核查本机条件；用户授权可在所提供的本地 Nacos 上修改验证配置，具体连接与作用域须可识别后操作。

2026-11-16 追加对齐：DEV、TEST、PROD 均支持显式选择单机或 GR，部署拓扑与 profile 解耦；补齐十张表的数据增长、保留、清理现状及缺失归档回收待办，明确配置治理与既有数据库迁移的边界。用户本轮仅授权更新 Spec，不实施、不提交。修订设计记录为 approved，既有验证证据保留；新增 T11/T12/V07 未完成，后续获得实施指令后再进入 implementing，不能沿用先前实施授权执行本轮新增任务。

## 初始盘点依据与范围（历史）

- 仓库 `nacos/{DEV,TEST,PROD}_GROUP/` 共 39 份 YAML，每组 13 个同名文件；已完成只读解析、导入关系、环境变量引用及三组差异检查。
- 六个运行服务：Auth、BFF、Gateway、IAM、Member、Security。
- 对照 classpath `application*.yml`、相关配置绑定和装配代码、Gradle 依赖、`deploy/services/`、环境说明及当前规格。
- 当前依赖为 Spring Boot 3.5.7、Spring Cloud 2025.0.0、OpenFeign 4.3.0、Spring Cloud Alibaba 2025.0.0.0；有效前缀以本仓库实际版本和装配代码为准。
- 证据属于仓库静态盘点，不证明目标 Nacos 已更新、真实服务已启动或目标发布已验收。

目标实施范围包括配置文件、必要的配置绑定/装配修复、显式存储拓扑及应用/维护工具一致接线、注释、无秘密环境示例、部署接线与使用文档。不改业务权限、密码阈值、会话期限、数据库模型、OAuth 协议或缓存架构；不执行 DDL、账本初始化、实际密钥轮换或清除任何既有身份。表结构、保留期调整和归档回收机制由用户后续新对话另行评审，本 change 仅记录现状、执行清单和待办。

## 工件与阅读顺序

1. [需求与验收标准](./REQUIREMENTS.md)：用户场景、约束和完成条件。
2. [配置地图与注释规范](./CONFIGURATION-MAP.md)：13 个文件、消费者、覆盖和生效方式。
3. [三套环境使用与变量契约](./ENVIRONMENTS.md)：IDE、容器、秘密分发、变量迁移和维护命令。
4. [无效配置修复清单](./INVALID-CONFIGS.md)：已确认问题、待绑定核查项及各自目标行为。
5. [设计与兼容方案](./DESIGN.md)：关键决策、迁移、回滚及验证边界。
6. [任务](./TASKS.md)：依赖、阶段、任务级验收和批准门禁。
7. [存储模式、表增长与迁移边界](./LEDGER-STORAGE.md)：已确认目标与当前实现差异、十表保留矩阵、本机增量脚本和后续账本专题待办。

## 并行变更与系统基线

- [安全配置归属基线](../../../../current/security/config-governance/SPEC.md)：已按最终消费关系更新。
- [传输加密](../../../../current/security/transport-crypto/SPEC.md)、[事件 Recording](../../../../current/framework/security-event-recording/SPEC.md)、[会话账本](../../../../current/security/session-ledger/SPEC.md)、[同源登录](../../../../current/security/same-origin-login/SPEC.md)。
- [账本性能专项](../../../active/20261115-security-session-ledger-performance/README.md)：`implementing`，正式压测挂起，等待隔离环境与执行时间确认。
- [目标环境发布验收](../../../active/20261031-security-same-origin-release-acceptance/README.md)：`draft`，承接实际 PROD 配置回读及业务验收，保持发布阻断。

## 评审状态（历史）

- 已确认：每组保留 13 个配置文件；秘密继续用环境变量；无效配置纳入修复；本轮仅 Spec 与任务；不提交。
- 已确认：本目录具体归属、变量迁移、修复目标、兼容策略与验收任务。
- 2026-11-16 批准来源：用户“Spec我确认了，先把状态更新为 approved，再按任务清单开始实施，过程中同步维护任务状态并完成相关验证，先不要提交”。已先记录 approved；完成批准记录后转 implementing，开始 T01/T02。
- 2026-11-16 修订来源：用户确认“所有环境都支持显式选择单机或GR”，要求写清各表增长/保留/清理、登记归档待办和配置/迁移边界；明确“先只更新Spec，不实施、不提交”，表专题后续新对话处理。当前状态由 validating 回到 approved 记录已确认的修订目标，实施权限以本条最新限制为准。
- 目标地址、账号、秘密、已部署密钥版本等属于部署输入，按检查表由运行环境提供，不在评审文件中填写真实秘密。

## 文档检查记录

2026-11-16 初版：七份工件、相对文件链接、代码围栏、13 个 Data ID 与仓库三组集合、review 状态和未开始的实施任务门禁检查通过；`git diff --check` 通过。改动仅限本目录与两处 Spec 索引，未运行构建或服务测试，未验证目标环境。

2026-11-16 本轮修订：7份变更文档的34个相对链接/围栏、十表规则与三份迁移脚本覆盖、模式键/CLI一致性、approved状态和新增任务未开始检查通过。对照本轮写入前4056个文件指纹，仅本目录7份文档及specs/README.md变化；代码、实际Nacos/启动/部署配置、SQL、current、HEAD与暂存区均未改变，`git diff --check`通过。S03/S04完成，T11/T12/V07及L01–L04保持未开始；本轮未构建、启动服务、连接Nacos或执行数据库操作。

## 完成记录

- 完成日期：2026-12-13。用户确认范围见 [D33](./DESIGN.md)。
- 关联提交：`4d693a059`（账本模式和环境准备）、`746471777`（配置治理 Spec 与离线交付证据关联）、`a0738624b`（已验结果和验收边界）、`a03b97e99`（PROD JVM 堆、Swarm 内存预留及 GR 实测记录）、`66dd4687d`（验收收尾及局域网演练打包基线）、`fe953fdd`（局域网演练结果）、`da700201`、`bad23ad4`、`1c2c1a2a`（T27–T29）。后续配置对齐 `b43fcff9`、`e1a02de4`（h2）和 `b47094ed`（Auth 登录页下线）。归档后用户明确要求提交并推送本次变更。
- 更新的 current capability 见 [C01](./TASKS.md#验收与归档) 所列配置治理、传输加密、安全事件、会话账本、同源登录五处基线。
- 实施与验收范围：全环境显式拓扑以及六服务统一环境准备已交付。本机 DEV 和独立 amd64 TEST 已按各自授权准备单机数据库并验收。真实三节点 GR 已在本机隔离环境验收。实际 PROD 未验，原生 Windows 免验。账本 [L01–L06](./LEDGER-STORAGE.md#ledger-review) 仅作后续评审交接。
- 最终设计差异：D32 将环境模式收敛到 NEW、IMPORT 并移除旧目录接管及旧版事务恢复。当前 h2 采用固定签名清单端点，Auth 已下线独立登录页。D33 将现场验收与配置治理归档分开。
- 本轮仅调整文档与索引。按仓库模板核对三组 39 份 YAML、18 套服务导入、五个权威调用方及 Auth 公开路径。各阶段的构建、实机和演练结果按原版本保留。

## 实施进度（历史）

2026-12-03 按用户指令登记批准并进入 implementing。T13–T17 实施后转 validating。V04–V07 和真实运行条件继续独立跟踪，不更新 current、不归档。

2026-11-16：批准记录完成后进入 implementing；T01/T02 进行中。已保存不含秘密的仓库配置基线 BASELINE.json。本机发现 Nacos 3.1.1、Redis、MinIO 和 MySQL 8.0.44；已只读确认 Nacos v3 健康接口正常，尚未写入配置或启动应用。

2026-11-16 实施完成进入 validating：T01–T10 已记录完成；45 项相关 Java 测试、4 项环境预检测试及六服务构建通过。两套 Compose 用无秘密夹具解析为六服务，Shell 语法与 39 YAML/18 imports/业务规则对照检查通过。真实 Nacos 的独立临时组 BFF/Gateway 启动验证进行中；完整登录仍缺本机账本 GR/表，尚未验收或更新 current。

## 修订前验证结论（历史）

修订前证据：49项Java与5项Python测试、六服务打包、39 YAML/18导入/业务规则对照和两套Compose解析通过；本机真实Nacos的BFF/Gateway启动、health、公钥路由及网关匿名me=401通过并完成清理。当时当前代码强制GR、本机缺Auth/IAM账本表及匹配运行秘密，完整六服务/真实登录未完成；TEST/PROD未实际部署。详见 [验证记录](./VALIDATION.md) 和 [结果](./VERIFICATION.json)，不回写历史结果。

上一轮Spec修订时尚未实施或验证显式模式。不能要求用户为了配置验收必须部署GR，也不能把补表等同于完成账本初始化或单机支持。不更新current或归档，不提交。Nacos 配置治理优先；后续表结构与归档专题不在本轮实施。

## 修订实施授权（历史）

2026-11-16：用户明确要求按更新后的Spec实施Nacos与全环境显式单机/GR接线并验证；T11/T12/V07获得执行授权，状态approved→implementing。禁止数据库迁移/初始化和表结构/归档回收；不提交、不提前更新current。T11/T12已接线，V07验证进行中；原文的“本轮仅Spec”指此前修订轮次，不再限制本次已授权接线。

## 11 月显式模式实施与验证结论（历史）

T11/T12已完成，状态implementing→validating。67项Java（59定向、2真实单机守卫、6真实Nacos ConfigData）与8项Python、六服务bootJar及39份YAML检查通过；三环境均可显式选单机/GR，应用与CLI采用同一枚举且不自动降级。六个临时Nacos组已清理，真实三Group未发布，MySQL表元数据未变。未执行数据库迁移/初始化、表结构/归档回收或提交。V04/V05/V06/V07仍按实际范围保留未完成，尤其没有新做真实GR正向/切主和完整登录验收；不更新current或归档。详见[本轮验证](./STORAGE-MODE-VALIDATION.md)与[结果](./STORAGE-MODE-VERIFICATION.json)。
