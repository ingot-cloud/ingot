# DEV、TEST、PROD 使用与环境变量契约

> 2026-12-03 [统一环境入口](./SERVICE-ENV.md)已进入验证。下文保留原 IDE 和部署路径的历史说明。实际操作请按[首次使用手册](../../../../services-env/README.md)和[Nacos 配置地图](../../../../nacos/README.md)。

本文件是规格中的目标使用说明，不是启动文件。原配置归属和变量接线已按T01–T10实施；本轮追加的显式单机/GR已接线，需使用匹配的新应用/维护包，单凭配置字段不能替代账本迁移和初始化。后续由 `nacos/README.md` 承接新增使用说明，其他文档链接到该入口。本轮已获接线与验证授权，不执行数据库迁移/初始化。

## 1. 三种配置来源

| 来源 | 配置内容 | 使用规则 |
|---|---|---|
| Nacos 对应 Group | 非秘密地址、库连接模板、issuer、origin、角色/ID、规则、开关和调优默认 | 功能主要入口；测试/生产的真实地址由部署者填写并核对，不从 DEV 值推断 |
| Java 进程环境 | Nacos 接入、密码和密钥；必要的实例覆盖 | 由 IDE 或部署工具保存/注入；不同环境秘密独立，不填写进仓库 |
| Compose `.env` / Shell | 镜像版本、资源、公开端口、挂载等 Compose 插值；显式传递的 IAM_DATABASE | 不自动全部进入容器；具体传递由 environment/env_file 决定 |

部署说明需要同时标明 Profile / Group / Namespace / 镜像版本。当前镜像的 `JAVA_OPTS` 带 `-Dspring.profiles.active=...`，其优先级高于同名 OS 环境设置；使用匹配的 test/prod 镜像，不通过只改 Group 切换完整运行模式。

## 2. 通用接入变量

| 变量 | 消费服务 | 要求 |
|---|---|---|
| `NACOS_SERVER_ADDR` | 六服务 | 本环境地址，必须在 Nacos 拉取前提供 |
| `NACOS_NAMESPACE` | 六服务 | 明确使用目标 namespace ID，当前约定 ingot；不是只看控制台显示名 |
| `NACOS_GROUP` | 六服务 | 分别为 DEV_GROUP / TEST_GROUP / PROD_GROUP，配置与服务发现须对应 |
| `NACOS_USERNAME` / `NACOS_PASSWORD` | 六服务 | 本环境接入凭据，按授权读取/发现；不使用通用默认秘密 |
| `REDIS_PASSWORD` | 六服务 | 本环境 Redis 凭据；不再以仓库已知默认密码作为部署方案 |
| `MYSQL_USERNAME` / `MYSQL_PASSWORD` | Auth/IAM/Member/Security | 每个进程的实际数据库账号；建议按消费库授权，BFF/Gateway 不下发 |
| `IAM_DATABASE` | IAM；Compose 插值处亦须提供 | 显式核对的目标库，不设隐藏默认 |

`MYSQL_DATABASE` 保留为 Auth/Member/Security 各自的可选实例覆盖；常规目标在对应 service 中核对。MySQL/Redis 地址、端口及 TLS 设置在对应 Group 提供明确非秘密值，`MYSQL_HOST/PORT`、`REDIS_HOST/PORT` 等已有变量可作为有记录的部署覆盖，不是每次启动必填项。

其他共享平台凭据是否可使用 common.env，取决于是否每个服务都实际需要；服务专属或数据库凭据放相应服务文件。common.env 不存所有服务密钥全集。

实例覆盖另列，不与秘密必填项混在一起：

| 变量 | 条件与目标默认 |
|---|---|
| `SERVER_PORT` / `MANAGEMENT_PORT` | 同机多实例或部署明确改端口时提供；默认端口表见 DESIGN.md；探针随之核对 |
| `LOG_PATH` | 自定义日志目录时覆盖；DEV 默认 user.home 下，TEST/PROD 为挂载目录 |
| `SENTINEL_LOG_DIR` | 自定义 Sentinel 日志目录时覆盖，默认按环境给出可写值 |
| `SECURITY_EVENT_SPOOL_DIRECTORY` | 本 change 新增的可选公共事件 spool 父目录覆盖；同服务多实例各填独立路径/卷 |
| `BFF_SECURITY_SPOOL_DIRECTORY` | 保留既有 BFF 特例；显式设置时优先于公共 spool 路径，未设置时采用本环境说明的安全默认 |

目录默认与覆盖都必须保留原有效 spool 状态。新增公共目录变量不要求所有 IDE/容器都填写；单实例使用环境默认，多实例按部署拓扑覆盖。

## 3. 会话权威与双向安全变更密钥

### 3.1 调用者登记

| 调用服务 | Nacos client-id | Auth callers 条目 | 角色 | 环境变量 | 谁持有同一份秘密 |
|---|---|---|---|---|---|
| BFF | bff | bff | BFF | `BFF_AUTHORITY_HMAC_KEY` | BFF、Auth |
| Gateway | gateway | gateway | GATEWAY | `GATEWAY_AUTHORITY_HMAC_KEY` | Gateway、Auth |
| IAM | iam | iam | RESOURCE | `IAM_AUTHORITY_HMAC_KEY` | IAM、Auth |
| Member | member | member | RESOURCE | `MEMBER_AUTHORITY_HMAC_KEY` | Member、Auth |
| Security | security | security | RESOURCE | `SECURITY_AUTHORITY_HMAC_KEY` | Security、Auth |

ID 固定写在服务 Nacos 文件中，值与 callers 的 map key 完全一致。秘密是 Base64，解码后至少 32 字节。Auth 用它验证 HMAC 请求签名，OAuth `oauth2_registered_client` 不参与该服务认证。同名变量由两个独立进程分别解析，部署工具必须下发同一份值，不会自动同步。

### 3.2 mutation-peer

| 通道 | 发起方 client-id | 秘密变量 | 校验端登记 |
|---|---|---|---|
| IAM → Auth | iam-mutation | `IAM_MUTATION_HMAC_KEY` | Auth mutation-peer.callers.iam-mutation |
| Auth → IAM | auth-mutation | `AUTH_MUTATION_HMAC_KEY` | IAM mutation-peer.callers.auth-mutation |

两变量只下发 Auth/IAM。Auth 的 mutation-peer.base-url 在 Auth 服务 Nacos 配置中填写实际 IAM 根入口；IAM 的该地址引用公共 `ingot.security.session-authority.base-url`，不重复维护 Auth 地址。服务认证不替代实际用户凭据。

### 3.3 Auth 账本

| 设置/变量 | 归属 | 要求 |
|---|---|---|
| `ingot.security.ledger.incarnation` | Auth Nacos | 持久部署标识，与控制记录匹配；迁移保留原值，不按启动随机生成 |
| `ingot.security.ledger.current-key-id` | Auth Nacos | 当前模板 v1；与完整 encryption-keys map 一致 |
| `AUTH_LEDGER_ENCRYPTION_KEY_V1` | Auth 进程环境 | Base64 32 字节 AEAD 密钥；所有 Auth 节点同一版本同一值 |
| `AUTH_LEDGER_INDEX_KEY` | Auth 进程环境 | 独立 Base64 32 字节索引 HMAC 密钥；不与 AEAD/服务认证复用 |

若目标已有其他账本版本，必须保留完整旧新映射及对应版本化环境变量，不能只保留 v1。历史密钥和灾备要求沿用[账本运行手册](../../../../databases/auth/README.md)。

### 3.4 单机/GR：所有环境显式选择

主要入口为本Group `in-database.yml` 的 `ingot.security.ledger.storage-mode`，必须明确为 `standalone` 或 `group-replication`；dev/test/prod全部允许两种值。Auth/IAM消费同一语义；数据库拓扑不同才在各自service覆盖。相同数据源的全部节点与离线工具必须一致，不能因GR不可用自动转单机。

普通IDE/容器无需新增必填拓扑环境变量；在Nacos填写非秘密模式。CLI单独提供 `LEDGER_STORAGE_MODE`。应用/CLI缺失、空值和未知值均拒绝；模式启动绑定、修改后受控重建。详细检查矩阵见 [LEDGER-STORAGE.md](./LEDGER-STORAGE.md) §2，单机仍要求持久账本、落盘、UTC/时钟、控制状态与实例/密钥，只有GR专属语句不执行。

新模式已由应用与维护工具消费。本机MySQL8.0.44的Auth/IAM守卫只读验证已通过，完整账本事务/登录仍未验证；先补表也不替代控制记录和密钥条件。十表迁移和initialize/promote均不是普通启动时自动动作。

## 4. Crypto 与其他功能秘密

| 变量 | 消费范围 | 必填条件/格式 |
|---|---|---|
| `CRYPTO_HYBRID_PRIVATE_KEY_K202607` | BFF/IAM/Member 的对应 kid 消费者 | 模板保留 k-2026-07 时必填；PKCS8 Base64，匹配该 kid 的 X509 公钥 |
| `CRYPTO_HYBRID_PRIVATE_KEY_K202608` | 同上 | 模板保留 k-2026-08 时必填；当前 active kid；格式同上 |
| `CRYPTO_AES_KEY` / `CRYPTO_AES_GCM_KEY` | 真正使用传统 AES/AES_GCM 模式的服务 | 按现有算法要求的原始密钥格式，不套用 HMAC Base64 规则；仅 HYBRID 时不列为必填，不保留可用默认秘密 |
| `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` | IAM/Member | 使用当前 MinIO provider 时必填；地址和 bucket 在服务配置中核对 |
| `DRUID_USERNAME` / `DRUID_PASSWORD` | 开启 Druid 控制台的数据库服务 | TEST/PROD 默认关闭控制台；启用时专门配置凭据/访问范围，不能用已知默认密码 |

上面两项 Crypto 私钥变量已在原T06接线；实际值仍须由运行环境提供。新 kid 采用稳定、可辨识的独立变量名并记录映射；不使用“CURRENT”别名让旧 kid 静默切换私钥。目标实际保留的每个 kid 都必须在清单中展开，不复用环境间私钥；现有环境只搬移配置载体，不自动生成替换值。

仓库当前相同的公开密钥不证明目标环境也应共用私钥。首次部署由部署者准备独立且匹配的公私钥；已有环境保留实际在用的每组匹配值。若核对发现既有跨环境共享秘密，需要另行确认轮换/切换方案，不能在本次搬配置时静默换值或以模板私钥补齐。

目前没有应用层传统 AES 调用的静态证据；实施时核对实际消费者后，将传统秘密设置保持为条件配置。Security 不因曾导入 Crypto 而被强制注入私钥；RUSTFS_* 不再作为当前 MinIO 运行部署的必填项。不得因这里列了凭据而安装新 provider。

## 5. DEV：IDE 保存一次，按服务启动

1. 准备 Nacos DEV_GROUP 的 13 份匹配配置、Redis、对应数据库；目标是在database显式选standalone或group-replication，本机单库选standalone，不附加隔离测试profile。核对既有Auth九表、IAM结果表、控制实例与密钥；数据库未同步先按LEDGER-STORAGE.md §4由用户执行增量迁移。单机模式已接线，数据库迁移/初始化仍不在本轮执行；不自动执行DDL/initialize/promote。
2. 为六个 Spring Boot 入口各保存一个 IDE 运行配置，Active profiles 选 dev；不要再加冲突的 JVM profile 参数。
3. 在 IDE 的 Environment variables 中填写 §2 的接入项，再按下面清单加服务专属变量。使用 IDE 模板复用非秘密接入值；秘密只保存在本地，不提交含秘密的共享运行配置。
4. 数据库服务加 MYSQL_USERNAME/MYSQL_PASSWORD；IAM 加 IAM_DATABASE。根据 §4 给 BFF/IAM/Member 提供实际保留的 HYBRID 私钥，IAM/Member 加 OSS 凭据。
5. DEV 默认日志 `${user.home}/.ingot/logs`、Sentinel `${user.home}/.ingot/sentinel`、事件父目录 `${user.home}/.ingot/security-recording/spool`；BFF 的目录特例也使用本机可写默认。运行时 spool 追加 application.name；同服务多实例需覆盖为不同父目录。
6. 按中间件 → Auth/IAM readiness → 其余服务 → Gateway/浏览器入口的依赖情况检查。Auth/IAM 之间有 RPC，进程启动成功与两端完全就绪分开判断，最终必须核对两个 readiness 分量及实际登录链。

IDE 示例只演示名字；尖括号内容须替换，不是可用秘密：

```dotenv
NACOS_SERVER_ADDR=<DEV_NACOS_ADDRESS>
NACOS_NAMESPACE=ingot
NACOS_GROUP=DEV_GROUP
NACOS_USERNAME=<DEV_NACOS_USER>
NACOS_PASSWORD=<DEV_NACOS_PASSWORD>
REDIS_PASSWORD=<DEV_REDIS_PASSWORD>
```

| 服务入口 | 在通用接入项之外注入 |
|---|---|
| InAuthApplication | MYSQL 凭据；五个 AUTHORITY_HMAC_KEY；两把 MUTATION_HMAC_KEY；AUTH_LEDGER_ENCRYPTION_KEY_V1、AUTH_LEDGER_INDEX_KEY，及目标历史账本版本 |
| InBffApplication | BFF_AUTHORITY_HMAC_KEY；保留 kid 的 HYBRID 私钥；实际使用的传统秘密 |
| InGatewayApplication | GATEWAY_AUTHORITY_HMAC_KEY |
| InIamApplication | MYSQL 凭据、IAM_DATABASE；IAM_AUTHORITY_HMAC_KEY、两把 MUTATION_HMAC_KEY；HYBRID 私钥；MinIO 凭据 |
| InMemberApplication | MYSQL 凭据；MEMBER_AUTHORITY_HMAC_KEY；HYBRID 私钥；MinIO 凭据 |
| InSecurityApplication | MYSQL 凭据；SECURITY_AUTHORITY_HMAC_KEY |

IDE 不会因仓库存在 services-env 文件就自动加载它们。若使用 IDE 自身支持的本地环境文件功能，显式选定文件；最终说明仍提供可直接填写 Environment variables 的步骤，不依赖额外插件。

`ledger-isolated-test` 仅属于隔离验收，并须显式设置配套测试开关。正常 DEV/TEST/PROD 的使用说明不得通过默认附加该 profile 解决账本启动失败。

## 6. TEST：部署工具注入

1. 使用 test profile 镜像；namespace/group 与 TEST_GROUP 匹配。发布本环境 13 份配置，填写本环境内部地址、数据库目标、平台/租户 origin、OAuth redirect URI、issuer 与公钥；不沿用生产域名作为未经确认的测试值。
   - database显式选择standalone或group-replication，两种均支持；镜像profile不限制拓扑。按实际选择检查就绪，单机功能验证与GR故障/切主验收分开记录；实际目标服务启动与登录证据须待独立数据库前置满足。
2. common.env 仅包含六服务确需的公共接入项；auth/bff/gateway/iam/member/security.env 按 §2–§4 分发专属变量。common 在前、专属在后加载。
3. Compose `.env` 填镜像版本、资源、挂载/端口及显式传递的 IAM_DATABASE。按六服务清单核验容器环境中存在所需名字，检查输出只显示名字和是否存在，不输出秘密。
4. 实际 `*.env` 不跟踪；仓库为六个服务和 common 提供 `.env.example`，必填值仅用说明占位，调优覆盖默认注释。运行前检查空值/未替换示例占位。
5. TEST 保持 require-https=true；开启诊断也不启用凭据请求日志。核对实际 readiness、登录/注销、资源鉴权、密钥不匹配拒绝以及依赖不可用 503。
6. 容器秘密或 env_file 改动后重建服务容器/更新任务；普通 docker restart 不重新载入 env_file。

非秘密可选覆盖按功能分组列在最终使用手册：MySQL/Redis 连接、DB_POOL_*、Tomcat、日志、HTTP 超时、目录。只有确有部署差异才启用，不把整个参数表写入 common.env。

## 7. PROD：同一变量集合，独立值与发布门禁

采用 §6 同一接线方式，使用 prod profile、PROD_GROUP、生产 namespace/服务发现、独立账号和秘密。关闭 Swagger、SQL 日志、Druid 控制台默认；明确 Actuator 访问范围、内部 TLS 或等效加密、CA 信任、持久目录权限和同服务多实例目录隔离。BFF HTTPS 保持开启。

拓扑目标与DEV/TEST相同：PROD也允许显式standalone或group-replication，不以profile强制GR。选择单机只声明同实例持久事务和业务能力，选择GR则另验证集群一致性/故障隔离；两者都不自动初始化或在故障时切换模式。已实现接线不授权直接修改线上模式，仍须匹配数据源与版本并经过发布验收。

生产不增加一套同义变量名；新增版本密钥按版本登记。Nacos 接入、数据库/Redis、HMAC、AEAD/索引、HYBRID、OSS、条件 Druid 秘密均按上述消费者下发，不能沿用开发默认秘密或把所有秘密写入 common.env。使用受控部署平台/文件权限提供环境，不在日志、命令参数或工单中展开真实值。

配置变更不代表可以发布：现有账本性能专项与目标环境发布验收门禁仍分别有效。此 Spec 不执行真实发布、TLS 演练、密钥轮换或秘密搬移。

## 8. 维护命令使用独立环境

仅在按账本运行手册执行初始化/启用/灾备命令时，维护进程使用 `LEDGER_JDBC_URL`、`LEDGER_JDBC_USER`、`LEDGER_JDBC_PASSWORD`、`LEDGER_ENCRYPTION_KEYS`（版本映射 JSON）、`LEDGER_CURRENT_KEY_ID`、`LEDGER_INDEX_KEY`、`LEDGER_INCARNATION`；恢复另按手册提供 `LEDGER_RESTORED_INCARNATION`。

追加目标是显式 `LEDGER_STORAGE_MODE=standalone` 或 `group-replication`，与所维护Auth数据源一致；缺失/未知值拒绝，不默认降级。CLI已在连接前校验该变量，使用包含此接线的匹配包。DDL、PREPARE初始化、REQUIRED提升和可选allow-switch是不同步骤，三份既有增量脚本见LEDGER-STORAGE.md §4，不从Nacos推送或普通启动隐式触发。

它们不进入六个普通应用启动模板，不在本 change 执行相关命令。HMAC 索引密钥/实例变更以及灾备均遵循原维护边界，不能用本次配置迁移重置账本。

## 9. 旧变量迁移表

| 旧项 | 目标处理 |
|---|---|
| SESSION_AUTHORITY_CLIENT_ID | 删除模板引用；服务 Nacos 固定 bff/gateway/iam/member/security |
| SESSION_AUTHORITY_CLIENT_SECRET | 替换为各服务专属 AUTHORITY_HMAC_KEY，与 Auth 登记共用该服务的一份值 |
| SESSION_AUTHORITY_BASE_URL | 常规地址移至 common Nacos；如确需部署覆盖，使用标准属性覆盖并记录来源，不保留两个并行主入口 |
| IAM_MUTATION_BASE_URL | 现有值迁至 Auth Nacos 的 mutation-peer.base-url；IAM 侧引用公共 Auth 地址 |
| AUTH_LEDGER_INCARNATION / AUTH_LEDGER_CURRENT_KEY_ID | 原值迁至 Auth Nacos 明确字段；不重新生成；encryption-keys 与历史版本保留 |
| AUTH_JWK_MASTER_KEY | 从当前应用必填说明/示例移除；不能替代账本 AEAD/索引密钥；不删除历史运维记录 |
| JASYPT_PASSWORD | 本运行链未接入 Jasypt，不作为本方案必填；移除无效配置/示例，不新增解密组件 |
| RUSTFS_* | 当前部署不需要；移除未消费段/示例，不切换实际 OSS provider |
| FEIGN_MAX_CONNECTIONS / FEIGN_MAX_CONNECTIONS_PER_ROUTE | 不再作为默认 JDK transport 的有效调优宣传；按 INVALID-CONFIGS.md 处置 |
| MYBATIS_PLUS_PERFORMANCE | 无实际消费时移除示例；不凭变量名启用新的拦截器 |

保留的 BFF_SESSION_TTL、BFF 指纹、DOWNLOAD_BUCKET 等已有可选覆盖须在最终变量目录中列出默认、消费者、是否需要跨服务一致；迁移不改变现有值。实现需生成完整变量目录，不能只交付本页的启动必需子集。
