# 持久化安全会话账本规格

## 权威与存储

Auth独占事务安全账本写入。BFF、Gateway、资源服务从受服务认证保护的权威通道读取身份；Redis、进程缓存和JWT本身不能替代在线登记或作为故障时的正向认证宽限。存储/一致性状态不确定返回503，不能伪装为零候选、空会话或认证成功。

Auth库包含九表：`auth_security_control`（结构/实例/执行门禁）、`binding`、`context`、`session`、`token`、`operation`、`scope`、`outbox`、`signing_key`；后八表同用`auth_security_`前缀。IAM库独立保存`iam_security_mutation`，它只证明本地业务事务结果，不证明身份有效，不存密码或凭据。权威DDL和运行入口见[Auth运行手册](../../../../databases/auth/README.md)。

内部ID为不透明字符串，索引使用独立HMAC-SHA256，敏感快照以带keyId和AAD的AEAD加密。瞬时字段UTC DATETIME(6)，接口时间ISO-8601 UTC；JWT NumericDate、TTL和OAuth数值时间保留协议语义。部门集合及嵌套映射防御性复制，读取不能修改当前身份，存储JSON契约保持。

控制实例`authorityIncarnation`及模式门禁必须匹配。运行只接受当前实例已登记凭据，不从旧JWT、HttpSession或Redis导入有效身份。[JWT 签名密钥](../jwk-management/SPEC.md)保存在加密账本，不能由缓存回滚替换。直接吊销的待补钥工单在新版本激活前保留，完成后随账本保留策略处理。

## 幂等签发与激活

绑定slotEpoch隔离重新登录，root保存原登录绝对截止及当前sid/generation，operation固定来源、目标、请求摘要、结果sid和执行fence。公开contextVersion是当前BFF会话关联的公开事务ID，不是凭据。

准备、候选签名和正式激活分开。IAM/策略/签名等外呼不占长行锁；签发前登记固定操作与结果，重试只能取同一结果。PENDING候选不能用于资源认证。Auth本地事务按既定凭据/撤销范围及绑定/root/session顺序核对来源CAS与执行fence，激活结果、消费旧凭据、推进代次和登记outbox；旧worker或竞争失败候选不能覆盖新代次。

持久提交后才报告成功、写Cookie。已完成结果交付仍须在IAM账号检查后最终重验，不能以COMPLETED事实跳过凭据或账号门禁。未采用、失败或未交付候选进入可靠回收；未知结果查询原操作，不重复签发。

## AT、RT与撤销

资源认证同时验证JWT和实际AT的HMAC登记、ACTIVE状态、有效期、当前sid/root/generation及正式撤销范围；仅sid存在不足以证明AT获准。普通refresh复用sid，组织切换建立新sid；合法轮换前AT可按原期限继续有效。refresh消费和保存使用版本条件及凭据证明，旧快照不能覆盖撤销或复活已消费RT。

标准`POST /oauth2/revoke`沿用OAuth客户端认证和空200响应。只根据已登记token及认证客户端定位固定sid，未知/重复token幂等；他客户端凭据拒绝，持久性失败503，不提前确认。token_type_hint不能改变实际凭据类型。

RT撤销关闭其固定sid/族及所有已签发AT，只有root仍指向该sid才关闭root；已消费旧RT不能扩展到新sid。AT单独撤销选定AT并同步当前快照失效metadata，保留其他未过期ACTIVE/PENDING的AT/RT（包含历史AT索引）。固定sid已无有效AT/RT时，同一事务退休该sid、条件关闭其root，释放并发会话名额；重复或迟到旧撤销不能影响新登录。撤销不走签发save、不延长任何截止、不解除凭据BLOCKED状态。

## 注销、恢复与安全变更

BFF注销绑定请求创建时捕获的contextVersion及正式Cookie证明，校验Origin/CSRF/指纹。错位绑定不能只凭事务ID关闭其他root；合法原Cookie可证明原归属，迟到旧注销仅关闭原root。200表示持久撤销完成，不发送正式或绑定Cookie的Set-Cookie删除；旧Cookie自然过期，新登录覆盖。503/超时保持注销待确认，不把未知结果当成功，重试不改绑新Cookie身份。

登录及组织切换恢复统一RECOVER_SESSION，只返回原绑定下仍为当前结果的同一Cookie。要求已有凭据证明、未变化的凭据代次、实时账号安全、正式范围及原操作/绑定/指纹/root/generation/sid/当前AT/恢复窗/截止均有效，IAM返回后最终重验。Gateway只能READ_SESSION，不能调用恢复。账号身份与原组织业务资格分开；原成员失效不能恢复权限，也不自动否定正常账号身份。

IAM密码/重置/锁定/禁用/强制改密等安全变更先在Auth登记固定操作和摘要，推进全局凭据代次并阻断派生能力；原租户正式撤销范围独立处理。IAM本地业务事务在执行fence内写入COMMITTED/ROLLED_BACK结果，Auth按可信结果持久收敛，未知跨库结果保持阻断并可靠重试。行锁内不调用Auth/IAM远程接口，不吞掉撤销失败，不通过删结果/清栅栏回滚。

全局凭据代次约束授权码兑换、RT、切换、候选提交、恢复和完成结果交付。普通另一租户已生效AT保持原正式撤销范围，不把全局派生栅栏误加到全部业务读取；跨租户改密后旧结果不能借此恢复。初始新鲜凭据登录的受限改密入口只由固定操作种类确定，浏览器不能声明豁免。

## 截止、服务认证与可靠任务

root绝对截止在原登录确定。派生会话取来源BFF与Auth凭据链较早截止；AT/RT、Cookie Expires、存储期限和refresh/恢复均不延长。事务默认600秒、执行租约30秒、完成恢复60秒，仍受原截止限制；已交付有效会话不会仅因恢复窗结束被撤销。

内部调用者使用独立密钥及BFF/GATEWAY/RESOURCE角色。HMAC-SHA256绑定方法、精确路径、UTC签名时间和已知DTO规范语义，时钟窗口30秒；Inside只控制内部可达性，不能替代服务认证或用户凭据。生产内部通道须TLS或等效加密，凭据请求日志关闭。BFF浏览器认证响应不暴露AT/RT/sid/正式sessionId；授权会话管理面的sid展示沿既有权限契约。

身份清理、跨库结果、审计和兼容投影通过独立通道、租约、执行代次及幂等投递处理。审计待办与安全提交同事务。投递失败重试，已提交的撤销保持有效。三组首装模板关闭新会话投影，旧投影任务仍可按原截止投递。Redis 缺失、过期或回退均不改变账本事实。

### 可靠任务的调度与领取

Auth 的 `ingot.security.ledger.adaptive-outbox` 和 `ingot.security.ledger.cluster-outbox` 独立配置，变更后逐节点重启。DEV 模板默认启用按需调度，TEST、PROD 采用固定调度，各环境集群领取开关默认关闭。按需调度在提交后唤醒，按到期时间等待并定期补扫。任一节点每通道只有一个调度所有者。

集群领取依赖[迁移 003、004](../../../../databases/auth/README.md)，需先确认所有成员均已应用。领取按通道索引轮转到期待办及过期租约，使用短事务和 SKIP LOCKED，不超出空闲执行槽。完成写回校验租约 fence。回退先关闭集群领取，再视需要关闭按需调度，保留索引和在途持久任务。

集群领取发现任务已到期但跳过了仍被锁定的行时，只追加一次 100 ms 快速复查。仍未拿到任务时按 1 秒间隔等待，数据库异常继续退避。快速复查不改变租约、重试身份或确认条件。

### 双端确认与保留

- Auth 保留九张权威账本表和独立的客户端注册表。新装启用投递证明和 Auth、IAM 双端确认。IAM 的 `auth-incarnation` 须与 Auth 控制记录同代。存量先安装 Auth 005 和 IAM 047，排空不兼容的旧读者与清理器，先启接收方。见[迁移和操作手册](../../../../databases/auth/README.md)。
- Auth 已完成任务与 READY 状态在本地提交，锁外请求 IAM 确认。IAM 只在本地终态、原操作、代次与截止一致时记录 `auth_retain_until`，Auth 取得持久回执后才可推进到 ACKED。双方按较长保护期计算各自的绝对截止。不以丢失响应、缺行、租约超时或一次查询失败替代回执。
- `ingot.security.retention.mode` 默认 `legacy`。普通链与退役签名记录沿用 30 天，已确认投递的普通任务沿用 365 天。只扫描当前生效期限。`observe` 同时比较拟缩短的期限，旧期限仍可生效。要停止物理清理使用 `paused`，投递、确认和撤销照常执行。
- 只有 `enforce` 逐类启用后才适用短期限。会话链和完成的普通安全任务下限 7 天，已确认审计投递下限 30 天，已完成退出的投影任务下限 1 天，双方确认的安全变更下限 90 天。初装未启用这些类别，未开启历史补确认。控制记录、撤销代次、仍有引用、缺证明或未决的记录受保护。
- 固定延迟 60 秒，默认每实例每表一批至多 100 行。仅 Auth 的 Outbox 可用 `ingot.security.retention.outbox-batches` 配置 1–10 批，三组首装和缺省均为 1。满页才续扫，整轮该表共用至多 5 秒。每批独立短事务并复查暂停、主库、实例、复制、池与在线负载。失败批回滚并暂停，已提交批次的游标和统计保留。其他表和跨表组不借新增额度。保护行占扫描名额。锁内核对本代、完整性、所有关联和截止，按原版本删除。刚刚解除待办的父链留至下一轮。异常暂停后须修复、隔离预演和受控重启。相关能力不构成实际站点的回收授权。

### BFF 完成态与恢复材料

Auth 006 增加恢复截止索引。所有节点和维护工具须先能读取 v1/v2。首装 `compact-bff-apps` 为空，`recovery-erasure-enabled` 关闭。满足兼容和回退条件后才独立开启擦除，再按应用启用 v2。新操作创建和激活均核对资格，在途的 v1 不自动升级。旧结果不批量改写。

v2 的 Cookie 索引不保存可逆凭据，完成态只在原操作的恢复窗口内保留一份可逆 Cookie。恢复默认至多 60 秒且不超过会话截止，仍需验证原绑定及实时身份。超过窗口立即拒绝恢复。后台擦除只清除可逆材料，保留迟到注销所需的不可逆证明。每 30 秒扫描实时和历史两类任务，各至多 100 条，共用 5 秒预算。异常暂停该节点的新格式写入与擦除，不可恢复已擦除的凭据。

## 高可用、保留和发布约束

DEV、TEST、PROD 均由 `in-database.yml` 显式设置 `ingot.security.ledger.storage-mode`。Auth 和 IAM 如使用不同拓扑，可在各自服务文件覆盖。缺失、空白或非约定值均拒绝。切换模式需受控重启或重建。离线维护显式指定与 Auth 数据源一致的 `LEDGER_STORAGE_MODE`。

| 模式 | 事务与故障边界 |
|---|---|
| `standalone` | 单个可写 MySQL 实例，跳过 GR 专属检查。单机不提供集群切主保证 |
| `group-replication` | 在共同约束上检查 ONLINE/PRIMARY、`BEFORE_AND_AFTER` 和 `ABORT_SERVER`。旧主、少数派或无法确认一致性时拒绝事务，不能自动降级到单机。Router 不替代事务守卫 |

两种模式都要求 `innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`、可写、UTC 和允许的时钟偏差。保留相应服务的控制状态、实例与密钥校验。运行账号无 DDL 或集群管理权限。配置推送和普通启动不会建表或启用空账本，迁移、`initialize`、`promote` 和启用组织切换分别按[运维手册](../../../../databases/auth/README.md)执行。

[单机与三节点 GR 功能验收](../../../changes/archive/2026/20261116-framework-nacos-configuration-governance/MANUAL-ACCEPTANCE.md#4-拓扑和回退--v07v06)覆盖单机事务与回退，以及 MySQL 8.4 三成员单主的事务、切主、故障拒绝与恢复。正式性能验收仍按专项的三节点 GR 方案执行。

各Auth共享持久实例、AEAD密钥环和独立HMAC索引密钥；不得按节点随机生成。密钥轮换覆盖存量密文/备份和已签凭据截止；备份恢复使用新的实例并隔离旧节点，旧身份不能被备份复活。正常GR追赶不重置应用GTID或实例。控制/撤销代次与未知跨库结果不自动删除；有界保留作业按关联截止与保留期清理，具体规则见运行手册。

Gateway/BFF/Auth/IAM与前端协调部署，不混跑旧Redis权威包或缺少contextVersion的旧前端。关闭新切换不能关闭撤销/权威验证；仅可回退已验收且无已知安全缺陷的账本兼容版本，已撤销身份不恢复。独立[性能门禁](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance)和[目标环境验收](../../../changes/active/20261031-security-same-origin-release-acceptance/README.md)未通过时正式发布继续阻断。

## 受管站点的密钥策略

受管站点的签名、加密密钥轮换和索引重置按[生命周期规则](../secrets-lifecycle/SPEC.md)执行。账本维护支持 references、rewrap、jwt-rotate 和 jwt-revoke。换写只更新仍匹配原始代次和密文的行，冲突重读，损坏行单列。后台工作者受同一策略租期约束。
