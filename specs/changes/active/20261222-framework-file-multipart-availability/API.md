# 文件上传与分片可用性

本次增量沿用 FC1 同源私有请求、平台会话、权限及 JSON 响应信封。浏览器前缀 `/api/file` 在 File 专用入口剥离。两个 GET 均不写入，不涉及 h2、幂等键或时间字段变化。

- `GET /api/file/v1/platform/files` 的分页 data 增加布尔值 `multipartEnabled`。仅当前主体有平台文件读取及上传资格且分片已开启时为 true。原 operations 保持不变。统计和回收站不增加字段。
- `GET /api/file/v1/uploads?mode=MULTIPART&page=1&pageSize=10` 的分页 data 同样返回 `multipartEnabled`。分片关闭时，合法且获授权的查询返回 HTTP 200 和 `S0200`，data 为 `{"multipartEnabled":false,"page":1,"pageSize":10,"items":[],"total":"0"}`，保留请求页码和页长。开启时为 true，即使本人暂无未完成上传。
- 上述列表是关闭扩展返回 404 规则的特例。保留身份、权限、参数及依赖错误。关闭时禁止新建分片和传片，核对、取消及过期回收规则不变。
- 先更新 File，再更新管理台。旧列表缺少标识时管理台只提供普通上传。混合版本中仅续传列表的旧 404 `ObjectNotFound` 等同关闭。
