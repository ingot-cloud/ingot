# 正式验收任务

承接[原总表](../../archive/2026/20261216-framework-file-center/TASKS.md)、[P2 部署余项](../../archive/2026/20261216-framework-file-center/phases/phase-02-integration/TASKS.md)、[P3 完整任务](../../archive/2026/20261216-framework-file-center/phases/phase-03-management/TASKS.md)及[P4 复验](../../archive/2026/20261216-framework-file-center/phases/phase-04-extensions/VALIDATION.md)。后端独立记录证据，与[对仓](../../../../../ingot-admin/specs/changes/active/20261222-common-file-release-acceptance/TASKS.md)逐项对齐。下列项目均待完成。

- [ ] V1 在冻结制品执行 B3V/F3V 和 B3DV/F3DV 余项。对照 IAM 精确权限、来源及字段、会话变化和真实存储，复核作业与原单、撤权重授、事件乱序和清理竞争。验证只读库、集群、调度及独立环境条件。覆盖 SYSTEM、只读、配置、显式内容、限定组织、发布、全域策略、销毁和租户身份。复验两站人工挑战、远程策略初始分组与取消。
- [ ] V2 保留默认批查 B，验证 50 个不同头像、实际字段与授权计数、命中后撤权和跨组织隔离，记录 C 关闭的决策及未跑范围。
- [ ] P3-04 / V3 分别验证标准版、增强版的 MinIO 热与低命中、双时长、固定和真实联动矩阵、2 RPS 及启动期压力。保留 503、限流、缺图、低命中超时和 P95 超限，逐窗按[双口径](../../archive/2026/20261216-framework-file-center/phases/phase-03-management/SINGLE-HOST-SLO.md)比较前后基线，不能用单机抽样替代。
- [ ] P3-05.5 / V4 补齐同版镜像、资源总量、多实例、实际分区、双入口和物理带宽证据。核验 DNS、ACL、证书轮换、故障饱和恢复、切流回退。独立物理节点按现场部署范围另行确认。
- [ ] V5 执行专项负载和长时间稳定性验证。核对连接、内存、对象、额度、副本回收、排队和审计，记录失败与恢复时间。
- [ ] P4 验证站点实际授权、私有桶与受管别名、代理配对、挑战策略分发及扩展启停。演练分享回收、分片释放、迁移冲突保留和反向切回。
- [ ] P3-05.7 与[现场验收](../20261031-security-same-origin-release-acceptance/TASKS.md#file-center)按版本汇总原始证据、计数与未测项。两仓分别签收并评审正式发布。当前阻断发布。

## 2026-12-22 部署材料复核

本机复核对应[文件中心部署与回退](../../../../deploy/services/FILE-CENTER.md)，与前端 20261222-common-file-release-acceptance 联合核对。以下结果不勾选现场任务。

- 在 DEV、TEST、PROD 逐组比对七服务导入顺序、14 个 Data ID 和变量目录。环境准备测试 39 项通过，未配置 IDEA_HOME，跳过 IntelliJ 本机序列化检查。七个 bootJar 的 Spring 配置绑定已核对。
- 部署工具 52 项通过。交付测试在本机通过 44 项（含受保护配置），另 3 项接收脚本使用 Linux 和 GNU tar 通过。IAM 初始化 28 项、数据库来源 6 项、身份库 29 项通过。身份库测试已按 Mapper 的 include 展开实际成员关系片段，业务 SQL 未修改。五库结构指纹核对通过。使用隔离 MySQL 8.4 和临时维护镜像验证五模块同库共 10 步、重复执行无写入、并发锁、摘要变动和异常结构拒绝。
- Gradle 对全量和 File 单项执行任务预览。使用实际组装逻辑和本地测试输入检查 TEST、PROD 的全量、File 单项及原六项选择。全量含五份 SQL，增量不含初装 SQL。直接部署包和全量目录均能在仓库外生成拓扑。
- 使用双宿主构建产物与合成镜像归档验证联合包收集、模板摘要和单、双副本渲染。未推送镜像，未运行真实七镜像安装、目标机切流或故障回退。上线前按上表在冻结版本重验。
