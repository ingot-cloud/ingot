# 实施总表

## 2026-12-22 完成记录

- [x] 本机功能已验收并提交 main。见[归档结论](./README.md)和[最终复审](./FINAL-REVIEW.md)。
- [x] P2 现场验收、P3-04、P3-05.5 / .7、V1–V5 和 P4 发布条件已拆至[独立专项](../../../active/20261222-framework-file-release-acceptance/TASKS.md)。下方保留历史检查状态。空框均为移交范围，未判为通过。

## 历史执行记录

> [P4](./phases/phase-04-extensions/TASKS.md) 已完成[隔离联验](./phases/phase-04-extensions/EXTENSIONS.md)和[本机双站点功能复验](./phases/phase-04-extensions/VALIDATION.md)，保持 validating。[最终复审](./FINAL-REVIEW.md)通过，双站点人工登录滑块和分享挑战后单次写入已核验。各扩展开关默认关闭，完整性能验收暂缓，目标环境与正式发布门禁保留。

> 2026-12-21 [P3 功能复核](./phases/phase-03-management/FUNCTIONAL-REVIEW.md)通过。按用户最新确认，已满足 P4 开发准入条件，尚未开工。完整性能验收暂缓，正式发布仍受门禁约束。以下历史结论按当时口径保留。

> 2026-12-21 [IAM 就绪、故障转移与 P3 复审](./phases/phase-03-management/FAILOVER-REVIEW.md)完成本机双站点验证。两版权限各 243 次，增强版单副本退出后事件自动确认。P3 仍开放，完整性能验收暂缓，P4 未准入，保留正式发布门禁。

> 2026-12-21 [权限竞态及副本退出复验](phases/phase-03-management/V1-RACES.md)完成本机标准版定向验证，保留启动期失败、完整性能验收和正式发布门禁。P3 未关闭。

> 2026-12-21 [修复后双站点联验](phases/phase-03-management/V1-DUAL-RECOVERY.md)完成两种单机布局的权限与故障选测，并验证历史缺失原件的离线处置。P3 仍开放，完整性能验收暂缓，P4 与正式发布均未放行。

> 2026-12-21 [P3 权限与恢复复验](phases/phase-03-management/V1-AUTH-RECOVERY.md)已补测跨组织权限、取件期限、事务回滚和原件补偿。继续暂缓完整性能验收。P3 仍开放，未准入 P4，正式发布门禁保留。

> 2026-12-21 后续按用户调整改为[单机抽样与容量推算](phases/phase-03-management/SINGLE-HOST-SAMPLE.md)，停止本机完整长测。保留原时延判据、未通过项和正式发布门禁。低命中有可用性失败，P4 未准入。

**P3 功能交接已完成。** [分阶段任务](./phases/phase-03-management/TASKS.md#p3-05)保留[本机记录](./phases/phase-03-management/DIRECT.md)和 P3-04 历次失败。C 继续关闭。B3V/F3V 最终制品全表、P3-05.5 和 .7 的正式发布复核保持开放。

> 原范围已批准，P3-05 按 .1–.7 的联合退出条件依次实施，已有失败保持开放。P1 隔离复验通过，P2 复审修正和本机复验通过，P3 已重新打开默认 MinIO 双口径门禁，P4 未启动。后续阶段和正式性能验收独立。

- [x] B00 用户明确确认 [需求](./REQUIREMENTS.md)、[设计](./DESIGN.md)、[外部接口](./API.md) 和 [内部协议](./INTERNAL.md)，核定显式授权、事务裁决、单协议初装、默认值与压测环境。状态 approved 后开工转 implementing。
- [x] B01 对照[前端总表](../../../../../../ingot-admin/specs/changes/archive/2026/20261216-common-file-center/TASKS.md)冻结 FC1 版本和样例。每次改接口先更新后端和前端副本，重新确认偏差。前端批准独立。

| 阶段 | 依赖 | 交接证据 |
|---|---|---|
| [P1 · 服务与协议](./phases/phase-01-foundation/TASKS.md) | B00、B01 | 身份、代理、上传绑定、读取、错误的接口夹具与隔离测试 |
| [P2 · 业务接入与性能](./phases/phase-02-integration/TASKS.md) | B1、前端 F1 | 业务写入矩阵、故障注入、两端网络记录与容量对照 |
| [P3 · 平台管理](./phases/phase-03-management/TASKS.md) | B2、前端 F2 | IAM 资源和菜单、权限矩阵、删除恢复及审计证据 |
| [P4 · 扩展](./phases/phase-04-extensions/TASKS.md) | B3、前端 F3 | 分享与分片、配额、空间迁移和故障恢复记录 |

- [x] B1 提供隔离服务与夹具，B1V 与 F1V 联验通过。 复验包含 50 张不同的有效头像。 [验收记录](./phases/phase-01-foundation/ACCEPTANCE.md)
- [x] B2 阶段二与 F2 联验，事务恢复和性能分别记录。见[首轮本机联验](./phases/phase-02-integration/FINAL.md)和[复审修正与复验](./phases/phase-02-integration/RECHECK.md)。
- [x] B3 [功能交接](./phases/phase-03-management/FUNCTIONAL-REVIEW.md)。阶段三与 F3 联验，无权读取、冲突及销毁保护通过。 [首轮验收](./phases/phase-03-management/ACCEPTANCE.md)和[复审修正与真实联验](./phases/phase-03-management/RECHECK.md)
- [x] B4 [阶段四](./phases/phase-04-extensions/TASKS.md) 与 F4 在隔离环境验证各能力启停、迁移切回、续传和分享撤销。
- [x] BV [本机双站点功能复验](./phases/phase-04-extensions/VALIDATION.md)完成。覆盖新库初始化、真实登录授权、双向认证、撤权重授、IAM 重启、分享脱敏与存储切回，命令与未测项见记录。
- [x] [归档前最终复审](./FINAL-REVIEW.md) B01–B14。核对 P1–P4 的权限、数据一致性、异常恢复和实际请求，回归已修问题并记录未测项。
- [x] 两站人工通过登录滑块，分享挑战后经确认只新增一次，已撤销。见[实测记录](./FINAL-REVIEW.md)。目标站点配置、性能和正式发布独立验收。
- [x] BC 已核对规则、技能、示例和交付说明，验收后更新当前基线、索引与[完成记录](./README.md)。

## 复审跟踪

| 风险 | 后端验收 | 前端联验 |
|---|---|---|
| 动态管理员、显式授权、撤权和元数据泄露 | B12、B31–B33 | F11、F31–F34 |
| 提交结果未知、导出误删、跨域同字段乱序 | B13、B22–B24 | F12、F23–F24 |
| 批量回源、错误拆分、代理鉴权 | B14、B25 | F13–F14、F22、F2V |
| 业务字段语义和下载状态 | B21–B23 | F21、F23–F24 |
| 公开、策略、分享、续传、配额和受管空间搬运 | B33–B34、B41–B44 | F33–F34、F41–F43 |

遇到契约偏离、授权语义放宽、来源无法识别、数据库结构不符或不可逆操作缺少恢复证据时，暂停受影响能力的启用，保留可独立验证的工作。

[P3 二次复验](./phases/phase-03-management/CLOSURE.md)已完成测量，业务 P95 超限，见 [分阶段任务](./phases/phase-03-management/TASKS.md)。P4 未启动。

P3 性能专项由[阶段任务](./phases/phase-03-management/TASKS.md)跟踪，B3V、F3V 与正式发布门禁独立。

[P3 性能专项结果](./phases/phase-03-management/PERFORMANCE.md)覆盖二次复验的本机状态。独立文件库、RustFS 组合最大增幅 7.92%。其余部署组合、正式容量与发布另验。

P3 默认 MinIO 双口径门禁重新开放，见[阶段任务](./phases/phase-03-management/TASKS.md)。当时暂停 P4。

2026-12-17 [默认 MinIO 与双口径复验](./phases/phase-03-management/DUAL.md)更新本机判定。P3-01、02、03、05、06、07 已完成，两组均有 P95 超限，P3-04、B3V 与 F3V 仍开放。历史单口径结果不再作为阶段通过依据。P4 未启动。

2026-12-18 [第三阶段资源隔离复验](./phases/phase-03-management/ISOLATION.md)完成。默认 MinIO 热、低命中各 51 窗，分别有 31、34 个压力窗超限。P3-04、B3V、F3V 仍开放，未开始第四阶段。

2026-12-18 [正常业务连续性补测](./phases/phase-03-management/CONTINUITY.md)已执行。正常读写通过，HTTP/1.1 同源连接饱和时存在排队，双口径 P95 仍超限，P3-04、B3V 与 F3V 保持开放。未开始第四阶段。

2026-12-18 [第三阶段慢响应与共享资源专项](./phases/phase-03-management/SLOW.md)已复验。慢头像和真实多标签调度整改完成，直接 HTTP/1.1 六批边界仍有排队。默认 MinIO 两组共 102 窗，热组 34/38、低命中组 33/38 个压力窗超限。P3-04、B3V、F3V 保持开放，未开始 P4。

2026-12-18 [HTTP/1.1 与本机 MinIO 复验](./phases/phase-03-management/HTTP1.md)完成。六批慢头像时首个成员请求发送前等待降至 1 ms，平台五路下载时业务读取成功。102 窗中热组 31/38、低命中组 34/38 个压力窗超限。后端首次并发绑定修复后另测 12 窗，4 个混合窗全部超限。P3-04d、P3-04h、P3-04k、B3V 与 F3V 保持开放，未开始第四阶段。

2026-12-18 [IAM、在线会话和 CPU 专项](./phases/phase-03-management/AUTH-PERF.md)完成实现与复验。真实登录、跨租户隔离、即时限制、50 个不同头像和下载保护通过。正式 102 窗中热组 33/38、低命中组 30/38 个压力窗失败，其中一窗有 8 批限流。同实例另测 5 窗无拒绝，两个混合窗仍超限。P3-04d、P3-04h、P3-04k、P3-04n、B3V 与 F3V 保持开放，未进入第四阶段。

## 第三阶段独立文件入口

- [x] B3D 对齐 20261216-framework-file-center 和 20261216-common-file-center 的 FC1、鉴权边界、入口清单及环境，分别取得实施确认。
- [x] P3-05.1–.2 第一轮实现只读会话鉴权、挑战与直连传输，本机验证文件路径不依赖 Gateway。
- [ ] V1 补齐本轮记录列出的身份竞态、策略、角色与部署矩阵，再判定联合退出。
- [ ] P3-05.3–.5 完成共享服务预算、IAM 实时批查、三种部署与多入口故障验证。本轮只验本机，保留正式发布门禁。
- [x] P3-05.6 [保持 C 关闭](./phases/phase-03-management/V4-TOPOLOGY.md)。B 完整实时批查不依赖签发或优化存储，未证明净收益。
- [ ] P3-05.7 修正传输计数，按稳定基线、完整固定矩阵、真实联动和专项负载分别判定。
- [ ] 按[联合验收表](./phases/phase-03-management/ACCEPTANCE.md#p3-05)记录每一项证据。安全、负载或双口径未通过时不得关闭正式验收或发布。

- [x] P3-05.1 / .2 完成第 1–6 项代码、接口约定和本机核心场景。见[阶段任务](./phases/phase-03-management/TASKS.md#v1-整改)和[联合复验](./phases/phase-03-management/V1-RECHECK.md)。第 7、8 项转入 .3。
- [x] 2026-12-19 人工挑战五项、取消建单与远程策略启动修复、双站点及跨组织复测。见[补充联验](./phases/phase-03-management/V1-HUMAN.md)。
- [ ] 完整 V1 余项继续按[阶段验收表](./phases/phase-03-management/ACCEPTANCE.md#p3-05)逐项核验。与 .3 分项跟踪。

- [x] P3-05.1 / .2 二次复审 R1–R5 实施和已覆盖的关键 V1 联验，人工通过后的回放单列。见[二次联验](./phases/phase-03-management/V1-FOLLOWUP.md)与[阶段跟踪](./phases/phase-03-management/TASKS.md#v1-二次复审)。R6 合并到 .3 第 8 项。

- [x] P3-05.1 / .2 第三轮六项整改和关键复验已完成，见[联验结果](./phases/phase-03-management/V1-ROUND3.md)及[阶段跟踪](./phases/phase-03-management/TASKS.md#v1-第三轮复审)。后续范围见[第三阶段](./phases/phase-03-management/TASKS.md#p3-053-资源隔离)。

- [x] [P3-05.3 本机联验](./phases/phase-03-management/V4-JOINT.md)验证 9 组逐池饱和、3 组专用连接耗尽、跨进程传输、App 真实身份及大文件并发时业务连续性。
- [x] P3-05.3 [写入定频复测](./phases/phase-03-management/V4-WRITES.md)完成两组各七窗、六个串行窗口及远程安全策略刷新耗时核对。
- [x] P3-05.3 [查单分段复测](./phases/phase-03-management/V4-RECEIPTS.md)核对 960 条查单的两次鉴权、IAM、数据库和连接器调度。保留计划 P95 单侧增长 12.91% 的结果。
- [x] P3-05.3 [业务预留与账号对照](./phases/phase-03-management/V4-BUDGET.md)完成本机业务连续性验证。保留查单、成员页及初始化的性能超限，B3V / F3V 未通过。
- [x] P3-05.4 [默认 B 批查与展示](./phases/phase-03-management/V2-BATCH.md)完成 144 次授权对照和 40 次冷、热切页。完整 V2 组合另验，C 关闭。
- [ ] P3-05.5 [三种部署与回退](./phases/phase-03-management/V4-TOPOLOGY.md)完成本机多实例、证书轮换、故障及恢复。保留同版镜像与资源总量复核。
- [x] P3-05.7 [直连负载校准](./phases/phase-03-management/V3-CALIBRATION.md)完成固定和真实列表的短窗诊断，保留失败窗。完整矩阵与 V5 仍开放。
- [x] P3-05.7 [独立发压和背景分区复测](./phases/phase-03-management/V3-PARTITION.md)已记录基线波动。V3 未通过，正式矩阵未启动。
- [x] P3-05.7 [接收端排队与 CPU 复核](./phases/phase-03-management/V3-RECEIVERS.md)已完成诊断及两仓记录。保留健康窗拒绝和业务超限。
- [x] P3-05.5 / .7 [宿主与矩阵诊断](./phases/phase-03-management/V3-HOST.md)记录两档缓存、固定与联动、独立补测、绑定正反序和原始中断。P95 与正式门禁保持开放。
- [x] 2026-12-21 B3V / F3V [本机权限复核](./phases/phase-03-management/PERMISSIONS-RECHECK.md)完成 125 项断言和浏览器对照，清理作业查单撤权问题已修复并联验。
- [x] 2026-12-21 P3-05.5 / .7 完成[单机 P95 候选口径](./phases/phase-03-management/SINGLE-HOST-SLO.md)及增强版主矩阵、独立补测试算。本轮不测试物理独立部署。
- [x] 2026-12-21 用户确认两仓采用[单机业务 P95 标准](./phases/phase-03-management/SINGLE-HOST-SLO.md)，独立物理部署不在本阶段验证范围。正式发布条件不变。
- [ ] 分别对标准版和增强版取新样本，按新版 V3 复验，正式发布前复核其余门禁。
- [x] 2026-12-21 单机采集和复算按真实部署绑定实例、资源和时延标准。分别检查两侧及两个时钟，保留原 10% 提醒和独立的基线稳定性判定。
- [x] P3-05.5 / .7 [就绪交接与 CPU 诊断](./phases/phase-03-management/V3-READINESS.md)核对三档准备、完整预热、实例连续性、线程运行时间与 JVM 抽样。未解除 P95 门禁。
- [x] P3-05.5 / .7 [网关、JVM 与调度诊断](./phases/phase-03-management/V3-TRANSIT.md)关联 5,250 条请求，复算连续基线和独立混合对照。稳定基线下仍超限，未改变门禁。
- [x] P3-05.5 / .7 [本机启动诊断](./phases/phase-03-management/V3-STARTUP.md)复原头像并发，复验分档启动、原预热、两轮 13 窗和业务逐请求。最终 14/16 项 P95 超限，未准入。
- [x] P3-05.5 / .7 [本机逐请求对照](./phases/phase-03-management/V3-CHAIN.md)核对入口、会话读取、IAM、在线核验和主库，验证新连接自动归组。
- [x] P3-05.5 / .7 [双专池诊断](./phases/phase-03-management/V3-AUTH-POOL.md)核对 JVM 恢复、主库连接预算、两端调用和按来源采样。性能及部署验收仍开放。
- [x] P3-05.5 / .7 [IAM 文件授权专池](./phases/phase-03-management/V3-IAM-POOL.md)完成增强版隔离诊断和预算订正。保留压力失败及其余部署门禁。
