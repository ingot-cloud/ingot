# 构建、交付与 Docker 部署

本能力覆盖 Ingot 六个业务服务的环境准备、镜像构建、标准包与客户包组装，以及目标机的安装、升级、续办和回退。发布人员交接原始归档与独立可信摘要，运维人员使用归档中的工具和实例自己的配置操作目标机。

- [当前契约与验收边界](./SPEC.md)
- [环境准备和 IDEA 使用说明](../../../../services-env/README.md)
- [Linux Swarm 直接部署](../../../../deploy/services/README.md#linux-swarm-部署) · [部署工具归档](../../../changes/archive/2026/20261214-framework-swarm-deployment/README.md) · [隔离验证](../../../changes/archive/2026/20261214-framework-swarm-deployment/VALIDATION.md)
- [交付包组装](../../../../deploy/release/README.md)
- [前端容器与 HTTPS 入口](./SPEC.md#前端容器与-https-入口) · [联合交付归档](../../../changes/archive/2026/20261215-framework-web-delivery/README.md) · [前端独立交付](../../../../../ingot-admin/deploy/README.md)
- [目标机操作](../../../../deploy/release/TARGET.md)及[数据库、配置与账本维护](../../../../deploy/release/MAINTENANCE.md)
- [CI 与运维交接](../../../../deploy/release/ci/README.md)
- [归档变更与验收记录](../../../changes/archive/2026/20261205-framework-release-delivery/README.md)
- [交付加密工具依赖升级与互操作验收](../../../changes/archive/2026/20261212-framework-release-age-dependencies/README.md)
- [环境初始化与离线实例验收](../../../changes/archive/2026/20261208-framework-environment-initialization/VALIDATION.md)
- [环境与交付入口精简及单组件验收](../../../changes/archive/2026/20261208-framework-delivery-workflow/VALIDATION.md)

[数据库字段密钥交付](./SPEC.md#字段密钥交付) · [单机、Compose、Swarm 和 Docker Desktop 验证](../../../changes/archive/2026/20261214-security-data-crypto/phases/VALIDATION.md)
