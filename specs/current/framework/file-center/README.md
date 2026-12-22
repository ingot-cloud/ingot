# 统一文件中心

File 维护文件及其业务引用、上传会话、受管存储和治理作业。IAM 与 Member 决定谁能操作业务对象，Auth 校验会话，OSS 驱动只承担私有对象读写。平台管理权限和业务内容权限分别核验。

- [当前契约与运行约束](./SPEC.md)
- [20261222-framework-file-defaults](../../../changes/archive/2026/20261222-framework-file-defaults/README.md) · [默认接入、导航与导入私件契约](../../../changes/archive/2026/20261222-framework-file-defaults/API.md) · [DEV 文件入口](../../../../services-env/README.md#dev-文件入口)
- [业务图片](../../iam/platform-capabilities/SPEC.md#业务图片上传) · [下载任务](../download-center/SPEC.md) · [底层对象存储](../oss/SPEC.md)
- [文件服务](../../../../ingot-service/ingot-file/) · [业务接入库](../../../../ingot-framework/ingot-file-client/) · [文件池部署](../../../../deploy/services/README.md#fc1-接收端隔离和布局清单)
- [20261216-framework-file-center](../../../changes/archive/2026/20261216-framework-file-center/README.md) · [浏览器 FC1](../../../changes/archive/2026/20261216-framework-file-center/API.md) · [内部契约](../../../changes/archive/2026/20261216-framework-file-center/INTERNAL.md)
- [管理台行为](../../../../../ingot-admin/specs/current/common/file-center/spec.md) · [正式发布待验](../../../changes/active/20261222-framework-file-release-acceptance/TASKS.md)

本机功能基线适用于新项目。正式性能、目标环境和发布结论独立跟踪。
