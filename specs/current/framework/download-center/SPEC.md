# 公共下载中心 SPEC

> 记录当前已验收的下载任务事实。不复述实施过程。

## 1. 任务

一条任务属于一个 `DownloadOwner`：授权域、租户（平台域为空）、成员。状态为 `PENDING`、`RUNNING`、`SUCCEEDED`、`FAILED`、`EXPIRED`。已成功但 `expiresAt` 已过的任务，查询时按 `EXPIRED` 返回。

列表和详情不返回对象路径。时间点为 UTC `Instant`，接口序列化为带 `Z` 的 ISO-8601。

## 2. 生命周期

`submit` 在事务内登记 `PENDING`。事务提交后交给模块私有有界线程池执行，并传播提交时的认证上下文。该线程池不是应用的 `Executor` Bean。

工作线程只接手 PENDING 任务，生成前重核来源权限。通过 DownloadArtifacts 发布产物。生成、保存、排队和超时失败分别记录原因。成功状态与可领取状态分开，登记尚未确认时不能提前交付文件引用。

## 3. 下载与清理

`GET /v1/tenant/downloads` 按创建时间倒序分页，`GET /v1/tenant/downloads/{id}` 只查本人任务。列表、详情不签发存储链接。下载中心按当前来源权限和文件登记确认计算 downloadAvailability。

| 状态 | 页面可执行操作 |
| --- | --- |
| PREPARING | 等待生成或文件登记确认，不发下载请求 |
| AVAILABLE | 仅本人、任务成功、未过期、来源仍允许且已确认，返回 fileRef |
| UNAVAILABLE | 无权、失败或不可用，不返回引用 |
| EXPIRED | 到期，停止下载 |

客户端通过 `GET /api/file/v1/references/{refId}/download` 下载，再核当前任务归属、权限和期限。成功文件默认保留 7 天。到期后走产物失效与清理流程。参见[文件中心](../file-center/SPEC.md)。

## 4. 成员表格导出

`POST /v1/tenant/members/workbook/export` 请求不变。返回的 ID 是下载任务 ID，来源 `iam.member-workbook`，标题「成员导出」，文件名 `成员通讯录.xlsx`。登记前在同一事务内校验租户设置版本并写审计。

`/workbook/{id}/status` 与 `/file` 只服务导入。导入原件与错误报告由 [File 私件通道](../file-center/SPEC.md#导入私件)保管。IAM 在 `iam_member_workbook` 中保存加密的私件标识和一次性密码文件。

## 5. 部门表格导出

`POST /v1/tenant/departments/workbook/export` 登记下载任务，来源 `iam.department-workbook`，标题「部门导出」，文件名 `部门信息.xlsx`。`departmentIds` 空或省略表示当前可见的全部部门；非空时由工作线程展开该部门及其下级。登记前在同一事务内校验组织版本并写审计。查询可用性及实际下载时复核 `iam-tenant:department:export`。部门导入任务仍在 `iam_department_workbook`。
