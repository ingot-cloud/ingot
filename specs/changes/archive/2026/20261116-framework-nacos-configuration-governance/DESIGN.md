# Design

## D33 验收范围与交接（2026-12-13 用户确认）

本次按本机 DEV、IDEA、独立 amd64 TEST、单机回退、三节点 GR 和各轮配置回归的实际证据验收。V05 中尚未执行的实际 PROD 核对（A06、A09、A11 目标部分及 12 月 12 日 Auth 配置交接）移交[目标环境发布验收](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)。V14 的原生 Windows 部分（A21、A25）免验，保留跳过记录。该决定取代早期等待两项人工结果后才可办理 C01/C02 的约定。

部署、登录、故障恢复和性能的正式发布门禁各自保留。账本 L01–L06 仅作后续评审线索。本次不变更运行代码、目标配置或数据库。

## D32 模式收敛为 NEW 和 IMPORT（已批准）

本项修订 D28 和 D30。下文 D28、D30 及 D31 中关于 EXISTING、旧目录接管、低层文件命令和旧版事务恢复的内容不再适用。

- 模式只表达实例密钥的来源。账本密钥、校验密钥和传输密钥是一套，和已写入数据库的账本数据、已发布到 Nacos 的公钥绑定，所以按整套生成或整套沿用，不提供按类别的开关。
- NEW：环境目录没有 `secrets.json` 时生成整套密钥。已有时沿用，只更新接入信息。带 `provision` 标记的预制材料仍可配合 `configDir` 使用。
- IMPORT：从 `importDir` 或 `runtimeDir` 加 `configDir` 取得密钥和快照。来源内容变化仍需 `confirmSource`。
- 首次成功后模式记入清单，不能切换。没有清单时，目录里存在 `secrets.json`（预制材料除外）、运行文件或快照即停止，残留的 `inputs.env` 不作为输入来源。
- 缺少 `env.gradle` 且目录为空时创建模板。目录已有清单或密钥时提示从成套备份恢复。只读检查始终要求 `env.gradle`。
- 未完成写入记录只认当前工具的格式，其余格式停止并提示从备份恢复。旧版 Python 恢复脚本和它的存储模块已删除，`contract.py` 仅作为测试夹具保留。
- 已停用的 `--root`、`--env-dir` 和 `local.gradle` 旧写法的提示保留，属于参数写法，不涉及模式。

## D31 四服务库名配置（已批准）

DEV、TEST、PROD 的 `env.gradle` 在 `ingotEnvironment.mysql` 中提供四个可选字段。新建独立环境省略库名时按下表取值。

| 服务 | 字段 | 默认库名 | 运行环境变量 |
|---|---|---|---|
| IAM | `iamDatabase` | `ingot_iam` | `IAM_DATABASE` |
| Auth | `authDatabase` | `ingot_auth` | Auth 进程的 `MYSQL_DATABASE` |
| Member | `memberDatabase` | `ingot_member` | Member 进程的 `MYSQL_DATABASE` |
| Security | `securityDatabase` | `ingot_security` | Security 进程的 `MYSQL_DATABASE` |

- 复用已有变量和按服务分发规则，兼容存量 `iamDatabase` 以及 `AUTH__MYSQL_DATABASE` 等覆盖。专属字段与同一目标的旧专属覆盖重复时明确提示。
- IMPORT 和 EXISTING 优先保留原运行材料、快照及已配置的库名。旧导出未提供 IAM 库名且快照也无法确定时，提示在 `env.gradle` 明确填写，避免接到另一个数据库。新建独立环境的默认 IAM 库名由 Setup 解析并写入运行文件和 TEST/PROD 的 `compose.env`，部署及进程直注仍检查真实库名和来源一致性。
- 保留 Nacos 变量引用和已部署包的运行契约。Setup 只更新本地派生材料。数据库创建、迁移、Nacos 发布、Auth 账本状态及密钥均不属于本次变更。回退时配合原工具恢复同版本环境配置与生成材料。

## 2026-12-04 单文件准备修订（已批准）

- D27 两个平台的无参脚本与 Gradle Setup 调用同一 JVM。插件通过 CLI 在执行期解析 Groovy 声明块和字面量，拒绝动态计算，不编译执行本机脚本。配置不进 Gradle 属性、日志和任务缓存。仅模板纳入 Git。缺文件时安全建模板并明确待填。Check 复算输出，只读。成功后无需再跑 Check。
- D28 NEW 仅在空目录首次生成，IMPORT 以显式目录为首次授权。已托管 DEV 可从现有输入生成 EXISTING 配置。将模式、来源及生成输入摘要绑定到清单，变更来源内容需确认，禁止换实例或静默切换。输入和运行项通过原文件事务更新。保留低层文件命令用于外部环境和旧材料。回退使用原工具及匹配的整套备份。
- D29 默认 Spring Boot，使用原模块、目录、主类、dev 和独立变量。可选 Application 或关闭生成。只替换或移除清单确认的托管项，保留用户配置和 IDE 视图偏好。

## 2026-12-04 已批准修订

[Windows 与 IDEA 初始化设计](./CROSS-PLATFORM-SETUP.md)修订 D20。与旧手册冲突时以本节为准。

- D21 仓库内独立 Gradle included build 提供插件和 JDK 21 CLI。两个脚本独立构建 CLI，前台传递参数。插件仅注册显式任务，隔离进程，禁用任务缓存和配置缓存复用。
- D22 在同一 inputs.env 中使用仅初始化消费的 SETUP_* 选项。团队目录或两项独立路径对应脱敏预览，确认摘要绑定来源。NEW DEV 仅用于显式独立空库。已有托管材料优先复用。
- D23 保留原命令、文件和核验契约。Windows 本地 NTFS 使用受限 ACL、拒绝重解析点、互斥与可恢复写入。Unix 保留权限和锁。旧未完成日志由保留的旧工具处理。
- D24 Docker 包装与独立 Python 预检沿用。跨实现通过合成样例对照，真实 Windows、IDE 操作和部署分开验收。
- D25 用户确认环境插件与 CLI 一起迁到 `ingot-plugin/ingot-environment-plugin`。插件 ID 为 `com.ingot.plugin.environment`，实现类归入同名 Java 包。根项目通过 pluginManagement.includeBuild 引入，构建名与目录同名。CLI 保留独立子项目和主类。原两个插件的版本、发布和引入方式不变。跨平台验证工具的最终位置见 D26。同步迁移维护命令、脚本、夹具和文档，原内部标识不设别名。回退时整套恢复对应版本源码，运行材料无需迁移。
- D26 用户确认验证工具随插件维护。四个文件归入 `ingot-plugin/ingot-environment-plugin/integration-tests/`，移除旧目录和旧入口。完整回归由维护者显式运行，普通插件构建不依赖业务服务制品或 IDEA。沿用 A24，运行材料和业务接口不变。

## 2026-12-03 已批准修订

[统一环境设计](./SERVICE-ENV.md) 定义以下决定、输入输出、错误处理和迁移步骤。下文第 1–10 节记录 11 月的设计和执行历史。涉及目录、示例、IDE 与工具的交叉约定以本节为准。

| 决策 | 设计及理由 |
|---|---|
| D15 | 通用运行输入上移至根目录 `services-env/`，可指定外部根目录。保留名称方便查找，避免依赖部署目录结构。编排插值、资源规格和部署脚本仍在 `deploy/services/` |
| D16 | 一份输入示例和一套分发规则覆盖六服务、三环境。DEV 普通连接有默认，IAM 库名显式核对。独立新 DEV 可生成材料，已有环境接入原值。应用继续读取进程环境 |
| D17 | IDEA 本地运行配置、按服务划分的运行文件和 Nacos 快照由同一次准备产生。预检复用现有逻辑，检查实际优先级和目标格式的有效值 |
| D18 | 新老目录显式切换，保留独立部署的相对路径兼容。旧值按用户选择导入，冲突报告到变量，回退恢复同一版本整套输入 |
| D19 | 本次工具仅准备并检查本地文件。Nacos 发布、数据库迁移、账本初始化、轮换和归档各自独立。容量及 Redis 取舍按[后续评审](./LEDGER-STORAGE.md#ledger-review)收集证据 |
| D20 | `services-env/README.md` 负责首次使用和日常操作，中英文主 README、文档中心、Nacos 和部署说明提供入口。可执行 `setup.sh` 默认引导 DEV，显式子命令供自动化调用。Shell 统一入口，内部复用 Python 预检 |

## 1. 方案与决定

| 决策 | 内容 |
|---|---|
| D01 | 保留每组 13 个 Data ID；采用 CONFIGURATION-MAP.md 的文件职责和六服务 import 矩阵 |
| D02 | 非秘密地址/规则/调优以 Nacos 为主要入口；OS 环境提供接入凭据、秘密和明确实例覆盖；只新增无秘密示例和总说明，不新增功能 Data ID |
| D03 | common 保存 session-authority.base-url/connect-timeout/read-timeout；消费端服务文件固定 ID、引用专属 HMAC；Auth 服务文件保存 callers/role；与 OAuth 客户端注册分离 |
| D04 | IAM/Auth mutation-peer 仍双向独立认证，IAM 引用公共 Auth 地址，Auth 单独配置 IAM 入口；不混用 authority、mutation、账本、HYBRID、JWT 密钥 |
| D05 | ledger.incarnation/current-key-id 移为 Auth Nacos 明确部署值；AEAD/索引与历史密钥通过环境注入；只迁载体，不轮换或初始化账本 |
| D06 | 事件 delivery/mysql 通用默认、日志/Swagger 默认移到 common；服务保留特例、事件 enabled/target/source/categories/retention/priority-overrides；维持现有有效值 |
| D07 | datasource 凭据引用移至 database，URL 留消费服务，BFF/Gateway 清除无消费段；IAM_DATABASE 继续显式必填 |
| D08 | 原版本统一 `ingot.security.crypto` 前缀并修复公钥条件，私钥按 kid 外置，Security 移除空导入。后续 [h2](../../../../current/security/transport-crypto/SPEC.md) 已移除原开关 |
| D09 | 无效配置逐项按 INVALID-CONFIGS.md 修复。普通 Feign 5s/10s 为明确修复，默认 NONE；不新启用 transport/压缩/第二套熔断，不增加重试 |
| D10 | 保留实际 MinIO，不为配置引入 RustFS；六服务完整接线，Security 使用当前已有 ingot/credential 制品名称；端口表统一 |
| D11 | 运行环境文件停止跟踪，仓库提供 common 和六服务 .env.example；保留开发者实际本地文件，不清 Git 历史、不收集秘密 |
| D12 | 新增 nacos/README.md 作为唯一完整使用入口，旧文档链接并移除过时必填宣传；每份配置注释遵循配套契约 |
| D13（修订） | DEV/TEST/PROD 均显式支持 standalone/group-replication；主入口为 in-database.yml 的 ingot.security.ledger.storage-mode，Auth/IAM 共用枚举语义，服务特例字段覆盖；CLI 显式 LEDGER_STORAGE_MODE，不按profile限制、不自动降级 |
| D14（修订） | Nacos治理不执行既有数据库迁移；十表增长与保留规则写实，已完成安全变更/旧实例归档等只列后续待办，表专题留待用户新对话 |

完整字段/变量契约分别见 [配置地图](./CONFIGURATION-MAP.md)、[环境说明](./ENVIRONMENTS.md) 和 [修复清单](./INVALID-CONFIGS.md)。它们与本设计一同评审。

追加对齐以 [存储与迁移边界](./LEDGER-STORAGE.md) 为准。D13/D14先获Spec修订确认，用户随后明确授权实施。新模式现已接线，真实验证结果分层记录；表结构、期限和归档回收仍不在本轮范围。

## 2. 现状与目标数据流

启动：匹配 profile 的进程 → 使用启动环境中的 NACOS_* 拉取对应 namespace/group → 按消费者矩阵加载共享功能及服务配置 → 环境引用绑定秘密 → 装配真实客户端/执行面 → 验证 readiness。

业务请求：Gateway/BFF/资源服务以各自 ID 和 HMAC 调用 Auth；Auth 从 callers 找到服务能力，再验证实际 Cookie/AT 与账本状态。JWT 验签、逐请求权威、撤销与依赖失败 503 保持。Auth 主要使用本地账本，不需要作为自己的远端调用者登记。

IAM 安全变更的双向通道仍使用独立 mutation-peer 配置。变更业务事务、身份 outbox、事件 Recording 各自语义不变；移动 event.delivery 不等于调整权威 outbox。

本变更无 DDL、无数据格式或公共接口变化；配置归属/名称和修复后的超时等属于部署兼容性变化，须协调应用、Nacos、环境和部署接线更新。

追加拓扑目标：相同 `storage-mode` 定义供Auth账本、IAM安全变更守卫和离线维护入口使用。单机保留持久性/UTC/时钟/可写状态、控制记录及实例/密钥校验，只免除GR专属语句与角色检查；GR保持既有门禁，故障不能切换成单机。普通应用不自动DDL或初始化。详细允许值、缺失拒绝、跨数据源覆盖和兼容矩阵见 LEDGER-STORAGE.md §2。

## 3. 值迁移与敏感日志

先捕获不含秘密的配置来源/有效值清单。配置搬迁以现有有效值为准；Auth/BFF 会话预算、密码策略、事件保留、缓存 TTL、provider 和历史密钥不因统一结构而调整。

OAuth issuer、已登记回调与应用映射也保留原有效值；它们不因统一内部 base-url 而被重写。首次部署按目标输入配置；已有运行环境如需改变这些身份/入口契约，先补充兼容设计并确认。

当前公共 Feign 旧前缀未表达真实期望，目标连接 5s/读取 10s 是列明的行为修复，不伪称行为完全不变。session-authority 的 2s/3s 及 mutation-peer 独立超时不随普通 Feign 改变。默认日志 NONE；即使操作者显式提高普通客户端日志级别，下列敏感 context 仍须 NONE：

- `RemoteAuthTokenService`
- `RemoteAuthSessionService`
- `organizationSessionService`
- `bffSessionLedger`

验证配置属性与专用 Bean 的优先级，不能因全局属性优先于 Bean 而泄露 sid/Cookie/PKCE/token。保留既有 Retryer.NEVER_RETRY；transport 不新增连接失败重放。错误映射保持真实认证失败与依赖故障分离。

## 4. 部署接线与实例目录

| 服务 | application.name | 业务端口 | 管理端口 | 关键 readiness |
|---|---|---|---|---|
| Auth | in-service-auth | 5100 | 6100 | securityLedger |
| BFF | in-service-bff | 5400 | 6400 | 既有健康/就绪 |
| Gateway | in-service-gateway | 7980 | 8798 | 既有健康/就绪 |
| IAM | in-service-iam | 5200 | 6200 | securityMutation |
| Member | in-service-member | 5300 | 6300 | 既有健康/就绪 |
| Security | in-service-security | 5050 | 6050 | 既有健康/就绪 |

端口保留 SERVER_PORT/MANAGEMENT_PORT 的显式实例覆盖；Compose、Dockerfile EXPOSE/HEALTHCHECK、classpath 默认和使用说明一致。管理绑定保留 127.0.0.1，不公开新增管理入口。Auth/IAM 的容器就绪检查使用管理 readiness 路径，其余按实际端点验证，不把存活检查当作所有依赖已就绪。

Security 加入 standalone/Swarm 模板及版本/资源变量，服务名 ingot-security、发现名 in-service-security；本变更验证时使用 `${REGISTRY_URL}/ingot/credential:${SECURITY_VERSION}`。后续发布构建已切换至 `ingot/security`，历史部署按原记录回退。[镜像迁移说明](../../../../../deploy/services/README.md#构建镜像)

DEV 路径默认位于 user.home；TEST/PROD 采用已挂载可写目录。spool 的实际路径包含 application.name，同服务多实例各用独立父目录/独立卷，保留原可靠状态，不能以迁路径为由删除旧 spool。部署示例必须展示实例隔离，未知或有在途 spool 的目录迁移按有界停机/保留原目录处理。

## 5. 配置来源及环境差异

使用 ENVIRONMENTS.md 定义的进程秘密矩阵。Nacos 中保留秘密变量引用，必须由每个 Java 进程提供；不假设 Nacos 服务端环境替调用服务展开引用。Nacos 接入秘密不能依赖先从 Nacos 读取。

普通非秘密配置在对应 Group 中填写；目标真实地址未知时记录为部署输入并在发布前核对，不能发布文档尖括号示例或把测试与生产模板的同域名当作已确认目标。

存储模式也是非秘密Nacos部署值，不要求每个IDE新增环境变量；三组均明确填值且全部允许两种拓扑。Auth/IAM不同库拓扑可在自身service字段覆盖；同一数据源所有节点与维护进程的模式必须一致。缺失/空值/未知值拒绝，使用共享枚举与常量，不复用isolated-standalone-test开关作为正常模式。启动绑定，修改后受控重建，不承诺热切换。

common.env → 服务 env_file → 必要 environment 的接线须验证最终值。停止默认激活成批调优变量。真实 *.env 从版本索引退出并忽略，但保留本地内容；改动时先识别是否有现存用户自定义，不能覆盖或删除。示例只保留变量名字和不可用占位，不复制原文件秘密。

## 6. 注释与运行文档

文件头、功能块、复杂字段、秘密格式、两端对应、单位/允许值、缺失语义和重启/刷新规则见 CONFIGURATION-MAP.md。三套环境说明明确 IDE 操作、profile 与 Group、按服务变量、目录/中间件前置、普通 DEV 与隔离测试的区别、Compose 两种环境文件、变更环境后的重建方法。

`nacos/README.md` 为唯一完整入口；`deploy/services/README.md`、`docs/guides/deployment/ENV-INSTRUCTIONS.md`、账本运行手册只保留本领域必要内容并链接总入口，纠正当前运行说明，不重写归档中的历史事实。Nacos 历史 SQL dump 不作为本次真源，不重新导入或批量重写历史 dump。

## 7. 迁移与兼容

1. 批准后先完成绑定核查，保存不含秘密的配置结构/消费者/实际行为基线，识别目标已存在的 kid、账本版本与实例。秘密由部署者自行对照，不读取后打印。
2. 在隔离验证环境准备 13 个 Data ID 的完整新配置、每服务秘密、数据库目标和匹配制品；先把既有通用身份变量的值按服务迁至新变量，保持 Auth 对应登记值。
3. 将原 incarnation/current-key-id 等非秘密值迁入 Auth Nacos，将私钥载体改为版本化环境引用；现有公钥/kid/私钥不换值，保留所有仍需版本。
4. 整套核对后重建各服务进程，并检查来源、真实对象、探针与认证链。不能只先推送会立刻刷新的 Nacos 片段给尚缺环境变量的旧实例；需要时采用维护窗口，排空并停止受影响服务后成套切换。
5. 六服务测试/冒烟和真实秘密缺失、错误密钥、503、日志检查通过后记录本 change 的验收范围。目标实际发布仍由独立发布 change 授权执行。

6. 新拓扑实现获得后续实施授权后，成套更新Auth/IAM及离线工具、三组database配置和使用说明；旧包不识别新字段，单独推送standalone不能启用单机。全空库仍需在独立数据库维护流程中先增量建表、显式initialize/promote。只为已有库改配置时保留原实例/密钥和控制记录，不因选择模式重置账本。

本机既有迁移顺序为Auth 001→002、IAM 039，详见 LEDGER-STORAGE.md §4。本变更只列清单，不执行迁移或初始化；缺数据库前置条件可以继续配置/绑定验证，完整登录证据保持未完成。后续归档回收、表结构精简和保留期调整不阻塞Nacos配置整理，也不包含在本次实现授权中。

不提供旧通用 client-secret 的隐式兜底、不混跑不匹配的新旧配置；移除旧变量引用属于协调配置迁移，不强制注销、重新签发或重新初始化已有身份。已有密钥无可信材料时先停止迁移，不把生成新值当作补齐配置。

## 8. 回滚

应用/39 份 YAML/环境与部署模板按成套版本回退到已验收的 ledger-compatible 版本；恢复原非秘密字段/变量映射和目录引用。真实秘密由部署者保留受控版本，Spec/日志不存值。

只恢复配置载体，不回滚数据库账本或复活已撤销身份；不回退 Redis/JWT-only、不执行 DDL/down SQL。历史 kid、账本密钥、incarnation 和未完成 spool/outbox 保持；取消的新配置/代码保留在 change 中说明，不删除变更历史。

配置缺失/绑定失败/探针失败时停止继续发布，恢复匹配的整套配置，不能用空值、默认秘密或测试 profile 放宽条件。已确认无消费的旧键无需运行别名；若需要新的跨版本兼容桥，须先补 Spec 并确认。

## 9. 测试与验收

| 层次 | 需要的证据 |
|---|---|
| 静态配置 | 39 份 YAML 可解析无重复键、Data ID 集合、消费者矩阵、环境差异、完整变量目录、无秘密默认、引用/文档链接 |
| 有效消费 | 使用真实绑定/条件装配验证 Feign/Sentinel/Crypto；对 MyBatis/转发等候选记录事实；不写只镜像 YAML 字面量的测试 |
| 安全边界 | HMAC 两端成功与拒绝、最小角色、真实 AT/Cookie 校验、依赖 503、敏感 Feign NONE、无写重放 |
| 运行接线 | Compose 无秘密预检、六服务配置/镜像 profile/端口/探针、BFF/Gateway 无 MYSQL/Crypto 空依赖、目录可写与独占 |
| 实际冒烟 | 匹配 Nacos/环境的六服务，平台/租户登录与退出、资源鉴权、基本上传/下载、事件投递；测试数据/秘密范围明确，不借用未授权真实系统 |
| 新拓扑矩阵 | dev/test/prod × standalone/group-replication的真实绑定/守卫验证，Auth/IAM/CLI枚举与缺失/非法值拒绝；单机不执行GR语句，GR故障不降级；两模式持久性/UTC/控制/密钥语义不变；实际MySQL单机和GR证据分开记录 |
| 生命周期说明 | 十表增长/保留/清理矩阵与当前代码一致；30/365天和100条未改为虚构的Nacos参数；永久/未决记录及缺失归档机制明确，L01–L04只作后续交接 |

只运行与此次绑定/部署变化相关的测试和必要回归。语法/模拟用例不替代真实运行，缺少运行环境时明确记录未完成，不提前勾选验收或更新 current。已存在的性能与目标发布门禁不因这里通过而解除。

## 10. 批准与执行边界

2026-11-16 已先完成七份工件的 review，用户确认后先记录 approved，再进入 implementing/validating。批准来源见 README；按任务维护状态，不提交、不提前更新 current。

用户追加授权尽量完成真实服务/Nacos 验证。已只读确认本机 Nacos 可访问，现有 MySQL 缺账本表与复制组；本次不自动实施 DDL/初始化。真实加载/启动使用独立临时 Nacos Group、端口和测试夹具，测试夹具密钥只服务隔离验证，不是用户在用秘密的生成/轮换；结束后停止本轮进程并清理本轮配置，现有 DEV_GROUP 和业务库保持原状。完整真实登录不因部分加载/冒烟通过而视为完成。

上一轮规格修订限制（历史）：用户已确认各环境显式拓扑与生命周期/迁移边界，本轮只更新Spec，不实施、不提交。README回到approved记录修订目标，T01–T10和原验证保留历史，新增T11/T12/V07不得开始；后续表专题由用户新对话处理。current仍描述当前强制GR实现，验收前不提前改写。

2026-11-16 最新实施授权覆盖上段上一轮的“仅Spec”限制：用户明确要求完成Nacos与全环境显式模式接线并验证，T11/T12已实施。应用/CLI在绑定/连接前校验原始模式，避免Spring宽松枚举回退接受非约定拼写；没有引入profile限制或单机默认。数据库迁移/初始化、表结构与归档回收仍禁止；新增证据见STORAGE-MODE-VALIDATION.md。
