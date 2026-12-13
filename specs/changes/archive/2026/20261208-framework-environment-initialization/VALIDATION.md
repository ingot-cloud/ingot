# 2026-12-13 环境初始化验收

## 环境和范围

用户指定本机隔离 Linux 实例。开发路径使用临时检出和独立 MySQL 8.0.44、Nacos 3.1.1。服务端使用 Docker Desktop 上的独立 Linux arm64 容器，内部 Docker 28.5.2、Compose v2，独立镜像库、网络、安装根和数据目录。使用 TEST 配置，Auth 和 IAM 显式选择单机存储。连接只到隔离实例。

- 环境插件 `:cli:test :cli:installDist validatePlugins` 通过，21 个测试通过，3 个 Windows 专属测试在 macOS 跳过。`SetupSmoke.java` 覆盖 NEW、IMPORT、脚本、重复执行、冲突、环境根目录和 TEST、PROD Gradle 入口。
- Linux 下 `python3 -B -m unittest discover -s tests` 通过 27 项，`PYTHONPATH=tool python3 -B tests/nacos-recovery.py` 通过 4 项。覆盖跨库混合增量、存量组件、已进入人工审批后的重试、计划号和初装回执、空账本与非空拒绝、管理员初始化范围、并发变化和写入响应丢失。
- 两端前端仅在临时检出中配置受信根。通过实际共享包的 KeyStore 运行 3 项空缓存测试。接受 TEST 清单，拒绝 DEV 清单，把最低世代设为 2 时拒绝第 1 代。正式验收产物保持最低世代 1。

## DEV 和本地环境入口

1. 单独选择 Member 时只创建所选库，其他库与 namespace 未创建。重复执行跳过。在含无关表的库上拒绝初装，原表和记录保留。
2. 四库使用独立名称和非默认端口。核对 IAM 只有平台账号，BCrypt 验证通过且要求首次改密，没有租户。Member 无用户，仅有内置角色。Auth 两个 OAuth 客户端与本实例 BFF 快照一致。Security 八类策略有正式种子。结构一致时四库全部跳过。
3. TEST 和 PROD 使用本地隔离数据库检查 IAM 口令门禁。缺少口令时停止，显式提供后初装成功，重跑跳过。没有连接生产环境。
4. 新建 DEV namespace 并发布 13 项，第二次全部跳过。制造加密配置冲突时拒绝覆盖，显式授权后仅发布 1 项。重复 Setup 保持原材料。手改本地快照后 init 拒绝执行，恢复原文件后检查通过。
5. 真实空账本执行 initialize、promote。单独验证 NEW 显式 apply 和 PREPARE 续办只需 promote。已达 REQUIRED 时跳过。
6. 分别验证 DEV、TEST 签名清单、活动公钥和私钥配对。两个环境使用各自的根和活动密钥。公共环境及非接收服务没有传输私钥，发布快照不含根私钥或运行私钥。

## 交付 T7 制品

| 构建或交付批次 | SHA-256 |
|---|---|
| fresh02 全量标准包 | `71a8adf9ff8a5a5dca02c0fca5bb6d2d71353af22fec2c8d410f42dfea6ad2b6` |
| checked03 全量客户包 | `33597c76bb58e5f47bd8798b4b056e13f07d4f2c1db1d58447ee36acb7a9b3e8` |
| upd01 IAM 标准包 | `99b3d387e1704b684028254cc09a0670cb80d56bceaec927a0cc2a0ca7365923` |
| upd01 IAM 客户包 | `fd7c4d5831f9ae46c28c51da8cb02ba256694d67bdb57e9c66ec6002b2a2da60` |
| 部署工具镜像 ID，linux/arm64 | `4b84a1ee6da2ca0fb620699ee29e44e9087486e98cfc8fb3a369dc5aeca0f607` |

已对两个实际可执行文件运行 `go version -m`。准备机和目标机的 `ingot-age` SHA-256 分别为 `3a00b5708bab2860e18b612aa44da823c72ba670854400ef3312f3de98e47a95`、`5180169ec2b29277fdda84b938785d16ada65e72ea1aa27b015299d8bdf4dc1b`。

使用本仓库锁定的 age v1.2.1 和 x/crypto v0.61.0，准备端 Go 1.26.0，目标工具从 Go 1.27.5 构建。全量标准包重新构建，checked03 通过 REUSE 指定原包和独立摘要。组件由本地已备好的四个同版本 arm64 镜像通过交付任务的外置组件目录提供。未验证在线拉取、远端 CI 和生产发布。

第一次冷启动发现组件回执没有记录初装资格，在业务库写入前退回审批。修复后重跑。前端最初直接使用标准 Base64，核验发现前端要求无填充 Base64url，按 DER 指纹复核后重新构建。打包预检已读取旧前端的候选批次没有签收。重新组装后逐文件比对实际交付的 514 个平台文件和 350 个租户文件。

TEST 活动 `kid` 为 `k-h2-test`，清单和前端最低世代均为 1。两个构建只含下面两把 P-256 根。指纹按 SPKI DER 的 SHA-256 计算。

- `30e53c25de5e4659f253e855be852d29b572a75aef525675edf55c1f0905b58d`
- `f6fd5451ab7c96dfb2ea2f0bf94f055bedebb6fd587249f5f013c371f7380693`

## 实例验收

- 全量安装记录 `deploy-0a24e13b19a74b9294cbd96b`。清空隔离引擎的镜像、容器、网络与安装根后，从归档执行 prepare-tools、check、install --bootstrap。MySQL、Redis、MinIO、Nacos 先就绪。本次新建的 Nacos 首次设置管理员并创建业务 namespace。四库执行 IAM 2 步、Auth 5 步、Member 和 Security 各 1 步。全部标为 verified，授权来源为 bootstrap。首次交接前核对零租户与零 Member 用户。账本到达 REQUIRED，显式 ledger apply 返回 skip。
- 回读 TEST_GROUP 的 13 项配置，逐项核对身份、YAML 类型和 UTF-8 摘要。使用 mysqldump 留取四个业务库及 Nacos 库的隔离备份。确认仅 BFF、IAM、Member 收到对应的运行私钥。对临时实例的请求大小上限做一次刷新并恢复原值，三个服务均记录第 1 代和 `k-h2-test`，再次核对所有远端配置与原快照相同。
- 使用交付的两套静态文件和 Nginx 模板，临时证书分别验证平台、租户域名，连接限定为回环地址。通过同源 HTTPS API 验证 CSRF、h2 登录、首次改密、受保护的 bootstrap 和 profile、注销及旧 Cookie 返回 401。通过平台入口创建临时账号与租户。用平台身份请求 Member 的 App 用户接口，成功解密预期的 ActionDenied，未授予会员访问权限。
- 测试限制包括临时 TEST 模板关闭滑块挑战，使用程序化 HTTPS 客户端完成业务流程，未做浏览器人工拖动验收。升级镜像用临时 Docker LABEL 区分，应用代码和数据库版本保持一致。首次改密后立即重登在预演中遇到一次凭据状态未同步，稍后重试通过，正式演练在改密后等待 5 秒再登录。
- IAM 单服务升级记录 `deploy-726739d5931f4cbc813d214c`。平台和租户再次登录、授权、注销均通过。仅 IAM 镜像及容器被替换，其他 5 个服务与 4 个中间件的容器 ID 和启动时间均不变。安装和升级均在离线目标机使用同一接收凭据完成受保护配置解密与核验。
- 整套回退记录 `deploy-28bf2279064140af98df73ca`。预览并批准六服务计划，执行 stop-switch，复核备份与账本后恢复全量版本。镜像身份恢复，六服务健康，双端复验通过。三次部署均有独立的 verified 记录，未结操作为空。逐条比对四库 9 条历史的步骤、来源、脚本摘要、部署 ID、计划号和结果，无重复执行。平台和租户账号均已改密，保留 1 个演练租户。账本实例标识未变化，仍为 REQUIRED。每个阶段均复验三服务的密钥分发、清单刷新和恢复。

## 清理

移除 DEV 容器、隔离 Linux 引擎及其数据卷、临时镜像与本次新增的 35 条构建缓存。与验收前清单逐项比对，7 个容器、11 个镜像条目、5 个网络、19 个卷保持原状，构建缓存恢复为 34 条。私有临时目录内的凭据、证书、备份、日志、演练账号、离线制品及构建副本均随验收清理。仓库仅保留实现、回归测试、操作说明与脱敏记录。
