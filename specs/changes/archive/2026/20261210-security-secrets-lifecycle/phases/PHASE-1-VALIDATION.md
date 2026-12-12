# 第一期验收记录

2026-12-12，已完成隔离模拟验收。范围为本机 DEV 文件只读复核、临时检出的三环境模板和独立 Docker 演练。未接入真实共享环境、TEST、PROD 或客户服务。未对真实业务数据执行恢复、重置、轮换或吊销。

## 已交付

- [盘点说明与逐环境登记模板](../../../../../../docs/guides/deployment/SECRETS-INVENTORY.md)列出每个用途、方向、签发方、备份及现场登记项。插件入口为 `ingotSecretsInventoryDev/Test/Prod`，CLI 使用 `inventory --env <环境>`。
- [恢复手册](../../../../../../docs/guides/deployment/SECRETS-RECOVERY.md)覆盖保管分工、准备机和签发根备份、独立检查点、原库接回、快照恢复、遗失与强制重置。
- [环境夹具](../../../../../../services-env/test_setup.py)验证脱敏、只读、缺件、权限、根私钥配对、双套件、历史版本、按服务启用的可选凭据和 IMPORT。备份及数据库复验见[隔离演练](../../../../../../services-env/test_recovery.py)。

## 本机 DEV

经用户确认同步已下线旧登录页的来源变更。同步前的来源与 `b47094ed^` 所有 DEV 模板的摘要吻合，目标与 `b47094ed` 模板一致。差异为 Auth 静态页面配置和两项旧公开路径。使用一次性来源确认后恢复原 `env.gradle` 字节。没有执行 Init、发布 Nacos 或重启服务。

| 检查 | 结果 |
|---|---|
| Setup 前后比较 | 实例、所有版本及原值、签名根、运行文件、IDEA 运行项一致。材料文件只有来源摘要变化，另更新托管清单、上次记录和 Auth 本地快照 |
| Check、CLI 和 Gradle 盘点 | 通过。20 个变量名中 17 项已分发，Druid 两项和固定初始密码本次未分发。7 个 HMAC 方向、1 个账本 AEAD 版本、独立索引、1 个 h2 运行版本、2 个根公私钥配对通过 |
| 启用项复核 | 本地存在初始化管理员和平台口令输入。盘点只确认输入存在，尚需签发方确认改密、退出和历史副本处置，禁止据此判定仍有效 |
| 证据保管 | 实际 JSON 仅在受限本地目录，未提交实例号、指纹、密钥、账号或口令。实际 TEST、PROD 未找到可核对的已准备环境，不能用模板结果替代 |

## 隔离验证

macOS、JDK 21、Python 3.14、MySQL 8.4.13 standalone。模拟共享 TEST 在临时检出的基础快照中显式选择单机模式，保留仓库原有拓扑。每个环境独立生成测试材料、数据库和临时恢复身份。下表中业务和工具测试分别执行。

| 验收 | 方法 | 结果与边界 |
|---|---|---|
| A01 | 插件校验、跨平台脚本的 macOS 路径、六服务实际生成文件、模板与变量目录对照 | 通过。只输出允许的元数据。密钥、根私钥、口令及其摘要不出现在盘点结果。权限过宽、私钥错配、文件缺失和未完成写入均拒绝，不生成部分报告。IMPORT 根保管标为外部待复核 |
| A02 准备材料 | DEV 和模拟 TEST 使用仓库 `ingot-age`，分别验证口令与 X25519 公钥模式。错误凭据、截断密文和清空后的环境不能通过。正确恢复后重跑盘点 | 通过。两个环境的还原结果分别与各自原清单一致。备份身份和核对记录使用不同临时目录。新目录位于同一台主机，独立机器和可信最新吊销记录仍待现场验证 |
| A02 数据库 | 真实 MySQL 运行 001–004 和 Auth bootJar 维护命令。先导出一致性副本，原库再提交变更。恢复原材料接回在线库，另把早期副本导入隔离库 | 通过。原库接受原实例。副本拒绝复用原实例，按新实例执行 `restore-prepare` 和 `promote` 后为 REQUIRED。旧实例维护请求被拒，新实例可用 |
| A02 会话 | 真实 MySQL 上分别重建 Auth 账本、BFF 事务及令牌授权对象，模拟外部 IAM 和令牌提供方 | 原实例读取原 Cookie、AT、RT 成功。恢复为新实例后旧 Cookie、AT、RT 拒绝，新登录、鉴权、注销及刷新令牌撤销通过。未跑浏览器与真实 IAM 网络链路 |
| A03 | 临时 MySQL 账户更换口令，模拟缺一版 AEAD、索引不匹配、准备材料全部丢失 | 旧口令不能新建连接，新值可用。缺失版本不可解密，其余版本可读。错误索引不能接回原权威。独立 DEV 在另一空目标重建，实例和根均变更。未处置共享环境真实数据 |
| A14 | 盘点 OAuth、第三方应用、一次性凭据和 age 交付的签发与恢复责任 | 已列入模板，实际换发与存量制品影响验证留在 T09、V02 |

### 复验入口

使用已安装 JDK 21、Python 3.12+、PyYAML、cryptography、OpenSSL 和 Docker 的受控测试机。先准备本机 `mysql:8.4` 镜像。以下流程只使用夹具，禁止传真实环境凭据。若 PATH 有 `age-keygen` 则使用一次性 X25519 身份，否则使用随机口令。此次公钥演练由本地临时工具调用仓库锁定的 age 库生成测试密钥。复验时核实所测模式。

```bash
./gradlew -p ingot-plugin/ingot-environment-plugin validatePlugins :cli:test :cli:installDist
java ingot-plugin/ingot-environment-plugin/integration-tests/SetupSmoke.java
./gradlew :ingot-service:ingot-auth:ingot-auth-provider:bootJar
python3 -B services-env/test_setup.py -v
docker build -t ingot-recovery-test:local deploy/release/tool
INGOT_RECOVERY_TOOL_IMAGE=ingot-recovery-test:local python3 -B services-env/test_recovery.py -v
```

单独复验账本时，按 `LedgerMysqlFixture` 给一次性隔离 MySQL 设置 `LEDGER_TEST_JDBC_URL`、`LEDGER_TEST_JDBC_PASSWORD`，入口库为 `ingot_ledger_test`。仅对临时实例赋予夹具创建及移除随机测试库所需权限。核对 XML 中跳过数，缺少变量时集成测试会跳过。

```bash
./gradlew --no-daemon :ingot-service:ingot-auth:ingot-auth-provider:test \
  --tests '*LedgerRestoreIntegrationTest' --tests '*LedgerCryptographyTest' \
  --tests '*JdbcSecurityLedgerIntegrationTest' --tests '*LedgerBffTransactionsIntegrationTest' \
  --tests '*LedgerTokenRevocationIntegrationTest' --rerun
```

本轮环境插件 20 项通过、3 项原生 Windows 测试跳过。Setup 回归开启 `INGOT_TEST_BOOT_JARS=1`，30 项通过，1 项依赖 IntelliJ 安装的测试跳过。Gradle 和脚本冒烟通过。Auth 定向 67 项通过、0 跳过。恢复演练两个场景通过。

## 真实站点上线前的独立责任

下列事项按站点填写，不能用模拟通过代替。模拟范围的 V01 已在[第二期验收记录](./PHASE-2-VALIDATION.md)收口。

- 安全、业务与运维按实际环境补录保管人、复核人、备份位置引用、外部签发方、当前启用项和独立吊销依据。复核初始化口令的使用与处置，不在仓库登记原值。
- 在另一台干净准备机按手册用独立交接的恢复材料、解密身份和数据库副本复演。核对一份早于最新吊销决定的归档无法恢复旧信任，保留拒绝和隔离证据。
- 在隔离目标实测完整登录、鉴权、注销和未决交易对账。按受影响用户、可读版本、历史副本与未知影响分别签收。生产切换须依据现场证据审批。

## 模拟验收补充

按用户追加要求，现场与模拟验收分列。独立临时检出未复制本机私有配置。个人 DEV 和模拟共享 TEST 使用不同的合成身份、准备目录、独立恢复身份文件、核对记录和 MySQL 8.4 容器。保管角色为测试准备方，复核角色为测试安全方，隔离与恢复由测试运维方执行。MySQL、age 为实际测试签发工具，外部生产站点未接入。每次恢复先移除准备目录、重新启动独立 JVM，再用原材料接回原库并另外还原旧快照。两个场景复跑通过。全套临时材料在验证后清除。以上模拟不替代物理异机演练或人工签收。
