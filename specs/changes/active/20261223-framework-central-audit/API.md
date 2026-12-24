# 操作审计 BFF 契约

同源 GET /api/bff/v1/audits/capabilities 和 /api/bff/v1/audits，网关去 /api。沿用 Cookie 中继和业务身份，无写操作、无新增 h2 标记。domain 为 PLATFORM 或 TENANT，只选择入口，实际身份、授权、租户均在各来源重验。

能力返回 R.data 的 mode、enabled、sources（IAM、FILE 字符串数组）、supportsAllSources。OFF 不读业务源。LOCAL 选择单一来源，CENTRAL 平台两源都有权限时可用 ALL。租户仅 IAM。无权限源不返回，服务故障与禁用分开。

列表传 domain、source。单来源参数、游标、返回的 items、references、retention、脱敏及 UTC 边界沿用原契约。ALL 使用 limit、cursor，返回 items（source、id、occurredAt、actor、action、target、result）和可选 nextCursor，按发生时间倒序。OFF 返回空页，权限不足 403、输入错误 400、依赖故障 503。读取不自动降级。先上线后端再切前端，旧来源接口保留。

## 来源契约

- BFF 调用 IAM 的 `/v1/{platform|tenant}/authorization/audits` 和 File 业务端口的 `/inner/file/v1/platform/audits`。各路径追加 `/capability` 后用 GET 核验读取权限，成功返回 `R.data` 模式名。来源列表的内部响应头 `X-Ingot-Audit-Mode` 必须与 BFF 同步。浏览器无需处理此头。
- File 内部只读查询要求内部来源标记及真实平台访问令牌。File 独立复核已交付的平台会话、注册客户端、IAM 文件审计权限和数据范围。浏览器、租户和未登录调用方不得直接访问。文件专用端口及原浏览器列表路径保持不变。
- IAM 保留 `actorMemberId`、`targetType`、`targetId`、`changeType`、`from`、`until`。File 保留 `actorId`、`tenantId`、`fileId`、`requestId`、`action`、`from`、`to`。所有列表支持 `limit`（默认 20，范围 1–100）、`cursor`。省略未选条件，切换来源或条件后清空游标。
- 统一页仅返回摘要，按时间降序，同刻 IAM 优先。两来源各自只推进已展示记录的游标。只要一个来源拒绝访问或依赖不可用，就不返回部分结果。来源页和文件详情继续使用原始字段与授权粒度。

IAM 单来源查询的 retention 对 PLATFORM 与 TENANT 均按当前授权域返回 enabled、onlineDays、archiveDays。0 天表示对应阶段长期保留。旧服务缺省时不展示期限。不改变已有路径、权限或字段类型。

## 统一列表（2026-12-24）

浏览器入口、筛选与时间契约不变。FILE 的 actorId 筛选为平台成员 ID，未选择时省略。行 actorLabel 为可读名称或状态，仅可见成员可带 actorId。ALL 的 actor 使用相同显示规则，可见成员可带 actorId。保留原始审计事件，不通过显示字段授权。limit 支持 20、50、100，条数或筛选变化时省略 cursor。
BFF 仅对 FILE 的已授权页调用内部 GET /inner/iam/v1/platform/audits/file-actors，ids 为逗号分隔的 1–100 个去重成员 ID。需内部来源标记、平台身份及文件审计读取权限。返回 R.data 中按 member:ID 索引的可见、隐藏或已删除引用。依赖不可用沿用审计 503，拒绝访问沿用 403。浏览器无新增请求，无新增 h2 标记。
