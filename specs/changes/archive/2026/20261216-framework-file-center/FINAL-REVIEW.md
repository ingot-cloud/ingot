# 文件中心 P1–P4 最终功能复审

> 复审后的决定见[功能归档](./README.md)。用户已确认验收，当前基线已更新。以下记录复审当时的结论，[正式发布验收](../../../active/20261222-framework-file-release-acceptance/TASKS.md)仍开放。

**本机功能复审通过，建议进入用户验收。** 当前为 validating，尚未合并或归档。关联 [20261216-common-file-center 前端复审](../../../../../../ingot-admin/specs/changes/archive/2026/20261216-common-file-center/FINAL-REVIEW.md)。以下编号用于本次复审。表中「本轮」指当前工作树的自动化或隔离联验，「复用」指已完成的分阶段验收，不计入本轮执行数。

## 发现与处置

1. **高优先级，迁移作业可见性，已修复。** 对仅失去某一组织范围的管理员，已有作业返回 403，未知编号返回 404。原操作回执还会返回作业编号。修复前 `FileGovernanceTest.migrationVisibilityFollowsCurrentScopeForProgressAndReceipt` 同时复现两处差异。现由 `FileMigrations.visibleJob` 统一检查当前存储读取、迁移、跨组织及来源目录范围。任一项不可见就隐藏整个作业，查询和回执均不披露进度或编号。无迁移资格时先拒绝。测试覆盖重授和来源撤回元数据。
2. **中优先级，挑战配置，已复验。** 隔离站点最初只在 File 加入文件写入策略。Gateway 验证时无法按 scope 找到签发策略，未产生分享。同步两端策略后通过。已补[部署说明](../../../../../nacos/README.md)，未修改默认登录挑战或开启文件扩展。
3. **中优先级，前端分片原单，已修复。** 共享 SDK 曾允许取消覆盖待核对操作号，详情和浏览器回归见对仓报告。FC1 无变更。

## 本轮双站点实测

环境为本机独立 HTTPS 两端口、Chrome、Nginx、Gateway、BFF、Auth、Security、IAM、Member、File、MySQL 8.4、Redis、MinIO。使用临时账号与授权数据，变更角色分配在隔离 IAM 库完成，权限仍由实际服务裁决。

- 平台与租户分别以正常登录策略收到 412，人工拖动滑块，验码 S0200，登录与 bootstrap 均 200。租户选择组织进入成员页，平台分享深链为 404，未发平台管理请求。
- 另开会话单独测试文件挑战。为准备会话，仅在隔离站点临时调整登录匹配路径，并让 Gateway 和 File 加载同一写入挑战。首次等待超时和策略不匹配均未新增分享。人工通过后，按用户明确授权由自动化点击浏览器确认框。两次 POST 的正文和非空幂等键相同，先 412、后 200。分享从 6 条增至 7 条，累计 7 条 SHARE_CREATE 提交审计。匿名下载 8,388,623 字节，关闭弹窗、撤销后再取 404。凭据与完整分享路径扫描覆盖七服务、重启前日志及代理，零命中。取消、配额和分片挑战的无写入证据见[上一轮](./phases/phase-04-extensions/VALIDATION.md)。
- 原库包含平台附件和租户成员头像。显式跨组织文件权限未授予头像的业务可见性，整空间迁移拒绝 403。另建隔离文件库验证正向和反向迁移，先迁平台 PDF，再加入可见组织 Logo，混合迁移每次切换 2/2。每次核对目录、PDF 全文、Range 前 8 字节及租户拒绝。撤掉组织范围后，Logo 从目录消失，平台附件仍在。两轮均已切回。
- 原库 24 条提交，4 条预期拒绝（1 次版本冲突、3 次拒权）。迁移库 18 条提交，1 次在用禁用被拒，4 次迁移均有排队和成功审计。两库各 2 个已绑定文件，均无未决操作、残片、原件在途写入、有效分享或预留。迁移库原空间 8,389,886 字节，备用空间保留 2 个延迟回收副本，占用相同，空间与配额合计均为 16,779,772 字节。延迟回收见[扩展联验](./phases/phase-04-extensions/EXTENSIONS.md)。

| 迁移权限实测 | 已有作业 | 未知编号 | 原操作回执 |
| --- | --- | --- | --- |
| 有权限或恢复原范围 | 200 | 404 | 200 |
| 保留迁移权限，失去作业内组织 | 404 | 404 | 404 |
| 撤销显式迁移授权 | 403 | 403 | 403 |

## 复审矩阵

| 编号 | 通过依据与边界 |
| --- | --- |
| B01 架构 | 本轮核对 File 管理字节、引用和作业，Auth 管会话，IAM 与 Member 保留业务判定。部门导入仍使用 IAM 私有桶，须预建，未将其改成通用下载。见 [P2 交接](./phases/phase-02-integration/CLOSURE.md) |
| B02 身份 | 本轮两站登录、未登录 401 和撤权。复用[双站点复验](./phases/phase-04-extensions/VALIDATION.md)首次改密、切组织和退出，以及[会话竞态](./phases/phase-03-management/V1-RACES.md) |
| B03 权限 | 本轮 SYSTEM 缺显式授权时写空间和配额 403，跨租户查上传拒绝，组织范围收窄与恢复见上。只读、配置、内容、字段、引用、缓存命中及失权复用[角色复核](./phases/phase-03-management/PERMISSIONS-RECHECK.md)与[故障转移](./phases/phase-03-management/FAILOVER-REVIEW.md) |
| B04 读取 | 本轮原件、206 和跨域拒绝。缩略图、50 个不同头像、局部失败和批查复用 [P1](./phases/phase-01-foundation/ACCEPTANCE.md) 与 [P2](./phases/phase-02-integration/RECHECK.md) |
| B05 上传 | 本轮格式、摘要、声明、限额、重复片和绑定。用途、到期、取消竞争及重复提交结合 File 测试和 [P2 验收](./phases/phase-02-integration/ACCEPTANCE.md) |
| B06 消费者 | 本轮成员头像和组织 Logo 从 READY 到 BOUND。替换、保持、清空、应用图标、导出、本人下载及密码文件并发仅领取一次复用 [P2 交接](./phases/phase-02-integration/CLOSURE.md)和[复验](./phases/phase-02-integration/FINAL.md) |
| B07 治理 | 本轮列表、详情、引用、作业与审计。统计、回收、恢复为停用、再次回收、永久清理及越权隐藏复用 [P3 验收](./phases/phase-03-management/ACCEPTANCE.md)和[功能复核](./phases/phase-03-management/FUNCTIONAL-REVIEW.md) |
| B08 策略 | 本轮预览、版本冲突、禁止再允许分享，原链接仍失效。公开与撤回复用 [P3 联验](./phases/phase-03-management/RECHECK.md) |
| B09 分享 | 本轮首次签发、两站匿名访问、撤销、过期 410、失权重授后旧链接 404 和日志脱敏。IAM 重启前后同授权链接复用[双站点复验](./phases/phase-04-extensions/VALIDATION.md) |
| B10 分片 | 本轮 8 MiB 加 15 字节，两次传首片结果相同，跨身份写入拒绝，完成并核对摘要。并发、租约、取消、清理结合 File 测试和[扩展联验](./phases/phase-04-extensions/EXTENSIONS.md) |
| B11 存储 | 本轮 2 KiB 上限拒绝 413，调额 640 MiB 后预留、结转和释放，迁移见上。RustFS、并发扣额、复制中断、恢复及回退见[扩展联验](./phases/phase-04-extensions/EXTENSIONS.md) |
| B12 一致性 | 本轮查单和撤权，复用[业务回滚与原件补偿](./phases/phase-03-management/V1-AUTH-RECOVERY.md)、[事件重投与乱序](./phases/phase-02-integration/FINAL.md)、[依赖故障及恢复](./phases/phase-03-management/V4-JOINT.md)。短时 503 仍需按原号核对 |
| B13 部署 | 本轮新库、IAM 种子、配置、两层代理和受信入口。启停顺序、独立资源与回退复用[拓扑验证](./phases/phase-03-management/V4-TOPOLOGY.md) |
| B14 质量 | 复核迁移查询共用判定、事务内回执、资源释放、有限重试和异常脱敏。与历史清理作业隐藏规则对齐，回归及剩余条件见下 |

## 契约与自动化

[FC1](./API.md) 与前端副本用 cmp 逐字节比对通过。核对控制面 `/api/file/v1`、原件和分片 `/files/v1`，实际请求覆盖 POST 建单、PUT 分片、POST 完成、PATCH 业务绑定、GET 作业及原单、DELETE 撤销分享时提供带引号的 If-Match。图片缺省保留、显式清空及替换凭证分别处理。核对状态枚举、字符串版本、权限域、UTC 到期、二进制与加密响应边界。先升级库、授权和服务及代理，再部署前端，默认关闭扩展。

JDK 21，Gradle 离线执行相关模块 test，合并各模块最后一次 XML 结果。共 2,260 项，2,241 通过，19 项按环境条件跳过，0 失败。Auth 首次缺测试账本地址，补独立库、Redis 和测试包后通过。IAM 复跑启用 MySQL HTTP、MinIO 和账本测试。File 重建 bootJar 后复跑 MySQL、Redis、MinIO 和长租约测试。

| 模块 | 通过 | 条件跳过 |
| --- | ---: | ---: |
| Commons、Access Control、File Client、Download、Gateway Rule Client、OSS Common、Security Common | 238 | 0 |
| Gateway、BFF、Member | 127 | 0 |
| IAM | 1,578 | 6 |
| Auth | 222 | 13 |
| File | 76 | 0 |

另验 IAM 生成物、File 发布数据库清单，IAM 初始化种子 28 项和部署池及拓扑 11 项均通过。条件跳过集中在 IAM 专项场景、只读 MySQL、账本集群与调度、外部配置和容量等，不计为通过。

## 归档与发布

- 本轮复审未发现尚未修复的功能阻断。BC 仍需核对交付说明、示例和技能，尤其区分旧 OSS 签名 URL 与 FC1 引用读取。确认 IAM 私有导入桶及挑战策略的部署说明。用户验收并合并后再更新 current、完成记录与跨仓归档链接。
- [P3 独立门禁](./phases/phase-03-management/FUNCTIONAL-REVIEW.md)继续保留。未重跑冻结制品全角色表、V3 完整性能矩阵、V5 长稳及独立物理节点。已有时延和低命中未通过记录有效。目标域名、证书、网络、配置分发与回退待现场核对。不得据此放行正式发布。
