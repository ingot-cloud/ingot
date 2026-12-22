# 平台操作审计与日志保留

> 状态：validating

## 元数据

- Change ID：`20261222-framework-platform-operation-audit`
- 领域：framework、iam
- 负责人：工作区维护者
- 创建日期：2026-12-22
- 目标发布日期：TBD
- 协作模式：一人全栈，关联 [20261222-common-platform-operation-audit](../../../../../ingot-admin/specs/changes/active/20261222-common-platform-operation-audit/README.md)

## 目标与范围

文件日志分级归档、到期清理和策略变更追踪，平台授权审计独立保留，独立保存分配来源。不改变租户授权、安全事件、既有路由和权限分配，不执行线上清库。

## 确认与工件

用户确认先提交现有工作，再按统一查询和分级保留方案继续。2026-12-22 补充确认归档后默认再留 180 天，后端 Nacos 可配置，前端只读。

[需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [接口](./API.md) · [任务](./TASKS.md)
