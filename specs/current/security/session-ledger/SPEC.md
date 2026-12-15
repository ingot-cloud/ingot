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

身份清理/跨库结果、审计和非敏感Redis投影使用独立可靠outbox通道、租约/fence及幂等投递。Redis投影不含凭据或原始sid，TTL按原绝对截止；旧ACTIVE投影不具备认证效力。审计事实与安全提交同事务，投递失败重试，不回滚已提交撤销。

### 可靠任务的调度与领取

Auth 的 `ingot.security.ledger.adaptive-outbox` 和 `ingot.security.ledger.cluster-outbox` 独立配置，变更后逐节点重启。DEV 模板默认启用按需调度，TEST、PROD 采用固定调度，各环境集群领取开关默认关闭。按需调度在提交后唤醒，按到期时间等待并定期补扫。任一节点每通道只有一个调度所有者。

集群领取依赖[迁移 003、004](../../../../databases/auth/README.md)，需先确认所有成员均已应用。领取按通道索引轮转到期待办及过期租约，使用短事务和 SKIP LOCKED，不超出空闲执行槽。完成写回校验租约 fence。回退先关闭集群领取，再视需要关闭按需调度，保留索引和在途持久任务。

保留作业每次完成后等待 60 秒，每实例每表单轮最多删除 100 行。outbox 仅清理已完成超过 365 天、关联上下文不再保护且密文校验通过的任务。容量核算应覆盖实际到期增长、成员空间和实例退出后的清理能力。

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
