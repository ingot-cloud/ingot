# 默认分层编译下的首窗写入与 Auth Outbox 握手 EOF

2026-12-26，接续[第 16 轮](./16-latency.md)。后端 `main` 基线 `6ecf3dd7` 加既有未提交改动。前端 `b4160815` 加既有改动仅用于回归。本轮使用隔离容器、合成身份和临时服务。

## 结论与适用条件

[第 18 轮](./18-direct.md)已在关闭额外只读检查时复验直接接流，保留默认分层编译。另核对[本轮第 38 窗的读延迟尖峰](./18-direct.md#受限宽搜索读延迟尖峰)和受控 CPU 加压对照。

本机三场各 30 分钟，三节点共享一套 MySQL。每场发出并正确完成 18 万读，每节点 6 万读。逐笔验证 9000 次有序改名的版本和回显，最终版本与更新审计行数相符。共 54 万读、2.7 万写。零拒发、零失败、零错页和越界，撤销角色后 72 次请求均为 403。

首窗为定速发起后的前 30 秒，共 3000 读、150 写。下表为首窗**从计划时间到写完成**的 P95，单位 ms。直接接流均保留原有每节点 16 次边界检查。额外接流检查只发 GET，有独立计时。第 16 轮 C1 仅作历史对照。

| 场景 | 本轮改前直接接流 | 仅改业务后直接接流 | 本轮正式长稳 | 相对改前降幅 | 上轮 C1 |
|---|---:|---:|---:|---:|---:|
| 纯宽搜索 | 2569.23 | 2118.22 | 145.22 | 94.35% | 153.93 |
| 受限宽搜索 | 2938.86 | 1962.27 | 370.13 | 87.41% | 214.95 |
| 受限分页 | 未另测 | 未另测 | 168.21 | 不适用 | 76.96 |

业务改动单独带来的两次降幅为 17.55% 和 33.23%，直接接流仍有秒级积压。正式长稳还启用了 IAM 模板中的 JDBC 参数和隔离夹具的只读接流检查。受限宽搜索首窗写 P95 仍超过 200 ms 的写间隔，高于上轮 C1。正式长稳的各场常态读写延迟中位数均降低。全部结果是本机对照样本，不能把联合收益全部归给业务代码，也不能保证每个自然秒完成 5 次更新。

## 定位与改动

1. [阶段计时](./17-profiles.json)来自改前一次性诊断，采集超过 50 ms 的 PATCH，记录阶段耗时与 JVM 累计编译时间，正式运行前已移除计时代码。改前两场前三笔调用依次落到不同 JVM。纯宽搜索首次三笔的审计、锁成员与核对范围、旧值装配、字段决策、写后回显平均分别为 169、143、87、118、118 ms，受限宽搜索对应为 200、95、58、56、76 ms。下一组 8 条慢样本的审计均值仅 10、13 ms。阶段值包含调度、数据库和初始化时间，未单独计量 Jackson。
2. 同期节点 0 两个相邻 5 秒采样点的累计编译时间分别增加 4.38、4.79 秒，三实例和同机数据库争用 CPU。编译计时来自 JVM 计数器，不能按等量请求耗时相加。前一写完成才能用新版本发下一笔，改前等待 P95 达 2369、2739 ms。数据库采样未见行锁等待增加，完整授权依赖汇总仍约每笔 1 次。
3. [审计写入器](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/audit/AuthorizationAuditWriter.java)在类初始化时绑定已有审计记录器，提前解析白名单和初始化 JSON 模块。事务内保留字段过滤和原子写入。[范围服务](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/authorization/evaluation/ResourceScopeAccessService.java)通过同一次授权判定取得操作范围，省去先准入再独立取视图。[授权求值](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/authorization/evaluation/AuthorizationEvaluator.java)在同一次准入中只查一次强制改密状态，写前、锁内和回显仍分别检查。
4. [成员更新](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/organization/MemberProfileCommandService.java)只需投影后的旧名称和头像。[旧值投影](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/organization/MemberQueryService.java)省去租户更新前的登录信息和整套操作提示装配，使用实际查看者、目标、字段策略和掩码。真实部门、写字段、范围、完整决策版本、乐观锁以及更新后详情仍走原检查。平台资料路径、外部接口、表结构、缓存和搜索 SQL 无变化。

## 方案对照与长稳证据

[逐窗原始数据](./17-tiered-performance.jsonl)包含 13 场 60 秒短测和 3 场长稳，共 206 窗。首窗保留每次写入的调用和等待微秒数，两者逐笔相加后取分位数。[资源摘要](./17-tiered-resources.json)含额外 GET 次数、耗时、每节点 CPU、堆、等待与数据库采样。三个正式场次各通过 `jcmd VM.flags -all` 核对三节点，结果均为 JVM 默认 `TieredCompilation=true` 和 `TieredStopAtLevel=4`。没有提前发送 PATCH，没有跳过首窗，也没有改变定速与过载停止规则。

短测各 6000 读、300 写，均通过。表中延迟单位 ms，数值仅反映该次样本。除两次 2 / 2 对照外，每节点过滤查询总上限和全范围搜索上限均为 3 / 3。第一版包含提前初始化、旧值精简和范围同次求值，最终版再去掉同一准入内的重复改密查询。

| 记录名 | 方案 | 首窗读 P95 | 首窗写 P95 | 首窗写等待 P95 |
|---|---|---:|---:|---:|
| baseWide | 改前纯宽搜索 | 312.33 | 2569.23 | 2369.25 |
| baseSearch | 改前受限宽搜索 | 481.67 | 2938.86 | 2738.88 |
| wideTwo | 改前纯宽搜索 2 / 2 | 358.70 | 892.77 | 692.79 |
| liteWide | 第一版纯宽搜索 | 370.83 | 2067.60 | 1867.61 |
| liteSearch | 第一版受限宽搜索 | 435.55 | 2574.59 | 2374.60 |
| jdbcSearch | 第一版受限宽搜索加 JDBC 参数 | 424.73 | 1967.84 | 1767.86 |
| liteTwo | 第一版受限宽搜索 2 / 2 | 783.70 | 802.46 | 602.47 |
| readySearch | 第一版受限宽搜索加 408 次分页、24 次详情 | 205.12 | 725.86 | 525.87 |
| pairSearch | 同上，改为 816 次首页和末页、24 次详情 | 294.39 | 807.92 | 607.93 |
| detailSearch | 第一版受限宽搜索加 408 次分页和 408 次详情 | 252.26 | 480.78 | 280.79 |
| bothSearch | 同上，加 JDBC 参数 | 252.66 | 416.55 | 216.57 |
| coldWide | 最终版纯宽搜索直接接流 | 306.25 | 2118.22 | 1918.24 |
| coldSearch | 最终版受限宽搜索直接接流 | 428.27 | 1962.27 | 1762.29 |

减少查询并发会牺牲读取，保留原预算。只增加组分页检查从 9.27 秒延长到 17.11 秒，写延迟没有进一步改善。选择分页和成员详情各一次，覆盖不同的代码路径。正式批次为 wideFinal、searchFinal、scopeFinal。下表按此顺序排列。

| 场景 | 额外 GET 计时 s | 首窗读 P95 | 首窗写等待 P95 | 首窗写调用 P95 | 首窗写 P95 / P99 / 最大 | 后 59 窗最差写 P95 |
|---|---:|---:|---:|---:|---|---:|
| 纯宽搜索 | 15.905 | 133.95 | 5.00 | 116.56 | 145.22 / 274.80 / 374.23 | 48.72 |
| 受限宽搜索 | 16.463 | 218.48 | 170.15 | 176.97 | 370.13 / 505.64 / 516.24 | 133.25 |
| 受限分页 | 1.240 | 90.02 | 5.05 | 113.89 | 168.21 / 442.15 / 509.43 | 43.57 |

180 个窗口中，179 个窗口的写 P95 低于 200 ms。仅受限宽搜索首窗高于该值。此处使用计划写间隔做对照，不新增 SLA。

每窗 P95 的中位数与[上轮长稳](./16-latency-performance.jsonl)对照。含排空的实际吞吐接近计划 100 QPS，独立有序写每秒计划 5 次。窗口末在途不计为失败，最终全部排空。

| 场景 | 读 P95 中位 C1 → 本轮 | 写 P95 中位 C1 → 本轮 | 最差读 P95 | 耗时 s / QPS | 末页改名 / 恢复可见 | 最大在途 / 连接等待峰值 |
|---|---|---|---:|---|---|---|
| 纯宽搜索 | 89.51 → 79.86 | 51.40 → 40.44 | 133.95 | 1800.060 / 99.997 | 4738 / 4769 | 8 / 1 |
| 受限宽搜索 | 100.53 → 87.28 | 55.96 → 43.88 | 427.45 | 1800.059 / 99.997 | 2400 / 2405 | 15 / 3 |
| 受限分页 | 62.33 → 54.40 | 42.09 → 34.34 | 90.02 | 1800.036 / 99.998 | 2401 / 2403 | 13 / 0 |

三节点合计 CPU 时间折算平均约 0.52、0.57、0.52 核，MySQL 分别为 5.59、6.21、3.59 核。分页 SQL 均值 50.91、56.21、32.16 ms，堆采样峰值 160、163、158 MiB。采样未见行锁等待和磁盘临时表增加。受限宽搜索第 38 窗读 P95 为 427.45 ms、写 P95 为 133.25 ms，短时连接池等待峰值为 3。同期单次宿主压缩页数增量峰值 72036，另有 CPU 负载上升，相关性不足以单独判定根因。后续窗口恢复，没有持续积压。

## Auth Outbox 握手 EOF

[隔离实验与历史时间线](./17-outbox.json)只记录时间、计数和错误类型。问题出在本机 Docker Desktop 29.9.3 发布端口的转发链路。JDBC 连到宿主回环端口后，虚拟机内 vpnkit 转发器需要再次连接目标 MySQL 的 3306 端口。短连接集中释放后，这一跳暂时分配不到可用源地址和端口，日志为 `connect: cannot assign requested address`。前端 TCP 连接已接受，驱动等待 MySQL 初始握手时遇到 EOF。事务扫描无法进入数据库，多个消费通道一起延后，超过即时任务回调的 5 秒等待。

- 通过宿主 Docker 后端的测试容器 ID、端口映射添加与删除时间，限定虚拟机控制台中同一容器地址的匹配窗口，避免复用 IP 串案。第 15 轮隔离库记录 12 次同类转发失败。第 16 轮库映射有效期为 09:24:41 至 09:30:08 UTC，记录 24 次，其中 09:25:31 和 09:27:20 两批首错与本地 17:25:31 和 17:27:20 的调度异常对齐。历史证据仅覆盖这些时段。
- 对照只使用自建临时 MySQL 8.4.13，Connector/J 8.3.0。保留一条控制连接，另一个串行循环按约 2.8 ms 间隔建连、向 MySQL 核对该连接的来源端口并关闭，首次异常立即停止批量建连。单独每秒探一次恢复，最多 65 次。累计 45 次 JDBC EOF，按时间顺序与 45 次转发失败一一对应，转发日志早约 1.1–14.4 ms。
- 第一轮紧接旧积压测试的 4543 次建连。又成功短连 6132 次后遇到 SQLState `08S01`、最内层 `EOFException`，连同恢复探测共 11 次失败，11.19 秒后恢复。第二轮等待先前连接释放后独立复测，成功短连 10578 次，含保留连接共观察到 10533 个不同源端口，范围 55000–65535，共 10536 个可能取值。出现 34 次失败，34.57 秒后恢复。观察到的端口范围不代表所有环境的系统配置，去重数也不等于同一时刻处于 TIME_WAIT 的连接数。
- 两轮在握手失败时，已有连接与容器内 TCP 直连均成功执行 `SELECT 1`。直连采样时仅 2 个会话，实例累计峰值 9，上限 380。达到连接上限错误、异常连接中断、容器重启和 OOM 均为 0。短连密度、转发源端口范围、报错点和自行恢复共同支持转发端临时源端口耗尽。没有修改宿主网络、MySQL 配置或业务重试策略。

### 修复与复验

[即时任务测试](../../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/test/java/com/ingot/cloud/auth/ledger/LedgerOutboxSchedulingIntegrationTest.java)沿用上轮的 Druid 池，完成状态轮询也复用同一池。[积压对照](../../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/test/java/com/ingot/cloud/auth/ledger/LedgerClusterClaimsIntegrationTest.java)每种领取模式独立使用上限为 8 的池，三名消费者各用自己的账本，退出后再关池。刻意使用独立连接的锁竞争测试未改。没有放宽领取、单次执行、完成时限和即时回调断言。

| 场景 | 第一次隔离对照 | 改后 |
|---|---:|---:|
| 两组各 600 条，含建库、清理、状态检查的 MySQL Connections 增量 | 4543 | 32 |
| 普通领取 600 条，ms | 4471 | 2700 |
| 集群领取 600 条，ms | 1808 | 1097 |

即时任务普通模式连跑三批、集群模式一批，每批各 1000 条，全部 DONE 且 attempts 为 1。提交至身份查询 P99 依次为 11、11、10、8 ms，池内创建连接 3、4、4、4 条，全流程新建 15、16、16、17 条。首次失败与持续失败退避两个故障注入用例通过。对同类问题，先区分连接池等待、服务端连接上限和 Docker 转发失败，再结合端口映射有效期与握手错误核对。勿在共享开发实例重放密集短连接。

## 整体回归

- JDK 21，仓库 Wrapper 强制执行 25 个模块的测试任务，`ingot-data-redis` 无测试源码。主套件 2732 项中 2720 项直接通过，零失败和错误。IAM 1674 项含 3 个条件方法，Auth 345 项含 9 个条件方法。按测试类与方法逐项核对另外执行的 XML，12 个条件方法全部补齐。重复执行和参数展开不重复计入主套件。
- IAM 专项 916 项通过。含授权求值 41、操作能力 2、读请求上下文 10、成员仓储 17、过滤许可与配对 3、SQL 防火墙 822、字段求值 13、命令装配 2、审计值 5、MySQL 字段编辑 1。加强[授权测试](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/authorization/evaluation/AuthorizationEvaluatorTest.java)中强制改密、开通撤销、完整版本依赖不可用时的成员修改范围判定，并在 HTTP 测试核对隐藏字段、写入拒绝、更新前后名称白名单与审计条数。
- 主套件含真实 Chrome 的角色和用户组流程、账号故障并发 32 项、加密模块 29 项、Nacos 6 项、组复制 3 项、Outbox 切主 1 项。正常移交与原节点崩溃两次场景，租约到期至接管分别为 56、1069 ms，到完成为 206、1099 ms。崩溃场景慢于上轮，测试完成且未见握手 EOF。
- MySQL 身份结构 31 项、初装契约 1 项、六库结构指纹、IAM 工具 26 项、部署预检 19 项、Redis 盘点 4 项、Node 性能工具 15 项、密钥及部署工具 30 项通过。临时实例按容器 ID 校验后回收。
- 前端 Node 22.17.0、pnpm 10.12.4。前端 `pnpm check` 与 `pnpm build:apps` 通过，含 Vitest 1402 项和 Node 43 项。构建仍有动态分包等警告。还原工具自动移除的 11 行组件声明，前端工作树与开始一致。

| 条件方法 | 结果 |
|---|---|
| P5 的 5 个方法 | 含两种投影对照，展开 7 项通过 |
| IAM 的 3 个方法 | 100 个租户各 1000 人，20 和 100 并发各 60 秒。67467、85092 次请求，零错误，P95 为 24.51、111.01 ms。成员上下文与每页 20 条分配的 P95 为 14.03、12.61 ms。大组另列 |
| Outbox 的 3 个方法 | 新建环境中即时任务 1000 条，P99 为 10 ms，池内新建 3 条连接。600 条积压普通与集群领取耗时 2677、1498 ms。空闲与未来任务各 65 秒，单节点 SQL 从 1151、1151 次降到 90、90 次，三节点从 3454、3451 次降到 270、265 次 |
| Auth 容量 1 个方法 | 10 万在线身份，单池每秒 1667 读，P99 为 6.764 ms。三池混合每秒 1667 读加 111 刷新，P99 为 12.527、64.938 ms。两池对应为 12.724、62.126 ms。账本库 SQL 摘要丢失计数为 0 |

### 历史查询

[未过滤深分页与完整会话](./10-deep.md)共 28 组测量，零错误，连接等待峰值 0。租户第 400、4000 页在 5 QPS 下 P95 为 142.44、142.54 ms。100 QPS 下完整会话能力、初始化和组列表为 15.36、16.92、11.84 ms。列表含首组成员在 20 QPS 下为 39.90 ms。

[原固定词与角色](./15-stability.md#历史路径与无匹配回归)共 10 类，各测三轮，不叠加写入。未启用接流检查、额外 JDBC 参数或 C1 限制。下表为三轮 P95 中位数，单位 ms。20 和 100 QPS 计时口径不同。

| 场景与总量 / 搜索 | 宽搜索 | 窄搜索 | 无匹配 | 小权限范围 | 50% 范围 | 范围带搜索 | 小范围带搜索 | 小组搜索 | 小组范围 | 小组组合 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 单进程 20 QPS 12 / 6 | 67.32 | 56.55 | 30.70 | 52.12 | 59.13 | 65.69 | 60.72 | 40.21 | 39.71 | 39.49 |
| 单进程 100 QPS 12 / 6 | 74.64 | 53.42 | 21.16 | 41.53 | 56.16 | 71.71 | 59.39 | 14.42 | 15.51 | 15.69 |
| 三进程 Druid 100 QPS 3 / 3 | 80.83 | 59.41 | 20.90 | 48.65 | 60.50 | 80.63 | 65.93 | 14.49 | 16.51 | 16.19 |

[90 组逐轮数据](./17-filter-regression.jsonl)中，20 QPS 的 30 组无错误，两个 100 QPS 场景各完成 12000 读，零拒发、零错误。相对[上轮](./16-filter-regression.jsonl)，无匹配搜索 P95 从 29.77、20.26、21.53 ms 变为 30.70、21.16、20.90 ms。Druid 的宽搜索从 85.86 降至 80.83 ms，受限搜索从 75.67 升至 80.63 ms。这些分时短测存在波动，不能据此认定变化由单项改动导致。

## 复现与回退

沿用[第 16 轮负载与判定](./16-latency.md#实验口径)。JDK 21，三个 IAM HTTP 子进程共用 MySQL 8.4.13，10 万成员、8 个读身份、17 个宽词，受限身份分奇偶两个部门。每节点 Hikari 8–64，InnoDB 缓冲池 128 MiB。只在临时测试进程设置堆、处理器、GC 和 MySQL 分配区。下列两个测试开关默认关闭，正式站点和部署模板未调整。

- [节点启动器](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/live/GroupReadCluster.java)的 `IAM_GROUP_NODE_JDBC` 只给子节点增加 [IAM DEV 模板](../../../../../../nacos/DEV_GROUP/in-service-iam.yml)已有的语句缓存、结果元数据缓存、本地会话状态与超时参数。没有开启服务端预编译。
- [接流检查](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/live/GroupReadTraffic.java)的 `IAM_GROUP_RW_READINESS` 在常规边界检查后按节点并行、节点内串行使用测试身份。搜索场景每节点 136 组分页和详情，共 816 次 GET。无搜索场景每节点 8 组，共 48 次 GET。检查分页命中、来源、范围以及被修改成员的原始版本 0 与名称。最多等待 60 秒，任何错误或超时都使测试失败。完成后[压测入口](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/live/TenantLiveMySqlHttpTest.java)才启动定速器。定速期间必须另外观测到改名与恢复。
- 这套只读检查依赖隔离测试数据。部署若考虑类似做法，须选择有授权的专用探针身份与合成数据，核算流量和启动成本，逐实例接流。未配置额外探针时参考直接接流结果，不能直接把夹具身份或重复 GET 写进生产健康检查。

后端根目录用仓库 Wrapper、离线缓存和本机镜像运行，每次使用新库。

~~~sh
work=$(mktemp -d) || exit 1
cat > "$work/local.gradle" <<'EOF'
allprojects {
    tasks.withType(Test).configureEach {
        if (project.name == "ingot-iam-provider") {
            maxHeapSize = "1792m"
            maxParallelForks = 1
            environment '_JAVA_OPTIONS', '-Xmx384m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC'
            testLogging.showStandardStreams = true
        }
    }
}
EOF
unset IAM_GROUP_RW_OBSERVE IAM_GROUP_RW_LARGE_POOL IAM_GROUP_FILTER_DRUID
unset IAM_GROUP_NODE_PROCESSORS IAM_GROUP_FILTER_SKEW IAM_GROUP_NODE_C1
export IAM_GROUP_NODE_JDBC=true IAM_GROUP_RW_READINESS=true
result=0
for scenario in WIDE SCOPE_SEARCH SCOPE; do
  IAM_TENANT_LIVE_MYSQL_HTTP_TEST=true IAM_GROUP_READ_BENCHMARK=true \
  IAM_GROUP_FILTER_BENCHMARK=true IAM_GROUP_FILTER_NODES=3 \
  IAM_GROUP_RW_SCENARIO="$scenario" IAM_GROUP_RW_SECONDS=1800 \
  IAM_GROUP_RW_MYSQL_ARENAS=4 INGOT_IAM_GROUP_FILTER_CONCURRENCY=3 \
  INGOT_IAM_GROUP_SEARCH_CONCURRENCY=3 \
  ./gradlew --offline --max-workers=3 --no-build-cache --init-script "$work/local.gradle" \
    :ingot-service:ingot-iam:ingot-iam-provider:test --rerun \
    --tests '*TenantLiveMySqlHttpTest.largeGroupReadBenchmark' > "$work/$scenario.log" 2>&1 || result=1
done
echo "$work"
test "$result" -eq 0
~~~

两个开关均设为 false、时长改 60 秒可复验最终代码直接接流。历史阶段计时与试验性检查组合只保留数据。Auth 隔离复验沿用[第 16 轮](./16-latency.md)的测试环境与变量，增加执行 `LedgerClusterClaimsIntegrationTest.compareThreeConsumersUnderBacklog`。

回退接流与 JDBC 对照只需关闭测试开关。业务代码可按本轮修改分别回退，Auth 连接复用仅作用于测试。无需表迁移、清理 Redis 或轮换密钥。保留项目默认并发 12 / 6，三实例 3 / 3 仅适用于本机本负载。多写者、真实网关、偏流与独立数据库资源仍需目标拓扑复验。[独立发布与性能门禁](../../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance)继续保留，L07-P 未关闭，状态保持 `validating`。
