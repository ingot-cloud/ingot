# 20261222-framework-file-defaults · 默认文件服务与平台文件中心

> 状态：completed
> 完成日期：2026-12-22

新系统默认启用文件服务。平台一级「文件中心」按权限显示，业务图片、导出与导入私件分别按引用或任务授权。关联前端变更 `20261222-common-file-defaults`。

[需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [接口](./API.md) · [验收记录](./TASKS.md)

## 归档结论

- 实现提交 `1232f2ece0b8`，对应前端 `bc246e3beb8f`。
- 更新 [文件中心](../../../../current/framework/file-center/SPEC.md)、[下载中心](../../../../current/framework/download-center/SPEC.md)、[底层存储](../../../../current/framework/oss/README.md)和[交付](../../../../current/framework/release-delivery/SPEC.md)。
- 同步 [IAM 持久化](../../../../current/iam/database-persistence/SPEC.md)、[身份与访问管理](../../../../current/iam/identity-access-management/SPEC.md)、[成员](../../../../current/iam/tenant-members/SPEC.md)、[部门](../../../../current/iam/tenant-departments/SPEC.md)、[字段保护](../../../../current/security/data-crypto/SPEC.md)、[配置归属](../../../../current/security/config-governance/SPEC.md)及 [h2 验签](../../../../current/security/transport-crypto/SPEC.md)。
- 默认接入、私件隔离及平台权限按批准方案完成。联验补充了 DEV 公开验签根导出及重建七个服务包的绑定检查。新库去除旧暂存表，本机已有空表和空桶保留，不再读写。
- 本次通过本机功能验收。TEST、PROD 仅更新本地模板，性能及现场交付继续由[独立发布验收](../../../active/20261222-framework-file-release-acceptance/TASKS.md)跟踪。
