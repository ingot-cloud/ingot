# Current Specifications

`current` 描述已经上线并验收的系统能力，是理解系统当前行为的首选入口。

上游产品意图与路线图见 [docs/requirements/VISION.md](../../docs/requirements/VISION.md) 与 [ROADMAP.md](../../docs/requirements/ROADMAP.md)。

新增或更新 current 时：

1. 按 `<domain>/<capability>/` 组织。
2. 根据最终代码和验收结果编写，不直接复制 active change。
3. 只记录当前有效事实，不保留实施过程和临时兼容逻辑。
4. 在对应 archived change 中记录本次更新的 capability 路径。

## 能力基线

- [framework / file-center](./framework/file-center/README.md) 统一上传、按引用读取、治理、配额、迁移、分片和分享。
- [framework / download-center](./framework/download-center/README.md) 管理本人导出任务及文件可用性。

- [security / data-crypto](./security/data-crypto/README.md) 记录 IAM、Member 新库的字段保护、检索和服务接入规则。
- [security / config-governance](./security/config-governance/README.md) 记录三组 Nacos 配置、七服务导入顺序及运行变量归属。
- [framework / security-event-recording](./framework/security-event-recording/README.md) 记录事件投递、队列、持久目录与存储。
- [security / same-origin-login](./security/same-origin-login/README.md) 记录双入口登录、会话隔离和目标环境验收边界。
- [framework / release-delivery](./framework/release-delivery/README.md) 涵盖环境准备、七服务交付、前端容器与 HTTPS 入口、客户包及目标机部署与回退。
- [framework / time-contract](./framework/time-contract/README.md)：API 带时区 ISO-8601、UTC 存储与截止判断、存储编码隔离及业务 Cron 时区。
- [security / secrets-lifecycle](./security/secrets-lifecycle/README.md) 记录盘点、轮换、吊销、退役和恢复。
- [security / jwk-management](./security/jwk-management/README.md)：JWT 签名、预生成、集群通知、平台换钥和多密钥验签。
- [security / transport-crypto](./security/transport-crypto/README.md)：h2 双向整包认证加密、签名清单与防重放。
- [security / credential-security](./security/credential-security/README.md)：凭证（密码）安全引擎与登录/改密闭环。
- [security / account-protection](./security/account-protection/README.md)：账号登录失败锁定、边沿安全事件、Redis 锁定信号与 BFF/Gateway 短路。
- [security / access-protection](./security/access-protection/README.md)：网关策略执行面、登录失败保护与 remote 弹性。
- [security / challenge-verification](./security/challenge-verification/README.md)：412 + PassToken 挑战验证，登录与敏感接口图形/滑块闭环。
- [security / security-event-center](./security/security-event-center/README.md)：统一安全事件模型、中心入库与跨模块上报接入。
- [security / session-safety](./security/session-safety/README.md)：账本权威sid、AT/RT撤销、强制下线与安全中心会话/并发策略。
- [gateway / header-conventions](./gateway/header-conventions/README.md)：网关自定义 Header 命名与内部头安全约定。
- [framework / oss](./framework/oss/README.md)：对象访问 URL 预签名与失败回退原始路径。
- [framework / download-center](./framework/download-center/README.md)：导出任务异步生成、按人隔离保存，并在保留期内签发下载链接。


- [framework / field-access-control](./framework/field-access-control/README.md)：集中字段目录、注解绑定、逐对象可见性、编辑/筛选门禁与缓存。

- [iam / role-version-application](./iam/role-version-application/README.md)：可读固定版本、历史来源发布、平台分配集合预检及持久批量应用。
- [iam / tenant-departments](./iam/tenant-departments/README.md)：租户管理部门树、根部门成员总数、非根直属 ACTIVE 人数及组织「成员与部门」目录种子。
- [iam / tenant-members](./iam/tenant-members/README.md)：租户按手机号添加成员、已移出重新加入，以及 xlsx 模板、下载中心导出和逐行导入。

- [iam / tenant-settings](./iam/tenant-settings/README.md)：组织资料更新与所有者转交验密。
- [iam / tenant-groups](./iam/tenant-groups/README.md)：用户组有效成员分页及来源。
- [iam / tenant-live-authorization](./iam/tenant-live-authorization/README.md)：拥有者、当前角色、分配、委派与角色工作区。
- [iam / tenant-field-policy](./iam/tenant-field-policy/README.md)：按资源配置及求值的组织字段策略。
- [iam / tenant-workbench](./iam/tenant-workbench/README.md)：工作台统计与导航排序。

- [iam / identity-access-management](./iam/identity-access-management/README.md)：双域身份、平台角色/字段、分配委派、SYSTEM 与跨能力边界。
- [framework / authorization-execution](./framework/authorization-execution/README.md)：SDK、MyBatis 范围及独立资源 RPC。

- [security / tenant-organization-switch](./security/tenant-organization-switch/README.md)：当前账号直接切换、严格恢复、权限与多标签上下文隔离。
- [security / session-ledger](./security/session-ledger/README.md)：持久身份/凭据/幂等/撤销账本及IAM安全变更结果；性能和目标发布门禁独立保留。
