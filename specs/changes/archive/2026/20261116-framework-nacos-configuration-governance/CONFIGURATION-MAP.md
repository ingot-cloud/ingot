# 配置归属与注释契约

配置归属与六服务导入顺序见[当前基线](../../../../current/security/config-governance/SPEC.md)。下表已对齐 h2 和独立登录页下线后的仓库配置。实际 PROD 以[发布专项](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)的回读与业务结果为准。

## 1. 固定的 13 个 Data ID

以下集合在 DEV_GROUP、TEST_GROUP、PROD_GROUP 完全相同。说明文件和 `.env.example` 不属于 Nacos Data ID。

| Data ID | 唯一主要职责 | 目标内容与边界 |
|---|---|---|
| `in-common.yml` | 共享运行默认与连接 | Redis；Servlet 通用参数；Jackson/UTC；Sentinel 运行目录；OpenFeign 有效配置；Actuator；公共日志/Swagger 默认；session-authority 地址/超时；事件 delivery/mysql 通用默认。不放调用服务 ID、callers、真实秘密或服务业务策略 |
| `in-database.yml` | 数据库访问与持久化拓扑基础 | JDBC driver、Druid 连接池/监控/Wall、MyBatis-Plus、数据库用户名/密码引用；新增 ingot.security.ledger.storage-mode，由Auth/IAM消费。仅数据库消费者加载，不放某个业务库 URL、DDL或初始化命令 |
| `in-bff-apps.yml` | 浏览器应用与入口注册 | `ingot.bff.apps`、require-https、origin、OAuth client ID/scope/redirect URI；仅 BFF/Gateway 共享。不放会话权威 HMAC 身份或账本密钥 |
| `in-security-crypto.yml` | h2 传输加密清单 | `ingot.security.crypto.hybrid` 的 `active-kid`、`key-pairs.<kid>.{suite,public-key,private-key}`（私钥仅引用环境变量）、`trusted-roots`、`key-set`、replay-namespace、max-body-bytes。三个服务共用这一份。服务文件只覆盖 `gateway-prefix`：BFF 为空，IAM 为 `/iam`，Member 为 `/member`。不再有 response-wrap、public-key-endpoint-enabled、secretKeys。Auth/Gateway/Security 不加载 |
| `in-security-policy.yml` | 跨服务安全规则/地板 | replay、credential、account.signal、既有租户校验豁免角色。移出 event.delivery/mysql；不放事件目标、锁定执行开关或网关规则 |
| `in-security-gateway.yml` | Gateway 规则/地板 | ratelimit groups/rules、blacklist items、violation-escalation 阈值、challenge groups/policies；不放域级 enabled/mode |
| `in-security-messages.yml` | 用户可见安全文案 | `ingot.security.login.messages`；纯文本、允许缺省回退；当前消费者 Auth |
| `in-service-auth.yml` | Auth 自身执行与权威登记 | 服务 JDBC URL、退出与错误处理、oauth2/issuer、ledger、session-authority.callers、mutation-peer、jwk 有效项、access/session、安全事件身份/目标/保留、Auth readiness |
| `in-service-bff.yml` | BFF 自身执行 | session-authority 的 bff 身份；user-type、事务/会话预算、指纹、account.bff、事件来源/目标/保留、敏感 RPC 日志限制 |
| `in-service-gateway.yml` | 网关路由与执行面 | routes、验证码、gateway 身份、account.gateway、policy.client、各安全域 enabled/mode、事件来源/目标/保留；只配置当前存在的路由 |
| `in-service-iam.yml` | IAM 自身业务与执行 | JDBC URL/显式库名、iam 身份、mutation-peer、account mode/lockout、事件来源/目标/保留、实际 MinIO、下载中心、微信、readiness |
| `in-service-member.yml` | Member 自身业务与执行 | JDBC URL、member 身份、account mode/lockout、事件来源/目标/保留、实际 MinIO、微信 |
| `in-service-security.yml` | 安全中心自身执行 | JDBC URL、security 身份、事件 admission/本地 MySQL 存储/保留；不为了导入 Crypto 文件而新增 Crypto 依赖 |

`in-common.yml` 的 MySQL 事件写入默认仅由启用 local+mysql Store 的消费者使用；这不使 BFF/Gateway 获得数据库依赖。Tomcat/Servlet 配置明确标注不控制 Gateway 的 Reactor Netty。

## 2. 目标导入矩阵

| 服务 | common | database | bff-apps | crypto | policy | gateway-policy | messages | 自身 service |
|---|---|---|---|---|---|---|---|---|
| Auth | 是 | 是 | 否 | 否 | 否 | 否 | 是 | 是 |
| BFF | 是 | 否 | 是 | 是 | 是 | 否 | 否 | 是 |
| Gateway | 是 | 否 | 是 | 否 | 否 | 是 | 否 | 是 |
| IAM | 是 | 是 | 否 | 是 | 是 | 否 | 否 | 是 |
| Member | 是 | 是 | 否 | 是 | 是 | 否 | 否 | 是 |
| Security | 是 | 是 | 否 | 否 | 是 | 否 | 否 | 是 |

顺序：common → database（需要时）→ bff-apps（需要时）→ crypto（需要时）→ policy/gateway-policy（需要时）→ 自身 service。Auth 的 messages 延续在 service 后导入的约定。

保留当前 optional 导入方式，不在本次扩展为配置中心可用性策略变更；optional 不表示必需的秘密/账本/注册配置可缺省，启动说明必须列明这些前置条件。

BFF 因 replay/account.signal 需要 policy，仍可能看到其中未执行的 credential 段。保留这个有说明的文件级冗余，不为它新增微小 Data ID。classpath 可见与业务实际执行分开记录。

## 3. 功能查找地图

| 要做什么 | 主要入口 | 必须同时知道 |
|---|---|---|
| 改 Redis 连接或通用日志/Swagger | common | 秘密来自进程环境，服务文件只保留特例 |
| 改数据库连接目标 | 对应 service 的 datasource.url | 池/监控/MyBatis 在 database；IAM_DATABASE 必填；账号仅下发数据库服务 |
| 任意环境选择单机或GR | database 的 ingot.security.ledger.storage-mode | standalone/group-replication；Auth/IAM消费、service可作有记录的特例覆盖；与profile解耦，CLI另显式LEDGER_STORAGE_MODE，不因探测失败降级 |
| 改平台/租户域名、Origin、OAuth 回调 | bff-apps | BFF/Gateway 同份配置；OAuth 注册表回调必须精确一致；与 HMAC client-id 无关 |
| 改 Auth 内部访问地址/权威超时 | common 的 session-authority | 仅 HTTP/HTTPS 根入口；IAM mutation-peer 引用同一地址；不是 issuer |
| 新增/改服务身份 | 调用服务的 service + Auth callers | 两端 ID/秘密一致，角色由 Auth 分配；不向 OAuth 客户端表插入登记 |
| 改 IAM/Auth 安全变更通道 | 两端 service 的 mutation-peer | 双向密钥独立；Auth 的目标是 IAM，IAM 的目标是 Auth |
| 改账本实例/密钥版本 | Auth 的 ledger | 必须匹配持久控制记录；密钥历史、离线初始化、维护要求见运行手册 |
| 查账本表增长、保留及本机补表 | 本change的 LEDGER-STORAGE.md | 当前30/365天、100条为代码规则，不是Nacos参数；迁移/初始化不由配置推送执行，归档回收仅列后续待办 |
| 改请求/响应加密 | crypto | 清单签名、kid 与环境私钥匹配；公钥端点固定为 `GET /crypto/public-keys`。网关入口前缀只写在对应服务文件 |
| 改密码策略 | policy 的 credential | mode=remote 时远端策略源为主，本地为既有地板 |
| 改账号锁定 | IAM/Member 的 account | 两套用户体系允许不同值；BFF/Gateway 只有各自执行/排除路径 |
| 改网关限流/挑战 | gateway-policy | service-gateway 控制 enabled/mode；remote 规则需在远端配置 |
| 改安全提示 | messages | 动态文案不参与安全决策，缺失/空白保留内置默认 |
| 改安全事件投递容量/路径 | common 的 event.delivery/mysql | 服务文件决定 enabled/target/source/categories/retention；本次不改优先级和事件语义 |
| 改 OSS/下载/微信 | IAM/Member 的 service | 仅保留实际 provider；下载中心当前仅 IAM |

## 4. 覆盖规则

1. 服务文件对共享文件作字段级覆盖；禁止复制完整公共段再改一个值。列表替换必须明确说明，不能假设跨文件列表追加。
2. 三个 Group 共享结构，按环境设置非秘密地址/域名、日志/Swagger/SQL 开关和可写路径；不同环境可以有不同策略值，但必须是有意差异。
3. 启动命令参数、JVM system property、直接属性形式的环境覆盖及 Config Data 的实际优先级，按本项目加载链验证并在最终使用手册写实测结果；不编造一个适用于所有来源的简化排序。
4. `${变量:默认值}` 中的环境值会替代默认值；部署示例不主动填满调优变量。直接设置 `INGOT_...` 等属性覆盖也必须能在脱敏来源检查中定位。
5. Compose 多个 env_file 的后项覆盖前项。统一为 common 在前、服务专属在后；environment 的显式字段只保留必要项，不重复覆盖专属秘密。
6. `NACOS_*` 接入信息必须在拉取配置前可用。数据库/Redis 凭据引用搬至相应 Nacos 文件；BFF/Gateway 不再带无消费的 datasource 凭据段。

## 5. 生效方式

| 配置类别 | 文档承诺 |
|---|---|
| profile、Nacos 接入、环境秘密、端口、Bean 条件开关、HTTP 客户端/池、目录、账本storage-mode | 修改后重建或重启相应进程；容器 env_file 修改后不能只执行保留旧环境的 restart；模式不能通过热推送切换运行事务 |
| 用户安全文案 | 延续现有 Environment 重绑定机制；测试 Nacos 刷新后后续登录读取新值 |
| Crypto 配置源重载 | `H2KeySetRegistry` 监听 `in-security-crypto.yml` 的 Nacos 刷新。刷新失败保留上一份完整快照。私钥仍在进程环境，推送不能改 OS 环境 |
| 其他策略、缓存失效、路由与事件运行参数 | 逐项依据现有消费/重建机制验证；未有证据的项标注重启生效，不统一承诺热刷新 |

## 6. 注释格式

每份文件开头说明职责、消费者、相邻功能的配置入口、覆盖顺序和生效方式。每个功能块说明用途及模式；复杂字段说明单位、允许值、依赖、默认/缺失语义、跨服务一致性要求。简单自明字段不逐行复述名字。

示意（后续写入实际 YAML，示意地址不是部署值）：

```yaml
# Auth 内部权威调用。消费者：Gateway/BFF/资源服务；Auth 在本地处理身份。
# 地址和超时修改后重启消费者；调用者 ID/秘密在各服务配置，登记在 Auth callers。
session-authority:
  base-url: https://auth.internal.example # HTTP/HTTPS 根入口，无业务路径；与 OAuth issuer 分开。
  connect-timeout: 2s                    # 连接预算；不决定 JDBC 或普通 Feign 的超时。
  read-timeout: 3s                       # 权威调用响应预算；故障保持 503，不使用 Redis/JWT 正向回退。
```

秘密字段说明格式与两端对应关系，不写真实值；`ledger.incarnation` 说明不随启动生成；spool.directory 说明是父目录且同服务多实例需不同实际目录。新增/修改 Java 配置绑定或装配时同步满足仓库 JavaDoc、常量及构造注入门禁。

storage-mode注释须说明消费者、两种允许值、全环境可选、缺失/未知值拒绝、与真实数据源一致及重启生效；单机不等于禁用账本，GR故障不降级。详细契约和迁移清单见 [LEDGER-STORAGE.md](./LEDGER-STORAGE.md)。这些注释已在三组in-database.yml写入；未发布到现有真实Group。
