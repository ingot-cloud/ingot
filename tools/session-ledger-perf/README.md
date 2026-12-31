# 会话账本压测工具

从批准的版本构建双端前端，再使用同一检出中的 `@ingot/shared` 信封加密实现。Node 22 负责固定速率发起和结果采集。测试网络、制品、账号来源及验收方法见 [P02 方案](../../specs/changes/archive/2026/20261115-security-session-ledger-performance/P02-PERFORMANCE-PLAN.md)。

```sh
node tools/session-ledger-perf/bundle-crypto.mjs "$FRONTEND_CHECKOUT" "$CRYPTO_BUNDLE" "$ENVIRONMENT" "$FRONTEND_TRUST_JSON"
node tools/session-ledger-perf/run.mjs --check "$PLAN" "$FIXTURE"
node tools/session-ledger-perf/run.mjs --run "$PLAN" "$FIXTURE" "$EVIDENCE"
node tools/session-ledger-perf/report.mjs "$EVIDENCE" measure > "$SUMMARY"
node tools/session-ledger-perf/assess.mjs "$CAMPAIGN" > "$ASSESSMENT"
INGOT_PERF_FRONTEND="$FRONTEND_CHECKOUT" node --test tools/session-ledger-perf/*.test.mjs
```

跨仓验签测试需要设 `INGOT_PERF_FRONTEND` 指向已按锁文件安装依赖的当前 h2 检出。只在回归测试中使用三组仓库模板作为输入。历史 A 不执行这项测试。

h2 的 `ENVIRONMENT` 取 `dev`、`test` 或 `prod`。`FRONTEND_TRUST_JSON` 使用同一候选构建清单中的公开 `frontendTrust` 文件，含 `environment`、`minimumGeneration` 和 `roots`。从独立交付记录核对摘要，不从待测接口取得信任根。工具复用对应检出的发布校验器，环境不匹配、输入不合法或未加载信任模块时终止。历史 h1 或专门验证仓库公开样例时省略最后两个参数，沿用原检出内容。

每版从对应检出分别构建 `cryptoModule`，用 `--check` 核对模块导出和 SHA-256。历史 A（`ingot@28beaeb11`、`ingot-admin@b2e55a4`）的 `baseline` 计划显式写入 `"cryptoProtocol": "h1"`，沿用其整包信封与公钥接口。省略时使用 h2。B 拒绝 h1，任一版本都不会在失败后自动切换协议或重发登录。比较 A/B 时分别登记协议、模块摘要及 Gateway 配置，协议成本参与端到端对照。

h2 负载使用与目标实例匹配的内置清单根和最低世代。每次主动登录刷新清单，先认证并解密响应，再处理业务结果和会话。明文成功响应和认证失败都计入失败。原始操作的 `keyset` 只记录验签后的世代、活动套件和刷新耗时（含网络与校验），后续触发挑战也保留。按档报告的 `keysetRefresh` 按入口、套件和世代分组，列出耗时分位数及相应登录结果。夹具和预热不计入正式档。报告拒绝重复提交、无成功提交记录的成功登录、缺失有效 h2 清单信息的提交。历史无协议标记的证据无法补证 h2。

每次调用可完成一档或一组连续档。用新的证据文件保存每组，按 P02 方案切换 A/B 环境、复位缓存及注入/恢复依赖故障。调用方通过 SIGINT 或 SIGTERM 中断当前压测，运行器记录停止原因并结束在途请求。旧版 A 只运行 `baseline`，新版 B 可运行全组。两版基线采用同一份操作速率和种子。通过预跑实测 HTTP 放大倍数后设置 `operationsPerSecond`。

采用轮换策略的隔离机密客户端可以先用专用一次性夹具探测 Auth。探针通过正常 HTTPS 连续刷新两次，每次使用上一轮返回的 RT。生成器识别 Auth 的 `S0200` 信封、保留标准 OAuth 响应兼容，按档汇总成功响应中 RT 的轮换与复用次数。专用探针的夹具用后销毁。

```sh
node tools/session-ledger-perf/probe-refresh.mjs "$AUTH_HTTPS_ORIGIN" "$PRIVATE_RT_FIXTURE" "$RT_PROBE_JSONL"
```

## 旧版 A 离线镜像与 A/B 运行参数

使用 Python 3.9+、本地 Docker 和已按 P02 重建的 Boot JAR。先把候选 B 使用的同架构 Corretto 21 基础镜像载入 Docker，核对其镜像 ID。构建器按原提交读取六个 PROD Dockerfile，逐个核对镜像内 `/app/app.jar`，将六个镜像导出到同一归档。选择与目标一致的架构，`$A_IMAGES` 指向尚未创建的输出目录。

```sh
python3 tools/session-ledger-perf/package-a.py "$ARTIFACT_MANIFEST" "$A_IMAGES" --architecture arm64
```

接收端按 `manifest.json` 核对 `images.tar.gz` 的 SHA-256，再执行 `docker image load --input "$A_IMAGES/images.tar.gz"`，逐个核对镜像 ID 和架构。平台与租户静态目录继续使用 `artifact-manifest.json` 中 A 的 `frontend` 条目，A 的 Nacos、四库 SQL 和 BFF 客户端按 `28beaeb11` 的契约准备并注入本轮专用凭据。应用卷、Nacos、数据库和 Redis 由两版各自独立持有。

本机演练结束后回收构建目录、离线归档和本轮镜像标签，保留制品摘要与脱敏结果。重跑时按 P01 固定提交、锁定依赖和目标架构重新构建，生成当轮清单并按上述方式重新核验。候选 B 的全量离线包使用仓库的交付入口。 [交付方式](../../deploy/release/README.md)

两版独立 Compose 环境文件都从 `env.8c16g.template` 开始，分别填写镜像的仓库和完整标签、绝对运行配置及应用卷路径、核实过的 IAM 库名、Gateway 端口、独立测试网络 `PERF_ISOLATED_NETWORK`。将从候选镜像提取并验证的 `ab-jvm.env` 六项 `PERF_*_JAVA_OPTS` 同样放入两份环境文件。用下列组合验证编排，并在目标接入记录实际生效的 CPU、内存、JVM 与连接池配置。旧镜像 BFF 和 Security 的默认 2 GiB 堆超过模板的 1 GiB 限额，覆盖值使两版一致为初始 128 MiB、最大 512 MiB。

```sh
docker compose --env-file "$PERF_COMPOSE_ENV" \
  -f deploy/services/docker-compose.standalone.yml \
  -f tools/session-ledger-perf/compose.ab.override.yml config --quiet
```

## 档位参数示例

```json
{
  "version": "B",
  "scenario": "peak",
  "seed": 20261115,
  "durationSeconds": 1800,
  "warmupSeconds": 300,
  "operationsPerSecond": 80,
  "refreshesPerSecond": 5,
  "origins": {
    "platform": "https://platform.example.test",
    "tenant": "https://tenant.example.test",
    "auth": "https://auth.example.test"
  },
  "cryptoProtocol": "h2",
  "cryptoModule": "/path/to/b-crypto.mjs"
}
```

`80` 是示例操作速率，Gateway 的 100 QPS 由实测到达量校准。可用场景为 `calibration`、`baseline`、`peak`、`burst`、`refresh`、`cold`、`outbox`。首次发压前会按夹具设置使用真实登录建立初始会话，夹具和预热的记录单列。复用同一场次的业务身份时，按 P02 先恢复初始业务数据和允许的会话状态，集中 RT 组准备独立的一次性凭据池。

突发、集中 RT 和恢复可以用 `windows` 数组描述。各项填唯一的 `phase`（例如 `steady`、`burst`、`recovery`）以及该档的 `durationSeconds`、`operationsPerSecond` 和 `refreshesPerSecond`。运行期间保留原会话和固定时间线，`report.mjs` 的最后一个参数选要汇总的档位。冷缓存组填 `warmupSeconds: 0` 及 `coldSignals`（`ready` 与 `start` 为两个本轮专用的新文件路径）。看到 `ready` 后复位应用和缓存，目标一旦就绪就创建 `start`，运行器用复位前的夹具会话立即发压。

夹具为权限 `0600` 的本地 JSON 文件，包含 `browsers` 和 `refreshes` 两个数组。浏览器条目填 `entry`（`platform` 或 `tenant`）、`accountId`、`username`、`password`、`initiallyActive` 和 `tenants`（平台为空数组，租户按初始组织、其他可切换组织排列）。每种入口都需要活跃身份和备用身份。刷新条目填已登记机密客户端的 `clientId`、`clientSecret`、通过真实流程签发的 `refreshToken`。进程只在内存中持有轮换结果，夹具、凭据和证据文件存放在各自的受控位置。测试 CA 使用正常 TLS 信任链，例如 Node 的 `NODE_EXTRA_CA_CERTS`。

正式 P02 计划设置 `fixtureProfile: "p02"`。`--check` 与发压前的校验都核对 20 个平台活跃身份、180 个租户活跃身份、20 个声明租户以及双端备用池，并汇总初始租户覆盖和具备切换配置的活跃身份数。可用 IAM 的 `performance-build` 生成身份池。它通过 IAM 引导接口校验成员上下文，浏览器登录及切换按 P02 实际发压时核对。 [P02 浏览器身份池](../iam/test-data/README.md#p02-浏览器身份池)

`refresh` 场景的 `20` 次/秒窗口读取夹具中的 `concentratedRefreshes`，条目格式与 `refreshes` 相同。60 秒档需要 1,200 条独立会话的现用 RT。多个集中档按计划的发起总数预留独立凭据。`refreshes` 用于预热、恢复和其他普通刷新。两池之间及池内的初始凭据均须唯一。发压器逐条消耗独立池，每条只尝试一次。记录中保留本轮序号、轮换计数及失败分类。正式夹具按正常授权码流程独立签发，使用完毕后销毁。

夹具登录收到 Gateway 的 `412 CHALLENGE_REQUIRED` 时，脚本以 `challenge_required` 记录并在发压前退出。正式场次需要先验证现行挑战策略下的成功登录链路，并把挑战请求和重试纳入 Gateway 到达率校准。[挑战验证契约](../../specs/current/security/challenge-verification/SPEC.md)

### 冷缓存复位

看到本轮 `ready` 后，在隔离环境登记并逐个复位能由权威库重建的 Redis 键，记录复位前后的存在状态。本机演练使用专用 OAuth 客户端在 `in:client_details` 下的登记缓存，删除后确认以 MySQL 中的客户端登记重新填充。复位期间保留 MySQL 账本、持久配置与 Redis 安全状态。

应用恢复就绪后创建本轮 `start` 文件。保留首个操作的开始时点、原会话和轮换结果，以及恢复末尾的错误率与资源样本。用独立会话预检已撤销凭据在复位后仍拒绝，并抽查已消费的旧 RT。

### 集中 RT 池账本核对

为集中池登记单独的机密客户端，预热、恢复和普通刷新使用其他客户端。签发后，在指向 Auth 主库的专用只读 MySQL 会话中设置 `@perf_client_id` 为本轮集中池客户端 ID，设置 `@perf_valid_through_utc` 为集中档结束的 UTC 时间。在该会话执行 `source tools/session-ledger-perf/mysql-refresh-pool.sql`，发压前后各保留一行 JSON。

发压前核对 `validInputs` 为 `true`、`mode` 为 `REQUIRED`，有效 RT 条数、不同上下文数、不同会话数和不同 RT 族数均等于本轮为该客户端签发的总数。查询只统计当前账本实例和当前会话代次，取 RT、会话和上下文到期时间以及已设置的绝对截止时间中的最早值。发压后再次核对这四个计数，用 `consumedRefreshRows` 的增量与本轮成功轮换数对账。将发压后查询的到期边界设为晚于查询时点的 UTC 时间，并沿用同一客户端。查询仅需读取 Auth 账本的 control、context、session、token 四张表的索引字段，输出只含时间、状态和计数。

## 证据核对

JSONL 保留起始时间、调度目标、每次操作、各步 HTTP 时间、状态及脱敏结果。汇总的 `dispatchesBySecond` 是压测机实际发起数。按 P02 把 Gateway/Auth 到达量、逐跳权威耗时、数据库/连接池余量、GR 和安全回归分别采集到同一场次的证据后验收。运行器的 `fullWindow` 仅用于核对是否发完计划操作和是否出现发生器容量不足。

### 采集与统计

将客户端 JSONL 和目标侧观察 JSON 作为独立证据，采集器按 UTC 对齐同一测量档，并保留原始仪表、日志或追踪记录。观察 JSON 的字段如下。

| 字段 | 数据口径 |
|---|---|
| `runId`、`phase`、`startsAtMs`、`windowSeconds` | 与发压器选中档位一致。通过 `report.mjs` 取得原档标识和起点。恢复档可提交完整窗口，验收工具按同一 UTC 边界提取客户端与目标侧末尾 120 秒。已对齐到末尾 120 秒的目标数据也可直接提交。 |
| `environmentSha256` | 已登记的同资源对照清单摘要。清单记录机器配额、数据库、Router、Redis、网络、数据规模及采集条件。各版制品和配置的摘要另存于该版部署记录。 |
| `arrivals` | 每秒一条 `{ "offsetSeconds": 0, "gateway": 100, "refresh": 5 }`，计入 Gateway 业务入口和 Auth RT 的全部实际到达。A/B 档另填依据入口放大倍数定出的 `expectedGatewayQps`。因错误或资源守卫停压时保留原计划时长及停压前所有完整秒的原始到达量。工具用截至触发点的完整秒判断是否达到该档负载。 |
| `mysqlNodes`、`pools`、`resources` | 登记三个 MySQL 成员别名以及所有应用连接池，必含 `auth`、`iam`、`member`、`security`。每 5 秒一条 `{offsetSeconds, mysql, pools}`，含窗起、窗末对齐点。MySQL 按别名记录 `{cpuSeconds,vcpus}`（核秒累计量与有效配额），连接池按别名记录 `{active,maximum}`。用 MySQL 实例的 CPU 计数和各池本地只读诊断获取实际值。 |
| `resourceStop` | 资源守卫停压时一并提交 `resource-monitor.py report` 的原始触发记录与 `resources`。验收按轮次、档位和触发时间核对发压器接收记录及实际磁盘、CPU 或连接池样本。相邻档位交界处按触发档归属。 |
| `authority` | 对实际调用方的每次 AT 权威请求，记录 `{caller,endpoint,startedAtMs,elapsedMs}`，端点为 `/inner/session-authority/access`。调用方超时与失败保留实际耗时或截止耗时。BFF 命令和安全故障探针另存。 |

Actuator 的 `spring.cloud.gateway.requests` 和 `http.server.requests` 用于核对已完成的服务端请求。Auth 的 HTTP 计数也包含授权码等其他令牌请求。验收的 `arrivals` 使用目标侧实际到达记录，按入口流量与 Auth RT 分类，逐秒放入测量窗口。可用 JFR 观察器导出该数组。 [逐秒入口到达量](./authority-observer/README.md#逐秒入口到达量)

### 资源探针

MySQL 容器运行在 cgroup v2 时，在每个成员的容器内读 `cpu.stat`、`cpu.max` 和 `cpuset.cpus.effective`。探针输出累计核秒、可见 CPU 配额及累计节流秒数。登记目标时同时核对宿主与上层 cgroup 实际配额。采样协调器在 `docker exec` 调用前后记录 UTC，保留采样时刻、耗时和原始输出。

```sh
docker exec -i "$PERF_MYSQL_CONTAINER" sh -s < tools/session-ledger-perf/mysql-cpu.sh
```

Auth、IAM、Member、Security 的 Druid 控制台保持默认设置。将 Java 源文件放在对应容器内，以应用进程相同身份启动采集器。探针通过 JDK 本机 attach 启动本地 JMX 连接，每收到一行 `sample` 输出一条带 UTC 时刻的 JSON。预检可读取一次，测量保留进程并由采样器每五秒发送命令。每个服务须有唯一 Druid 池，连接池发生切换或指标缺失时报错。输出包括活跃数、上限、空闲数和累计等待，无对象名称、URL 或 SQL。

```sh
docker cp tools/session-ledger-perf/DruidPoolSnapshot.java "$PERF_APP_CONTAINER:/tmp/DruidPoolSnapshot.java"
printf 'sample\n' | docker exec -i "$PERF_APP_CONTAINER" \
  java -Xmx64m -XX:+UseSerialGC /tmp/DruidPoolSnapshot.java "$PERF_APP_PID"
```

对齐每个测量档起点和五秒边界，逐成员放入 `mysql`，逐池放入 `pools`，保留窗末读数。验收入口逐秒检查每个完整 60 秒到达率窗口，并按五秒采样步长检查每个完整 60 秒的 MySQL CPU 使用率。

### 按档采样与资源停压

采样器读取发压器的 JSONL 窗口，调度上述探针并保存包含原始时间戳的资源样本。采样配置的 `mysql` 和 `pools` 是别名到 `{ "container": "容器名或 ID", "context": "已登记的 Docker context" }` 的映射，`context` 缺省时使用当前 context。`pools` 还可填写实际 JVM `pid`，默认 1。先把 `DruidPoolSnapshot.java` 放到每个应用容器的 `/tmp`。正式运行登记三个独立 MySQL 成员和四个应用池。

采集各应用的 JVM CPU 与 GC 时，按相同格式在 `applications` 登记 `auth`、`iam`、`member`、`security`、`gateway` 和 `bff`，并在对应容器放置同一份 `DruidPoolSnapshot.java`。与 `pools` 同名的应用使用相同容器和 PID，通过一次本地 JMX 连接读取两组指标。`applications` 的每个样本包含 JVM 累计 CPU 纳秒 `cpuNanos`、GC 累计次数 `gcCount` 及累计毫秒 `gcMillis`。通过 `generatorContainer` 登记独立发压容器后，`generatorContainer.load` 提供同档的 cgroup CPU 核秒、节流秒数和有效 CPU 配额。发压机的宿主机 CPU 同步从目标环境采集。

`run.mjs` 在相同档位边界记录 Node 进程的 CPU 时间 `cpuUserUs`、`cpuSystemUs` 和 V8 GC 的累计次数 `gcCount`、累计耗时 `gcDurationMs`。`report.mjs` 在 `generatorResources` 中输出这些样本。按 `runId`、档位和 `offsetSeconds` 与资源采样结果对齐，各项累计计数用相邻样本差值观察变化。

在每个 `mysql` 成员下填写 `dataPath`、`minFreeBytes` 和 `mysqlOptionFile`，依次指定数据目录、已登记的可用字节低水位和容器内的 MySQL 客户端配置文件。配置使用只读账号直连该成员。采样器记录数据目录所在文件系统的容量和可用字节、InnoDB 累计读写与 fsync、各成员看到的 GR 角色与状态，以及本节点事务认证和远端事务应用队列长度。节点标识以摘要记录。

候选 B 的 `ledger` 配置同样填写 `container`、可选 `context`、`mysqlOptionFile` 和 `database`。用指向 Router 的 MySQL 客户端配置查询 Auth 库的账本模式及三类 outbox 的待处理、到期和最老等待。Redis 的 `redis` 配置填写 `container`、可选 `context`、ACL `user`、容器内 `passwordFile` 及可选 `port`，默认 6379。账号仅需 `INFO` 权限，采样包括连接、内存、命中、淘汰、错误及复制状态。MySQL 和 Redis 观测凭据存放在测试容器的私有文件，测试结束后随夹具回收。

恢复组在 `ledger` 增填已登记的 `iamDatabase` 和 `recoveryPhases`，后者列出采样计划对应的恢复档名称。通过预检后，采样器在指定档位的末点执行 Auth/IAM 只读计数。观测账号需额外读取 Auth 当前实例的范围和操作状态，以及 IAM 安全变更的状态列。报告的 `recoveryIdentities` 记录 Auth `BLOCKED` 范围数、Auth `PREPARED` 安全变更数、IAM 非终态安全变更数和响应节点摘要。

已配置的依赖探针通过预检后写入就绪文件。运行期间保留 `ok`、`unavailable` 或 `unaligned` 读数状态与时间。按档报告在 `resources` 中同窗输出 `disks`、`mysqlState`、`ledger` 和 `redis`。用这些字段核对磁盘阈值、各成员视图与队列，以及恢复窗口的 Redis 和 outbox 曲线。

将同一个绝对路径分别填入采样计划的 `stopFile` 和发压计划的 `resourceStopFile`。采样计划另填独立的 `readyFile`，文件初始均为空缺。先启动 `capture`，待就绪文件出现后再启动发压器。

```sh
python3 -B tools/session-ledger-perf/resource-monitor.py capture "$RESOURCE_PLAN" "$EVIDENCE" "$RESOURCE_JSONL"
python3 -B tools/session-ledger-perf/resource-monitor.py report "$RESOURCE_JSONL" "$PHASE" > "$RESOURCE_OBSERVATION"
```

相邻档位共用一个边界采样。同一数据库按五秒区间 CPU 利用率连续达到 90%、同一池在 30 秒内每次采样达到 90%，或数据文件系统的可用字节到达 `minFreeBytes` 时，采样器保存触发位置并写入包含本轮 ID 的停压文件。发压器停止调度、回收在途请求，保留 `resource_limit`、触发档位、触发时间和已发起的记录。经核对已达目标负载且有至少 60 秒连续到达证据的停压档记录为失败。证据不足时仍保留已确认的资源触发细节，档位容量判定待验。GR 多数派和安全断言由现场监控触发停压。

`report` 的 `mysqlNodes`、`pools` 和 `resources` 可用于同一 `runId`、`phase` 和窗口的目标侧观察文件。冷缓存场景复位应用后，在放行冷启动信号前重新启动采样器，使用新的采样输出及就绪路径，`firstPhase` 填本次冷启动测量档。两次采样期间使用同一未创建的停压路径。

### 权威认证的调用方计时

候选 B 中 Gateway 和资源服务自行构造 HTTP 客户端。需要调用方原始事件时，可在隔离压测进程上使用 [JFR 观察器](./authority-observer/README.md)。观察器单独挂载到已验收的应用包，Gateway 按实际订阅计时，资源服务与 BFF 按各自同步调用计时。导出的 AT `access` 数组可直接填入目标侧 `authority` 字段，BFF 命令另行导出。

### MySQL 只读快照

候选 Auth 库可用下列只读快照核对主从、持久性和各通道的 outbox 待处理数、到期数和最老年龄。`oldestAgeMs` 从创建时间起算，包含未来任务。`oldestOverdueMs` 仅计算当前账本已到期的待办或过期租约，分别以 `available_at`、`lease_until` 为准，无到期任务返回 `null`。采样 SQL 和解析器应配套部署。观测账号只授予所需只读权限。每次运行输出多行 JSON。

```sh
mysql --login-path="$PERF_MYSQL_LOGIN" --database="$PERF_AUTH_DB" \
  --batch --raw --skip-column-names < tools/session-ledger-perf/mysql-observe.sql > "$MYSQL_SNAPSHOT"
```

### V8 历史容量快照

`mysql-outbox-capacity.sql` 保留历史统计口径。新增 `pastLegacyWindow` 为本代已完成且超过 365 天的记录数。`eligible` 只扣除直接关联根中无截止或未满 365 天的记录，`eligibilityVerified` 固定为 false。它是该窗口的初筛上限，未验证完成证明、较长期限、确认、操作及其余引用。现场还要以[完整盘点](../security-storage/auth_retention_inventory.sql)和应用预演复核。不能用此数计作可删空间或清理吞吐。

在专用隔离库按成员单独运行 [mysql-outbox-capacity.sql](./mysql-outbox-capacity.sql)。它会全表扫描，仅用于容量核对，放在发压窗口之外。账号需要读取 Auth 控制表、outbox 和 context 的查询列及表统计信息。缺失当前控制行时无输出，不能按零行验收。

```sh
mysql --defaults-extra-file="$MYSQL_OPTIONS" --batch --raw --skip-column-names "$AUTH_DATABASE" \
  < tools/session-ledger-perf/mysql-outbox-capacity.sql
```

表和索引字节按物理总行数摊分，空表的 `bytesPerRow` 为空。上一完整 UTC 日新增数、已完成超过 365 天仍受关联上下文保护的数量、通过旧期限及直接根检查的候选上限均按当前账本统计。候选数不代表密文已校验或已删除。用多日代表性日增量 × 365 × 实测每行字节估算各成员的基础空间，另计滞留、碎片、日志、迁移及磁盘余量。清理窗口单独核对期初候选、新到期、实际删除和期末候选。

### 审计积压恢复

隔离窗口开始时记录数据库 UTC 时间 `ISOLATED_AT_UTC`。恢复审计下游前，针对该时点以后进入 Auth 审计队列且仍待处理的任务冻结一批。`AUDIT_BATCH` 指向本轮专用私有目录中的新文件，工具以 `0600` 保存本批事件 ID。指定指向当前主节点的 MySQL 登录路径或 `--mysql-option-file` 配置文件，通过同一个只读连接查询 Auth 和 Security 两库。配置文件使用当前用户所有的 `0600` 文件。观测账号只需读取 `auth_security_control` 的当前账本信息、`auth_security_outbox` 的任务索引列和 `fw_security_event.event_id`。账号使用 MySQL 8.4 的 `caching_sha2_password` 时，选用支持该插件的 `mysql` 客户端。本机演练用 MySQL 镜像自带客户端和私有 CA 验证了 TLS 服务端身份。

```sh
python3 -B tools/session-ledger-perf/audit-recovery.py --login-path "$PERF_MYSQL_LOGIN" \
  --auth-database "$PERF_AUTH_DB" --security-database "$PERF_SECURITY_DB" \
  freeze "$AUDIT_BATCH" --since-utc "$ISOLATED_AT_UTC" > "$AUDIT_FREEZE_PROOF"

python3 -B tools/session-ledger-perf/audit-recovery.py --login-path "$PERF_MYSQL_LOGIN" \
  --auth-database "$PERF_AUTH_DB" --security-database "$PERF_SECURITY_DB" \
  sample "$AUDIT_BATCH" >> "$AUDIT_RECOVERY_JSONL"
```

`freeze` 输出批次摘要、原批数量和冻结时已落库数。零积压时返回数量 `0`，现场按 P02 记录下界。恢复后按采样节奏重复 `sample`，保留与恢复起点同一 UTC 时间线上的证据。`done` 是 Auth 已确认任务数，`persisted` 是安全中心至少有一行的事件数，`duplicateReceipts` 计多余的落库行。`complete` 要求原批每项均完成且各落库一次。压测中持续入队的新任务通过 MySQL 总量快照跟踪。P05 结合实际恢复时间核对 15 分钟门槛及身份安全结果。测试结束后删除私有批次文件，保留脱敏的冻结与恢复统计。

### 汇总验收档位

将需要比较的档位登记到一个 campaign JSON，路径相对于 campaign 文件。比如两次峰值/恢复观测登记到同一个 `windows` 数组；同一 run 和 phase 只能登记一次。A/B 两轮按实际顺序填写，引用各版的相同阶梯，保留原始档位。

```json
{
  "windows": [
    {"id": "peak_b", "kind": "peak", "client": "b.jsonl", "phase": "measure", "target": "b-target.json"}
  ],
  "baselineRounds": []
}
```

`kind` 使用 `baseline`、`peak`、`burst`、`refresh`、`cold`、`outbox` 或 `recovery`。A/B 轮定义形如 `{"order":"AB","A":["old_low","old_high"],"B":["new_low","new_high"]}`，下一轮使用 `BA` 和新的运行证据。

集中 RT 档报告 `concentratedRefreshPool`。工具检查独立池的尝试数与计划一致，且成功响应使用新 RT。旧的运行记录仍可用于检查到达率和延迟。集中池及其后续恢复的完整证据以带本轮独立池调度记录的运行验收。

为突发、集中 RT 和冷缓存的恢复档填 `after`，引用同一轮次中紧邻的压力档 ID。使用完整的 5、4、5 分钟恢复档，汇总器按各自产生的测量边界检查末尾两分钟的流量、错误和资源预算，以及连续五秒采样上的三个 GR 成员视图。末点还要求同一主节点读回 `REQUIRED` 和三个为零的身份计数。`recovery` 汇总按 3 次突发、1 次集中 RT、3 次独立冷启动验证恢复覆盖。审计积压按原批恢复证据验收。 [原批恢复取证](#审计积压恢复)

把两版校准实测的每次共有业务操作平均 Gateway 到达数填入 `baselineCalibration.gatewayPerOperation`。需要补测时，在 `extraGatewayQps` 填两个相邻档位间的补测目标。下方是配置格式示例，数值来自示例输入。可将同一份校准对象另存为 JSON，通过 `node assess.mjs --baseline-ladder CALIBRATION_JSON` 导出两版共用的 `operationsPerSecond` 及各自的 `expectedGatewayQps`。对照中的两轮使用同一份校准对象，并保存实测校准证据。

```json
{
  "gatewayPerOperation": { "A": 1.125, "B": 1.25 },
  "extraGatewayQps": [95, 105]
}
```

验收逐档核对计划发起数和服务端实际到达。每版从最低登记档开始，测到首个明确失败档或共同的 200 QPS 计划上限。只测到稳定的低档时，报告已测成功吞吐，容量结论保持 `pending`。首个失败档的发起速率给出上界，最后稳定档的成功吞吐给出下界。`ratio` 保留两版最高稳定档的实测比值，`ratioBounds` 给出已测范围下可判定的比值区间。两轮都能确认区间下界达到 90% 时通过。区间上界低于 90% 时判失败，区间跨越门槛时按相邻档补测。稳定到计划上限时，同时报告该范围内的结果和已测容量下界。

输出还包含逐档到达率、错误率、负载配比、资源余量，以及峰值和三次或更多突发的原始样本合并分位数。P05 同时核对观测来源、最终制品、GR/身份回归、outbox 恢复及资源清理。

## 本机容量实验

使用独立空的 MySQL 8.4 测试实例。测试连接 URL 的库名为 `ingot_ledger_test`，按 Auth 测试夹具提供 `LEDGER_TEST_JDBC_URL` 和 `LEDGER_TEST_JDBC_PASSWORD`。测试会新建随机库并删除该库，实测 10 万会话的表与索引约 1.38 GiB，另需日志、临时文件和磁盘余量。仅在专用测试库运行这一档。

```sh
LEDGER_TEST_CAPACITY=true ./gradlew :ingot-service:ingot-auth:ingot-auth-provider:test \
  --rerun --tests '*LedgerLocalCapacityIntegrationTest' --info
```

测试使用首装的停写投影设置，合成授权不包含 BFF 操作。造数和测量后各输出一次 `authority-inventory`，核对有效会话、AT 和 RT 索引、已消费 RT、待处理身份任务与零投影。每次保存授权都会增加身份任务。这里不运行投递或清理工作者，不能把这些待办按已投递审计估算。

测试以合成身份写入 Auth 实际账本，按计划时刻至返回统计读取和轮换的时延，失败直接使测试失败。先测单池，再重建三次池，最后在同一 JVM 的三个和两个独立连接池上叠加轮换。通过 `authority-local` 核对分位数和样本数。测试默认使用 standalone 和本地合成授权，无法替代三节点 GR 的 HTTP 往返、登录、切换或正式流量验收。

同一批样本另输出 `authority-timing`，按 stage、读或轮换、池数和速率分组。三个 part 都使用单调时钟，以微秒报告 P50、P95 和 P99。

- `dispatch` 从计划到提交，反映发压线程的调度滞后。
- `queue` 从提交到工作线程开始执行，包含执行器调度开销。
- `execution` 从工作线程开始执行到本次调用和断言结束，包含借连接等待。轮换包括保存后验证旧、新 RT 的两次额外查询。

单个样本的三段之和等于原始端到端耗时。分位数分别计算，不相加。某阶段第一次工作线程失败会立即输出 `authority-failure`，包括实际失败时刻距本阶段起点的毫秒数、排队及执行时间、连接池序号、占用、上限、等待线程与异常类型。最终仍按原异常判失败。采样没有记录 SQL 或业务参数。服务实际池的计时边界见[Auth 数据源耗时](../../databases/auth/README.md#auth-数据源耗时)。

排查缩减池数后的等待时，可单独跑三组连接预算对照。24 个调用线程不变，每秒 1667 读加 111 次轮换，每组 30 秒，三轮按 ABC、BCA、CAB 排列。A 为三池各 8，B 为两池各 8，C 为两池各 12。每组从新连接池直接接流，共用同一 MySQL 和 10 万会话，RT 不重复。`authority-pool` 分池输出活跃峰值、借用数、等待次数和累计等待毫秒，包含建连等待。多线程的累计等待可能高于墙钟时间。该对照不改变应用连接配置。

```sh
LEDGER_TEST_CAPACITY=true LEDGER_TEST_POOL_BUDGETS=true \
  ./gradlew :ingot-service:ingot-auth:ingot-auth-provider:test --rerun \
  --tests '*LedgerLocalCapacityIntegrationTest.comparePoolBudgets' --info
```

若需在同一个隔离测试库复测 P02 到达量，单独启用长测。额外预留造数和收尾时间。三次新建连接池各跑 3 分钟，每秒 100 读加 5 次轮换。三个池一起稳态 30 分钟，再跑三轮 200 读加 10 次轮换各 4 分钟，每轮后回到 100 读加 5 次轮换 5 分钟。最后 100 读加 20 次轮换 1 分钟，再恢复 4 分钟。总计划 71 分钟、498000 读、25800 次轮换。所有 RT 都来自夹具，按阶段单调推进，每个只用一次。初始合成凭据时限仅在该长测设为 3 小时。

```sh
LEDGER_TEST_CAPACITY=true LEDGER_TEST_CAPACITY_MIXED=true \
  ./gradlew :ingot-service:ingot-auth:ingot-auth-provider:test --rerun \
  --tests '*LedgerLocalCapacityIntegrationTest.measureMixedLedgerTraffic' --info
```

`authority-phase` 及 `authority-complete` 给出阶段和实际总耗时。长测和连接预算对照在本地调度器上每 5 秒输出一组 `authority-sample`，包含计划秒数、实际取样毫秒和各池的在用、上限及等待数。最后一次在该段请求全部返回后取样。外部采样和本地调度时间要分开核对。该测试只调 Auth 服务进程内的账本方法，不含协议处理、浏览器、挑战、组织切换或真实授权端点。首次 HTTP 预检出现 412 仍按 P02 停止。不得将此结果计入正式 A/B 或站点门禁。

使用专用的三成员单主 GR 集群做相同的进程内对照时，将 `LEDGER_TEST_JDBC_URL` 指到该测试集群的 Router 读写端口，仍使用专用的 `ingot_ledger_test`，并切换至该测试库的凭据。在上述长测命令显式增加 `LEDGER_TEST_CAPACITY_GR=true`。初始化和每次账本操作都执行 GR 守卫，造数结束和全场结束各检查一次三成员在线、当前为主库和 10 万有效会话。预留三份数据、复制及二进制日志空间。只在已经隔离的测试集群创建和删除随机库。该模式也可用于短测和连接池对照。请勿在正式集群或已有业务库上使用。

### 清理容量和工作者降容

在上述专用隔离库上单独执行。每项新建随机库并在结束后回收。测试使用临时数据，按数据库时钟与实际 60 秒固定延时跨过各轮截止。前两项并发调度三名工作者，中途撤下一名，分别用缺省一批和显式六批核对每分钟到期 300、300、300、600、1200 行时的提交、保护记录与前台读取。第三项验证普通凭据和回执的单批边界。第四项直接预置 1300 条到期回执，等于每秒 20 条持续 65 秒的到期量，对照两个工作者各六、七批与单工作者十批的上限。该项不等待真实时钟。预留约 20 分钟，不能代替现场吞吐验收或授权更改实际保留期。

```sh
LEDGER_TEST_RETENTION_LOAD=true ./gradlew :ingot-service:ingot-auth:ingot-auth-provider:test --rerun \
  --tests '*LedgerRetentionIntegrationTest.threeWorkersDrainReceiptsAfterAWorkerLossAndBursts' \
  --tests '*LedgerRetentionIntegrationTest.optionalBatchesCatchUpDuringWorkerLossAndBursts' \
  --tests '*LedgerRetentionIntegrationTest.scheduledCleanupKeepsUpWithNewDeadlinesAndPreservesForegroundReads' \
  --tests '*LedgerRetentionIntegrationTest.outboxCapacityAfterSixtyFiveSecondsAtTwentyPerSecond' --info
```

对照三成员单主 GR 时，把专用测试库连接和身份切换至 Router 读写入口，并另设 `LEDGER_TEST_RETENTION_GR=true`。两项工作者实验各自在开始和结束核对主库及三名在线成员，执行每笔物理事务时重新校验主库、落盘和本代控制记录。观察 `RETENTION_RATE` 的扫描轮次、工作者、批数、实际清理量和到期积压，`RETENTION_READ` 为并行读取样本，`RETENTION_DONE` 表示最终对账通过。`RETENTION_LIMIT` 单列固定到期量下的轮后积压。单批压力档需保留积压证据。

### 年度空间和理论清理上限

将 [V8 快照](#v8-历史容量快照)的单个非空 JSON 和假设文件交给年度容量估算工具。假设文件示例为 `{"rates":[1,2,5,10],"freeFraction":0.30,"workers":[1,2,3]}`。rates 是平均每秒写入的 outbox 行数，workers 是同一主库上独立执行保留清理的 Auth 实例数。先按业务事件实测任务放大倍数，不能直接填 Gateway QPS。

```sh
node tools/session-ledger-perf/capacity.mjs "$SNAPSHOT_JSON" "$ASSUMPTIONS_JSON"
```

假设文件可选 `outboxBatches` 为 1–10 的整数，缺省 1。仅对照明确启用 `ingot.security.retention.outbox-batches` 的 Auth 实例。估算假定每批都能扫描并回收 100 行，忽略调度与事务耗时。各批共享最多 5 秒，短页、受保护记录和负载保护都可能降低实际速度。若批大小低于 100，这一上界还会进一步高估。不能据此自动提速或认定有余量。

模型按 365 天计算每个成员的 outbox 数据和索引。保留可用空间时按基础空间除以一减预留比例计算。默认按每实例每分钟最多一批、每批最多 100 条推算保留期满后的最小日积压增量，假定进入可清理状态的速度与新增速度相同。清理耗时、锁竞争、关联保护、实际载荷变化和其他表需另行评估。零增量只表示理论上限足够，不能据此放行。
