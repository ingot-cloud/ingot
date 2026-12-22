# 正式验收任务

承接[原总表](../../archive/2026/20261216-framework-file-center/TASKS.md)、[P2 部署余项](../../archive/2026/20261216-framework-file-center/phases/phase-02-integration/TASKS.md)、[P3 完整任务](../../archive/2026/20261216-framework-file-center/phases/phase-03-management/TASKS.md)及[P4 复验](../../archive/2026/20261216-framework-file-center/phases/phase-04-extensions/VALIDATION.md)。后端独立记录证据，与[对仓](../../../../../ingot-admin/specs/changes/active/20261222-common-file-release-acceptance/TASKS.md)逐项对齐。下列项目均待完成。

- [ ] V1 在冻结制品执行 B3V/F3V 和 B3DV/F3DV 余项。对照 IAM 精确权限、来源及字段、会话变化和真实存储，复核作业与原单、撤权重授、事件乱序和清理竞争。验证只读库、集群、调度及独立环境条件。覆盖 SYSTEM、只读、配置、显式内容、限定组织、发布、全域策略、销毁和租户身份。复验两站人工挑战、远程策略初始分组与取消。
- [ ] V2 保留默认批查 B，验证 50 个不同头像、实际字段与授权计数、命中后撤权和跨组织隔离，记录 C 关闭的决策及未跑范围。
- [ ] P3-04 / V3 分别验证标准版、增强版的 MinIO 热与低命中、双时长、固定和真实联动矩阵、2 RPS 及启动期压力。保留 503、限流、缺图、低命中超时和 P95 超限，逐窗按[双口径](../../archive/2026/20261216-framework-file-center/phases/phase-03-management/SINGLE-HOST-SLO.md)比较前后基线，不能用单机抽样替代。
- [ ] P3-05.5 / V4 补齐同版镜像、资源总量、多实例、实际分区、双入口和物理带宽证据。核验 DNS、ACL、证书轮换、故障饱和恢复、切流回退。独立物理节点按现场部署范围另行确认。
- [ ] V5 执行专项负载和长时间稳定性验证。核对连接、内存、对象、额度、副本回收、排队和审计，记录失败与恢复时间。
- [ ] P4 验证站点实际授权、私有桶与受管别名、代理配对、挑战策略分发及扩展启停。演练分享回收、分片释放、迁移冲突保留和反向切回。
- [ ] P3-05.7 与[现场验收](../20261031-security-same-origin-release-acceptance/TASKS.md#file-center)按版本汇总原始证据、计数与未测项。两仓分别签收并评审正式发布。当前阻断发布。
