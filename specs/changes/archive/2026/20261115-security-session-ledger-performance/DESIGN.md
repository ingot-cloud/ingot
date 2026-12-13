# 性能验证设计

## 2026-12-13 本机模拟与发布验收分工

按本轮用户要求继续完成本机可执行项，用资源限额、隔离数据库、合成身份与实测行大小模拟现场条件。记录输入、执行路径、样本、错误、未覆盖项与清理结果，不改生产路径和 P02 通过标准。

用户已确认将仍需目标主机、真实挑战及最终包的工作按原门槛移交 `ingot/20261031-security-same-origin-release-acceptance`。本变更只对已执行的实施与本机验证收口。交接需保留双仓来源、未达标样本及独立阻断，模拟结果不解除性能门禁。

本设计承接既定门槛，Auth 权威事务、Gateway 与资源认证、BFF 交付与恢复、IAM 读取及 Redis 派生链路按实际跳数测量。用户已确认首轮输入，具体的发压、采样、回归和验收方法见 [P02 压测方案](./P02-PERFORMANCE-PLAN.md)。

## 输入与方法

先登记目标CPU/内存、磁盘与持久性、三节点GR/Router、网络、连接池、峰值QPS/业务比例、并发与突发、运行时长/预热/采样及版本。建立同资源基线，再分场景执行峰值/2倍突发、RT集中、冷缓存与outbox积压，保留失败率、延迟分布、DB/池/GC与积压恢复证据。尚未确认的输入不写成既成事实，不启动有中断风险的目标环境负载。

<a id="p01-inputs"></a>

### P01 输入盘点

#### 仓库已确认

| 输入 | 仓库证据 |
|---|---|
| 应用部署 | 六服务支持 Docker Compose 单机和 Swarm。仓库提供 `4c8g`、`8c16g`（默认推荐）、`16c32g` 三档模板，默认各服务一个实例。按一个实例计算，六服务容器 CPU / 内存限额合计依次为 6 核 / 8 GiB、9.5 核 / 13.5 GiB、13 核 / 25 GiB。模板限额需结合宿主机、数据库和中间件的实际部署核算。[部署说明](../../../../../deploy/services/README.md) · [4c8g](../../../../../deploy/services/env-templates/env.4c8g.template) · [8c16g](../../../../../deploy/services/env-templates/env.8c16g.template) · [16c32g](../../../../../deploy/services/env-templates/env.16c32g.template) |
| 数据库与持久性 | 专项设计按三节点 MySQL 8.4 单主 GR 与 Router 链路验收。仓库部署支持显式选择 `standalone` 或 `group-replication`。两种模式均要求 `innodb_flush_log_at_trx_commit=1`、`sync_binlog=1` 和 UTC。GR 另要求 `BEFORE_AND_AFTER`、ONLINE/PRIMARY 检查与 `ABORT_SERVER`。MySQL 8.4.13 已有独立三节点 GR 的事务和故障恢复功能证据。[账本运行手册](../../../../../databases/auth/README.md) · [三节点实测](../20261116-framework-nacos-configuration-governance/STORAGE-MODE-VALIDATION.md) |
| 应用运行默认值 | Auth、IAM、Member、Security 的 PROD Druid 配置缺省为初始连接 5、最小空闲 5、最大活跃 50，取连接最长等待 5000 ms。PROD 镜像初始堆默认 128 MiB。Auth、Gateway、IAM、Member 默认最大堆取容器内存限额的 50%，BFF、Security 默认最大堆为 512 MiB。实际生效值需核对目标环境的覆盖配置。[PROD 数据源模板](../../../../../nacos/PROD_GROUP/in-database.yml) · [部署说明](../../../../../deploy/services/README.md) |
| 负载范围 | 平台、租户两个同源入口。以登录、普通业务读取、RT 刷新、组织切换、注销为工作负载分类，记录入口流量与各跳的服务调用、SQL、事务及连接池等待。峰值、2 倍突发、集中刷新、冷缓存及 outbox 积压沿用已批准场景。[同源发布范围](../../../active/20261031-security-same-origin-release-acceptance/README.md) · [账本逐请求测量计划](../20261116-framework-nacos-configuration-governance/LEDGER-STORAGE.md#ledger-review) · [性能验收要求](./REQUIREMENTS.md) |
| 历史证据与版本 | `candidate10` 在同宿主三台 1 vCPU VM 上，以恢复后的三节点 GR、200 次预热、无并行负载完成 1000 次串行权威请求。默认配置 P95 60.05 ms、P99 90.61 ms，未达标。原同资源吞吐基线尚无实测。2026-12-07 从 `66dd4687d` 构建的局域网 amd64 PROD 离线包，通过了 `4c8g` 限额下的六服务启动与双端 HTTPS 冒烟，账本模式为 `standalone`。[历史性能数据](../20261112-security-tenant-organization-switch/LEDGER-PERFORMANCE-CONTROLS.md) · [局域网演练](../20261116-framework-nacos-configuration-governance/MANUAL-ACCEPTANCE.md#2026-12-07-局域网-amd64-prod-演练) |

#### 已确认的首轮负载与基线

用户已确认按 `8c16g` 应用资源模板、三节点 MySQL 8.4 单主 GR / Router 以及下列负载与版本设计压测。首轮用合成流量，生产峰值与自然流量占比待目标数据验证。

| 项目 | 已确认输入与计量口径 |
|---|---|
| 峰值和突发 | 平台与租户合计 100 QPS 峰值、200 QPS 突发。统计 Gateway 接收的两个同源 `/api` 入口请求，用 60 秒平均值核对发压档位并保留每秒请求数。预跑依次用 25、50、75、100 QPS 检查延迟、错误和资源余量。 |
| 双入口与业务配比 | 按浏览器业务操作的发起次数分配，平台 10%、租户 90%。全量操作中普通受保护读取 95%、登录 2%、组织切换 1%、注销 2%。切换全部从租户端发起。登录和切换会产生多次 HTTP 请求，预跑时按实际请求数校准操作发起速率，使 Gateway 入口总量达到对应 QPS。 |
| RT 刷新 | 经现有 OAuth 客户端从 Auth 按 5 次/秒发起真实刷新，与 Gateway 100 QPS 混合负载同时运行。2 倍突发对应 200 QPS 与 10 次刷新/秒。按 Auth 入口单独统计实际刷新和失败，集中刷新另按 P02 定义。 |

**原吞吐门槛的对照版本**为账本引入前的双仓提交 `ingot@28beaeb11` 与 `ingot-admin@b2e55a4`。在隔离环境按同资源比较两版共有操作的稳定成功吞吐。组织切换在当前待测包单独验收。若旧包无法复现或共有操作无法对齐，90% 门槛继续待验，提交评审确认基线。[验收门槛](./REQUIREMENTS.md) · [A/B 设计](./P02-PERFORMANCE-PLAN.md#3-运行顺序与时长)

**待测包**为 `ingot@fe953fdd7` 与 `ingot-admin@9c5944c`。以完整混合负载的初测结果作为 P04 优化前对照。

#### 执行前登记

P03 预检核实实际机器、存储、网络、制品摘要、配置覆盖值和执行窗口。P02 定义压测数据规模、预热、采样、场景时长和错误率预算。[执行方案与预检](./P02-PERFORMANCE-PLAN.md#1-运行登记与数据准备)

## 安全/接口/迁移/兼容

不改变现有R<T>/时间/错误码、Cookie及token期限，不新增公开grant或放宽身份校验；默认无DDL或协议改动。若优化需要索引、池配置或其他行为变化，先补设计、兼容与迁移/回滚评审。仅回退ledger-compatible版本，不恢复已撤销身份，不回退Redis权威。任何安全断言失败即停止达标计数并保留证据。

独立 OAuth 授权码在首次换码前沿用待签发状态，清理任务等待授权码、会话与原上下文中最早的截止时间。任务按读到的会话版本执行撤销，晚到的任务保留已完成换码的会话。P01 的固定提交保留用于复现。正式首轮执行前确定包含修复的协调候选包及摘要。 [本机复验记录](./P03-EVIDENCE.md)

## 工件和边界

保存输入清单、精确包/配置摘要、命令、原始测量出处、脱敏统计、失败重跑与清理。主变更F12可在功能安全范围收口，性能门禁依然由本change阻断发布。三VM同宿主功能验收不是目标性能或物理容灾验收。

前端承接端到端操作延迟及页面可用性与错误反馈，共用逻辑遵循已有的 `packages/` 依赖方向。
