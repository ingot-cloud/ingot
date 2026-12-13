# 租户与对象范围

- 账号、平台成员、租户成员分别识别。租户列来自可信上下文，按完整资源键检查域。平台能管理组织不代表拥有租户业务身份。会员与同号管理账号的授权快照隔离。
- [组织拥有者](../../../../specs/current/iam/tenant-live-authorization/SPEC.md)按当前组织 ownerMemberId、账号和成员有效性动态求值，仍受应用开通和资源能力限制。普通成员还需核对有效人群、分配与委派上限。
- 列表、count、详情、导出按各自精确操作执行范围检查。IAM 成员查询使用 `ObjectScopeSql`，独立业务服务用 SDK 的 `ScopeSql.restrict` 约束查询，详情可用 `requireTarget` 校验实际对象。同一查询的记录与总数保持一致。保留条款间 OR、条款内各维度 AND，不把多个部门交集平铺成并集。参照[持久化规范](../../../../specs/current/iam/database-persistence/SPEC.md)和[关联分页](../../in-framework/references/association-lists.md)。
- 详情和写入用真实实体 ID、ownerMemberId、tenantId、departmentIds 构造 `ScopeTarget`。创建检查新归属，转移检查旧、新两端。事务中锁定对象后重验版本、范围和写权限，失败整笔回滚。
- 覆盖跨租户同 ID、成员身份变化、过期、角色保存后下一请求、空范围及移交。租户成员详情无操作资格为 403，有资格但目标不存在或不可见为 404。
