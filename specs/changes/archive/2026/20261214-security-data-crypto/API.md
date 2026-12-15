# 管理端接入

平台社交配置 /api/iam/v1/platform/social-configs 保持原操作权限。GET 分页记录移除 appSecret，返回布尔值 secretConfigured。禁止通过 GET 条件传密钥。POST 创建必须填写，PUT /{id} 修改仅提交新输入，缺省保留，拒绝空白与显式 null。内部配置 RPC 保持原状。由前后端成套切换，清除旧页面缓存。浏览器不持有数据库密钥。

App 用户 GET /api/member/v1/platform/member/user/page 保留 phone 参数，只接受完整手机号或四位尾号，其他片段拒绝。平台授权对象中的账号按完整登录名搜索。现有身份、错误封装与字段权限不变。

## 环境任务

沿用 Dev、Test、Prod 三套 Setup、Check、Init、Secrets 和 SecretsInventory 入口。CLI 与 Gradle 共用 [fieldCrypto 声明](../../../../../services-env/README.md#fieldcrypto)。脱敏盘点增加 fieldCrypto.iam 和 fieldCrypto.member，各项仅含 scope、active、versions、indexId 和 indexSuite。服务读取本域的 INGOT_IAM_FIELD_KEYS 或 INGOT_MEMBER_FIELD_KEYS 文件路径，准备结果附带 INGOT_FIELD_SCOPE。TEST、PROD 的 compose.env 增加目标机 INGOT_FIELD_KEY_DIR。业务 HTTP 接口、数据库表和 SQL 本轮不变。

## 客户交付包

沿用 `ingotDeliverTest` 和 `ingotDeliverProd` 的 `release.delivery.includeEnvironment`。受保护交付的 `environmentMaterial.fieldKeys` 列出所选服务中的 iam、member，工具能力为 `versions.fieldKeys = 1`。私有清单的文件集合及配置版本覆盖相应 `field-keys/<服务>.json`。目标机沿用 `--identity` 或 `--passphrase-file`，单个服务部署记录增加 `fieldRevision`。容器内路径和业务接口保持不变。普通包首次安装和未启用加密交付的独立编排沿用外置目录。

## 独立 Compose 与 Swarm 入口

- 在目标端先独立验包并执行 `deploy.sh prepare-tools`，再用 `standalone-deploy.sh` 或 Manager 上的 `swarm-deploy.sh` 执行 `check`、`deploy`。加密交付使用 `--release-dir <验包目录>`、`--identity <私钥文件>` 或 `--passphrase-file <口令文件>`，可指定 `--state-dir <独占目录>`。Swarm 可沿用 `--internal-gateway`。环境、作用域和服务选择来自同一客户包。
- Compose 私有目录持久化版本文件，Swarm 按服务和摘要创建 Secret。应用仍读取 `/run/ingot/field-keys.json`。状态绑定维护目录、Docker 目标、客户、环境和实例，保存已验证版本、待办和摘要。单服务 `rollback --state-dir <目录> --service iam` 等命令恢复应用镜像并保留当前密钥。
- 按[独立部署手册](../../../../../deploy/services/README.md#加密交付)管理已有基础设施，独立脚本不执行数据库、Nacos、组件和接管其他实例的操作。
