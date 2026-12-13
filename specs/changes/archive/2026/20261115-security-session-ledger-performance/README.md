# 持久会话账本性能专项

> 状态：completed
> 完成日期：2026-12-13
> 创建日期：2026-11-15

用户于 2026-12-13 确认本机验证后归档双仓专项，正式性能验收移交已有发布验收专项。**本机实施与验证完成，L07-P 未通过，正式发布仍阻断。** 后续只在 [LP01–LP05](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance) 跟踪双仓目标环境验收。保留原版本、门槛、暂停条件与历史失败记录。

- [本机模拟结果与边界](LOCAL-SIMULATION.md) · [开发基线](../../../../current/security/session-ledger/README.md) · [本专项任务](./TASKS.md)
- 版本依据为 ingot@dba3df9b 与 ingot-admin@540daa4 加本轮工作区变更。后端工具与测试提交为 `b7ce081d`、`ef456ef3`、`7cc3d833`。
- 与原计划的差异为本地验证和正式放行分开收口。未完成的目标环境验收沿用 [P02](P02-PERFORMANCE-PLAN.md) 和 [V1–V8](P04-OUTBOX-ACCEPTANCE.md)。归档未改变生产配置或批准容量。

- Change ID：20261115-security-session-ledger-performance
- 关联双仓：ingot / ingot-admin 同名change
- 来源：用户“把性能拆成独立Spec……性能继续保留发布阻断，先不要提交”。
- 前置功能证据：[组织切换主变更](../20261112-security-tenant-organization-switch/README.md)、其F09–F13最终包/验收工件。
- 发布约束：正式性能门禁通过前，账本/组织切换的正式发布仍阻断；主变更功能验收收口及将来归档不解除此门禁。

[需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [任务](./TASKS.md) · [接口边界](./API.md)

[P03 实施与证据](./P03-EVIDENCE.md)记录已构建制品、发压工具验证和本机回归。正式结果由目标环境发布验收专项登记。

P04 的 [Auth outbox 调度与集群领取设计](./P04-OUTBOX-SPEC.md)给出分阶段实施步骤。按需调度、通道索引和集群领取已在隔离环境完成对照，三个 Auth 进程经 Router 连接三节点 GR 验证了租约接管。[验收矩阵与本机结果](./P04-OUTBOX-ACCEPTANCE.md)记录实测范围，以及后续三实例部署、故障接管和 10 万用户容量验证。

[2026-12-13 本机复验](./LOCAL-VALIDATION-20261213.md)补充了历史 A 与当前 h2 的工具适配、双入口挑战预检、浏览器回归、三进程切主和保留清理结果。真实入口各返回一次 `412 CHALLENGE_REQUIRED`。本机未启动正式发压，正式发布仍受独立门禁约束。

## 历史承接（下列状态仅代表记录当时）

原三台 VM 的容量受限性能结果保留在主变更的历史工件。正式性能验收使用 P01 确认的目标规格和负载。 [历史性能验证](../20261112-security-tenant-organization-switch/LEDGER-PERFORMANCE-CONTROLS.md)

F12实际补验另发现主变更标准OAuth RT撤销失败（F12-N01）；安全修复与新包复验仍由主变更跟踪。本专项不承接或掩盖该安全失败，解除性能门禁也不能解除安全/目标发布门禁。

F13更新：主变更标准RT撤销P1已修复，A13/V02功能安全验收完成；本专项性能仍未通过、状态draft、发布阻断不变，不将安全通过转换为性能通过。目标环境发布依赖同样保留。

F14跟进：主变更新增组织恢复/AT-only名额边界修复及复验，不扩大性能范围；本专项仍draft、未通过且阻断发布。主变更收口状态以其F14最新证据为准。

F14验收更新：主变更两项修复及57/418、40组三VM功能安全复验完成；本性能专项仍draft、未通过且发布阻断，不因A13/V02重新收口解除。

主变更归档承接（2026-11-15）：用户已授权组织切换与账本功能安全基线更新current后归档；本专项继续active/draft、未通过且独立阻断发布，不改变原门槛/失败数值或目标规格/QPS待确认状态。前置验收以主变更F14及CLOSEOUT为准，归档不解除门禁。
