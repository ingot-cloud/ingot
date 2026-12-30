# Nacos 配置使用手册

首次使用请从[服务环境准备](../services-env/README.md)开始。本页维护配置归属、发布核对和变量目录。

这里是配置归属和环境使用的总入口。仓库 `DEV_GROUP`、`TEST_GROUP`、`PROD_GROUP` 每组保留相同的 14 个 Data ID；文件内容需发布到对应 namespace/Group 后才被服务读取。仓库 YAML 是配置真源，历史 `databases/archive/exports/ingot_nacos_config.sql` 不用于覆盖现有环境。

密钥和密码由 **Java 服务进程的环境变量**提供。Nacos 服务端的环境变量不会自动传给消费服务。ID、角色、规则、地址和普通调优主要在 Nacos 中维护，环境文件不预先激活全部可选调优。

## 按功能找配置

| 要改的功能 | 主要文件 | 关联说明 |
|---|---|---|
| Redis、通用 HTTP、日志、Swagger、健康与事件投递运行默认 | [in-common.yml](./DEV_GROUP/in-common.yml) | 服务文件最后覆盖；Tomcat 不控制 Gateway 的 Netty |
| Druid、数据库账号引用、连接池、MyBatis-Plus、账本存储拓扑 | [in-database.yml](./DEV_GROUP/in-database.yml) | URL/目标库在服务文件，由五个数据库服务加载 |
| 平台/租户 origin、HTTPS、OAuth client ID/回调 | [in-bff-apps.yml](./DEV_GROUP/in-bff-apps.yml) | Auth、BFF、Gateway 和 File 共用，回调与 Auth OAuth 注册精确一致 |
| 请求/响应加密、HYBRID kid、公钥、私钥引用 | [in-security-crypto.yml](./DEV_GROUP/in-security-crypto.yml) | BFF、IAM、Member 消费 [h2 签名清单](../specs/current/security/transport-crypto/SPEC.md)，按 kid 外置私钥，不使用传统固定 AES 密钥 |
| 密码强度/历史/过期/初始密码、防重放、账号信号 | [in-security-policy.yml](./DEV_GROUP/in-security-policy.yml) | local 读本地，remote 以安全中心为主、本地为既有地板 |
| 网关蜜罐开关与可信代理 | [in-service-gateway.yml](./DEV_GROUP/in-service-gateway.yml) | 只在网关进程生效，见[蜜罐观察](#蜜罐观察) |
| 网关限流、名单、违规升级、挑战规则 | [in-security-gateway.yml](./DEV_GROUP/in-security-gateway.yml) | 只放规则；域开关和来源在 Gateway 服务文件 |
| 用户安全提示 | [in-security-messages.yml](./DEV_GROUP/in-security-messages.yml) | Auth 消费，纯文本，缺省/空白回退默认 |
| 账本、调用者登记、issuer、会话/登录保护 | [in-service-auth.yml](./DEV_GROUP/in-service-auth.yml) | Auth 自己的数据库 URL、callers、mutation-peer 和 readiness |
| JWT 签名轮换和集群通知 | [in-service-auth.yml](./DEV_GROUP/in-service-auth.yml) | `ingot.security.jwk.prepare-before` 默认 7d，0s 关闭预生成。`cluster-enabled` 和 `require-approval` 默认 false。受管站点始终独立签批，详见 [JWK 配置](../docs/modules/authorization-server/JWK-CONFIGURATION.md) |
| BFF 会话/事务预算、指纹、服务身份、认证 RPC 日志 | [in-service-bff.yml](./DEV_GROUP/in-service-bff.yml) | 四个敏感 Feign context 固定 NONE |
| 路由、验证码、网关服务身份、安全域执行/策略缓存 | [in-service-gateway.yml](./DEV_GROUP/in-service-gateway.yml) | 不保留已删除的 `/auth/token/**` 路由 |
| IAM 数据库/服务身份、双向安全变更、锁定、下载/微信 | [in-service-iam.yml](./DEV_GROUP/in-service-iam.yml) | IAM_DATABASE 必须显式核对，导入原件与错误报告由 File 私有保存 |
| IAM 大组成员分页与姓名检索 | [in-service-iam.yml](./DEV_GROUP/in-service-iam.yml) | [每实例并发上限与高负载调优](#iam-大组查询并发) |
| File 独立库、存储与受信入口 | [in-service-file.yml](./DEV_GROUP/in-service-file.yml) | 默认启用，要求认证代理、私有桶及显式来源 |
| Member 数据库/服务身份、锁定、微信 | [in-service-member.yml](./DEV_GROUP/in-service-member.yml) | 锁定规则可以与 IAM 不同 |
| 安全中心数据库/服务身份、事件接收/存储/保留 | [in-service-security.yml](./DEV_GROUP/in-service-security.yml) | 当前不消费 Crypto；会话管理 RPC 固定 NONE |

表格链接展示 DEV 文件；TEST/PROD 的对应同名文件在各自 Group 下。安全事件的 delivery/mysql 在 common；各服务自己的 enabled/target/source/categories/retention/priority-overrides 在服务文件。Recording 不等于 Auth 身份账本 outbox。

## 蜜罐观察

[网关蜜罐使用指南](../docs/modules/security-center/GATEWAY-HONEYPOT.md)介绍用途、首次启用、平台授权、验证和排查。默认关闭。修改目标分组 `in-service-gateway.yml` 中的 `ingot.security.honeypot.enabled` 后重启网关。停用时设为 false 并重启，既有记录按中心策略留存。

平台和租户入口只观察经反代送达网关的四条预留路径。命中返回空 404，单实例每秒最多尝试上报 10 条，不触发封禁。默认记录连接对端地址，仅在确认直连代理覆盖 X-Real-IP 时将其 IP 加入 `ingot.security.honeypot.trusted-proxies`。

## 服务加载关系和覆盖

| 服务 | 按顺序加载的文件（均省略 in- 与 .yml） |
|---|---|
| Auth | common → bff-apps → database → service-auth → security-messages |
| BFF | common → bff-apps → security-crypto → security-policy → service-bff |
| Gateway | common → bff-apps → security-gateway → service-gateway |
| IAM | common → database → security-crypto → security-policy → service-iam |
| Member | common → database → security-crypto → security-policy → service-member |
| Security | common → database → security-policy → service-security |
| File | common → bff-apps → security-gateway → database → security-policy → service-file |

服务文件覆盖已导入的公共字段；列表配置按完整列表替换看待，不假设追加。BFF 为 replay/account.signal 加载 policy，会看到其中不由它执行的 credential 段，不为此继续拆文件。

`optional:nacos:` 保留现有导入方式，**不表示秘密、账本或注册配置可以缺省**。`${NAME:默认值}` 会被同名进程环境替换；因此改 Nacos 前要检查 IDE/容器是否仍启用旧覆盖。直接属性形式的 JVM/环境覆盖同样需要核对。Compose env_file 后项覆盖前项，本模板统一 common 在前、服务专属在后，environment 仅保留明确的部署接线。

## 服务身份、OAuth 与账本密钥

`session-authority.client-id/client-secret` 用于后端调用 Auth 的 HMAC 服务认证，Auth 在 `session-authority.callers` 登记；**不会查询 OAuth 客户端表**。例如 IAM 的 ID 为 `iam`，对应 Auth 的 `callers.iam`，两端分别从各自进程读取同一份 IAM_AUTHORITY_HMAC_KEY。

| 消费服务 | client-id / Auth callers 名称 | Auth 角色 | 同一秘密的持有者 |
|---|---|---|---|
| BFF | bff | BFF | BFF、Auth：BFF_AUTHORITY_HMAC_KEY |
| Gateway | gateway | GATEWAY | Gateway、Auth：GATEWAY_AUTHORITY_HMAC_KEY |
| IAM | iam | RESOURCE | IAM、Auth：IAM_AUTHORITY_HMAC_KEY |
| Member | member | RESOURCE | Member、Auth：MEMBER_AUTHORITY_HMAC_KEY |
| Security | security | RESOURCE | Security、Auth：SECURITY_AUTHORITY_HMAC_KEY |
| File | file | RESOURCE | File 与 Auth 共享 FILE_AUTHORITY_HMAC_KEY |
| 文件专用入口 | file-entry | FILE_ENTRY | File 与 Auth 单独配置 FILE_ENTRY_AUTHORITY_HMAC_KEY |

这些 HMAC 密钥为 Base64，解码后至少 32 字节；不同服务、不同环境分别管理。同名变量不会在两个进程之间自动同步。Auth 还会检查实际 Cookie/AT；服务认证成功不能代替用户身份。权威故障仍为 503，不回退 Redis 或 JWT-only。

其他秘密保持独立用途：

| 秘密 | 谁需要 | 格式/条件 |
|---|---|---|
| AUTH_MUTATION_HMAC_KEY、IAM_MUTATION_HMAC_KEY | Auth、IAM | 两个方向分别认证，Base64 至少 32 字节；不与资源查询密钥复用 |
| AUTH_LEDGER_ENCRYPTION_KEY_V1、AUTH_LEDGER_INDEX_KEY | Auth | 各自独立 Base64 32 字节；所有 Auth 节点同版本同值 |
| CRYPTO_HYBRID_PRIVATE_KEY_H2 | BFF、IAM、Member | 仓库 RSA 模板使用 PKCS8 Base64，匹配本环境 `k-h2-*` 公钥。不同环境的材料独立。其他 kid 按套件和快照变量注入，SM2 使用 32 字节标量的标准 Base64。根私钥只留在签发端 |
| MINIO_URL、MINIO_ACCESS_KEY、MINIO_SECRET_KEY | File | 当前 MinIO 的实际凭据，不向其他服务下发 |
| DRUID_USERNAME、DRUID_PASSWORD | 主动开启控制台的数据库服务 | 默认关闭；启用时必填并限制访问范围 |
| INITIAL_PASSWORD_FIXED_VALUE | 主动采用 FIXED 初始密码模式的消费者 | RANDOM 默认不消费；FIXED 时必须明确注入，不使用历史默认密码 |


三个 Group 的 `in-service-auth.yml` 与 `in-service-iam.yml` 均含 `ingot.security.retention`。首装使用 legacy，短期类别为空，开启投递证明及双端确认。存量保留原值。该项与事件库 retention 独立。启用 IAM 确认前必须替换 `auth-incarnation` 为 Auth 实际控制记录值，禁止使用占位值。务必先扩库和升级全部读者，确认旧作业已退出。按[分类清理手册](../databases/auth/README.md#可靠投递和保留)逐实例发布并验证生效值，不能仅凭仓库模板判定线上已启用。

`ledger.incarnation` 必须在 Auth Nacos 中替换为已初始化控制记录的原值；仓库的 `REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION` 是不可运行的部署占位。`current-key-id` 必须存在于 encryption-keys，当前模板 v1。已有环境保留实例、期限和仍有效的历史密钥版本，不恢复已作废的 kid，不能为了填齐模板重新生成或清库。详见[账本运行手册](../databases/auth/README.md)。

## MySQL 拓扑：所有环境显式选择

主要入口是每个Group现有 `in-database.yml` 的 `ingot.security.ledger.storage-mode`，只由Auth/IAM消费。**DEV、TEST、PROD都支持下面两种值**，不随profile限制：

| 值 | 实际含义 | 保留的检查 |
|---|---|---|
| `standalone` | 单个可写MySQL实例 | 落盘、UTC/时钟、账本控制状态及实例/密钥；不执行GR专属SQL |
| `group-replication` | MySQL GR主节点 | 上述全部检查，加ONLINE/PRIMARY、BEFORE_AND_AFTER和ABORT_SERVER |

仓库DEV明确选standalone，TEST/PROD明确选group-replication；后两者可以根据真实部署改为standalone。配置值不是环境限制，也与Docker Compose单宿主/Swarm的服务编排方式无关。Auth/IAM实际使用不同数据库拓扑时，在各自 `in-service-*.yml` 覆盖同一字段；同一数据源的所有节点与离线工具必须一致。

模式缺失、空值、未知值或非约定拼写均拒绝；GR故障不自动降为单机。模式在启动时绑定，修改后受控重建进程，不热切换。普通IDE/容器无需增加必填模式环境变量；如确需实例覆盖，可记录直接属性环境覆盖 `INGOT_SECURITY_LEDGER_STORAGE_MODE`，同样只能填上述两值。

### 配置整理与数据库迁移的边界

DEV、TEST、PROD 三份仓库模板供空库首次安装使用。推送配置不执行建表、实例初始化、历史数据迁移或回收。首装先执行 [Auth 数据库准备](../databases/auth/README.md#数据库准备) 和 [IAM 初装](../databases/iam/README.md)。升级存量库按各自迁移记录核对差量，不重放初装脚本或种子。

| 核对点 | 首装 | 已有实例 |
|---|---|---|
| Auth 账本和 IAM 变更 | Auth 001–006，IAM 初装已含变更、宽限及确认列 | 核对 Auth 003–006、IAM 039、045–049 等所需增量、索引和指纹，按库内已执行版本补齐 |
| 口令存储 | 两端均为 `TARGET` | 只支持 TARGET。仍依赖旧表时先在原版本完成[离线对账](../tools/iam/password-grace.md) |
| Auth 会话投影 | `INGOT_LEDGER_PROJECTION_WRITES_ENABLED` 仅允许 `false`，仍处理遗留任务 | 新投影生产已移除，旧读者或回退依赖未退出时停止升级 |
| 投递与回执 | 双方 `ingot.security.retention.proof-writes-enabled`、`confirmation-enabled` 均为 `true`。IAM 的 `auth-incarnation` 与 Auth 的 `ledger.incarnation` 对齐 | 先升级兼容读者和停旧作业，再按 [Auth 操作手册](../databases/auth/README.md#可靠投递和保留) 分步启用。不能覆盖原实例号 |
| Auth Outbox 清理 | `ingot.security.retention.outbox-batches` 为 1。每批最多 100 行，同一轮共用最多 5 秒 | 缺省仍为 1。评审通过后才可设置 1–10，退回 1 只影响后续执行。IAM 不使用此开关 |
| 保留和恢复 | `legacy`，链路 30 天、已证明任务 365 天。不补扫、不缩短期限，不启用 BFF v2 写入或恢复材料擦除 | 按已批准的保留期限及开关运行。只有预演验证及独立审批通过后才可按类别缩短 |

建表后用匹配的持久实例和密钥完成离线 `initialize`、`promote`，分别核对 PREPARE、REQUIRED。组织切换另行 `allow-switch`。环境工具只生成待核对快照。登录前核对实际控制记录、进程覆盖及两端加载的生效值。

## IAM 大组查询并发

[DEV](./DEV_GROUP/in-service-iam.yml)、[TEST](./TEST_GROUP/in-service-iam.yml) 和 [PROD](./PROD_GROUP/in-service-iam.yml) 的默认值相同。下表按单个 IAM 实例计算，仅限制[大组有效成员查询](../specs/current/iam/tenant-groups/SPEC.md#大组分页与并发)。全范围姓名搜索在过滤总额度内另设上限。受限范围查询使用总额度。

| 配置项 | IAM 进程环境变量 | 默认值 | 取值 |
|---|---|---:|---|
| `ingot.iam.group-filter-concurrency` | `INGOT_IAM_GROUP_FILTER_CONCURRENCY` | 12 | 1 至 12 的整数 |
| `ingot.iam.group-search-concurrency` | `INGOT_IAM_GROUP_SEARCH_CONCURRENCY` | 6 | 1 至过滤总上限的整数 |

### 高负载试验示例

多个 IAM 实例共用一个数据库，受限范围查询持续占用较多 CPU、写入排队时，可在隔离环境将以下两个变量一起注入 IAM 进程。仅将总上限降到 4 会使默认搜索上限 6 超出预算，环境生成与交付预检会拒绝该组合，绕开预检时 IAM 也会拒绝启动。

```dotenv
INGOT_IAM_GROUP_FILTER_CONCURRENCY=4
INGOT_IAM_GROUP_SEARCH_CONCURRENCY=4
```

使用[环境工具](../services-env/README.md#overrides)时，将以下两行加入已有的 `ingotEnvironment` 下的 `overrides` 块。工具会去掉 `IAM__` 前缀，只写入 `runtime/iam.env`。

```groovy
IAM__INGOT_IAM_GROUP_FILTER_CONCURRENCY = '4'
IAM__INGOT_IAM_GROUP_SEARCH_CONCURRENCY = '4'
```

已有站点先核对目标 Group 的 `in-service-iam.yml` 保留了对应占位符。按部署流程更新 IAM 运行环境，滚动重启或重建 IAM 实例后生效。

### 调优与回退

1. 先用 12 / 6 记录基线，再固定实例数、数据分布、请求速率和数据库参数，单独对照 4 / 4。三实例共享库时，过滤 SQL 并发总上限从 36 降到 12。调整这两项不会改变连接池配置，入口排队和等待 SQL 许可仍共用 5 秒预算。
2. 分开检查各节点的流量占比、读写 P95 / P99、排队与超时、数据库 CPU 和表缓存溢出。请求集中在少数实例时先核对分流。[本机复验](../specs/changes/archive/2026/20261229-iam-group-load-recovery/results.md#条件差异)中，80% 偏流的全范围搜索在 12 / 6 下通过。受限查询长测通过时还调整了数据库缓存和接流前检查，不能据此将 4 / 4 推广到所有站点。
3. 若排队加重、出现超时或写入延迟恶化，停止扩大流量，恢复上一次验证通过的参数。使用仓库默认值时移除两个覆盖，重新生成或更新 IAM 运行环境并滚动重启，复核同一负载下的结果。

## DEV：IDE 配置

先准备 DEV_GROUP 中匹配版本的配置、Redis、MinIO 和相应数据库；在 in-database.yml 显式选择实际存储模式，本机单库使用 standalone。Auth 仍需要已迁移并初始化的持久账本，IAM需要安全变更结果表；两模式均检查落盘、UTC与时钟。普通 dev 不自动建表或初始化；只连通数据库或添加模式字段不代表账本已就绪。

在 IDEA 运行根项目 Gradle 任务 `ingotSetupDev`，或使用 `services-env/setup.sh`、Windows 的 `services-env/setup.bat`，按[手册](../services-env/README.md)生成七个基础 DEV 运行项，CENTRAL 还生成审计服务运行项。下表供核对每个进程的实际输入。

五个基础库及可选审计库（`auditDatabase`）都可在 `env.gradle` 的 `mysql` 分组配置。新建环境采用各自的 `ingot_*` 默认名，已有环境沿用原库名。Setup 把解析后的 IAM 库名显式写入运行材料，Auth、Member、Security、File 的自定义库名作为各自进程的 `MYSQL_DATABASE` 下发。 [库名字段与默认值](../services-env/README.md#全新独立-dev)

| IDE 入口 | 在通用项之外添加 |
|---|---|
| InAuthApplication | MYSQL 凭据；六个常规 AUTHORITY_HMAC_KEY，文件池另配 FILE_ENTRY_AUTHORITY_HMAC_KEY；两把 MUTATION_HMAC_KEY；账本 AEAD/索引及实际历史版本秘密 |
| InBffApplication | BFF_AUTHORITY_HMAC_KEY；实际保留 kid 的 HYBRID 私钥 |
| InGatewayApplication | GATEWAY_AUTHORITY_HMAC_KEY |
| InIamApplication | MYSQL 凭据、IAM_DATABASE；IAM_AUTHORITY_HMAC_KEY、两把 MUTATION_HMAC_KEY；HYBRID 私钥、对应的 File 业务密钥 |
| InMemberApplication | MYSQL 凭据；MEMBER_AUTHORITY_HMAC_KEY；HYBRID 私钥、对应的 File 业务密钥 |
| InSecurityApplication | MYSQL 凭据；SECURITY_AUTHORITY_HMAC_KEY |
| InFileApplication | MYSQL 凭据、FILE_AUTHORITY_HMAC_KEY，按启用能力补齐独立入口、来源及存储配置 |
| InAuditApplication（仅 CENTRAL） | 独立审计库凭据和两份来源密钥。IAM 和 File 分别持有本来源密钥，BFF 不持有来源密钥 |

DEV 默认日志 `${user.home}/.ingot/logs`，Sentinel `${user.home}/.ingot/sentinel`，事件父目录 `${user.home}/.ingot/security-recording/spool`；BFF 有自己的可写目录特例。可用 LOG_PATH、SENTINEL_LOG_DIR、SECURITY_EVENT_SPOOL_DIRECTORY 或 BFF_SECURITY_SPOOL_DIRECTORY 覆盖。spool 运行时追加 application.name；同服务多实例必须用独立父目录/卷，迁移不能删除旧状态。

`ledger-isolated-test` 只供显式隔离验收，不是让普通 DEV 启动成功的默认补丁。

## TEST / PROD：容器和环境文件

[部署目录](../deploy/services/README.md)中的两个基础 Compose 模板均包含七服务，CENTRAL 全量交付时自动合入审计服务。目录 `.env` 是 Compose 插值输入；`services-env/common.env` 和各服务 `.env` 是注入 Java 进程的输入，二者不同。

按[部署与迁移手册](../services-env/README.md)准备运行目录。用 INGOT_SERVICE_ENV_DIR 显式选择绝对路径。省略时只读编排旁旧目录。实际环境文件保留本地，按受控来源迁移。

填入本环境接入值和秘密；CHANGE_ME_* 不能作为运行值。common 只放所有服务共享的接入项，MYSQL/OSS/Crypto/HMAC 等专属秘密留给实际消费服务。环境文件可能被 Docker dotenv 解析，包含 `$` 等特殊字符的值按 dotenv 引号规则填写；不能将其当 Shell 脚本执行。

| 项目 | TEST | PROD |
|---|---|---|
| 镜像 profile / Nacos Group | test / TEST_GROUP | prod / PROD_GROUP |
| 接入、账号和秘密 | 独立测试值 | 独立生产值 |
| BFF HTTPS | 开启 | 开启 |
| Swagger/SQL 日志 | 按测试需要 | 默认关闭 |
| Druid 控制台 | 默认关闭，主动开启需凭据 | 默认关闭，主动开启需凭据和受限范围 |
| 内部 Auth/IAM 通道 | 核对地址及加密通道 | TLS 或等效加密、CA/信任明确 |

镜像 JAVA_OPTS 中已有 `-Dspring.profiles.active=test/prod`，不能只改 NACOS_GROUP 或 SPRING_PROFILES_ACTIVE 就认为完整切换了 profile。Nacos 接入的 namespace ID、配置 Group 和服务发现 Group 必须一致。

各 Group 的内部 URL/Redis/MySQL/MinIO 地址是环境配置入口；TEST/PROD 的 Docker DNS 地址仅为接线示例，实际部署前必须核对。issuer、Origin 和 OAuth 回调各有自身契约，不能从内部 base-url 推导或自动重写。TEST 与 PROD 的 `in-bff-apps.yml` 模板使用相同的 origin 和回调。部署前逐环境比对实际入口、Auth 注册与回读结果。首次部署准备匹配本环境的公私钥。

复制资源模板为部署 `.env` 后，填写所选服务的镜像版本、资源、挂载、Gateway 公开端口和显式 IAM_DATABASE。Security 构建镜像名称为 `ingot/security`，运行应用名为 `in-service-security`，不靠改配置切换制品。

单机模板默认每服务一实例。Swarm 新部署的 spool 父目录按 `{{.Service.Name}}/{{.Task.Slot}}` 隔离；升级已有部署前必须先对照原有目录和挂载，保留/有界迁移旧状态，不能直接切空目录。任务重调度还需可访问相应持久卷。已有 BFF_SECURITY_SPOOL_DIRECTORY 会优先于公共路径，多副本时也必须单独核对。

## 预检、启动与验证

仓库三套 h2 初装模板可在后端仓库根目录用 `python3 -B services-env/h2_templates.py status` 只读验签。到期前按[模板签发与恢复流程](../docs/guides/deployment/SECRETS-LIFECYCLE.md#仓库初装模板)逐组续签。已有实例继续使用其自身的签发端和信任根。

预检是本地只读工具，需要 Python 3 和 PyYAML；不调用 Nacos、不执行 SQL、不启动容器，不打印秘密。它检查实际必填变量、占位、用途格式、可用的本地两端 HMAC、h2 清单及 RSA 或 SM2 公私钥配对、重复 YAML。它不能证明远端账本已准备或服务已就绪。

```bash
# 在仓库根目录：选择与你要发布/已导出的 YAML 快照一致的路径。
python3 deploy/services/preflight.py --group DEV_GROUP --config-dir /absolute/matching/nacos-snapshot

# 只检查 Gateway，不要求数据库或 Crypto 秘密。
python3 deploy/services/preflight.py --group DEV_GROUP --service gateway

# 检查当前终端/IDE 启动器的进程环境；不会自动读取 IDE 另一个进程的环境。
python3 deploy/services/preflight.py --group DEV_GROUP --service gateway --process-env

# 查看完整变量名字与消费服务目录，不读取真实秘密。
python3 deploy/services/preflight.py --catalog
```

默认配置目录是仓库的所选 Group，环境目录由 INGOT_SERVICE_ENV_DIR 指定，省略时为 deploy/services/services-env；独立 `preflight.py` 可用 `--env-dir`、`--compose-env` 指向本机实际文件。`services-env/setup.sh check` 则使用 `--env-root` 指向含 `test/`、`prod/` 的父目录。默认 Auth incarnation 占位必须在匹配的部署快照和 Nacos 中替换。只在 Nacos 控制台改值而仍拿旧仓库模板预检，会正确提示快照不匹配，不能把结果当远端验证。

PyYAML 不可用时换用已配置 PyYAML 的项目 Python 环境。预检只检查已选择服务；单选不能验证另一进程的真实值。涉及 HYBRID 的检查缺少 OpenSSL 时会失败。

按现有部署脚本启动匹配的实例后，检查管理端口及实际认证链：

| 服务 | 业务/管理端口 | 探针 |
|---|---|---|
| Auth | 5100 / 6100 | /actuator/health/readiness，包含 securityLedger |
| IAM | 5200 / 6200 | /actuator/health/readiness，包含 securityMutation |
| Member | 5300 / 6300 | /actuator/health |
| BFF | 5400 / 6400 | /actuator/health |
| Gateway | 7980 / 8798 | /actuator/health |
| Security | 5050 / 6050 | /actuator/health |
| File | 5500 / 6500 | /actuator/health |

端口可通过实例环境覆盖，覆盖后探针也要匹配；管理地址继续绑定回环。环境文件改动要重建容器/更新任务，`docker restart` 不会重新读取 env_file。真实验证还要覆盖登录/退出、资源鉴权、依赖失败 503、敏感日志、上传/下载与事件投递。

账本初始化/灾备命令须先显式设置 `LEDGER_STORAGE_MODE=standalone` 或 `group-replication`，与所维护Auth数据源一致。LEDGER_JDBC_*、LEDGER_ENCRYPTION_KEYS、LEDGER_CURRENT_KEY_ID、LEDGER_INDEX_KEY、LEDGER_INCARNATION（恢复另有 LEDGER_RESTORED_INCARNATION）仅给维护进程，详见[运行手册](../databases/auth/README.md)。不能把它们与普通应用启动变量混用。性能/目标发布门禁仍由对应 Spec 独立验收。

## 修改何时生效

| 修改 | 使用方式 |
|---|---|
| profile、Nacos 接入、进程秘密、客户端/池、端口、目录、条件 Bean 开关、账本storage-mode | 重建或重启相应进程；只发布 Nacos 不会改变 OS 环境 |
| 安全提示文案 | 已有 Environment 重绑定，Nacos 刷新后后续登录读取 |
| Crypto 的配置源 | h2 清单刷新时校验并原子替换，失败保留上一份有效快照。私钥环境值改变仍要重建进程，回退不能恢复已作废的 kid |
| 其他策略、缓存、路由、事件参数 | 按其已有重建/刷新机制；未验证支持的项按重启生效操作 |

## 平台操作审计与文件日志

通过[环境初始化](../services-env/README.md#可选审计服务)的 `AUDIT_MODE` 统一选择模式。[in-common.yml](./DEV_GROUP/in-common.yml) 的 `ingot.audit.mode` 引用这一变量。缺省为 `LOCAL`。保留 `mode: ${AUDIT_MODE:LOCAL}`。初始化、交付与预检均校验此引用，不在 YAML 或单个服务中另设模式。模式在启动时确定，变更后统一重启 IAM、File、BFF 和已部署的审计服务。前端通过 BFF 读取能力与授权范围，无需构建不同版本。

| 模式 | 业务审计写入与查询 | 额外部署 |
| --- | --- | --- |
| `OFF` | 停止采集和本地维护，查询返回空页并提示未启用。保留授权来源事实、独立安全事件、历史表及已有待发记录 | 无 |
| `LOCAL` | IAM、File 分别在业务库保存和查询，平台按已授权来源切换 | 无 |
| `CENTRAL` | 两个服务在业务事务内登记待发事件，异步送达独立的 `ingot_audit` 库。平台具备两项权限时可查看「全部」 | [审计服务、建表和回退步骤](../ingot-service/ingot-audit/README.md) |

**升级时保留现场期限**。将原 `in-service-iam.yml` 与 `in-service-file.yml` 的 `audit-retention` 配置按原层级移入 `in-common.yml`，清除重复覆盖。两个模式沿用同一套天数。前端只展示期限。组织操作审计使用独立配置。安全事件不参加以下过期任务。

| Data ID | 配置项 | 默认天数 | 范围 |
| --- | --- | ---: | --- |
| in-common.yml | `ingot.file.audit-retention.read-days` | 90 | 预览、下载授权 |
| in-common.yml | `ingot.file.audit-retention.operation-days` | 180 | 上传、启停、文件配置、回收、恢复、分享和公开发布等 |
| in-common.yml | `ingot.file.audit-retention.critical-days` | 365 | 模板修改、存储、迁移、永久删除及未分类操作 |
| in-common.yml | `ingot.file.audit-retention.archive-days` | 180 | 文件日志归档期 |
| in-common.yml | `ingot.iam.audit-retention.online-days` | 0 | 平台域授权、成员、目录等操作 |
| in-common.yml | `ingot.iam.audit-retention.archive-days` | 180 | 平台域操作归档期 |
| in-common.yml | `ingot.iam.tenant-audit-retention.online-days` | 180 | 租户授权操作在线期，列表仅可查询当前组织 |
| in-common.yml | `ingot.iam.tenant-audit-retention.archive-days` | 180 | 租户授权操作归档期 |

- 各自配置块下的 `enabled: false` 暂停归档和清理。仓库配置启用，未提供开关的旧环境默认暂停。天数填非负整数，0 表示在对应阶段永久保留。在线改为 0 不会恢复已归档数据，已有归档仍按归档期处理。
- 在线期从操作时间计算，每天按 24 小时计。归档期从实际归档时开始计算。缩短期限也会影响历史记录，先核对存量并备份，再发布。归档后不在在线列表中显示。清理不可撤销。
- `CENTRAL` 由中心每分钟按类别维护，每类每阶段最多 1000 行。原表标记归档，保留去重键，到期才删除。切换模式后，旧库的历史记录需单独管理。
- `LOCAL` 下 File 每小时 UTC 第 15 分钟执行，IAM 第 25 分钟执行。每实例每阶段每轮最多 10 批，每批 200 条。到期量超过处理能力会积压，需监控各库到期行数和调度错误。批次失败回滚，下轮重试。
- 以下为本地审计基线的安装与降级步骤。新装使用初始化脚本。已有环境先停止旧节点写入并备份，在各自业务库执行 [文件 001](../databases/file/migrations/001_audit_retention.sql) 和 [IAM 041](../databases/iam/migrations/041_platform_audit_retention.sql)。后者回填平台分配创建人和本人操作标记。禁止旧实例在回填后继续写入。继续执行 [042 与待发表升级](../databases/README.md#审计升级与回退)，核对后发布服务、Nacos 配置及前端。
- 降级需先停写和调度，先核对 [042 回退限制](../databases/README.md#审计升级与回退)，使用遇错即停的客户端依次在对应库执行 [文件恢复](../databases/file/migrations/001_audit_retention.rollback.sql) 和 [IAM 恢复](../databases/iam/migrations/041_platform_audit_retention.rollback.sql)。脚本恢复尚未清理的归档并保留新增表。若 IAM 检查发现旧版依赖的本人授权证据缺失，先从备份补齐并复核权限，禁止直接降级。

## 旧配置迁移

| 旧项 | 本次处理 |
|---|---|
| SESSION_AUTHORITY_CLIENT_ID/CLIENT_SECRET | 改为服务 Nacos 固定 ID 与各服务 AUTHORITY_HMAC_KEY |
| SESSION_AUTHORITY_BASE_URL、IAM_MUTATION_BASE_URL | 地址进入 common/Auth 服务配置，IAM 引用公共 Auth 地址 |
| AUTH_LEDGER_INCARNATION/CURRENT_KEY_ID | 原值移入 Auth Nacos，AEAD/索引秘密仍环境注入 |
| AUTH_JWK_MASTER_KEY | 当前账本路径不消费；不能替代新的两类账本秘密 |
| JASYPT_PASSWORD、ENC(...) | 当前运行链未接入解密组件，不作为本方案功能宣传 |
| RUSTFS_* | 当前 provider 为 MinIO，清除无消费段，不切换存储实现 |
| 旧 feign.*、MYBATIS_PLUS_PERFORMANCE 等 | 有效 Feign 前缀修正；零消费者项删除；不凭旧值开启额外传输/算法 |

普通 Feign 明确采用 5s/10s（可按需覆盖），默认日志 NONE；BFF 四个敏感 context 和 Security 会话管理 context 在各服务固定 NONE。保持 JDK transport，不新启用 OkHttp/HC5、压缩、第二套熔断或业务写重试。MyBatis 配置只保留实际 Plus 入口，原本未生效的 REUSE、延迟加载、30s 超时不会因搬配置被打开。

现有实际环境文件需要按新清单逐项迁移，但保留本地原内容作为核对依据；不要为补齐新变量随机替换在用密钥。三组升级应协调应用、Nacos、环境和部署模板，不先给旧实例推送尚缺变量的新配置。回退使用成套且兼容持久账本的已验收版本，不恢复已撤销身份或回退 Redis 权威。

## 新项目文件接入

先按[文件中心部署与回退](../deploy/services/FILE-CENTER.md)核对交付范围、所选库的初始化、入口与回退条件。三组模板的 `FC1_ENABLED`、`FC1_BUSINESS_ENABLED`、`FC1_MANAGEMENT_ENABLED` 均默认 true。独立部署时由拓扑覆盖各池开关并开启隔离。仅设置这三个开关无法代替证书、凭据、站点映射和接收端隔离。本机见 [DEV 文件入口](../services-env/README.md#dev-文件入口)。

平台治理默认启用。使用新库的 IAM 和 File 初始化脚本，部署含文件管理、文件策略、存储管理、文件回收站、文件操作日志和分享管理的平台前端及配套入口。分享管理另受分享开关控制。先就绪 File，再启动 IAM 并刷新平台会话。一级「文件中心」按可见子页显示，保留原页面地址。回收站要求文件读取及回收两项，分享关闭时最多显示五页。目录不授予内容访问或其他操作。关闭时先收回写操作并停自动清理，再关闭 File 和 IAM 的管理开关。管理关闭时不再提供匿名公开地址。保留治理记录、禁用状态和已经排队的作业，重新启用前核对作业队列。

受管空间与配额写入默认关闭。新库先部署包含空间动作的 IAM、Auth 和 File，再部署平台页。各 File 副本使用相同的 `FC1_SPACE_LIMIT_BYTES` 和 `ingot.file.spaces.aliases`。别名以小写字母开头，后续允许小写字母、数字、下划线、短横线，最多 64 字符。`primary` 保留给默认空间。例如在受管环境登记 `archive: RUSTFS` 只允许创建对应驱动的空间目录项。当前上传仍写默认空间。不得在目录中填写地址、桶名或凭据。

如需为文件写入启用滑块，先让 Gateway 与 File 加载同一份 `in-security-gateway.yml` 挑战策略，核对 scope、挑战类型和路径，再开放流量。Gateway 验码后会按 scope 查找签发策略。只有 File 命中规则时，写入可能收到 412 但无法取得通行凭证。发布前验证取消不写入、通过后明确继续且同一幂等键仅提交一次。

三个扩展开关默认关闭。先部署新文件库结构、IAM 授权资源和 Auth 路径，再升级所有 File 实例及两层代理，最后升级平台页面。先在隔离站点验证回退。

- 迁移需要空间治理。各副本提前登记 `ingot.file.spaces.buckets` 的别名与私有桶映射，桶名不能重复。仅支持同一端点、同驱动的受管桶。先检查目标容量和反向切回条件，再启用 `FC1_MIGRATION_ENABLED` 并让源停止写入。保留期 24 小时内复核摘要并反向迁移。关开关会停止新调度和源清理，需等在途批次退出。已迁移的映射和凭据必须保留。
- 分片需要空间治理。核定主库暂存容量、单片 8 MiB 的数据库报文和代理时限，完成配额与迁移演练后才启用 `FC1_MULTIPART_ENABLED`。仅适用于平台 PDF 和 XLSX。默认 24 小时，策略可缩短。关闭后仍核对未决写入并清理过期分片。
- IAM 和 File 同步启用 `FC1_SHARING_ENABLED`。只对显式允许分享的业务附件自有引用开放。新旧 IAM 的分享授权版本不兼容，升级前先停签发，核对并撤销存量分享，全部副本升级后再签发。匿名入口必须禁记请求 URI、凭据及请求头。禁止采集签发响应正文。回退先停签发与匿名入口，再撤销所有有效分享并核查操作记录，完成后方可恢复开关。单独关闭开关不会永久撤销旧链接。

确认管理已启用、具备空间配置权限且已核实真实站点容量后，在 File 打开 `FC1_SPACES_ENABLED=true`。站点上限按每个空间计，允许 1 至 9007199254740991 字节。空间和归属限额可收紧到零，未设置时沿用站点上限。管理关闭后仍执行既有额度。回退前核对查单，按需先恢复默认空间为可写并调整生效中的额度，再关入口。原件及派生的未决写入继续占用预留，孤立对象在物理清理成功后释放占用。每日 UTC 00:10 核对目录与两层账目，告警后停写复核，禁止直接清零。

只有在验证回收期限、来源核对和存储删除后，才在 File 设置 `FC1_AUTOMATIC_CLEANUP=true`。默认仅执行手动提交的平台清理作业。IAM 私有工作簿独立按 24 小时到期，过期即拒读并由 File 定期清除。关闭自动清理后不会生成新的定时作业，已排队作业仍执行。自动作业每分钟扫描到期孤儿和回收项，来源状态未知或水位不齐时保留对象并退避重试。

按[文件池布局](../deploy/services/README.md#fc1-接收端隔离和布局清单)在文件池 Auth 和 File 启用 `FC1_ENABLED`，配置仅由这两方持有的 `FILE_ENTRY_AUTHORITY_HMAC_KEY`。它与常规 File 调用身份的 `FILE_AUTHORITY_HMAC_KEY` 必须分开。业务 Gateway 不接收文件路由或入口密钥。为 File、IAM、Member 配好内网 HTTPS 服务根地址及下表所列的业务密钥，再同步启用 `FC1_BUSINESS_ENABLED`。每个 `FC1_*_KEY` 独立生成，使用至少 32 字节随机值的标准 Base64，只有表中列出的进程持有。每个来源单独持有自己的意图摘要密钥，禁止写入 Nacos、前端或 Git。

显式关闭基础文件通道时，业务图片写入矩阵内的请求（包括只改文字的同一接口）返回 503，导出产物无法登记。全新数据库需包含来源凭证、事务事件和文件服务表。联调先核对服务间签名、当前身份、查单与事件确认，再开放表单及下载入口。故障时保留数据库和预留，不回退到对象存储直链。

## 完整变量目录

下面按当前仓库所有配置引用生成，不包含变量值；必填是“所选消费服务加载该功能时”的要求。目录 `.env` 中镜像/资源/卷/域名插值变量另见 deploy/services/env-templates，不能把它们全当 Java 服务变量。

<!-- VARIABLE_CATALOG_START -->
| 变量 | 消费服务 | 条件 |
|---|---|---|
| `ACCOUNT_LOCKOUT_ENABLED` | iam, member | 可选覆盖 |
| `AUDIT_BIND` | audit | 可选覆盖 |
| `AUDIT_DATABASE` | audit | 可选覆盖 |
| `AUDIT_DATABASE_PASSWORD` | audit | 仅 CENTRAL 必填，由 Setup 按服务分发 |
| `AUDIT_DATABASE_USER` | audit | 仅 CENTRAL 必填，由 Setup 按服务分发 |
| `AUDIT_ENDPOINT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `AUDIT_FILE_KEY` | audit, file | 仅 CENTRAL 必填，由 Setup 按服务分发 |
| `AUDIT_IAM_KEY` | audit, iam | 仅 CENTRAL 必填，由 Setup 按服务分发 |
| `AUDIT_MODE` | audit, auth, bff, file, gateway, iam, member, security | 可选，默认 LOCAL。CENTRAL 全量交付包含 audit |
| `AUTH_LEDGER_ADAPTIVE_OUTBOX` | auth | 可选覆盖 |
| `AUTH_LEDGER_CLUSTER_OUTBOX` | auth | 可选覆盖 |
| `AUTH_LEDGER_ENCRYPTION_KEY_V1` | auth | 必填 |
| `AUTH_LEDGER_INDEX_KEY` | auth | 必填 |
| `AUTH_MUTATION_HMAC_KEY` | auth, iam | 必填 |
| `BFF_AUTHORITY_HMAC_KEY` | auth, bff | 必填 |
| `BFF_FINGERPRINT_ENABLED` | bff | 可选覆盖 |
| `BFF_FINGERPRINT_MODE` | bff | 可选覆盖 |
| `BFF_SECURITY_SPOOL_DIRECTORY` | bff | 可选覆盖 |
| `BFF_SESSION_TTL` | auth, bff | 可选覆盖 |
| `CREDENTIAL_MODE` | bff, file, iam, member, security | 可选覆盖 |
| `CRYPTO_HYBRID_PRIVATE_KEY_H2` | bff, iam, member | 必填 |
| `DB_FILTERS` | auth, file, iam, member, security | 可选覆盖 |
| `DB_KEEP_ALIVE` | auth, file, iam, member, security | 可选覆盖 |
| `DB_LOG_ABANDONED` | auth, file, iam, member, security | 可选覆盖 |
| `DB_POOL_INITIAL_SIZE` | auth, file, iam, member, security | 可选覆盖 |
| `DB_POOL_MAX_ACTIVE` | auth, file, iam, member, security | 可选覆盖 |
| `DB_POOL_MAX_WAIT` | auth, file, iam, member, security | 可选覆盖 |
| `DB_POOL_MIN_IDLE` | auth, file, iam, member, security | 可选覆盖 |
| `DB_QUERY_TIMEOUT` | auth, file, iam, member, security | 可选覆盖 |
| `DB_REMOVE_ABANDONED` | auth, file, iam, member, security | 可选覆盖 |
| `DB_REMOVE_ABANDONED_TIMEOUT` | auth, file, iam, member, security | 可选覆盖 |
| `DB_SLOW_SQL_MILLIS` | auth, file, iam, member, security | 可选覆盖 |
| `DB_STAT_MERGE_SQL` | auth, file, iam, member, security | 可选覆盖 |
| `DB_TX_QUERY_TIMEOUT` | auth, file, iam, member, security | 可选覆盖 |
| `DB_WALL_ALTER_TABLE` | auth, file, iam, member, security | 可选覆盖 |
| `DB_WALL_CREATE_TABLE` | auth, file, iam, member, security | 可选覆盖 |
| `DB_WALL_DROP_TABLE` | auth, file, iam, member, security | 可选覆盖 |
| `DB_WALL_TRUNCATE` | auth, file, iam, member, security | 可选覆盖 |
| `DRUID_ALLOW` | auth, file, iam, member, security | 可选覆盖 |
| `DRUID_DENY` | auth, file, iam, member, security | 可选覆盖 |
| `DRUID_PASSWORD` | auth, file, iam, member, security | 启用控制台时必填 |
| `DRUID_STAT_VIEW_ENABLED` | auth, file, iam, member, security | 可选覆盖 |
| `DRUID_USERNAME` | auth, file, iam, member, security | 启用控制台时必填 |
| `DRUID_WEB_STAT_ENABLED` | auth, file, iam, member, security | 可选覆盖 |
| `FC1_APP_CLIENTS` | file | 可选覆盖 |
| `FC1_AUTH_ORIGIN` | file, iam, member | 可选覆盖 |
| `FC1_AUTOMATIC_CLEANUP` | file | 可选覆盖 |
| `FC1_BUCKET` | file | 可选覆盖 |
| `FC1_BUSINESS_ENABLED` | file, iam, member | 可选覆盖 |
| `FC1_CONTROL_PORT` | auth, file, iam, member | 可选覆盖 |
| `FC1_DATA_PORT` | file | 可选覆盖 |
| `FC1_DRIVER` | file | 可选覆盖 |
| `FC1_EDGE_SECRET` | file | 可选覆盖 |
| `FC1_ENABLED` | auth, file | 可选覆盖 |
| `FC1_FILE_ORIGIN` | iam, member | 可选覆盖 |
| `FC1_IAM_ARTIFACT_KEY` | file, iam | 可选覆盖 |
| `FC1_IAM_EVENT_KEY` | file, iam | 可选覆盖 |
| `FC1_IAM_INTENT_KEY` | iam | 可选覆盖 |
| `FC1_IAM_ORIGIN` | file, member | 可选覆盖 |
| `FC1_IAM_PEER_SHA256` | auth | 可选覆盖 |
| `FC1_IAM_REQUEST_KEY` | file, iam | 可选覆盖 |
| `FC1_IAM_RESOLVE_KEY` | file, iam | 可选覆盖 |
| `FC1_ISOLATION_ENABLED` | auth, file, iam, member | 可选覆盖 |
| `FC1_KEY_STORE` | auth, file, iam, member | 可选覆盖 |
| `FC1_MANAGEMENT_ENABLED` | file, iam | 可选覆盖 |
| `FC1_MEMBER_EVENT_KEY` | file, member | 可选覆盖 |
| `FC1_MEMBER_INTENT_KEY` | member | 可选覆盖 |
| `FC1_MEMBER_ORIGIN` | file | 可选覆盖 |
| `FC1_MEMBER_PEER_SHA256` | auth, iam | 可选覆盖 |
| `FC1_MEMBER_REQUEST_KEY` | file, member | 可选覆盖 |
| `FC1_MIGRATION_ENABLED` | file | 可选覆盖 |
| `FC1_MULTIPART_ENABLED` | file | 可选覆盖 |
| `FC1_PEER_SHA256` | auth, file, iam, member | 可选覆盖 |
| `FC1_REGION` | file | 可选覆盖 |
| `FC1_SHARING_ENABLED` | file, iam | 可选覆盖 |
| `FC1_SPACES_ENABLED` | file | 可选覆盖 |
| `FC1_SPACE_LIMIT_BYTES` | file | 可选覆盖 |
| `FC1_STORE_PASSWORD` | auth, file, iam, member | 可选覆盖 |
| `FC1_TRUST_STORE` | auth, file, iam, member | 可选覆盖 |
| `FEIGN_CONNECT_TIMEOUT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `FEIGN_LOGGER_LEVEL` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `FEIGN_READ_TIMEOUT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `FEIGN_SENTINEL_ENABLED` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `FILE_AUTHORITY_HMAC_KEY` | auth, file | 必填 |
| `FILE_ENTRY_AUTHORITY_HMAC_KEY` | auth, file | 可选覆盖 |
| `GATEWAY_AUTHORITY_HMAC_KEY` | auth, gateway | 必填 |
| `HEALTH_DISK_THRESHOLD` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `HEALTH_SHOW_DETAILS` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `IAM_AUTHORITY_HMAC_KEY` | auth, iam | 必填 |
| `IAM_DATABASE` | iam | 必填 |
| `IAM_MUTATION_HMAC_KEY` | auth, iam | 必填 |
| `INGOT_CLIENT_CACHE_TTL` | auth | 可选覆盖 |
| `INGOT_IAM_GROUP_FILTER_CONCURRENCY` | iam | 可选覆盖 |
| `INGOT_IAM_GROUP_SEARCH_CONCURRENCY` | iam | 可选覆盖 |
| `INGOT_LEDGER_PROJECTION_WRITES_ENABLED` | auth | 可选覆盖 |
| `INGOT_PASSWORD_STORAGE` | auth, iam | 可选覆盖 |
| `INGOT_SECURITY_LEDGER_STORAGE_MODE` | auth, iam | 可选实例覆盖，默认读对应 Group 的显式拓扑 |
| `INITIAL_PASSWORD_FIXED_VALUE` | bff, file, iam, member, security | FIXED 时必填 |
| `LOG_FILE_MAX_HISTORY` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_FILE_MAX_SIZE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_FILE_TOTAL_SIZE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_LEVEL_ALIBABA_CLOUD` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_LEVEL_APP` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_LEVEL_CLOUD` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_LEVEL_NACOS` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_LEVEL_ROOT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_LEVEL_SECURITY` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_LEVEL_WEB` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `LOG_PATH` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `MANAGEMENT_ENDPOINTS` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `MANAGEMENT_PORT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `MAX_FILE_SIZE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `MAX_REQUEST_SIZE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `MEMBER_AUTHORITY_HMAC_KEY` | auth, member | 必填 |
| `MINIO_ACCESS_KEY` | file | 必填 |
| `MINIO_SECRET_KEY` | file | 必填 |
| `MINIO_URL` | file | prod/test 必填 |
| `MYBATIS_PLUS_ID_TYPE` | auth, file, iam, member, security | 可选覆盖 |
| `MYBATIS_SHOW_SQL` | auth, iam, member, security | 可选覆盖 |
| `MYSQL_CONNECT_TIMEOUT` | auth, file, iam, member, security | 可选覆盖 |
| `MYSQL_DATABASE` | auth, file, member, security | 可选覆盖 |
| `MYSQL_HOST` | audit, auth, file, iam, member, security | 可选覆盖 |
| `MYSQL_PASSWORD` | auth, file, iam, member, security | 必填 |
| `MYSQL_PORT` | audit, auth, file, iam, member, security | 可选覆盖 |
| `MYSQL_PREP_STMT_CACHE_SIZE` | auth, file, iam, member, security | 可选覆盖 |
| `MYSQL_PREP_STMT_SQL_LIMIT` | auth, file, iam, member, security | 可选覆盖 |
| `MYSQL_SERVER_PREP_STMTS` | auth, file, iam, member | 可选覆盖 |
| `MYSQL_SOCKET_TIMEOUT` | auth, file, iam, member, security | 可选覆盖 |
| `MYSQL_SSL` | audit, auth, file, iam, member, security | 可选覆盖 |
| `MYSQL_USERNAME` | auth, file, iam, member, security | 必填 |
| `NACOS_GROUP` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `NACOS_NAMESPACE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `NACOS_PASSWORD` | audit, auth, bff, file, gateway, iam, member, security | 必填 |
| `NACOS_SERVER_ADDR` | audit, auth, bff, file, gateway, iam, member, security | DEV 可沿用本机默认，TEST/PROD 准备工具要求显式填写 |
| `NACOS_USERNAME` | audit, auth, bff, file, gateway, iam, member, security | 必填 |
| `REDIS_DATABASE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_HOST` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_PASSWORD` | audit, auth, bff, file, gateway, iam, member, security | 必填 |
| `REDIS_POOL_MAX_ACTIVE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_POOL_MAX_IDLE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_POOL_MAX_WAIT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_POOL_MIN_IDLE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_PORT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_SSL_ENABLED` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `REDIS_TIMEOUT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `SECURITY_AUTHORITY_HMAC_KEY` | auth, security | 必填 |
| `SECURITY_EVENT_SPOOL_DIRECTORY` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `SENTINEL_LOG_DIR` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `SERVER_PORT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `SERVICE_AUTH_HOST` | auth | 可选覆盖 |
| `SHUTDOWN_TIMEOUT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `TOMCAT_ACCEPT_COUNT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `TOMCAT_CONNECTION_TIMEOUT` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `TOMCAT_MAX_CONNECTIONS` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `TOMCAT_MAX_POST_SIZE` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `TOMCAT_THREADS_MAX` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |
| `TOMCAT_THREADS_MIN` | audit, auth, bff, file, gateway, iam, member, security | 可选覆盖 |

版本化变量按所选快照的全部现役及历史映射准备。控制台与固定初始密码凭据只分发给启用该功能的进程。
<!-- VARIABLE_CATALOG_END -->

Druid 保留 `stat,wall`。默认 `DB_STAT_MERGE_SQL=false`，按原始 SQL 模板统计，预编译参数仍须使用占位符。动态 SQL 的统计条目可能增加，禁止拼入敏感字面量，统计控制台仍默认关闭。诊断需要归并时可以将该变量设为 true 并重启对应实例，对照线程采样和延迟。请勿通过移除 wall 或关闭在线核验降低开销。

文件池可单独配置 `MYSQL_SERVER_PREP_STMTS=true`，只复用预编译语句，默认关闭。鉴权结果和授权行不参与缓存。先按各实例 `DB_POOL_MAX_ACTIVE × MYSQL_PREP_STMT_CACHE_SIZE` 之和核算总上限，为其他连接、执行中语句与滚动升级保留余量，再核实服务器 `max_prepared_stmt_count`、`Prepared_stmt_count` 及执行/预编译次数。P3 隔离站点采用每实例 12 个连接、每连接 96 条语句、`MYSQL_PREP_STMT_SQL_LIMIT=8192`。这组参数仅适用于该次测试，连接数、模板长度和内存上限需按目标并发复核。回退时取消文件池覆盖并滚动重建连接。
