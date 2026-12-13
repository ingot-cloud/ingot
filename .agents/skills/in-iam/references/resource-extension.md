# 业务资源接入

依照[执行契约](../../../../specs/current/framework/authorization-execution/SPEC.md)和 [iam-ops 示例](../../../../examples/iam-ops/README.md)逐层接入。

1. 通过 `ingot-access-control` 注册 `ResourceKey(domain, applicationCode, resourceCode)`。核实目录 application_id、resource_id 和精确操作。禁止从编码前缀、集合第一项或单个枚举推断归属。业务操作可使用编译期常量，无需扩充 IAM 核心枚举。
2. `ResourceObjectProvider` 声明真实 ID 类型、操作读写模式、实际支持的范围、树能力、DTO 字段和安全默认值。候选、回显、存在性与执行使用同一 ID。跨操作共用参数时核对应用、资源与类型，未知能力拒绝，不回退 ALL。
3. 独立服务使用 `AuthorizationAccess` 或 `@RequireIamAction` 做操作准入，再显式执行范围与字段检查。`IamAccess` 留在 IAM 内部。`HasAnyAuthority` / `AdminOrHasAnyAuthority` 遇到 IAM 会话须走在线可信端口，端口缺失或失败不可回退 JWT。非 IAM 会话沿用原 authority 语义。
4. IAM 仅使用服务端白名单中的固定服务发现名和完整描述。对象 RPC 校验专用签名、时间窗、原始身份及签名中的 AuthorizationContext，内部 header 不替代签名。字段清单走独立签名路径。候选只返回最低必要信息，合法空保留为空，故障明确返回 503。

验证候选、详情、列表、导出和写入的真实对象一致性，覆盖跨应用同码、未知能力、空范围、依赖中断和恢复。[历史联调步骤](../../../../specs/changes/archive/2026/20260912-iam-identity-access-management/RESOURCE-EXTENSION-VERIFICATION.md)仅作场景参考，当前规则以上述基线为准。
