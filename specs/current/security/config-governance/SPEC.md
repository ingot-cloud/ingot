# 安全配置落点 SPEC

> DEV、TEST、PROD 使用同一组配置名称和导入关系。配置模板与现场生效值分别核对。

## 1. 分层与环境入口

| 层 | 配置归属 |
|---|---|
| L0 密钥 | Nacos 记录版本、公钥及环境变量引用。密码、HMAC 密钥、账本密钥与 h2 传输私钥只下发到各自的消费进程 |
| L1 共享策略与运行默认值 | 多进程共用的规则、阈值、连接参数及事件投递默认值 |
| L2 服务执行配置 | 各服务的开关、策略来源、路径、身份与数据源 |
| L3 事件配置 | 各服务的目标、来源、类别、保留及优先级覆盖 |

`mode=local` 使用本地规则，`remote` 以安全中心为策略源并保留本地地板。Auth 的用户提示独立存放，文案不参与安全决策。

[环境准备](../../../../services-env/README.md)以各环境的私有 `env.gradle` 为入口。NEW 用于独立实例，IMPORT 接入已有实例并保留配套材料，首次成功后模式固定。DEV 在 `services-env/`，TEST、PROD 在外部环境根的 `test/`、`prod/`。Check 只验证本地输入和生成结果。部署时核对远端 namespace、配置和发现 Group、运行时材料及服务就绪情况。

## 2. Data ID 与消费者

仓库 [Nacos 模板](../../../../nacos/README.md)在 `DEV_GROUP`、`TEST_GROUP`、`PROD_GROUP` 中各有以下 14 个 Data ID。

| Data ID | 内容 | 导入服务 |
|---|---|---|
| `in-common.yml` | Redis、HTTP、日志、Swagger、健康、会话权威连接、事件投递与 MySQL 写入默认值 | 全部七服务 |
| `in-database.yml` | Druid、数据库凭据引用、MyBatis-Plus、账本拓扑 | Auth、IAM、Member、Security、File。拓扑由 Auth、IAM 使用 |
| `in-bff-apps.yml` | 两个 origin、HTTPS、OAuth 客户端、scope 和回调 | Auth、BFF、Gateway、File |
| `in-security-crypto.yml` | h2 签名清单、信任根、密钥版本与私钥引用 | BFF、IAM、Member |
| `in-security-policy.yml` | replay、credential、account.signal、租户校验豁免角色 | IAM、Member、Security、BFF、File |
| `in-security-gateway.yml` | 限流、黑名单、违规升级、挑战规则 | Gateway、File |
| `in-security-messages.yml` | 面向用户的安全提示 | Auth |
| `in-service-auth.yml` | 数据源、账本、权威调用方、双向安全变更、issuer、JWK、登录与会话策略 | Auth |
| `in-service-bff.yml` | 服务身份、登录事务与会话预算、指纹、账号保护 | BFF |
| `in-service-gateway.yml` | 路由、服务身份、策略开关与来源、账号保护、蜜罐观察 | Gateway |
| `in-service-iam.yml` | 数据源、服务身份、双向安全变更、账号保护、File 业务来源、菜单开关与下载中心 | IAM |
| `in-service-member.yml` | 数据源、服务身份、账号保护与 File 业务来源 | Member |
| `in-service-security.yml` | 数据源、服务身份、事件接收与本地存储 | Security |
| `in-service-file.yml` | 独立库、私有存储、内部通道与[治理开关](../../framework/file-center/SPEC.md) | File |

三组模板默认启用 File 基础读写、业务来源和管理。仅 File 接收 MinIO 凭据。共享模板与环境私有材料分开管理。DEV 使用[本机文件入口](../../../../services-env/README.md#dev-文件入口)，TEST 和 PROD 使用独立站点材料与受信代理，分别执行配置发布和验收。

<a id="六服务导入顺序"></a>
### 七服务导入顺序

以下为各 profile 的 `spring.config.import` 顺序，省略 `in-` 和 `.yml`。

| 服务 | 从先到后 |
|---|---|
| Auth | common → bff-apps → database → service-auth → security-messages |
| BFF | common → bff-apps → security-crypto → security-policy → service-bff |
| Gateway | common → bff-apps → security-gateway → service-gateway |
| IAM | common → database → security-crypto → security-policy → service-iam |
| Member | common → database → security-crypto → security-policy → service-member |
| Security | common → database → security-policy → service-security |
| File | common → bff-apps → security-gateway → database → security-policy → service-file |

服务配置逐字段覆盖公共默认值，列表按整项替换。`optional:nacos:` 不免除必填属性校验。Auth 末尾导入 `in-security-messages.yml`，每次过期失败按当前 Environment 绑定，缺失、空白或删除时回退内置文案。见[凭证安全提示](../credential-security/SPEC.md#9-密码过期阻断登录提示)。

### 服务身份与生效方式

- `ingot.security.session-authority` 的地址、连接和读取超时在 common。各调用方在自身服务文件配置 `client-id` 和 `client-secret`。Auth 的 `callers` 登记 `bff → BFF`、`gateway → GATEWAY`、`iam/member/security/file → RESOURCE` 和 `file-entry → FILE_ENTRY`。文件入口仅复核已交付会话，不能用普通 File 身份替代。七个调用方各用独立的 HMAC 密钥，与 OAuth 客户端注册分离。Auth 与 IAM 的 `mutation-peer` 两个方向各用独立密钥。
- Nacos 接入参数在拉取配置前提供。五个数据库服务分别解析目标库，IAM 检查 `IAM_DATABASE`。BFF、Gateway 无需 MySQL 凭据。账本模式与维护工具约束见[会话账本](../session-ledger/SPEC.md)。
- Compose 先加载 `common.env`，再加载对应服务的运行文件。`INGOT_SERVICE_ENV_DIR` 可显式指定运行目录，省略时沿用编排旁旧目录。检查最终进程值与 Compose 插值，变更环境后重启 Java 进程或重建容器。仅重启容器不会重读 env_file。
- 拓扑、客户端和目录等启动期配置需受控重启或重建。动态文案和 [h2 清单刷新](../transport-crypto/SPEC.md)依各自契约生效。变更或回退时配套核对制品、配置快照、实例、历史有效密钥和持久目录。

### Auth 与 IAM 首次部署

`in-service-auth.yml` 与 `in-service-iam.yml` 分别声明凭证存储和回收开关。双方的 `ingot.security.password-storage` 仅支持 `TARGET`。Auth 只允许关闭新投影。三组首装均启用投递证明和双端终态确认。`ingot.security.retention.mode` 仍为 `legacy`，不缩短旧期限。密码模式和实例标识按启动时配置核验。存量切换不得套用首装配置，详见[账本](../session-ledger/SPEC.md)。

Auth 的 `ingot.security.client-cache-ttl` 默认 300 秒。客户端管理缓存不包含密钥。客户端认证和历史账本解码按相应用途查注册库，不依赖列表缓存。修改和换密成功提交后失效新旧标识及列表。客户端授权同意按独立数据处理。

## 3. 前缀地图

| 前缀 | 层 | dataId | 消费者 |
|---|---|---|---|
| `ingot.security.credential` | L1 | `in-security-policy.yml` | IAM、Member、Security |
| `ingot.security.login.messages` | 展示文案 | `in-security-messages.yml` | Auth（平台与租户共用） |
| `ingot.security.replay` | L1 | `in-security-policy.yml` | IAM、Member、BFF、Security |
| `ingot.security.account.signal` | L1 | `in-security-policy.yml` | IAM、Member 写；BFF（及 Auth 代码默认 TTL）读 |
| `ingot.security.event.delivery` / `mysql` | L1 | `in-common.yml` | 七服务导入，MySQL 参数仅本地 MySQL Store 消费 |
| `ingot.security.crypto.hybrid` | L0/L2 | `in-security-crypto.yml`，服务文件覆盖 `gateway-prefix` | BFF、IAM、Member |
| `ingot.security.account.lockout` + `mode` | L1+L2 | `in-service-iam.yml` / `in-service-member.yml` | 各用户体系一份（B/C 可不同） |
| `ingot.security.account.bff` | L2 | `in-service-bff.yml` | BFF |
| `ingot.security.account.gateway` | L2 | `in-service-gateway.yml` | Gateway |
| `ingot.security.honeypot` | L2 | `in-service-gateway.yml` | Gateway 启动时读取。`enabled=false`、`trusted-proxies=[]`，变更后逐实例重启，见[蜜罐观察](../access-protection/SPEC.md#41-网关蜜罐) |
| `ingot.security.access` | L2+地板 | `in-service-auth.yml` | Auth（登录失败四维，不是 Gateway） |
| `ingot.security.session` | L2 | `in-service-auth.yml` | Auth |
| `ingot.security.oauth2` / `jwk` | L2/L0 | `in-service-auth.yml` 或 `in-service-bff.yml` | Auth / BFF |
| `ingot.security.ratelimit` `enabled`/`mode` | L2 | `in-service-gateway.yml` | Gateway |
| `ingot.security.ratelimit.policy.groups/rules` | L1 | `in-security-gateway.yml` | Gateway |
| `ingot.security.blacklist` / `violation-escalation` | 同限流拆分 | 同上 | Gateway |
| `ingot.security.challenge` `enabled`/`mode` | L2 | `in-service-gateway.yml` | Gateway |
| `ingot.security.challenge.policy.groups/policies` | L1 | `in-security-gateway.yml` | Gateway |
| `ingot.security.policy.client` | L2 缓存调参 | `in-service-gateway.yml` | Gateway |
| `ingot.security.event` L3 | L3 | 各 `in-service-*.yml` | 对应进程 |

旧前缀 `ingot.security.account-lock-signal` / `account-lock-bff` / `account-lock-gateway` 已废弃，代码不再读取。

## 4. 已知限制

1. BFF import `in-security-policy.yml` 会在配置源中看到未执行的 `credential` 段；不要在 BFF 上改那一段。
2. Auth / BFF 经 `account-core` 传递依赖 `ingot-security-credential`；Auth 不 import policy yaml，避免把生产凭证策略绑到不执行该能力的进程。彻底拆掉该 `api` 依赖是后续可选 change。
3. Member `lockout.lockDurationMinutes` 现网仍可能为 30，与 account-protection SPEC 推荐的 15 分钟漂移，本能力不改数值。
4. `databases/archive/exports/ingot_nacos_config.sql` 是历史 dump，不以它为 Nacos 真源。

## 受管站点的密钥策略

策略公钥、作用域、运行时策略与独立检查点通过可信部署输入固定。签发私钥与审批身份不得由普通 Nacos 配置分发。见[密钥生命周期](../secrets-lifecycle/SPEC.md)。
