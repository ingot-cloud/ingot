# OSS 对象字段与业务图片

## 先区分新增、保留和清空

[IAM 与 Member 图片契约](../../../../specs/current/iam/platform-capabilities/SPEC.md#业务图片上传)适用于成员头像、组织头像、应用 Logo 等已接入的图片字段。其他附件先查所属业务的上传协议，不擅自套用图片协议。

- 新增或换图时，客户端按用途向 IAM 或 Member 的 `/v1/assets/uploads` 提交文件，更新已有对象还需目标标识。业务请求只提交一次性 `avatarUploadId` 或 `iconUploadId`，不同时提交对应原字段。不要把任意路径、预签名 URL 或本地预览当作新图凭证。
- [StagedImageUploads](../../../../ingot-framework/ingot-oss/ingot-oss-common/src/main/java/com/ingot/framework/oss/upload/StagedImageUploads.java) 负责暂存和绑定。服务端从可信身份及实际操作确定归属、用途和目标，上传和绑定都检查资格，锁定未过期凭证并与业务写入同事务消费。未绑定的过期对象由清理任务处理。
- 原图只允许保留当前引用。PATCH 未提交的字段不改，清空按该 DTO 的明确语义处理。仅允许图标名的场景保留 Iconify 分支。

## 存储与回显

对象入库只存 `bucket/objectName`。`IamOssPaths.store` 和 `@OssSaveUrl` 处理路径规范化，不能承担授权或凭证消费。响应使用 `@OssUrl`，无法依赖 OSS 模块的 DTO 在消费模块使用 Jackson mixin，参考 `IamOssJacksonConfiguration`。签发失败遵循[预签名回退契约](../../../../specs/current/framework/oss/SPEC.md)，前端不拼 host，不长期缓存签名 URL。

验证创建与更新、保持原图与显式清空、用途或目标错配、跨身份、过期和重复消费、事务回滚及读取签发。参考 [StagedImageUploadsTest](../../../../ingot-service/ingot-iam/ingot-iam-provider/src/test/java/com/ingot/cloud/iam/application/asset/StagedImageUploadsTest.java)。
