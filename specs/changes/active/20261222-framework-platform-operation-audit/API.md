# 接口

沿用平台授权审计与文件审计 GET 列表的鉴权、查询参数、时间格式、传输和错误码，无新增写接口。列表可选 retention 只读，天数为整数，0 表示永久，enabled 表示任务开关。文件使用 readDays、operationDays、criticalDays、archiveDays，平台 IAM 使用 onlineDays、archiveDays。文件日志可选 targetId 和 changes，历史缺失或权限不足时不显示明细。后端先行。

## 前后端对接

| 浏览器 GET | 后端 GET | 权限与返回 |
| --- | --- | --- |
| `/api/iam/v1/platform/authorization/audits` | `/v1/platform/authorization/audits` | `iam-platform:authorization-audit:read`，随平台游标页返回 `retention`。租户页不返回此配置 |
| `/api/file/v1/platform/audits` | `/v1/platform/audits` | `iam-platform:file-audit:read`，按文件来源、组织和当前操作范围裁剪，空页与后续页也带 `retention` |

两者复用平台浏览器身份、网关和原有请求封装，无新增密钥、加密字段或可写参数。原有 `ActionDenied`、无权限、不可用及错误状态保持不变。日期查询使用原 UTC 时间点，起点含、终点不含，游标按来源独立维护。旧版响应未提供期限时隐藏说明，不推断清理日期。

文件审计中，`UPDATE_POLICY` 在有全局策略读权限时返回 `targetId` 和 `changes.before`、`changes.after`。两端包含版本及实际变化的设置字段，例如 `maxBytes` 以字节为单位，显式清空记为 null。存储操作在具备全局存储读权限时返回空间 `targetId`。历史无明细时省略，沿用原操作号和文件编号。变更原因仅操作本人可见。

```json
{
  "retention": { "enabled": true, "readDays": 90, "operationDays": 180, "criticalDays": 365, "archiveDays": 180 },
  "items": []
}
```
