# 双入口与会话账本

1. 按[同源登录](../../../../specs/current/security/same-origin-login/SPEC.md)区分 PLATFORM 与 TENANT。网关识别可信入口，BFF 使用对应应用，浏览器只持 HttpOnly Cookie。保留服务端 OAuth 与 PKCE 边界，不恢复独立 Auth 登录页。
2. 按[组织切换](../../../../specs/current/security/tenant-organization-switch/SPEC.md)从当前已验证上下文确定账号、成员、组织和来源版本。提交时重验目标资格。区分候选为空、资格拒绝、上下文冲突和依赖不可用。`BFF_CONTEXT_CHANGED` 触发实际身份核对，禁止自动重放业务写入。
3. 按[持久会话账本](../../../../specs/current/security/session-ledger/SPEC.md)维护签发、激活、撤销及幂等边界。Auth 独占权威账本写入，依赖不可用时返回 503，不能用 JWT 或缓存替代在线判定。结果未知先核对原事务，迟到结果不得覆盖新登录或新组织。
4. 回归平台和租户登录、并发刷新、直接切换、撤销、旧响应与退出重试。区分功能验收、性能压测和目标环境发布，复查 active 中独立门禁及暂停条件。
