# 运维与指南

部署、性能调优、故障排查、框架升级与配置示例。

## 访问防护

[网关蜜罐使用指南](../modules/security-center/GATEWAY-HONEYPOT.md)介绍诱饵观察、授权、首次验证、排查和停用。

## 性能优化

| 文档 | 说明 |
|------|------|
| [OPTIMIZATION-SUMMARY.md](./performance/OPTIMIZATION-SUMMARY.md) | 优化内容总览与导航 |
| [MICROSERVICES-RESOURCE-PLANNING.md](./performance/MICROSERVICES-RESOURCE-PLANNING.md) | 单机多服务资源分配 |
| [CONFIGURATION-COMPARISON.md](./performance/CONFIGURATION-COMPARISON.md) | 单服务 vs 多服务配置对比 |

## 故障排查

| 文档 | 说明 |
|------|------|
| [TROUBLESHOOTING-SERVICE-HANG.md](./troubleshooting/TROUBLESHOOTING-SERVICE-HANG.md) | 完整排查流程 |
| [QUICK-REFERENCE-TROUBLESHOOTING.md](./troubleshooting/QUICK-REFERENCE-TROUBLESHOOTING.md) | 30 秒快速诊断 |

工具：[自动诊断脚本](../../bin/troubleshoot.sh)

## 部署

| 文档 | 说明 |
|------|------|
| [服务器交付手册](./deployment/SERVER-DELIVERY.md) | 把 TEST 或 PROD 交付到服务器：填写配置、准备环境、生成交付包、安装和以后的更新 |
| [开发与离线发布操作手册](./deployment/ENV-INSTRUCTIONS.md) | 从 DEV 初始化和首次运行到离线打包、交接及安装 |
| [TEST 和 PROD 环境准备](../../services-env/README.md#test-和-prod) | 配置目录、运行变量、Nacos 快照和资源规格 |
| [构建与交付指南](../../deploy/release/README.md) | 在线与离线标准包、客户包组装和受保护配置 |
| [目标机部署与回退](../../deploy/release/TARGET.md) | 验包、安装、升级、续办和回退 |
| [首次安装与维护](../../deploy/release/MAINTENANCE.md) | 中间件、数据库、Nacos 和账本操作 |
| [CI 发布与运维交接](../../deploy/release/ci/README.md) | GitLab Runner、制品归档和可选 SSH 部署 |
| [文件中心部署与回退](../../deploy/services/FILE-CENTER.md) | 按审计模式选择服务和库、隔离入口、双站联验与回退 |
| [服务部署指南](../../deploy/services/README.md) | 使用 Docker Compose 或 Swarm 直接部署服务 |
| [DOCKER-MULTI-ENVIRONMENT.md](./deployment/DOCKER-MULTI-ENVIRONMENT.md) | Docker 多环境构建 |
| [DOCKERFILE-MULTI-ENV.md](./deployment/DOCKERFILE-MULTI-ENV.md) | Dockerfile 多环境配置 |
| [DOCKERFILE-MIGRATION-GUIDE.md](./deployment/DOCKERFILE-MIGRATION-GUIDE.md) | Dockerfile 迁移 |

## 升级

| 文档 | 说明 |
|------|------|
| [Upgrading-to-Spring-Framework-6.x.md](./upgrade/Upgrading-to-Spring-Framework-6.x.md) | Spring Framework 6.x 升级要点 |

## 配置示例

| 文件 | 说明 |
|------|------|
| [env.gradle.example](../../services-env/env.gradle.example) | 每个环境唯一的配置文件：接入信息、初始化、镜像仓库、目标架构和交付内容 |
| [local.gradle.example](../../local.gradle.example) | 可选。本机的环境根目录和发布输出目录 |
| [deploy.env.example](../../deploy/release/deploy.env.example) | 目标机的实例、材料路径、维护凭据文件和健康检查参数 |
| [config-examples/README.md](./config-examples/README.md) | 使用说明 |
| [application-prod-optimized.yml](./config-examples/application-prod-optimized.yml) | 生产优化应用配置 |
| [gateway-routes-optimized.yml](./config-examples/gateway-routes-optimized.yml) | 网关路由配置 |
