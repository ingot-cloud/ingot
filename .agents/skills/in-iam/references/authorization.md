# 授权执行与角色生命周期

| 域 | 角色与分配 | 授权决策 |
| --- | --- | --- |
| 平台自有角色 | 发布不可变固定版本，分配显式升级，字段变更不修改已发布版本 | 可缓存的读取最长 30 秒，受源端绝对截止限制。预览与执行隔离，实际写入必须 fresh |
| 租户私有与平台维护的共享角色 | 分配引用 roleId，保存后后续请求按当前权限求值 | 租户读取、预览、写入均绕过跨请求授权缓存，单次请求内可复用 |

对照 [RemoteAuthorizationClient](../../../../ingot-framework/ingot-access-control/src/main/java/com/ingot/framework/authorization/RemoteAuthorizationClient.java) 和[租户即时授权](../../../../specs/current/iam/tenant-live-authorization/SPEC.md)。依赖故障关闭授权，不使用 LKG、地板、旧 JWT 或过期决策放行。空授权与故障分开。适用缓存的写入方在提交后先清本地再广播。测试参考 [RemoteAuthorizationTest](../../../../ingot-framework/ingot-access-control/src/test/java/com/ingot/framework/authorization/RemoteAuthorizationTest.java)。

## 特权与委派

- 受限管理员的派生授权须受本人一条有效来源的主体、角色、期限和范围上限约束，禁止拼接或再委派。
- SYSTEM 超管要求服务器验证真实 `RoleConstants.ROLE_ADMIN_CODE` 系统定义、有效平台 MEMBER 直接分配且无委派。租户、组、普通治理角色和 JWT 名称都不能产生该资格。在线 `platformAdministrator` 与 permissionCodes 分开，消费服务不从范围缓存推断身份。
- 超管动态获得启用平台操作、ALL 范围和注册业务字段 FULL。仍执行对象、字段及物理能力检查，禁止自行跳过过滤或暴露内部凭证。
- 授予、撤销、期限及相关成员或账号行政状态变更先取平台统一授权锁，事务内重验操作者并保留至少一个长期可用超管。失败回滚，成功提交后广播。自动安全锁定沿原策略，涉及在线快照的节点需同版本部署。
