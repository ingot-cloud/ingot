# 三实例首窗写入与 Auth 即时任务复验

2026-12-26，接续[第 15 轮](./15-stability.md)。基线为后端 `main` 的 `6ecf3dd7` 及上轮未提交改动，前端 `b4160815` 和已有改动只用于验证。本轮仅使用新建的隔离数据库、合成数据与临时服务。

## 实验口径

三个独立 IAM 测试 JVM 各自通过 Hikari 池访问同一个 MySQL 8.4.13 容器。发生器、节点、容器共用 12 核、24 GiB 主机，HTTP 走环回。每场重建 10 万成员的组、12250 个直接绑定和两个重叠的 10 万人部门。集群合计每秒 100 次读，另有单写线程每秒 5 次 PATCH。按计划时间计时，逐次等待上一个版本完成再发下一个版本，保留所有排队时间。开跑前沿用原有只读边界检查，没有用写请求预热。

- [读写夹具](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/live/GroupReadTraffic.java)轮换 8 名普通用户、3 个节点和 17 个高命中子串。WIDE 为全范围宽搜索，SCOPE_SEARCH 在单部门可见一半成员的范围内宽搜索，SCOPE 为同范围不带搜索的分页对照。不同部门的可见范围互斥。拥有者在三个节点轮换更改最后一名成员的姓名，使其交替命中和移出搜索结果。按重叠写入区间核对总数、顺序、来源和内容。写侧核对版本、返回值和审计数，撤权后各节点每名查看人必须返回 403。
- [定速器](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/live/GroupReadLoad.java)每 10 ms 安排一次读，每 200 ms 安排一次写，30 秒一窗，跨窗不排空。最多 192 个在途读，任一拒发、已发失败、错页或提前停止都计失败。连续两窗有拒发、已知错误或完成不足计划 95% 即停。未开延长观察模式，未补发。排空时间计入整场吞吐。
- 从单笔原始计划时间到写线程开始执行为等待时间，之后到 PATCH 响应解析和断言完成为调用耗时。写总耗时仍从计划时刻起算。各分位数独立计算，不能将两个 P95 相加。首窗 150 笔按计划顺序保留等待和调用耗时，微秒值向下取整，其余窗口保留汇总。表中延迟均为毫秒，常态数值用 60 窗分位数的中位数，最差窗取最大值。各场分时运行，背景负载存在差异。
- [逐窗数据](./16-latency-performance.jsonl)顶层堆和 GC 属于发生器，runQps、runSeconds 为整场值。[资源摘要](./16-latency-resources.json)记录各节点、主机和数据库指标。连接池约每 10 ms 取样，数据库约每 5 秒采样，差值取实际测量内首末样本，不能代替端到端计数和审计核对。

## 30 分钟验收

**本机三场全部通过。** 每场各 60 窗，18 万次读取、9000 次更新及审计全部正确，三个节点各处理 6 万读。合计 54 万读、2.7 万写，零拒发、零已发失败、零错页和权限范围错误，三场撤权后 72 次请求均按预期返回 403。

对照[上一轮相同场景](./15-stability-performance.jsonl)的 wideArena、combinedScoped、scopeArena。最终批次为 wideFinal、searchFinal、scopeFinal。下列前后数值包含应用优化和仅针对本机 IAM 测试节点的 JVM 参数调整。两场带搜索的首窗写入 P95 分别降低 97.64% 和 96.30%。

| 场景 | 首窗写 P95 前 → 后 | 首窗写最大 前 → 后 | 首窗读 P95 前 → 后 | 第 2–60 窗最差写 P95 前 → 后 |
|---|---|---|---|---|
| 纯宽搜索 | 6509.62 → 153.93 | 6725.37 → 648.98 | 966.50 → 104.80 | 198.06 → 84.48 |
| 受限宽搜索 | 5803.70 → 214.95 | 6038.02 → 794.33 | 791.48 → 125.69 | 115.56 → 81.59 |
| 受限分页 | 1141.17 → 76.96 | 1282.25 → 439.39 | 113.74 → 66.50 | 682.85 → 44.93 |

| 场景 | 首窗写等待 P95 | 首窗调用 P95 | 首窗写 P99 | 全部窗写 P95 中位 前 → 后 | 全部窗读 P95 中位 前 → 后 | 最差读 P95 前 → 后 |
|---|---:|---:|---:|---|---|---|
| 纯宽搜索 | 4.99 | 106.96 | 536.53 | 67.43 → 51.40 | 84.29 → 89.51 | 966.50 → 112.42 |
| 受限宽搜索 | 14.96 | 112.40 | 683.18 | 72.38 → 55.96 | 92.91 → 100.53 | 791.48 → 129.62 |
| 受限分页 | 4.87 | 74.59 | 410.99 | 55.61 → 42.09 | 56.32 → 62.33 | 214.77 → 66.50 |

前三笔写入仍有初始化成本。受限宽搜索的首窗写 P95 仍比 200 ms 的计划间隔略高。每场后续 59 个窗口的写 P95 均低于 85 ms。常态读 P95 中位数分别增加 5.22、7.62、6.01 ms。不能承诺每秒都完成 5 次写入。

| 场景 | 含排空耗时 s / QPS | 改名 / 恢复可见次数 | 单窗最少完成读 | 窗末最大在途 | 节点合计平均核数 | MySQL 平均核数 | 分页 SQL 均值 ms | 节点堆峰值 MiB |
|---|---|---|---:|---:|---:|---:|---:|---:|
| 纯宽搜索 | 1800.059 / 99.997 | 4732 / 4774 | 2993 | 9 | 1.25 | 5.87 | 53.17 | 162 |
| 受限宽搜索 | 1800.067 / 99.996 | 2387 / 2417 | 2993 | 10 | 1.43 | 6.50 | 58.90 | 167 |
| 受限分页 | 1800.045 / 99.998 | 2401 / 2403 | 2995 | 6 | 0.96 | 3.81 | 33.94 | 156 |

数据库采样区间未见行锁等待增长，三场连接池等待采样峰值均为 0。表中节点合计核数根据进程 CPU 时间差计算。可见次数只统计定速读中实际观测到改名或恢复的末页。

## IAM 瓶颈与修复

### 串行写入积压

在未改业务实现的两轮 60 秒复测中，WIDE 和 SCOPE_SEARCH 首窗的前 3 次 PATCH 分别耗时约 821、1029、943 ms 和 678、975、910 ms，接下来还有多笔超过 200 ms。只要前一笔未完成，下一笔就必须等待版本推进。排队 P95 分别达到 4416.23 和 5238.02 ms，首窗的高延迟主要来自积压。采样期间未见数据库行锁等待增长或磁盘临时表。

受限宽搜索期间两次 MySQL 摘要快照之间，成员更新次数从 22 增至 99，租户授权依赖汇总从 89 增至 323，折合每次 PATCH 约 3 条。该汇总读取成员 COUNT、版本 SUM、ID 最大值等信息，覆盖本租户约 10 万行。第二次快照的汇总语句均值约 26.9 ms，成员 UPDATE 均值约 0.73 ms。实际写入行本身开销较小。

[授权求值](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/authorization/evaluation/AuthorizationEvaluator.java)对租户成员修改准入和[修改后能力提示](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/authorization/evaluation/ObjectCapabilities.java)按次调用[租户权限求值](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/authorization/evaluation/TenantAuthorizationEvaluator.java)，省去这两处不消费的完整版本汇总。不缓存、不向只读上下文写入局部视图，不从先前的准入结果推断提交资格。字段写入决策和完整会话照常生成完整授权版本。锁前准入、锁内重验、改密限制、目标可见性、成员版本、字段投影和审计均保留。未改变对外字段、表结构、Redis 或筛选 SQL。

调整后 WIDE 的首窗数据库采样差为 136 次更新、135 次汇总，SCOPE_SEARCH 的节点编译对照为 125 次更新、125 次汇总。跨采样边界会相差一条。每次写入约保留一次完整汇总。只改代码时 WIDE 和 SCOPE_SEARCH 写 P95 分别降到 3184.69 和 2097.45 ms，仍有明显的首窗积压。

### 同机启动与编译对照

下表为本轮全部短测的首个 30 秒窗口。各场均沿用第 15 轮每实例 3 / 3、384 MiB 最大堆、2 核估算、SerialGC 和临时 MySQL 的 4 个 glibc 分配区上限。每场均独立启动节点。共 54000 次读、2700 次写，零拒发和错误。

| 批次 | 秒 | 改动 | 读 P95 | 写 P95 | 写最大 | 调用 P95 | 等待 P95 |
|---|---:|---|---:|---:|---:|---:|---:|
| wideBefore | 60 | 原纯宽搜索 | 546.53 | 4616.21 | 4758.32 | 379.20 | 4416.23 |
| searchBefore | 60 | 原受限宽搜索 | 623.17 | 5438.00 | 5527.18 | 399.13 | 5238.02 |
| wideView | 60 | 纯宽搜索，仅改权限求值 | 382.62 | 3184.69 | 3372.45 | 319.98 | 2984.71 |
| searchView | 60 | 受限宽搜索，仅改权限求值 | 413.99 | 2097.45 | 2262.41 | 290.77 | 1897.46 |
| wideC1 | 60 | 再将发生器和节点限为 C1 | 128.73 | 196.25 | 677.01 | 112.83 | 10.40 |
| searchNodes | 90 | 受限宽搜索，新求值，仅节点限为 C1 | 145.09 | 191.67 | 766.95 | 128.66 | 5.02 |
| searchScale | 150 | 受限宽搜索，新求值，发生器与节点用分层编译并将 CompileThresholdScaling 设为 4.0 | 955.29 | 3188.88 | 3256.84 | 302.48 | 2988.90 |

最终长稳选用仅节点限制 C1，发生器仍用原分层编译。对照支持同机 JVM 启动期间编译开销对积压有影响，无法把总改善全部归因于一项参数或代码改动。C1 会牺牲部分稳态性能，需要对照读尾延迟和 CPU 使用量。

## Auth 即时任务的偶发超时

### 分开验证建连和调度

在本机新建单独的 MySQL 8.4.13 临时容器，按[调度集成用例](../../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/test/java/com/ingot/cloud/auth/ledger/LedgerOutboxSchedulingIntegrationTest.java)从提交计到第一次进入身份查询。见[分批故障与连接记录](./16-outbox-results.json)。每批独立建库，仍逐个提交 1000 条，单个回调等待 5 秒，P99 上限 1000 ms，全部任务必须 DONE 且只领取一次。每批外层用 MySQL 的 Connections 计数差观察新建连接，包含初始化、清理和状态查询。

1. 旧夹具的 DriverManagerDataSource 每个事务建立一条物理连接。前两批 P99 为 19、18 ms，却新建了 5028、5027 次连接。第二批结束时，宿主到该测试端口有 9355 条 TIME_WAIT 连接。第三批在等回调时超时，三个通道均有扫描延后，清理库时新连接读握手报 EOF。紧接着第四批在准备阶段即报 EOF。MySQL 峰值并发连接 4，最大连接数 380，连接上限错误、异常中断计数和容器重启次数均为 0。
2. 加入异常类型和退避时长记录并调整首次重试，暂时保留旧数据源。两批各新建 5027 次连接，P99 为 19、20 ms。第三批再次在 5 秒内未得到回调，SECURITY、AUDIT 和 PROJECTION 的调度日志均确认最内层异常为 EOFException。说明在连续短连接压力下，建连路径失效足以导致这一超时。没有证据定位到底层转发、宿主端口或某个驱动的具体故障点。原先日志也不足以证明每一次历史超时均源于同一原因。
3. 单独注入故障，在安全队列空闲至少三次扫描、领取入口首次失败时，旧实现会直接休眠先前的空闲间隔，安全队列可到 5 秒，另外两个队列可到 30 秒。已消费掉的本机提示不能保证再次到达。原实现在 2.5 秒恢复断言失败。这项缺陷与持续建连失败分开验证。
4. [调度器](../../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/ledger/LedgerOutboxScheduler.java)分开计算空闲和故障退避。首次失败的计划退避为 1 秒，期间可被新提交唤醒。连续失败按 2、4 秒等递增至原有通道上限，持续提交不会绕过退避。关闭时可唤醒等待，恢复仍按持久任务、租约和 fence 重查。日志仅增加异常类名和计划退避时长。普通领取和集群领取均已验证首次故障恢复、连续两次故障时第二次退避至少 2 秒、新提交不丢失，以及恢复后任务完成。数据库持续不可用时不承诺 5 秒内完成。
5. 即时基准复用[账本测试夹具](../../../../../../ingot-service/ingot-auth/ingot-auth-provider/src/test/java/com/ingot/cloud/auth/ledger/LedgerMysqlFixture.java)中的 Druid 池，沿用原容量测试构造方式，最多 8 条连接、借出等待上限 5 秒，消费者停止后释放。其他用例仍可直接建立独立连接。没有修改线上数据源、建连超时、领取和完成事务，也没有重放业务写入。

| 同一隔离实例连续复测 | 每批 1000 条的 P99，ms | 每批池内新建连接 | 每批含建库等的新建连接 |
|---|---|---|---|
| 普通领取 6 批 | 11、11、10、10、10、11 | 3、3、4、4、4、3 | 16、16、17、17、17、16 |
| 集群领取 1 批 | 8 | 4 | 18 |

可在隔离 `ingot_ledger_test` 实例上使用原账本测试变量和 `LEDGER_TEST_OUTBOX_BENCHMARK=true`，用 Wrapper 强制重跑 Auth Provider 的 `LedgerOutboxSchedulingIntegrationTest`。另设 `LEDGER_TEST_SCHEDULING_CLUSTER=true` 复验集群领取。故障注入两个方法不需要开启性能开关。无需改动真实站点或启用集群领取配置。

## 整体回归

- JDK 21，仓库 Wrapper 强制执行 25 个模块测试任务，`ingot-data-redis` 无测试源码。主套件 2732 项，2720 项直接通过，零错误和失败。IAM 1674 项含 3 个条件方法，Auth 345 项含 9 个条件方法。按类名、方法与独立 XML 对应检查，12 个条件方法已补跑，参数化和重复测试不重复计入主套件。
- IAM 单独跑 896 项，含[授权求值](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/authorization/evaluation/AuthorizationEvaluatorTest.java) 41 项、操作能力 2 项、读请求上下文 10 项、成员仓储 17 项、过滤许可和配对 3 项、SQL 防火墙 822 项及真实 MySQL 字段编辑提示 1 项。验证了完整版本仍对成员变化敏感、局部权限不能输出完整版本、撤销开通在下次准入立即生效。
- 主套件含真实 Chrome 用户组与角色操作、账号故障和并发 32 项、crypto 29 项、Nacos 6 项、组复制 3 项、Outbox 切主 1 项。正常移交和原处理节点崩溃两次测试中，从租约过期到接管分别为 53、26 ms，到完成分别为 219、56 ms。
- MySQL 身份结构 31 项、初装契约 1 项、六库结构指纹、IAM 工具 26 项、部署预检 19 项、Redis 盘点 4 项、Node 性能工具 15 项、密钥及部署工具 30 项通过。临时服务在核对容器 ID 后回收。
- 前端 Node 22.17.0、pnpm 10.12.4，`pnpm check` 和 `pnpm build:apps` 通过，含 Vitest 1402 项和 Node 43 项。构建仍有动态分包等提示。还原构建工具移除的 11 行组件声明，前端状态与开始时相同。

| 条件方法 | 验收结果 |
|---|---|
| P5 的 5 个方法 | 含两种投影对照，展开 7 项通过 |
| IAM 的 3 个方法 | 100 个租户各 1000 人。20、100 并发各 60 秒，72088、92868 次请求，零错误，P95 为 22.09、98.25 ms。成员上下文与 20 条分配页 P95 为 11.44、10.20 ms。大组数据另列 |
| Outbox 的 3 个方法 | 新一套回归环境中即时任务 1000 条，P99 为 11 ms，池内新建 3 条连接。600 条积压的普通和集群领取为 4732、1763 ms。空闲与未来任务各 65 秒，单节点 SQL 从 1152、1150 次降到 90、90 次，三节点从 3445、3448 次降到 269、270 次 |
| Auth 容量 1 个方法 | 10 万在线身份，单池每秒 1667 次读，P99 为 7.465 ms。三池每秒 1667 读加 111 刷新，对应 P99 为 11.651、58.890 ms。两池对应为 12.785、58.895 ms。账本库 SQL 摘要丢失计数为 0 |

### 历史查询

[未过滤深分页与完整会话](./10-deep.md)共 28 组测量，零错误，连接等待峰值 0。租户第 400、4000 页在 5 QPS 下的 P95 分别为 144.37、139.35 ms。完整会话能力、初始化和组列表在 100 QPS 下分别为 15.03、15.95、10.21 ms。列表和首组成员在 20 QPS 下为 40.49 ms。

[原固定词与角色](./15-stability.md#历史路径与无匹配回归)共 10 类，各测三轮，不叠加写入，未启用节点 C1。下表为本轮三轮 P95 中位数，单位 ms。20 和 100 QPS 计时口径不同。

| 场景与总量 / 搜索 | 宽搜索 | 窄搜索 | 无匹配 | 小权限范围 | 50% 范围 | 范围带搜索 | 小范围带搜索 | 小组搜索 | 小组范围 | 小组组合 |
|---|---|---|---|---|---|---|---|---|---|---|
| 单进程 20 QPS 12 / 6 | 67.80 | 54.99 | 29.77 | 50.44 | 58.13 | 65.14 | 60.12 | 38.74 | 42.09 | 38.63 |
| 单进程 100 QPS 12 / 6 | 71.37 | 52.36 | 20.26 | 39.73 | 53.53 | 69.19 | 59.15 | 14.30 | 15.12 | 15.54 |
| 三进程 Druid 100 QPS 3 / 3 | 85.86 | 57.01 | 21.53 | 45.48 | 59.32 | 75.67 | 64.59 | 14.23 | 16.24 | 16.42 |

[过滤回归的 90 组原始记录](./16-filter-regression.jsonl)中，20 QPS 的 30 组无错误和连接等待。两组 100 QPS 各完成 12000 次读取，零拒发、零错误。与上轮同配置相比，无匹配 P95 分别从 30.43、20.84、22.30 ms 降至 29.77、20.26、21.53 ms。Druid 的宽搜索三轮 P95 中位数从 79.95 升至 85.86 ms。短测只用于回归对照，不能将分时运行的差异全部归因于业务改动。

## 复现与回退

[测试节点启动器](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/live/GroupReadCluster.java)新增 `IAM_GROUP_NODE_C1`，默认关闭。开启时只给子进程加 `-XX:TieredStopAtLevel=1`。与[上轮资源设置](./15-stability.md#运行建议与回退)相比，最终三场只新增此开关，其他参数沿用原设置。InnoDB 缓冲池 128 MiB，Hikari 每节点最少 8、最多 64 条连接，借出等待 5 秒。以下设置用于本机测试进程，没有写入既有环境或交付模板。

用 JDK 21、仓库 Wrapper、缓存依赖和镜像在后端根目录执行。每场单独记录返回码，测试流量只到临时实例。保留原条件检查，不设置观察模式。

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
unset IAM_GROUP_NODE_PROCESSORS IAM_GROUP_FILTER_SKEW
result=0
for scenario in WIDE SCOPE_SEARCH SCOPE; do
  IAM_TENANT_LIVE_MYSQL_HTTP_TEST=true IAM_GROUP_READ_BENCHMARK=true \
  IAM_GROUP_FILTER_BENCHMARK=true IAM_GROUP_FILTER_NODES=3 \
  IAM_GROUP_NODE_C1=true IAM_GROUP_RW_SCENARIO="$scenario" IAM_GROUP_RW_SECONDS=1800 \
  IAM_GROUP_RW_MYSQL_ARENAS=4 INGOT_IAM_GROUP_FILTER_CONCURRENCY=3 \
  INGOT_IAM_GROUP_SEARCH_CONCURRENCY=3 \
  ./gradlew --offline --max-workers=3 --no-build-cache --init-script "$work/local.gradle" \
    :ingot-service:ingot-iam:ingot-iam-provider:test --rerun \
    --tests '*TenantLiveMySqlHttpTest.largeGroupReadBenchmark' > "$work/$scenario.log" 2>&1 || result=1
done
echo "$work"
test "$result" -eq 0
~~~

设 `IAM_GROUP_NODE_C1=false` 可复验仅调整业务求值的效果。短测用 `IAM_GROUP_RW_SECONDS=60`。回到改动前须同时恢复原求值逻辑。Auth 调度优化可独立回退，按原调度模式重新启动进程，未改变领取与幂等协议，无表结构和缓存迁移。

## 验收边界

后续[默认分层编译与握手 EOF 复验](./17-tiered.md)补充了不限制 C1 的首窗实测与 Docker 虚拟机转发失败证据。下文为本轮当时的结论。

通过本机均匀路由、单写者有序改名和当前权限样本的联合验收。覆盖了首窗，仍需在真实部署拓扑比较默认分层编译和节点 C1 的稳态 CPU、读尾延迟、启动期间写排队和 GC。特别要单测多写者冲突、真实网关、节点偏流和独立数据库资源。本次没有调整线上并发上限，项目默认仍为 12 / 6。若出现拒发、持续积压、错页或权限异常，停止扩压并回退到已验证配置。独立的[目标环境性能与发布验收](../../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance)仍保留，L07-P 未关闭，状态保持 `validating`。
