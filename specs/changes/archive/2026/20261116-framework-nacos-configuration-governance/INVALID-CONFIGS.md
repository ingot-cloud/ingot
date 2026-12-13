# 无效配置与环境漂移修复清单

本清单把已确认问题与尚需运行绑定核查的候选分开。详细Spec已获用户批准并实施；修复结果与实际/未执行的验证范围见文末和 VALIDATION.md。

2026-12-04 本机 DEV 实机复核 B05。可执行 jar 中，单根和全类路径扫描会重复加载同一 Mapper，IAM 因重复注册 identity 结果映射无法启动。按 B05 的实际资源覆盖要求，三组只保留覆盖应用与依赖的全类路径扫描及独立 SDK 路径。验收增加三组应用、框架、SDK 各自映射只加载一次，并复核打包服务启动。其他 MyBatis 参数保持原值。

## 1. 已确认项及目标

| 编号 | 仓库证据 | 目标处理 | 必须验证 |
|---|---|---|---|
| F01 | common 的主体使用 feign.client/okhttp/httpclient/compression/circuitbreaker；本地 OpenFeign 4.3.0 配置元数据使用 spring.cloud.openfeign.* | 使用当前有效前缀；显式配置普通 Feign 连接 5s、读取 10s；默认日志 NONE。保留现有默认 JDK transport，不为清理而启用 OkHttp/HC5、压缩或第二套熔断。删除不适用于该 transport 的池参数和示例 | 实际客户端/Options/Logger.Level、连接/读取超时、特殊客户端覆盖；超时变化属于明确行为修复 |
| F02 | common 的 feign.sentinel.enabled 与本仓库 SentinelAutoConfiguration 读取的 spring.cloud.openfeign.sentinel.enabled 不同 | 使用后者，保留默认 true 和 FEIGN_SENTINEL_ENABLED 可选覆盖；不再宣称旧键有效 | true/false 均能控制自有 Sentinel Feign.Builder 装配；禁用时不能误装另一 Sentinel builder |
| F03 | InCryptoProperties 使用 ingot.security.crypto；公钥控制器条件读取 ingot.crypto.hybrid | 条件统一到 `ingot.security.crypto.hybrid`，不保留双前缀。2026-12-11 的 h2 删除了 `public-key-endpoint-enabled`：`GET /crypto/public-keys` 随 crypto 自动配置提供，不能再关掉 | BFF 匿名路由仍放行该端点；响应是 `application/jose` 的签名清单，不是 `R<>` |
| F04 | Security 导入 crypto，但当前 Gradle 运行依赖没有 ingot-security-crypto | 移除六服务中 Security 的无消费者导入及私钥要求；不新增运行依赖；依赖证据纳入验证 | Security 启动不需要 Crypto 私钥；BFF/IAM/Member 的导入不丢失 |
| F05 | IAM 的 DEV/PROD 有 rustfs 段，TEST 无；当前实际依赖为 MinIO | 删除未消费 RustFS 配置和运行示例，保留 MinIO、下载桶和对象存储契约 | IAM/Member 实际 OssService 仍为原 MinIO；上传/下载链不变；不切 provider |
| F06 | common 有 jasypt.encryptor.password，版本表仅声明依赖字符串，运行依赖未接入 | 移除无效段和 JASYPT_PASSWORD 必填宣传；不引入 Jasypt；密钥仍经环境引用 | 六服务无需 JASYPT_PASSWORD；文档不承诺 ENC(...)；现有明文公开配置读取不变 |
| F07 | 部署/环境说明仍要求 AUTH_JWK_MASTER_KEY 用于 Redis JWK，实际 AuthServerJwkConfiguration 使用 LedgerSigningKeys | 更新当前运行文档与环境示例，列清账本 AEAD/索引密钥；核查 Auth jwk 字段，仅保留被现有路径消费的设置 | JWT 使用持久账本签名/验签，原密钥与期限保留；历史记录不改写，不回退 Redis |
| F08 | TEST/PROD 网关仍包含 /auth/token/**；session-safety current 已说明 TokenEndpoint 删除 | 三组移除该过时路由谓词，只保留当前存在且原已暴露的 /auth/client/** | 路由集合一致，旧端点不复活，不扩大匿名接口，现有登录/会话管理正常 |
| F09 | common 与服务配置混用公共参数和身份；新必填变量未进入 deploy 示例 | 按配置地图拆分公共连接、服务身份、Auth 登记和 mutation-peer；完整接入按服务的环境变量 | 身份签名成功/错误密钥/未知 ID/角色越权/依赖 503；无通用共享秘密 |
| F10 | 三组 Crypto 有相同明文 RSA 私钥，AES/OSS/Nacos 等存在已知秘密默认值；实际 *.env 被跟踪 | 将秘密外置并建立无秘密示例；停止跟踪实际文件，保留本地内容；普通配置迁移不生成或更换密钥 | 当前变更不新增秘密；新模板无可用默认秘密；缺少必需值或遗留示例占位由预检/绑定阻止使用；只保留获准使用的历史 kid 和匹配公钥，已作废 kid 不得恢复 |
| F11 | Compose 缺 Security；BFF Dockerfile 使用 7980、Security 使用 5200/6200；Gateway Compose 管理端口与 classpath 默认不同 | 加入 Security，统一端口/探针/示例。Security 沿用当前构建的 ingot/credential 镜像名，版本变量 SECURITY_VERSION，不顺带重命名制品 | 六服务的业务/管理端口和容器健康检查一致；Security 5050/6050、BFF 5400/6400、Gateway 7980/8798 |
| F12 | 环境模板主动写满调优变量，服务 env_file 在 common 之前，且 BFF/Gateway profiles 带无消费的 datasource 凭据 | common 在前、专属在后；普通调优覆盖默认注释；数据库凭据移至 database，由四个数据库服务持有 | 进程最终来源/值与说明一致；BFF/Gateway 无需 MYSQL 凭据；IAM_DATABASE 的 Compose 与进程传递完整 |
| F13 | event.delivery/mysql 放在 policy，Auth/Gateway 不加载；JavaDoc/基线仍描述旧归属；日志/Swagger 多份复制 | 通用事件运行默认和日志/Swagger 移到 common，服务仅留特例和事件执行配置；更新实际代码说明和最终 current | 同服务有效配置保持原值，DURABLE 与身份 outbox 不混淆，来源/目标/保留/优先级不变，日志不泄露凭据 |

F01 的默认 transport 以当前依赖及装配证据复核为 JDK；若实际运行发现存在其他自定义 transport，先补充证据与兼容设计并重新确认，不能按本表强制替换。NONE 仅作为缺省，不授权输出敏感 RPC；所有认证上下文必须显式限制 NONE。

## 2. 需要绑定核查的候选

以下项已定位到可疑配置，尚不能仅凭文件内容认定其真实运行行为。任务 T02 必须给出消费证据和结论；只在本节的确定性处置规则内实施。

| 编号 | 候选 | 核查与处置规则 |
|---|---|---|
| B01 | in-database 同时配置 mybatis.configuration 与 mybatis-plus.configuration | 核对实际 SqlSessionFactory/Configuration；以 MyBatis-Plus 为当前入口，必要配置写入有效前缀，迁移值使用实际生效值，删除未消费重复段。禁止顺带打开二级缓存/延迟加载或改变 executor；确需改变则先更新设计重新确认 |
| B02 | common 的 spring.web.forwarding / spring.webflux.forwarding | 核对当前 Boot 元数据和自有绑定；无消费则移除，保留已支持的 server.forward-headers-strategy=framework；Host/Origin/客户端地址通过实际代理链验证 |
| B03 | Auth jwk.max-active-keys/cache-refresh-interval 及旧环境变量 | 核对持久签名与资源验签路径；字段实际有消费者则按用途保留，无消费者则移除配置和当前说明；不删除共享框架能力，不改变历史签名保留期限 |
| B04 | MYBATIS_PLUS_PERFORMANCE 等只出现在环境模板的变量 | 生成全部环境引用与消费者目录，零消费者项从运行示例清除；条件消费项注明条件，禁止按名字猜功能 |
| B05 | 三组 credential.cache、mapper-locations 差异 | 对齐相同功能字段，缺省值以绑定类有效值为准；Mapper 路径保留所有实际需要的 classpath/classpath*/SDK 模式并做打包资源验证；不调缓存 TTL 换性能 |
| B06 | 传统 AES 密钥配置和公钥端点消费者 | 2026-12-12 按 h2 更新。固定传输密钥与 h1 已删除。BFF、IAM、Member 按清单核对每个 kid 的套件、格式和配对材料，不再要求全部为 RSA |

2026-11-16 B04/F13 实施核对补充：六服务 Logback 的 maxFileSize 读取 `logging.logback.rollingpolicy.max-size`，而 YAML 和 Boot 有效字段是 `max-file-size`。修正 XML 到已存在的标准字段，保留 100MB 默认值，使既有 LOG_FILE_MAX_SIZE 覆盖真正生效；不改日志格式、路径或保留期。该项属于已批准的配置消费核查与修复范围。

2026-11-16 F11/F12 部署核对补充：BFF/Security 模板默认 1g 容器，却有 test 1g、prod 2g 的固定最大堆，prod 初始堆也为 2g。将这两服务 test/prod 的默认初始堆设为 128m、最大堆 512m，给 1g 容器保留本地内存；Security prod 元空间起始/上限为 128m/256m、Direct 上限64m。此修复只消除明显的启动资源冲突，不宣称容量/性能达标，仍由环境调优核算。单服务脚本统一委托同目录 Compose 启动，消除未加载 .env 就拼镜像名及提前删除旧容器/镜像的过时接线；旧制品用于成套回退。

2026-12-07 F12 PROD 启动补验：`4c8g` 为 Auth、Gateway、IAM、Member 各限制 1.5 GiB，四个 PROD 镜像仍固定 2 GiB 初始堆并启用预触页，隔离容器以 `OOMKilled` 退出。保留默认资源模板，四个 PROD 镜像改为 128 MiB 初始堆、容器内存上限的 50% 作为默认最大堆，给元空间、直接内存和 JVM 其他开销留出空间。进程显式传入的 `JAVA_OPTS` 仍可覆盖镜像默认值。验收以实际镜像在模板限额下的 JVM 启动结果为准，目标环境服务容量仍按原性能专项验证。

同一次验收复核发现，`4c8g` 在 Swarm 仍为这四个服务请求 2 GiB 内存预留。Swarm 包装脚本在交给 Docker 前按有效的 `*_MEMORY` 限额收敛内存预留。限额足够时沿用原预留；旧 `.env` 无需新增字段。验收使用 Docker 的只读 Stack 渲染，核对三套模板及单次覆盖的实际限额和预留。

若核查结论需要改变权限、公共接口、会话/密码规则、实际 transport、存储 provider、数据库模型或密钥生命周期，超出本表规则时先回写 Spec 并重新确认，不在“清理无效配置”的名义下实施。

## 3. 三环境有意差异

- DEV 使用本地开发 origin、允许本机 HTTP；TEST/PROD require-https=true，origin/回调/issuer 按各目标环境填写并匹配 OAuth 注册。
- DEV/TEST 可以保留所需 Swagger/SQL/应用调试，PROD 默认关闭；所有环境的认证 RPC 日志均为 NONE。
- DEV 使用用户可写目录，TEST/PROD 使用明确的挂载目录；同服务多实例目录隔离。
- 各环境账号、密码、HMAC、AEAD/索引、HYBRID/OSS 凭据独立；公开公钥必须匹配本环境的私钥。
- 目标业务阈值等有意差异必须列明；未说明的缺键/遗留 provider/旧路由不作为合理环境差异。

真实目标域名、内部入口、已部署密钥版本和秘密由部署者在实施后的使用检查表中填入，不在本轮猜测或连接目标环境核验。

## 4. 修复证据要求

每项登记：原配置来源、绑定/装配证据、修复后唯一入口、有效行为差异、自动化/实际冒烟结果。静态 YAML 通过不能代替对象生效验证，模拟响应不能代替真实登录；未执行的目标环境验证保留未完成。

本 change 不在本轮保存真实秘密、生成密钥或修改目标 Nacos；也不将本清单中的未消费项改写为 current 已修复事实。

## 5. 关键盘点来源

- [公共配置现状](../../../../../nacos/DEV_GROUP/in-common.yml)、[数据库配置现状](../../../../../nacos/DEV_GROUP/in-database.yml)、[实际依赖版本](../../../../../versions.gradle)。
- [Sentinel 装配条件](../../../../../ingot-framework/ingot-sentinel/src/main/java/com/ingot/framework/sentinel/SentinelAutoConfiguration.java)。
- [Crypto 属性绑定](../../../../../ingot-framework/ingot-security/ingot-security-crypto/src/main/java/com/ingot/framework/security/crypto/InCryptoProperties.java)与[公钥控制器装配](../../../../../ingot-framework/ingot-security/ingot-security-crypto/src/main/java/com/ingot/framework/security/crypto/InCryptoConfiguration.java)。
- [IAM 依赖](../../../../../ingot-service/ingot-iam/ingot-iam-provider/build.gradle)、[Security 依赖](../../../../../ingot-service/ingot-security/ingot-security-provider/build.gradle)和[发布构建的 Security 命名迁移](../../../../../deploy/services/README.md#构建镜像)。
- [已删除 token 端点的基线](../../../../current/security/session-safety/SPEC.md)、[当前 Auth 账本签名装配](../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/config/AuthServerJwkConfiguration.java)。
- [单机部署现状](../../../../../deploy/services/docker-compose.standalone.yml)、[Swarm 部署现状](../../../../../deploy/services/docker-compose.yml)、[过时环境说明](../../../../../docs/guides/deployment/ENV-INSTRUCTIONS.md)。

## 6. 实施结果

| 项目 | 结果与验证范围 |
|---|---|
| F01/F02 | 前缀、超时、日志和开关修复；真实Feign代理、Sentinel装配测试通过，未启用新transport |
| F03/F04 | 原版本完成前缀、条件与消费者修复，Crypto 模块 22 项通过，Gateway 未注入 Crypto 秘密仍健康。h2 的固定清单端点见 F03 |
| F05/F06/F07/F08 | 删除无消费的 provider、Jasypt、Redis JWK 配置及旧 token 路由。DEV 与独立 amd64 TEST 的 Auth 历史 kid 和双端会话已复验，MinIO 上传下载在 DEV 实测通过 |
| F09/F10 | 服务身份/秘密归属和无秘密示例完成；HMAC/HTTP契约、全六服务夹具预检通过，实际.env保留本地并退出跟踪 |
| F11/F12 | 六服务 Compose、端口、探针、堆预算和环境顺序已验证。独立 amd64 TEST 六服务部署及回退通过。PROD 镜像堆与 Swarm 预留修复在隔离环境复验，V05 的实际 PROD 部分已移交发布专项 |
| F13 | 公共运行参数/日志归位、Logback滚动大小源修复，文档和模块示例同步；现有规则对照及Nacos两服务启动通过 |
| B01/B02 | 删除无消费MyBatis/forwarding键；真实H2 SqlSessionFactory确认原有效默认，server.forward-headers-strategy保留 |
| B03/B04 | 按真实JWK装配/变量图清理无消费配置与示例；旧框架历史能力保留；Logback错键已修复 |
| B05/B06 | 三组显式对齐相同缓存默认及所需mapper匹配；原验收时传统秘密仅条件引用，HYBRID 两服务路径通过。h2 后的现行条件见 B06 |

配置绑定、运行和回退的证据已由 V06 核对。实际 PROD 已移交发布专项，原生 Windows 免验，最终范围见[验收交接](./MANUAL-ACCEPTANCE.md#prod-handoff)。[初次验证](./VALIDATION.md) · [机器可读结果](./VERIFICATION.json) · [收尾审查](./MANUAL-ACCEPTANCE.md#5-一次汇总结论)
