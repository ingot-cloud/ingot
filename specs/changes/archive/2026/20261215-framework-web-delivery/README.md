# 前端容器联合交付与 HTTPS 入口

> 状态：completed

## 目标与范围

2026-12-15 · 20261215-framework-web-delivery · 交付工具支持前端容器和 HTTPS，保留原 dist 交付。关联前端 [20261215-common-web-delivery](../../../../../../ingot-admin/specs/changes/archive/2026/20261215-common-web-delivery/README.md)。输入来自本次多轮方案确认，无 inbox 投递，无业务 API 变更。

## 工件

[需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [任务](./TASKS.md)

## 执行记录

用户已明确同意双仓八阶段方案并要求开始实施，优先验证 STANDALONE。GitLab Runner、nginx-proxy、EXTERNAL 实机验证本轮免验。禁止影响现有部署，隔离资源验证后清理。生产验收、实际签发系统及正式性能仍须现场确认。

用户确认调整双仓边界并实施。前端独立交付证书和入口工具，后端可选联合组装并维护 Gateway、BFF 和 Nacos 注册。沿用既有隔离验证和 P2 范围。

用户确认启动工具容器化。沿用关联变更，前端负责运维镜像和 Shell，后端适配前端清单与联合交付。

## 归档结论

2026-12-16 用户确认本轮开发与本机验收完成，授权归档、提交与推送。后端实现 `a2216483a2` 已进入 `main`，前端配套实现 `d04d414b60`。更新[交付基线](../../../../current/framework/release-delivery/SPEC.md#前端容器与-https-入口)。业务 API 和数据库无变更。

经用户确认，原设计中的证书与入口工具迁至前端，最终使用第 3 版清单和运维镜像。后端可选校验并组装前端包，保留独立 dist 路径。后端管理 Gateway、BFF 与 Nacos 注册，站点单独启用或回退 HTTPS 入口。操作见[交付手册](../../../../../deploy/release/README.md#目标前端构建)。

[本机验收](./TASKS.md)覆盖六服务业务联调与离线交接，最终版联合包复验范围为前端组件。Linux 受管安装、正式发布和独立性能验收仍由[目标环境验收](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#web-delivery)跟踪。
