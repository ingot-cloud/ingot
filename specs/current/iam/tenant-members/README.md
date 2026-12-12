# 租户成员入职

租户添加成员按手机号匹配或新建全局账号。没有账号时返回一次性初始密码；已有唯一有效账号则只加入当前组织。已移出成员可复用原行重新加入，旧授权关系清除。成员表格提供空白模板、下载中心导出和逐行导入任务。

- 负责人：jy；验收日期：2026-10-21。
- 关联模块：`ingot-iam-provider`、`ingot-commons`。
- 关联前端：`ingot-admin/specs/current/org/members-departments/`。
- [当前规则与接口约束](./SPEC.md)
- [已验收变更](../../../changes/archive/2026/20261018-iam-tenant-member-onboarding/README.md)
- [已移出成员重新加入](../../../changes/archive/2026/20261020-iam-tenant-member-rejoin/README.md)
- [成员表格导入导出](../../../changes/archive/2026/20261020-iam-member-batch/README.md)

传输契约于 2026-12-12 切换为 [h2 双向整包加密](../../../changes/archive/2026/20261211-security-transport-crypto-h2/README.md)。
