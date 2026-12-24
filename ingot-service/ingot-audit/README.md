# 集中审计服务

只在 `CENTRAL` 部署。浏览器始终请求 BFF。IAM 和 File 校验身份与业务权限后查询中心，按当前权限过滤目录、引用与敏感字段。内部接口不发布到公网或 Gateway。

使用[交付包](../../deploy/release/README.md#审计服务范围)时，在目标环境选择 CENTRAL，重新 Setup、Check 后生成全量包。自动包含审计镜像、独立库初装脚本和内网编排。按目标机手册准备数据库维护账号，部署时中心先于 IAM 和 File 启动。下方单独构建和启动步骤适用于手动部署。

## 初次启用

1. 先以 [LOCAL 配置](../../nacos/README.md#平台操作审计与文件日志) 部署新版 IAM、File 和 BFF，再发布两个前端宿主。核对原有列表、期限和权限。
2. 在 [现有环境配置](../../services-env/README.md#可选审计服务) 中选择 CENTRAL，运行 Setup 和 Check。新装用 Init，已有库按[审计升级步骤](../../databases/README.md#审计升级与回退)执行。
3. 中心进程使用 `MYSQL_HOST`、`MYSQL_PORT`、`AUDIT_DATABASE`（默认 `ingot_audit`）、`AUDIT_DATABASE_USER`、`AUDIT_DATABASE_PASSWORD`。Setup 分发两份独立的随机密钥 `AUDIT_IAM_KEY` 和 `AUDIT_FILE_KEY`，各至少 32 个字符。IAM 和 File 各自只接收对应的密钥。BFF 与前端无需中心密钥。
4. 构建 `./gradlew :ingot-service:ingot-audit-service:bootJar`。服务默认监听 `127.0.0.1:5600`，管理端口 `127.0.0.1:6600`。按需设置 `AUDIT_BIND`、`SERVER_PORT`、`MANAGEMENT_PORT`。跨主机部署时设置共享 `ingot.audit.endpoint`（默认 `http://127.0.0.1:5600`），使用内网 HTTPS 入口并限制来源。沿用对应环境的 Spring profile 和 Nacos 凭据。
5. 暂停业务写入。发布公共快照及配套运行环境，启动中心，检查健康和数据库连接，重启所有 IAM、File、BFF 实例后恢复写入。分别产生一条审计，确认待发表排空、来源列表及合并列表可查。模式切换不会迁移历史记录。

## 投递与故障

- 业务事务只写本库 `fw_audit_outbox`。事务回滚时不投递，待发表写入失败时业务回滚。每轮最多 10 批，每批最多 64 条。内网 `POST /internal/audits/{IAM|FILE}/batch` 成功确认后删除待发记录，重复事件按来源和原始 ID 去重。不同内容复用同一 ID 时拒绝确认。
- 内网 `POST /internal/audits/{IAM|FILE}/search` 只读取在线事件。中心故障时查询返回 503，未确认事件留在业务库，10 秒起退避，最长 5 分钟。恢复后自动续投。监控待发数、最早创建时间、重试次数及磁盘容量。持续失败时先查连接、凭据、表结构和冲突事件，不直接删待发记录。
- 回退时停写，确认两侧待发表已排空或已备份，停止中心，在同一环境入口改回 `LOCAL`，重新 Setup、Check 并重启业务服务与 BFF。保留各库和历史记录。切回 `CENTRAL` 才会继续投递积压。停用模式下的旧库需要单独安排历史保留与清理。

## 存储扩展

[AuditStore](src/main/java/com/ingot/cloud/audit/AuditStore.java) 定义批量写入、游标查询和过期维护。当前由 MySQL 实现，按来源、域、组织、操作人、对象和时间建立索引。归档通过设置 `archived_at` 移出在线查询，保留原始事件键。替换存储时提供新的 `AuditStore` 实现并替换默认 Bean，保持幂等、授权条件、时间精度、排序和两阶段期限一致。前端和两个业务服务无需感知引擎。
