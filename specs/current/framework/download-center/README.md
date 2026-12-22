# 公共下载中心

> 能力域：`framework` / `download-center`

## 摘要

导出提交后立即返回。下载中心异步生成文件，通过[文件中心](../file-center/SPEC.md)登记引用，按域、租户和成员隔离。本人在保留期内查看状态并下载，后续导出接入同一套任务，不再各自保存文件内容。

## 边界

- **含**：任务登记、异步生成、产物发布、按引用下载、过期清理、来源权限复核；IAM 租户域「我的下载」；成员与部门表格 xlsx 导出。
- **不含**：成员 JSON 导出；导入任务、错误报告和一次性密码；平台域下载接口；手动删除与重新生成。

## 所有者

- 契约：`ingot-framework/ingot-download`、`ingot-commons` 的 `com.ingot.framework.commons.model.download`
- 存储与接口：`ingot-iam-provider`（表 `iam_download_task`）

## 关联模块

- 产物登记与到期清理使用 `DownloadArtifacts`，内容授权见[文件中心](../file-center/SPEC.md)
- 接入方：成员表格导出 `iam.member-workbook`；部门表格导出 `iam.department-workbook`

## 文档索引

- [SPEC](./SPEC.md)
- 来源变更：[20261021-framework-download-center](../../../changes/archive/2026/20261021-framework-download-center/README.md)
