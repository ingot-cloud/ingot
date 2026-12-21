# P3-05.3 资源隔离与 V4 定向复验

2026-12-19 · 后端 `20261216-framework-file-center` · 前端 `20261216-common-file-center`

第 7、8 项和 R6 已实施，本机定向用例通过。两仓保持 implementing。后续[真实业务联验](./V4-JOINT.md)补充了 IAM 二次调用的配置及实测。B3D3、F3D3 的完整容量核验仍开放，.4 未启动。本文的连接数和时间是本机夹具结果，不能据此决定生产放量。

## 接收端

- File 从受信入口时间开始计算批次预算，访问 Auth、IAM、Member 时传递内部截止。读取完整响应体计入时间，超时取消 HTTP 交换。无可信响应时返回 503。只有明确的容量拒绝传递 429 FileThrottled。App 状态、清理和制品核对也使用受限调用。
- Auth 的文件监听仅接受会话核对和经配置的实际 AT 核验，按调用者校验证书指纹，保留原角色与服务签名。IAM、Member 的专用监听仅接受规定的来源核对路径，业务端口拒绝这些路径。mTLS 与请求限制先执行，原有用户、签名、防重放和实时权限检查保持执行。
- 来源再次核验 AT 使用专用 Auth 客户端。请求进入文件作用域后使用单独的 HikariCP 与 Lettuce 资源。事务管理器、JdbcTemplate 和 ORM 通过同一路由取得连接。文件 JDBC 获取上限 250 ms，锁等待设置为 1 秒，SELECT 上限 1000 ms，网络读取上限 1500 ms。文件 Redis 复用独立原生连接，逻辑借用有界，命令超时 500 ms。没有在文件池失败时自动转回业务池的分支。

可在接收服务的 Micrometer 注册表中查看 `ingot.file.receiver` 下的 active、peak、accepted、rejected、aborted、expired 和 execution。准入直接尝试，不设应用层等待队列。执行耗时从拿到名额起算，实际连接器排队和数据库等待仍须另行采集。

## 启用与回退

保留原版本的兼容启动方式。新隔离链路由 `ingot.file-isolation.enabled=true` 显式启用，未对用户环境执行切换。未启用时不具备本节的接收端保证。

1. 先冻结业务峰值与余量，按服务、资源和实际副本数编制清单。Auth、IAM、Member 分别配置 `ingot.file-isolation.requests`、`jdbc`、`redis`，各项包含 `total`、`reserved`、`overhead`、`file`、`replicas`。每副本文件上限乘副本数，加业务预留及固定开销不得超过总量。JDBC 同时核对 Druid 实际配置。当前只启用与业务同一权威 MySQL、独立文件连接池及单机 Lettuce 的组合。跨服务共用基础设施时仍需合并各清单核对真实容量。
2. 先准备 Auth 的 `ingot.file-channel` 专用端口、密钥库、信任库与 File 入口指纹。另配 `ingot.file-isolation.authority-peers` 中 file、iam、member 三个独立服务证书的 SHA-256 小写指纹。证书与服务签名分别核验。密钥、口令从受控环境注入。
3. IAM、Member 启用原文件来源能力，配置各自 `ingot.file-channel.control-port`、`key-store`、`trust-store`、`password`、`peer-sha256` 和 `auth-origin`。后者为 Auth 文件专用 HTTPS 地址，不含路径。IAM 还需配置 `ingot.file-isolation.member-peer-sha256`，必须与 File 的指纹不同。Member 配置 `ingot.file-isolation.iam-origin` 指向 IAM 专用 HTTPS 根地址。核实 File 的两个业务来源 origin 指向对应专用监听，Auth origin 指向专用端口。启用前核对对端证书、签名、调用者、连接池和真实账本。不得将配置缺失解释为允许走普通池。
4. 停止文件新准入并排空旧请求，依次切换 Auth、两个来源、File 和统一浏览器入口。保留原件未决预留、回执和清理锁。回退同样先关文件新准入、排空、成套恢复配置和服务，再核对在线鉴权。接收端与发送端不匹配时保持文件入口关闭。
5. 统一入口模板在同一 Nginx 实例共享额度。多个独立入口未统一准入时不得按本结果扩容。入口具体渲染与测试命令见前端仓库 `deploy/web/README.md`。三种部署、证书轮换、网络 ACL、全局清单和切流演练由 .5 复核。

## 本机证据

| 用例 | 实测 |
|---|---|
| 消费后校验 | 新增的 Range 不一致、事务结束时到截止两项先复现了槽位残留，修复后均立即归零。重复消费和旧代次释放不能影响新持有者 |
| 共享预留与续租 | 两个 Transfers 实例访问同一 H2 测试库。8 路上限、128 MiB 共享预算、校验竞争、断流、过期重用、迟到续租与重复释放通过。模拟时钟跨越 145 秒、211 秒检查活跃与失联路径 |
| 真实慢正文 | 打开 FC1_SLOW_LEASE，回环 TCP 每 5 秒传一段，经实际上传接收逻辑运行 125 秒。全程并行保留校验额度，跨过原 120 秒后超额申请仍为 429，原单最终 RECEIVED，持有量归零。存储写使用测试替身，两接收对象未跨进程 |
| 接收监听 | 临时 PKCS12 证书、嵌入式 Tomcat 真实业务与专用监听。错误端口或非允许路径 403。占满 1 路时下一文件请求 429，普通端口 200。释放后专用请求 200。Auth 过滤器另用测试证书匹配结果核对三类调用与未知调用，来源二次调用使用模拟传输验证分流与错误分类 |
| 数据库与 Redis | 新建 MySQL 8.4、Redis 8.2 实例，Spring 加载来源接收端和专用客户端配置。测试清单每项总量 4、业务 2、开销 1、文件 1、副本 1。最初的 Druid 副池在饱和时未按期退出，改为专用 HikariCP 后，额外文件借用超时，业务线程仍能获取连接。第一次用 SELECT 测行锁时，查询时限与锁等待同为一秒，曾先触发 MySQL 3024。改用事务内 UPDATE 单测锁等待，约 1 秒触发 1205，另核对查询上限。独立 Redis 原生连接、超额拒绝、业务 PING、释放后再借和事务复用通过 |
| 入口与预检 | 两个监听、两个 worker 共用一个 Nginx。DEVICE、IPUA、未知设备均验证 H1 四批，含导航共五路。多余批次、下载、导航和 PUT 均 429、Retry-After 3，上游调用计数不增加。八组设备共 32 路后再拒绝。另有 19 项 njs 预检回归，数据端仅收到一条合法请求 |
| 双标签和慢响应 | Chrome 关闭 Web Locks，H1 五路、H2 十六路慢传输时额外文件请求均 429，普通业务探针均 200，H2 六路对照也通过。取消后上游在途归零。控制端返回内部跳转后，数据端已连接且不返回正文，约 2006 ms 收到 503 并释放。另验响应头和部分正文已到达时完整响应仍受原截止约束 |

### 回归范围

- JDK 21 Gradle Wrapper 构建 Auth、IAM、Member、File 四个 bootJar。Commons 20、Security Common 108、File Client 12、File Provider 52、Auth 选定账本与授权测试 172、IAM 图片和文件管理 10、Member 26。合计 400 项，391 通过，9 条件跳过，0 失败。独立 MySQL、Redis 和 MinIO 用于对应集成测试。Auth 的组复制、集群声明、Nacos 配置、容量及 Outbox 调度与容灾专项缺少专用环境或开关，未计入通过。
- 前端 admin-core 677、platform 171、shared 24、auth-core 41、org 100，合计 1013 项通过。两个宿主构建、站点工具 14 项、预检 19 项、Chrome 与 Nginx 容量脚本通过。ESLint 为 0 错误、121 警告。
- 复测入口为 `node scripts/verify-file-capacity.mjs` 和 `python3 deploy/web/tests/verify_preflight.py`。后端关键测试为 FileFoundationTest、FileIsolationTest、FileReceiverTest、FileAuthorityReceiverTest。真实池测试通过 FC1_TEST_MYSQL、FC1_TEST_REDIS 指定回环端口，FC1_TEST_PASSWORD 由临时环境提供，使用隔离 fc1 库。禁止对在用业务库运行夹具。

## 当轮待验范围

下列缺口为定向测试结束时的状态。逐池业务、跨进程、App 及大文件的后续结果和新增配置见[真实业务联验](./V4-JOINT.md)。

本轮联验将慢上游、接收端、数据库和身份分开压测。普通探针由本机测试处理器响应。尚未在同一次真实站点负载下逐池耗尽 Auth、IAM、Member 并同时核对登录、成员、初始化、写入和查单。仍需验证 App 真实登录链、跨进程传输失联、各服务资源峰值与排队、完整带宽及 CPU、磁盘和后台作业的业务预留。以这些结果决定是否通过 B3D3 与 F3D3。

[前轮发现](./V1-ROUND3.md)的远程登录初始分组及未决原件最终收敛继续跟踪。活动传输槽位与 file_put 未决写入保护分开判定。完整 V1、B3V/F3V、默认 MinIO 102 窗和双口径 P95、全新初始化、目标环境与正式发布均保持开放。
