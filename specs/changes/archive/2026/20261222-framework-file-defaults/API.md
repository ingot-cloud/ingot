# 文件服务对接

依据后端 20261216-framework-file-center 的 FC1 及 20261222-framework-file-defaults。登录后 POST /api/file/v1/uploads 声明、PUT /files/v1/uploads/{uploadId} 发送摘要与字节、POST /api/file/v1/uploads/{uploadId}/complete 完成。图片保留省略、清空 null、替换提交 UploadId，读取 FileRef。授权失效、上下文变化或入口故障时禁止回退。授权与写入按原契约，结果未知只核对原单。
租户部门、成员 /workbook/import 与 /workbook/{id}/file 继续由 IAM 校验任务归属和操作，浏览器不持有内部存储地址。PASSWORDS 仅成员原有一次性入口。仅变更私有存储。bootstrap 的 platform.file.center 是平台一级目录，六个子页 routeName、viewPath、path 保持不变。分享关闭隐藏对应页。

## 浏览器与服务

- 两个管理站点的控制面使用同源 `/api/file/v1/`，数据面使用 `/files/v1/`。声明和完成携带 `Idempotency-Key`，传输携带 `In-File-Sha256` 与文件 MIME。引用由 File 复核当前身份和业务范围。业务写入继续使用原加密、上下文及查单规则。停用、过期、越权和失败均禁止回退旧 URL。
- `/api/iam/v1/tenant/{members|departments}/workbook` 下的 `POST /import` 发送 multipart 的 file 和 mode（CREATE、UPDATE）。`GET /{id}/file?artifact=WORKBOOK|ERRORS` 仍返回 filename、contentType、contentBase64。成员 PASSWORDS 继续由 IAM 加密并原子领取一次。保留租户、任务归属、动作、到期和错误码约束。1000 行上限不变，F1 加密后的私件不超过 32 MiB，明文达到 24 MiB 提前拒绝。
- `/platform/file-center` 仅作平台目录，按子页操作并集 ANY 匹配，最终需有可见子页。子页仍在 `/platform/settings/` 下，依次为 files、file-policies、file-storages、file-trash、file-audits、file-shares。回收站要求文件读取与回收同时满足，分享关闭时隐藏最后一页。直接访问仍须通过服务端授权。
- 上线顺序为同版五库与受管材料、接收端及 File、IAM 与 Member、双站同源入口与管理台。刷新会话核对菜单。分享、空间、分片、迁移和平台自动清理分别配置，未默认开放。撤回时先停止新写，保留对象、操作和引用，恢复一致的服务、配置与入口。

## 内网私件

仅 IAM 调用 `POST /inner/file/v1/workbooks/{uuid}/{put|read|remove}`。使用独立派生的 iam-workbooks 身份，按 FC1 规则签名路径、请求体、时间和一次性随机数。无查询参数，put 传 F1 密文，read 和 remove 传空体。写入和删除成功返回 204，读取成功返回 200 与禁缓存的二进制密文。无效请求 400，验签失败或重放 403，缺失及过期读取 404，服务异常 503。IAM 用业务表、租户、任务 ID、产物类型绑定密文。File 单独登记有效期和就绪状态，24 小时后拒读并重试回收，不进入通用列表、分享或下载引用。此接口不对浏览器开放。
