# 2026-12-12 传输加密验证记录

隔离环境的 V03 传输往返、V04 换钥演练通过。三项边界测试和普通 App 用户 GET 成功路径经修复均已通过，见[四项修复复测](#四项修复复测)。目标环境发布门禁保持关闭。

## V03 同源 HTTPS 与标记接口

隔离副本运行 nginx、Gateway、BFF、Auth、IAM、Member、Security、Nacos、MySQL 和 Redis。两个管理台生产构建在隔离副本中使用临时签名根。Firefox 独立配置文件信任临时 CA，访问证书包含回环 IP 的 HTTPS 入口，协商 TLS 1.3，未忽略证书错误。系统信任库和日常环境未改动。

- 默认 Gateway 的登录挑战返回 412。仅在临时 Gateway 关闭滑块挑战后执行自动化成功路径，未验收真实滑块操作。
- 平台页面提交 `POST /api/bff/auth/platform/login`，返回加密 200。按首次改密要求提交 `PUT /api/iam/v1/me/password`，返回加密 200，退出后新口令登录、用户初始化均成功。
- 管理台没有 Member 当前用户 GET 调用点。在同源页面用共享包和 Axios 发送 `GET /api/member/v1/app/user?lang=zh&view=brief&x=1&x=2&name=a%20b`。签名路径为 `/member/v1/app/user`，Member 收到 `/v1/app/user`，原始查询串一致，重复参数顺序和 %20 均保留。请求无正文，`In-Crypto-Tag` 长 38 个字符。
- 封装后把 brief 改为 full，收到明文 `crypto_integrity_error`。原请求仍能通过认证并解密响应，再次发送收到明文 `replay_nonce_dup`。RSA 和国密均覆盖这组操作。
- 平台身份访问 App 接口解密得到 `ActionDenied`。另建临时 App 客户端、普通会员及租户关系，补全客户端令牌配置后 Auth 签发成功。即使指定租户，令牌仍缺少 `org`，Member 的 JwtTenantValidator 拒绝，浏览器解密得到 401 `invalid_token`。未修改租户校验。成功响应由 AppUserEncryptionTest 覆盖，该次失败的原因及修复后的业务 200 见下文。

本次 nginx 到网关及服务使用 HTTP。按[交付计划第 2 阶段](./phases/DELIVERY.md)及[同源部署说明](../../../../../deploy/services/SAME-ORIGIN-LOGIN.md)，目标部署须另验内网 TLS 或服务间认证，确认会话凭据保护后才能放行。

## V04 按世代发布到隔离 Nacos

演练最初发现刷新读取上一代配置。改为 Spring 环境更新后重新绑定、校验并替换快照，再从第 1 代重跑。BFF、IAM、Member 对每次有效发布均更新至预期世代。

| 世代 | 操作与观察 |
|---|---|
| 1 → 2 | 浏览器封装登录 POST 后暂停发送。RSA 甲切到 RSA 乙，保留甲。继续发送，响应 Kv 为甲、Nh 为乙，登录与 bootstrap 均为 200。只发出一次 POST。 |
| 3 | 切换到 SM2_SM4GCM，保留 RSA 乙。切换前封装的 GET 能解密响应并得到国密提示，新请求用国密完成往返。 |
| 4 | 以更高世代恢复 RSA 乙。已封装的国密请求仍可解密响应，新请求使用 RSA 乙。 |
| 5 | 新旧根分别签同一份内容。浏览器分别使用仅旧根、新旧双根、仅新根验证，三组均通过。重复使用同一根和内容不同的负例由单测覆盖。 |
| 6 | 仅新根单签，旧根客户端拒绝，含新根的客户端通过。移出国密密钥后，先前封装的 GET 返回明文 crypto_kid_unknown。另发布不配对材料和低世代清单，三个服务均保留第 6 代。 |
| 7 → 8 | 在 RSA 乙登录 POST 发出前切换至国密并移除乙。页面提示结果未知，无自动重放。手动重新提交后国密登录和 bootstrap 均为 200。最后以第 8 代恢复 RSA 乙。 |

## 回归范围与验收索引

| 验收 | 证据 |
|---|---|
| A01、A02、A03 | BffLoginEncryptionTest、MarkedEndpointEncryptionTest、CurrentPasswordEncryptionTest、AppUserEncryptionTest 和 H2TransportFilterTest。覆盖方法及查询串绑定、GET 头缺失、重复、错误编码、混用正文、未标记接口单独携带该头、篡改不占 nonce、重放和存储故障。DefaultReplayGuardTest 已启用 JUnit Platform。 |
| A04、A05 | V03、V04 和前端 envelope.interceptor.spec、challenge.spec 覆盖认证失败、GET 重新封装一次、写请求停止、原密钥解密与轮换提示。反向量覆盖状态码及提示被改。 |
| A06、A07 | H2ProtocolVectorTest、H2NegativeVectorTest、KeySetManifestTest 和前端 vectors、key-store 测试。两套算法共用向量，含空明文、损坏签名、双签内容、受众、世代、过期、缓存与安全上下文。 |
| A08 | H2KeySetRegistryTest、InCryptoConfigurationTest 和 V04，覆盖初始加载、刷新、坏材料保留旧快照。 |
| A09、A11 | 分别见 V03 和 V04。 |
| A10 | DeployedKeySetTest 校验三环境清单与网关前缀。扫描三组活动配置和当前跟踪的 Nacos SQL 导出，未发现已作废 kid 或私钥标记，导出未命中旧固定密钥字段。范围限工作区，未改写历史。 |

后端六个 bootJar 构建成功。Java 54 项、IAM 测试客户端 24 项、部署预检 8 项、环境准备与交付选测 11 项、账本压测工具 4 项通过。前端 684 项单测、22 例同源夹具、构建和类型检查通过，范围见[前端记录](../../../../../../ingot-admin/specs/changes/archive/2026/20261211-packages-transport-crypto-h2/README.md)。夹具忽略自签证书错误，信任链结论仅来自 V03。

## 修复前的边界测试记录

以下三项在隔离副本中单独运行，不计入上述常规回归通过数。按设计要求断言时均未通过。

| 项目 | 复现方式与观察 | 验收要求 |
|---|---|---|
| 运行中到期 | 先用可控时钟加载有效的 SM2 清单，把时钟推进到过期后 1 秒。用新时间戳和有效标签发送标记 GET，H2TransportFilter 仍调用了下游处理链。 | 过期后停止受保护接口。加载时和运行中都应拒绝过期清单。 |
| 媒体类型冲突 | 在 WebApplicationContextRunner 中启用 MVC 与 InCryptoConfiguration，注册标记了 InCryptoHybridContext 且声明 consumes 为 multipart/form-data 的 POST。上下文启动成功，映射表中存在该方法。 | 启动时应拒绝冲突映射。 |
| 国密预检 | 使用已验签的第 7 代清单调用 preflight.validate。正确私钥通过，替换成独立随机的 32 字节值也通过，31 字节值才被拒绝。 | 预检应验证实际配对。Java 的 H2KeySetRegistryTest 已验证服务端拒绝不配对的私钥。 |

## 四项修复复测

2026-12-12 在独立副本运行六个服务、临时 MySQL 和 Redis。服务使用新生成的材料、本地配置和静态服务发现，未改动日常 Nacos。此前 V03 已验证可信 HTTPS 和 nginx，本次针对 App 身份与运行中到期的补测从本机回环直接进入真实 Gateway。

| 项目 | 修复和证据 |
|---|---|
| 清单过期 | H2KeySetRegistryTest 用可控时钟核对 7 天、1 天及到期告警去重，达到 expiresAt 即停用。拒绝同世代改写后仍可通过更高世代续签恢复。H2TransportFilterTest 确认过期请求不执行下游、不占 nonce。隔离实测使用 28 秒清单，过期前加密 GET 为 200，过期后使用已缓存的公钥和新时间戳、nonce 请求，收到明文 500 crypto_unavailable，清单端点返回 503 和 no-store。 |
| 媒体类型 | InCryptoConfigurationTest 用真实 MVC 映射注册验证类级标记 multipart、下载和流式响应均阻止启动。普通上传及标记 JSON 响应可启动。六个服务完成构建并在隔离环境启动。 |
| SM2 配对 | 部署预检通过 OpenSSL 从 32 字节标量重新导出公钥并完整比较。有效配对通过，等长错配、零值和越界标量被拒绝。分别以支持 SM2 的 OpenSSL 和本机 LibreSSL 运行 9 项测试，不支持时拒绝国密预检。 |
| 普通会员 GET | Member 按已加入的租户组装认证详情，Auth 签发带 org 的令牌。修复后发现的 503 由 IAM 管理账号快照查询引起，App 会员现在只保留自身权限。MemberIdentityTest 和 AuthorizationSnapshotFilterTest 覆盖绑定、未选租户、未加入租户及同号账号隔离。旧管理账号仍按原规则读取快照。 |

Firefox 在回环同源测试页加载前端共享包，仅注入测试根及临时会员令牌。带原始查询串的 GET 无正文、标签长 38 个字符。篡改被拒，原请求解密后为 200 和 S0200，昵称、角色及租户列表与测试会员一致，重放被拒。Python 测试客户端另验证同一令牌改用未绑定租户返回加密的 401，登录选择未绑定租户返回 400 且不签发令牌，会员令牌读取平台角色选项返回 401。

本轮 Java 回归共 83 项，包括 crypto 28、replay 8、数据权限 17、Member 13、BFF 登录 5 和 IAM 加密 12。另有 11 项环境与交付选测通过，包括打包后的 Spring 配置绑定、迁移和回滚。该计数与前一轮有重叠。临时服务、测试库、数据卷及浏览器材料在复测结束后清理。

## 验收边界

- 换根前须先部署支持双签规则的单根版本。隔离构建已验证按环境选择根和最低世代，真实交付制品尚待交付专项验收。
- V04 使用单独生成的国密材料。环境工具初装的国密材料在归档前另行验证。到期告警使用可控时钟测试。演练通过主动发布推进世代，未按真实时间等待整个重叠窗口。
- 已停掉六个服务并移除四个临时容器、匿名卷和本次下载的 nginx 镜像。测试账号、会话、密钥和临时信任材料不随记录保存。

## 归档前复核

2026-12-12 在两仓隔离副本中完成。此轮未重新部署 V03/V04 服务，前述实链路记录仍适用。下表与前轮有重叠，不累加。

| 范围 | 结果与证据 |
|---|---|
| T06 环境材料 | `validatePlugins`、`:cli:installDist` 成功。CLI 单测 20 项通过，3 项 Windows 专用测试未在 macOS 运行。环境与交付选测 14 项通过，含 `test_java_dual_suite_and_preflight`、`test_python_dual_suite_and_wrong_suite`、进程检查、六个 bootJar 的 Spring 绑定、重复准备、导入及回退。 |
| A07、A08、A10 | 在独立初装模板保留 RSA，新增不同 `kid` 的 SM2 并设为活动。Java 与 Python 生成混合清单，核对 32 字节标量、65 字节未压缩点、套件格式、唯一活动项、签名及进程分发。重复准备保持材料不变。等长错配、零值、越界标量、未知套件、活动项漂移和损坏签名被拒。部署预检 10 项分别在支持 SM2 的 OpenSSL 和系统 LibreSSL 下通过，不支持 SM2 时拒绝国密配对。 |
| T07 调用方 | IAM 工具从配置取得根，25 项通过，含双签、RSA 交互、国密请求封装、共享响应向量、改状态码和明文成功拒绝。使用本次前端源代码打成的本地模块。会话账本压测工具共 13 项通过，覆盖强制刷新、响应解密入口、明文拒绝与挑战处理，未执行正式负载。 |
| 两端互操作 | 六个服务 bootJar 构建成功，crypto 28 项通过。前端 `pnpm build:packages` 与 684 项单测通过。Node 加载共享包并读取两份 CLI 初装清单，分别用 RSA 和国密封装 GET，均无正文且标签长 38。另在隔离副本只内置本环境的两个根和最低世代 2，重新打包共享模块。默认 KeyStore 接受本环境第 2 代，拒绝另一环境第 2 代和本环境第 1 代。 |
| 清理 | 临时材料、测试报告、编译产物、共享模块和依赖副本均限定在临时工作区，验证后移除。未修改日常环境、目标 Nacos、数据库或系统信任库。 |

### 已登记的后续工作

- `20261208-framework-environment-initialization` 跟踪真实初装、重跑、冲突拒绝与恢复。配置治理的 CONFIGURATION-MAP、ENVIRONMENTS 和 INVALID-CONFIGS 已更新。
- `20261208-framework-delivery-workflow` T7 核对交付制品的环境根、最低世代和升级回退。`20261210-security-secrets-lifecycle` T03/T07 跟踪离线签发、轮换、吊销及备份恢复。
- `20261031-security-same-origin-release-acceptance` E01/E03/E04 继续阻断目标发布，待验内网保护、证书、实际挑战和现场恢复。两仓性能专项继续跟踪正式压测，前端登录刷新专项保留真实账号人工验收。

2026-12-12 用户确认 h2 验收归档。以上事项继续由对应变更跟踪，目标环境发布仍受阻。

2026-12-14 [前端登录刷新专项](../../../../../../ingot-admin/specs/changes/archive/2026/20261204-packages-login-public-key-refresh/VALIDATION.md)完成隔离环境双端真实账号和人工滑块验收。目标环境发布和正式压测仍由各专项跟踪。
