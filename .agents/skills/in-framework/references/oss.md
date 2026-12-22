# 文件引用、业务图片与对象存储

## 业务接入

新项目按[文件中心](../../../../specs/current/framework/file-center/SPEC.md)及 [FC1 第 2、4 节](../../../../specs/changes/archive/2026/20261216-framework-file-center/API.md)选择上传用途、目标和字段。IAM 与 Member 接收业务绑定，File 接收文件声明、字节和完成请求。

- 审查 [ImageWriteAdvice](../../../../ingot-framework/ingot-file-client/src/main/java/com/ingot/framework/file/ImageWriteAdvice.java) 和对应业务方法。按当前身份、目标、字段和用途复核，业务图片达到 READY 后才可消费。只提交 avatarUploadId 或 iconUploadId。保留时省略，明确清空传原字段 null。图标名分支按业务契约保留。
- 文件读取使用 FileRef。按当前引用和来源鉴权，不向浏览器返回对象路径或预签名 URL。换图、组织切换和撤权后检查旧引用失效、缓存重验及迟到回包隔离。
- 核对业务事务回滚、待送事件重投和过期清理。超时先查原单，验证请求号同载与异载、跨身份、重复消费和显式清空。参考 [ImageWriteAdviceTest](../../../../ingot-framework/ingot-file-client/src/test/java/com/ingot/framework/file/ImageWriteAdviceTest.java)。

## 存储驱动

[OSS 契约](../../../../specs/current/framework/oss/SPEC.md)描述存储工具和预签名回退，只适用于明确使用该工具的服务端场景。受管文件统一由 File 负责存储。导出走[下载中心](../../../../specs/current/framework/download-center/SPEC.md)，部门和成员导入原件与错误报告经 IAM 加密交 File 私有保存，保留任务权限。初始密码仅用 IAM 的一次性领取接口。
