# 超大组深分页与完整会话权限版本聚合

后续搜索和受限成员范围的压测、连接顺序与姓名覆盖索引见[过滤分页专项](./11-filtered.md)。下文保留本阶段测量结果。

本轮接续[用户组列表验收](./09-groups.md)。后端基于 `main` 的 `6ecf3dd7` 加已有工作区改动，前端为 `b4160815` 加原有浏览器夹具。本轮只修改后端。未提交，未变更本机已有实例。

## 瓶颈和处理

1. 组 5220 有 12250 条直接关联。规则指向部门 5307 并包含下级，两个部门各命中 10 万人。合计 212250 条来源去重后是 10 万人。原计数和取页各展开一次递归部门和 UNION。取页的执行计划还包含租户成员排序、按成员探测集合和丢弃前面页的记录。第 4000 页响应只返回 20 人，每次读取的语句检查约 46 万行。
2. 现在由[关系 SQL](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/persistence/IamMembershipSql.java)从组可达部门按租户和部门查已有覆盖索引。用同一份去重 ID 同时计算精确总数及主键有序的当前页，再回查 20 人资料。越界或空组时左连接保留总数，[仓储](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/persistence/OrganizationMemberRepository.java)不返回空成员。总数与页内成员属于同一条语句的读取视图。
3. [成员查询](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/persistence/mapper/IamTenantMemberMapper.java)在全范围且无搜索时依赖直接关系和部门任职的复合外键。其余情况将原成员范围和显示名转义匹配放在计数、分页之前。停用账号和已移出成员仍按原规则展示。保留实体上的字段解密、可见部门、成员来源和字段投影。总数只映射到查询结果，不参与数据库写入或接口序列化。
4. [完整会话](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/infrastructure/persistence/mapper/TenantAdministrationMapper.java)逐次读取当前租户的成员数、版本和、最大成员 ID 等依赖。旧计划从租户账号索引定位 100004 行，还需读取成员表中的 version。新索引 `idx_iam_tenant_member_version (tenant_id, version)` 通过 InnoDB 二级索引携带的主键覆盖这三项。真实夹具末尾的 EXPLAIN ANALYZE 显示聚合由 30.6 ms 降至 8.8 ms，仍读取 100004 行。没有新增 Redis 键、异步计数、失效通知或汇总表。
5. 新库通过[权威 DDL](../../../../../../databases/iam/001_identity.sql)及生成的初装 SQL 创建索引。同步结构快照、字典、逐表评估与交付指纹。保留数据的已有测试库可按 [048 说明](../../../../../../databases/iam/migrations/README.md#member-version-index)升级或恢复旧结构。代价是每个租户成员增加一条索引记录，更新版本时也会维护该索引。

## 同机压测

- 先在上轮完成后的工作区加测量，再改实现。用 JDK 21、仓库 Wrapper、独立的 MySQL 8.4 和双节点 IAM 夹具运行 [largeGroupReadBenchmark](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/live/TenantLiveMySqlHttpTest.java)。固定向第一个节点发压，使用测试身份 owner-a。各阶段重建相同规模数据，新增 10 万名租户成员、90 万条部门关联和 10 万条直接组关联。
- 同时开启 `IAM_TENANT_LIVE_MYSQL_HTTP_TEST=true` 和 `IAM_GROUP_READ_BENCHMARK=true`，不设置 `IAM_GROUP_BENCHMARK_ROUND`。运行 `./gradlew :ingot-service:ingot-iam:ingot-iam-provider:test --tests '*TenantLiveMySqlHttpTest.largeGroupReadBenchmark' --rerun-tasks`。测试使用隔离 MySQL，须本地已具备镜像。旧基线没有新增的覆盖索引计划断言。
- 每轮定速发起 4 秒。第 400、4000 页各 5 QPS，每页 20 人。会话两个接口各 20 QPS。上述场景各 3 轮，逐指标取中位数。100 QPS 为单轮 400 次。按计划发送时刻计算端到端延迟，完成吞吐包含最后请求排空。SQL 计数覆盖 SELECT 与 WITH。检查行数来自 performance_schema 摘要差值，不能当成全部物理读或递归内部实际处理的行数。
- 各阶段同时保留原小组、平台对照。[逐轮数据](./10-deep-performance.jsonl)含实际发送、完成吞吐、P50、P95、P99、错误数、响应字节、SQL 及连接等待采样。四秒短测受预热和调度影响，仅按相同入口与负载纵向比较。

| 场景 | 目标 QPS | 基线 P95 ms | 优化 P95 ms | 独立复测 P95 ms | 基线每请求检查行数 | 优化每请求检查行数 |
|---|---|---|---|---|---|---|
| 第 400 页 | 5 | 296.57 | 149.60 | 155.23 | 316564 | 100616 |
| 第 4000 页 | 5 | 298.92 | 145.96 | 154.47 | 460544 | 100596 |
| capabilities | 20 | 44.44 | 29.00 | 28.69 | 100220 | 100220 |
| bootstrap | 20 | 46.39 | 30.35 | 30.40 | 100290 | 100290 |
| capabilities | 100 | 6477.05 | 14.09 | 15.49 | 100220 | 100220 |
| bootstrap | 100 | 6657.20 | 15.26 | 17.98 | 100290 | 100290 |
| 租户小组摘要 | 100 | 10.44 | 10.69 | 10.67 | 161 | 161 |
| 小组摘要与首批成员 | 20 | 39.95 | 39.54 | 41.85 | 948 | 862 |

- 基线第 400 页首轮 P95 为 166.53 ms，后两轮为 296.57 和 301.62 ms。保留全部样本。第 4000 页的平均 SQL 时间从 268.40 ms 降至 107.49 ms，21 条读取替代原 22 条。两页平均响应大小在改动前后相同。
- 100 QPS 的 capabilities 和 bootstrap 完成吞吐由 40.12 和 40.08 提高到 99.76 和 99.73 次/秒，Hikari 等待峰值从 156 和 136 降到 0。独立复测完成吞吐为 99.73 和 99.67 次/秒，等待峰值 均为 0。三阶段共 84 组样本，均零错误。

## 回归与验收

- 双节点 IAM 和真实 MySQL 验证第 400、4000、5000、5001 页的总数、每一项的顺序、直接与部门来源、尾页与越界。配合[仓储测试](../../../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/organization/OrganizationMemberRepositoryTest.java)复核重复来源、仅部门、停用与移出、范围为空、部门范围、跨租户同号组、特殊字符搜索与超大偏移。两条 SQL 都验证过密文解密。版本断言同时覆盖两个会话入口、同租户非当前成员更新和其他租户隔离，组列表仍验证实时撤权。
- 大组夹具仅对本地 MySQL 8.4 的固定数据分布断言 SQL 摘要平均检查行数在 10 万到 20 万之间，包含下界。小组保留原每请求少于 10 万的检查。新增会话版本查询覆盖索引计划断言。校验测试与实现同时保留，不将某台机器的耗时写成固定门槛。
- 后端 JDK 21、仓库 Wrapper、离线、关闭构建缓存并强制执行测试。25 个模块共 2714 项，2702 通过，12 个条件方法独立补跑，失败和错误均为 0。IAM 为 1658 项，含 3 个条件方法。两条新映射均通过 SQL 防火墙兼容测试。真实 Chrome 两个浏览器夹具、账号故障与并发 32 项、crypto 29 项、组复制 3 项、切主 1 项、Nacos 6 项均通过。
- 前端仅复验。Node 22.17.0、pnpm 10.12.4 执行 `pnpm check` 通过，Vitest 1402 项、Node 43 项。已撤销构建对组件声明的自动改写，前端工作区状态与开始时一致。
- 隔离 MySQL 身份结构 30 项及初装来源 1 项通过。048 验证补装、重复执行、跨租户聚合结果和错误定义拒绝。六库指纹、IAM 工具 26 项、部署预检 19 项、Redis 盘点 4 项、Node 性能工具 15 项、密钥与部署工具 30 项均通过。

### 条件方法

按主回归中的方法数量记录，独立补跑的对照用例与参数化展开不重复计入主回归。

| 方法 | 结果 |
|---|---|
| P5 采样 5 个 | 加上两个投影对照共 7 项通过。两代投影关闭后均为零行、零写入 |
| IAM 3 个 | 大组见上表。100 租户各 1000 人，20 和 100 并发各 60 秒，完成 72390 和 92554 次，P95 为 21.97 和 98.43 ms，均零错误。成员上下文和 20 条分配页 P95 为 10.52 和 11.62 ms |
| Outbox 3 个 | 展开 6 项全部通过。1000 条即时任务 P99 为 17 ms。各 600 条积压普通和集群领取耗时 4473 和 1739 ms。65 秒无任务与未来任务采样中，单节点 SQL 从 1152 和 1151 次降到 90 和 90 次，三节点从 3451 和 3448 次降到 265 和 265 次。摘要丢失为 0 |
| Auth 容量 1 个 | 10 万在线身份通过。单池每秒读取 1667 次时 P95 和 P99 为 4.514 和 5.704 ms。三池和两池同时每秒读取 1667 次、刷新 111 次时，读 P99 分别为 10.904 和 11.177 ms，刷新 P99 分别为 57.243 和 53.672 ms |

授权规模和 Outbox 空闲采样共用本机、使用不同 MySQL 实例。Auth 容量和最终用户组复测分别独立运行。按容器 ID 清理本轮临时服务，未改已有 DEV 数据或应用配置。

## 边界

本次结论限于本机测试数据和短时负载。成员精确总数仍要去重全部命中关系，深偏移仍有排序代价。限制范围或按名称搜索需在分页前匹配成员，本轮验证了其正确性，未单独做 10 万人搜索压测。完整版本聚合按租户成员数线性增长，写密集、索引冷启动、更多租户同时登录和长时间负载需在目标环境另测。未做真实 BFF Cookie 登录、现场升级或发布。保留 validating 和独立性能、发布门禁。
