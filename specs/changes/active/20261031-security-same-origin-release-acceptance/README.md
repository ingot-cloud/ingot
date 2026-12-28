# 同源双入口目标环境发布验收

> 状态：draft
> 创建日期：2026-10-31
> 更新日期：2026-12-28
> 类型：已验收双入口实现的首次部署环境验收。

平台端 `apps/admin-platform` 与租户端 `apps/admin` 各自包含 `/login/`、管理页面和同源 `/api`。默认使用平台、租户两个 HTTPS 域名；纯 IP HTTPS 双端口是可选部署方案，按实际目标选择验收。独立登录站及四站架构已退役。

原同源登录变更已由用户确认平台/租户登录、退出、切换组织和多标签页本地验收通过并归档。后续 IAM 验收补充了真实服务登录、锁定恢复、改密及会话规则证据，前端登录外观与错误提示也已验收归档。本 change 只承接这些证据尚未覆盖的目标环境项目，不将已有本地验收重新设为待办，也不据此宣称生产已发布。

## 当前范围

- 2026-12-28 补充[存储专项](./TASKS.md#storage-lifecycle)的 10 万会话容量、清理降容与 IAM 长测结果。共享宿主出现查询等待超时和拒发。独立资源与现场挑战仍待验收。

- 2026-12-27 登记 [Auth 与 IAM 存储生命周期现场验收](./TASKS.md#storage-lifecycle)。本机已做初装、故障及审计积压模拟，平台登录预检按 412 停止。实际站点和异机保管端未指定，维持 draft 和原发布门禁。

- 2026-12-16 接收[前端容器交付与 HTTPS 入口现场验收](./TASKS.md#web-delivery)。复用双仓本机 STANDALONE 和离线交付记录，按站点实际选择验证目标架构、入口、交付链路与恢复。保持 `draft`，未执行现场发布。

- 2026-12-15 接收双仓 [JWT 密钥管理的目标环境验收](./TASKS.md#jwt-key-lifecycle)。本机已经验证功能和交互，实际站点的权限、密钥变更、签批投递、缓存失效、恢复和正式性能仍须取证。此次仅记录交接，状态保持 `draft`。

- 2026-12-15 接收前后端[数据库字段加密现场验收](./TASKS.md#data-crypto)。首次部署的开发基线已通过本机验收。实际站点的加密交付、页面操作和性能证据仍待收集，继续受 E00 的授权范围约束。

- 2026-12-14 双仓网关蜜罐和后端 Swarm 工具按开发基线归档。目标站点的[蜜罐观察与读取](./TASKS.md#gateway-honeypot)及[Swarm 部署与恢复](./TASKS.md#swarm-deployment)按实际选用范围执行。此次仅登记交接，E00–E05 和 L07-P 仍待验，状态保持 `draft`。

- 2026-12-13 用户确认由本专项承接 [Nacos 配置治理](../../archive/2026/20261116-framework-nacos-configuration-governance/README.md) V05 的实际 PROD 验收及 Auth 配置回读。按[目标核对清单](./TASKS.md#nacos-prod)执行，原生 Windows 已在原专项免验。E00–E05 仍待验。
- 按新系统首次部署验收两个同源入口，不要求建设或恢复四站环境。
- 验证实际 TLS/CA、反代、长停留/休眠，以及目标网络、节点和依赖下尚未覆盖的安全与故障场景。
- 验证成套部署、监控/补偿及首次部署失败恢复。旧 Cookie/Redis 盘点与迁移仅在目标确有旧系统时适用。
- 状态保持 `draft`；本轮用户确认调整 Spec，不执行部署、故障注入或账号状态变更。目标环境与执行条件确认后按任务进入 `approved`。

## 文档与证据

- 来源：[已归档实现](../../archive/2026/20261031-security-same-origin-login/README.md)。
- 当前实现：[同源登录基线](../../../current/security/same-origin-login/README.md)。
- 首次部署规划与已验收范围：[IAM 最终确认](../../archive/2026/20260912-iam-identity-access-management/USER-ACCEPTANCE.md)、[验收收口](../../archive/2026/20260912-iam-identity-access-management/ACCEPTANCE-CLOSEOUT.md)。
- 前端已完成：[登录外观](../../../../../ingot-admin/specs/changes/archive/2026/20261030-ingot-login-appearance/README.md)、[登录错误提示](../../../../../ingot-admin/specs/changes/archive/2026/20261106-ingot-login-error-feedback/README.md)。
- [剩余需求](./REQUIREMENTS.md)、[执行设计](./DESIGN.md)、[验收任务](./TASKS.md)。

## 调整记录

2026-11-11 用户确认按现行实现与规划调整：明确双域默认方案、首次部署范围和已有验收归属；原 R01–R05、E00–E05 编号保留。旧系统切换步骤改为条件适用，目标环境缺失证据继续待验。本次只更新 Spec 与索引，不改运行代码、配置或 current，不归档本 change。


## 组织切换与会话账本发布门禁

主变更已按用户授权更新开发current并归档，完整来源见[组织切换与账本收口](../../archive/2026/20261112-security-tenant-organization-switch/CLOSEOUT.md)。本change继续active/draft、未通过并独立阻断目标发布，E00–E05不因主变更归档勾选。性能专项亦未通过，两个门禁分别满足后才可确认正式发布。

E03可复用F14的57定向/418回归、40组三VM功能安全证据以及各历史版本的明确复用范围；不得替代真实CA/长停留/物理休眠或目标链路实测。E04仍须核对Auth九表+IAM结果表、强GR、实例/密钥/服务认证和协调制品，演练监控/可靠任务及首次部署恢复；不恢复已撤销身份、不回退旧Redis权威或已知缺陷包。未执行目标部署，不宣称生产已更新。

## 2026-12-13 双仓账本性能验收交接

用户确认归档[后端本机实施](../../archive/2026/20261115-security-session-ledger-performance/README.md)和[前端同名变更](../../../../../ingot-admin/specs/changes/archive/2026/20261115-security-session-ledger-performance/README.md)。本变更统一跟踪 [LP01–LP05](./TASKS.md#ledger-performance)，单独判定 L07-P。性能门槛、授权及暂停条件沿用原方案。当前没有正式通过结论，发布仍阻断。
