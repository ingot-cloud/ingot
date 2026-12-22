# 统一文件中心与文件资源治理

> 状态：completed

## 2026-12-22 功能归档

用户确认两仓 P1–P4 本机功能验收通过并授权本地归档。前期提交 ad1e17f4、63c4cace，P4 及最终修复已提交到本仓 main（`156893aa`）。关联 [20261216-common-file-center](../../../../../../ingot-admin/specs/changes/archive/2026/20261216-common-file-center/README.md)。[最终复审](./FINAL-REVIEW.md)覆盖本轮实测、既有证据与未测条件。

- 当前基线已更新至[文件中心](../../../../current/framework/file-center/README.md)、[下载中心](../../../../current/framework/download-center/SPEC.md)、[OSS 边界](../../../../current/framework/oss/SPEC.md)、[业务图片](../../../../current/iam/platform-capabilities/SPEC.md#业务图片上传)、部门、选择器、工作台、组织设置、[配置归属](../../../../current/security/config-governance/SPEC.md)及[交付契约](../../../../current/framework/release-delivery/SPEC.md#文件服务与独立入口)。
- 文件访问由独立受信入口承接，普通业务仍走原 Gateway。按最新批准保留实时批查 B，实验 C 关闭。平台扩展独立启用，迁移限定同一受管端点，成员和部门的导入私有资料按原业务处理。按用户确认将完整性能和目标环境从功能验收拆出，没有放宽正式判据。
- AGENTS 的分仓、规格与权限流程继续适用。修订 in-framework 图片和导出指引、in-deployment 入口及 OSS 示例的适用范围。IAM 和安全技能的权限及会话规则继续适用。Nacos 手册补齐挑战 scope 和扩展启停，部署及性能文档改用归档路径。
- 已移交[文件服务性能与发布验收](../../../active/20261222-framework-file-release-acceptance/TASKS.md)。保留既有失败与全部正式发布条件，未推送或部署到目标环境。

### 归档复核

- 已将三套环境各 14 个配置项、七个服务的导入顺序与源码逐项比对。预检工具生成的变量目录与手册一致。文件池 Auth 与 File 共用独立入口凭据，常规 File 身份另配。确认部门导入仍需 IAM 的私有桶。
- Agent 指引、IAM 初装 SQL、File 发布清单及 Git 差异检查通过。部署预检 16 项、文件池与拓扑 11 项通过。浏览器契约和前端副本逐字节一致。
- 9 份 SHA256SUMS 覆盖的 790 份采集文件校验通过。其中 756 份仅随本机目录保留，由本阶段的忽略规则排除。其余样本与校验清单沿用原有版本控制范围。完整复算前先按清单补齐本地数据。

## 分阶段记录

以下为各轮当时的状态与决定，以本页归档结论为准。
>
> [P4](./phases/phase-04-extensions/TASKS.md) 已完成[隔离联验](./phases/phase-04-extensions/EXTENSIONS.md)和[本机双站点功能复验](./phases/phase-04-extensions/VALIDATION.md)，保持 validating。[最终复审](./FINAL-REVIEW.md)通过，双站点人工登录滑块和分享挑战后单次写入已核验。各扩展开关默认关闭，完整性能验收暂缓，目标环境与正式发布门禁保留。

> 2026-12-21 [P3 功能复核](./phases/phase-03-management/FUNCTIONAL-REVIEW.md)通过。按用户最新确认，已满足 P4 开发准入条件，尚未开工。完整性能验收暂缓，正式发布仍受门禁约束。以下历史结论按当时口径保留。

> 2026-12-21 [IAM 就绪、故障转移与 P3 复审](./phases/phase-03-management/FAILOVER-REVIEW.md)完成本机双站点验证。两版权限各 243 次，增强版单副本退出后事件自动确认。P3 仍开放，完整性能验收暂缓，P4 未准入，保留正式发布门禁。

> 2026-12-21 用户确认采用[单机业务 P95 标准](./phases/phase-03-management/SINGLE-HOST-SLO.md)。V3 单机标准版、增强版均验绝对时间和增量。10% 增幅告警，前后基线差超过 10% 仍不通过。独立物理部署不列入本阶段验证。既往结果、独立专项和正式发布门禁保留。 [权限联验](./phases/phase-03-management/PERMISSIONS-RECHECK.md)通过，P4 未准入。
> 2026-12-20 [宿主调度与矩阵复测](./phases/phase-03-management/V3-HOST.md)完成本机 B 固定和联动各 102 窗，另有 120 窗补测。主矩阵 125/152 个压力窗 P95 超限，P3 未通过，P4 未启动。
> 2026-12-20 [冷启动与混合负载复核](./phases/phase-03-management/V3-READINESS.md)在本机分档就绪后完成原预热，保留未分档的 429 对照。业务 P95 仍超限，P3 开放。
> 2026-12-20 [网关与 JVM 复测](./phases/phase-03-management/V3-TRANSIT.md)已定位可运行等待和基线波动。稳定基线下 P95 仍超限，P3 保持开放。
> 2026-12-20 [启动与基线复测](./phases/phase-03-management/V3-STARTUP.md)区分入口和上游拒绝，保留原预热、双口径性能门槛及目标环境门禁。
> 2026-12-20 [逐请求关联与主库连接重建](./phases/phase-03-management/V3-CHAIN.md)已在本机核实七类连接和业务链路。P95 仍超限，正式门禁保持。
> 2026-12-20 [Auth 与 IAM 文件专池](./phases/phase-03-management/V3-AUTH-POOL.md)追加本机 JVM 恢复、主库按来源计时和 P95 对照。未达到 P4 准入。
> 2026-12-20 [IAM 专池和主库预算](./phases/phase-03-management/V3-IAM-POOL.md)核实同版权威实例隔离和宿主竞争。业务 P95 仍超限，P3 未退出。
>
> 2026-12-20 [Auth、IAM 接收端复测](./phases/phase-03-management/V3-RECEIVERS.md)记录请求分派、线程等待、连接借用、日志和 GC 对照。V3 仍未通过，P4 暂停。
>
> 2026-12-19 [分区复测](./phases/phase-03-management/V3-PARTITION.md)记录采集修正后稳定基线下的头像、下载及目录超限，P4 暂停。
>
> 2026-12-19 [直连负载校准](./phases/phase-03-management/V3-CALIBRATION.md)已记录分区、缓存和真实联动结果。业务延迟仍超限。保留 P3 复核，不进入项目 P4。
>
> 2026-12-19 [部署与回退](./phases/phase-03-management/V4-TOPOLOGY.md)记录 .5 本机结果和 .6 关闭 C 的依据。继续补验部署和性能，P4 暂停。
>
> **P3-05.1 和 P3-05.2 第三轮整改及关键复验已完成。** 2026-12-19 [第三轮记录](./phases/phase-03-management/V1-ROUND3.md)列明覆盖范围及远程登录初始分组的独立问题。用户已确认两仓按[阶段任务](./phases/phase-03-management/TASKS.md#p3-05)完成 P3 剩余工作，达到项目 P4 准入条件后停下。完整 V1、P3 性能及发布门禁仍开放。
>
> 历次记录见[首轮](./phases/phase-03-management/DIRECT.md)、[复验](./phases/phase-03-management/V1-RECHECK.md)、[二次联验](./phases/phase-03-management/V1-FOLLOWUP.md)和[人工挑战](./phases/phase-03-management/V1-HUMAN.md)。
> 2026-12-16 创建 · 领域 `framework` · 负责人待指定 · 发布日期未定

Change ID 为 `20261216-framework-file-center`。用户已认可整体方案，第一阶段隔离复验已通过，第二阶段复审修正与本机复验通过，P3 默认 MinIO 双口径性能门禁未通过，P4 未启动。前端 [20261216-common-file-center](../../../../../../ingot-admin/specs/changes/archive/2026/20261216-common-file-center/README.md) 独立审批。两仓只在对应阶段都获准且契约一致后联调。

## 本轮评审

**P3-05 第一轮（九项修订后）**。默认 B 路径只读已交付会话，在 IAM 实时批查 50 个不同引用。先验证共享服务业务预留，再验证单机标准版与单机增强版。C 是可独立关闭的头像上下文实验。性能要求保留默认 MinIO、102 窗和逐窗双口径分档门槛，另验基线稳定性、写入、后台作业与长稳负载。历史数据只用于校准。

先看[独立入口设计](./DESIGN.md#p3-05)、[浏览器契约](./API.md#p3-05)、[实施顺序](./phases/phase-03-management/TASKS.md#p3-05)和[验收表](./phases/phase-03-management/ACCEPTANCE.md#p3-05)。资源预留见[资源隔离复验](./phases/phase-03-management/V4-CAPACITY.md)、[真实业务联验](./phases/phase-03-management/V4-JOINT.md)、[写入定频复测](./phases/phase-03-management/V4-WRITES.md)及[查单分段复测](./phases/phase-03-management/V4-RECEIPTS.md)。P1、P2 和 P3-04 记录描述当时部署。P3-05 条款按已批准范围替代文件路由、身份中继、缩略图优化和部署的旧要求，其他权限、事务、性能与发布约束继续生效。

2026-12-18 的[原架构复验](./phases/phase-03-management/AUTH-PERF.md)中，业务 Gateway 文件路由已为零，文件控制及上传预检仍经文件专用 Gateway。本轮已移除后一跳，保留可信反代。单机和独立部署均以同源入口为准。先验证直连的安全等价性，再单独评估列表优化，禁止以迁移旧系统、放宽鉴权或降低负载作为前提。

## 评审导读

| 需要决定的事 | 草案选择 | 详见 |
|---|---|---|
| 50 张头像如何加载 | 列表返回引用，可附短时上下文。一次额外请求，IAM 实时批量核验，每项独立判断 | [客户端契约第 3 节](./API.md)、[读取链路](./DESIGN.md) |
| 谁处理字节 | 文件控制和预检经可信反代直达 File，Nginx 代理原件，File 在内网组装缩略图 | [架构与交付](./DESIGN.md) |
| 上传后怎样避免丢图或误删 | 业务库原子消费凭证、登记引用及事件。文件中心回查归属并对账 | [服务间协议](./INTERNAL.md) |
| 平台管理员能做什么 | 在现有「系统设置」下管理文件。区分元数据、内容、跨租户与销毁权限 | [范围与验收](./REQUIREMENTS.md)、[接口第 5 节](./API.md) |
| 如何交付新项目 | 空库初装、单一 FC1、私有存储和两宿主配套启用。无旧系统迁移 | [阶段二](./phases/phase-02-integration/TASKS.md) |

## 范围与依赖

以现有 [OSS 适配](../../../../current/framework/oss/SPEC.md)、[业务图片](../../../../current/iam/platform-capabilities/SPEC.md#业务图片上传) 和 [下载中心](../../../../current/framework/download-center/SPEC.md) 为代码边界，保留 OSS 多实现与业务授权。覆盖 File 服务、客户端 SDK、IAM、Member、Gateway、交付工具及现有导出任务。浏览器契约以本目录 [API.md](./API.md) 为源，前端保存同版副本。内部协议仅在后端维护。

[总任务](./TASKS.md) 汇总 [P1 基础](./phases/phase-01-foundation/TASKS.md) → [P2 接入](./phases/phase-02-integration/TASKS.md) → [P3 管理](./phases/phase-03-management/TASKS.md) → [P4 扩展](./phases/phase-04-extensions/TASKS.md)。每阶段分别记录范围、测试、回退与未验项目。发布仍受[既有现场与性能验收](../../../active/20261031-security-same-origin-release-acceptance/README.md)约束。

## 评审时请重点看

- 首版选择 50 张 SMALL 一批、响应上限 2 MiB、单流上传默认 30 分钟，分片会话默认 24 小时。首图 P95 和实际显示成功率见[联合验收预算](./phases/phase-02-integration/TASKS.md)。历史验证见各阶段记录，直连性能待验。
- 一次业务意图一个操作号。创建响应丢失查来源，导出取消须来源裁决。平台代管与组织自改同一字段共用引用代次。P4 只涉及本系统运行后的受管空间搬运。
- SYSTEM 动态权限不满足显式高风险分配。跨租户内容默认关闭。所有者服务可禁止管理端预览、下载或分享。未知归属文件只进入对账，不自动认领或删除。

## 记录

2026-12-16 用户明确批准两个 change（approved），授权 P1 隔离实施与联合验收，结束后停下复审。

2026-12-16 进入 implementing，仅 B1/F1。FC1 契约与样例已核对，SHA-256 为 `0b1889ef3baf8bfde635685dc5e6e513541c91d3c9961740ef1bd40033ce0ae2`。P2–P4 未启动。

2026-12-16 首轮只验证了 1 个有效引用和 49 个缺失引用。复审后按[阶段任务](./phases/phase-01-foundation/TASKS.md)补验，MinIO 与 RustFS 均通过 50 张不同有效头像的[隔离联合复验](./phases/phase-01-foundation/ACCEPTANCE.md)。

2026-12-16 用户指示继续实施，进入 [P2](./phases/phase-02-integration/TASKS.md)。业务联验与性能分别记录，P3、P4 及生产放量未启动。

2026-12-17 [P2 本机收尾验收](./phases/phase-02-integration/FINAL.md)通过。保留独立的目标环境和正式性能门禁。未开始第三阶段。

2026-12-17 两仓六项复审修正与[第二阶段重新验收](./phases/phase-02-integration/RECHECK.md)通过。后续阶段及目标环境容量验收尚未开始。

2026-12-17 用户批准开始[第三阶段](./phases/phase-03-management/TASKS.md)，限平台文件治理。按既定接口联验，P4 和目标环境放量不在本次范围。

2026-12-17 [第三阶段本机联验](./phases/phase-03-management/ACCEPTANCE.md)完成。管理和自动清理默认关闭，B3V、F3V 随后完成[真实会话与性能复验](./phases/phase-03-management/RECHECK.md)。P4 未启动。

2026-12-17 [P3 二次复验](./phases/phase-03-management/CLOSURE.md)曾重新打开第三阶段门禁。功能验证完成，性能门禁仍开放，未进入 P4。

2026-12-17 [P3 性能专项](./phases/phase-03-management/PERFORMANCE.md)完成。独立文件库与 RustFS 本机组合通过真实联验、拆分、混合和原时长复核。未进入 P4。

2026-12-17 [默认 MinIO 与双口径复验](./phases/phase-03-management/DUAL.md)更新本机判定。P3-01、02、03、05、06、07 已完成，两组均有 P95 超限，P3-04、B3V 与 F3V 仍开放。历史单口径结果不再作为阶段通过依据。P4 未启动。

2026-12-18 [第三阶段资源隔离复验](./phases/phase-03-management/ISOLATION.md)完成。默认 MinIO 热、低命中各 51 窗，分别有 31、34 个压力窗超限。P3-04、B3V、F3V 仍开放，未开始第四阶段。
