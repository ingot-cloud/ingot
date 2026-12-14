# 蜜罐命中查询

平台安全中心提供只读接口。诱饵本身只返回空 404，不是业务接口。

| 层 | GET 路径 |
| --- | --- |
| 浏览器与管理台 request | `/api/security/platform/security/policy/honeypot-events` |
| Gateway | `/security/platform/security/policy/honeypot-events` |
| Security（StripPrefix=1） | `/platform/security/policy/honeypot-events` |

同源平台会话，沿用未标记的策略查询，无 h2 和请求体。后端校验 PLATFORM / platform-security / honeypot-event 的 `platform-security:honeypot-event:read` 及有效 ALL。无租户读取、写操作或导出权限。

## 查询和返回

- 首次省略查询参数。下一页同时传上页返回的 `cursorReceivedAt`（带偏移 ISO-8601 时间点）与 `cursorId`（十进制正 long 字符串）。只能成对传递，空值、重复、格式非法、溢出均拒绝。刷新省略两者。
- 服务端每次按接收时间查最近 24 小时内的网关蜜罐事件，按 (receivedAt, id) 倒序，严格小于游标，每页 20 条。无总数，无客户端可选事件类型、来源、范围或条数。
- 成功 200，`R` 的 `code=S0200`，`data.items` 为数组，空页为 []。有下一页时 `data.hasMore=true`，`data.nextCursorReceivedAt`（UTC Z）及 `data.nextCursorId`（字符串）取末条位置。末页为 false，两个 next 字段为空或省略。禁止把 ID 转为 JS number。

| items 字段 | 含义 |
| --- | --- |
| eventId | 32 字符事件标识，作为行键 |
| occurredAt / receivedAt | 发生时间和中心接收时间，UTC Z |
| appId | platform-admin 或 tenant-admin，表示命中入口 |
| clientIp | 来自可信反代或连接对端的 IP，取不到时为空或省略 |
| method | GET、HEAD 或 POST |
| path | 网关预留路径，不含 /api 和查询串 |

只返回白名单投影。缺失或无法识别的展示值用空值或省略，不回显任意扩展、原始 Host、请求头、参数或正文。时间按当地时区展示，游标原样传递。

## 失败语义

非法游标返回 400 InvalidArgument。沿用会话、IAM 拒绝及依赖异常语义，包括 401、403 ActionDenied / DataScopeDenied、503 AuthorizationUnavailable。存储故障返回错误，不能伪装空页。网关挑战由现有处理器负责。客户端使用统一错误反馈，当前有权时可手动重试。
