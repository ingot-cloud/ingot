# 环境变量说明

首次接入、独立 DEV、迁移和部署请按[统一环境手册](../../../services-env/README.md)操作。

完整且唯一的变量目录、服务消费者、秘密格式、IDE DEV 步骤、TEST/PROD 部署及旧变量迁移见 [Nacos 配置使用手册](../../../nacos/README.md)。

- Nacos 中配置非秘密业务规则/地址/默认调优，秘密在 Java 进程环境中提供。
- Nacos 接入在拉取配置前准备；数据库/OSS/Crypto/HMAC 等只下发实际消费服务。
- Compose `.env` 是插值输入，`INGOT_SERVICE_ENV_DIR` 指向进程运行文件，未设置时沿用编排旁的旧目录；同名不代表自动互通。
- 按无秘密的 [env.gradle 模板](../../../services-env/env.gradle.example)准备私有配置。Setup 生成 `inputs.env`，也能接管已有完整旧目录。实际配置和生成材料包含秘密，禁止提交。
- 当前 Auth 的签名密钥保存在持久账本；旧 `AUTH_JWK_MASTER_KEY` 不能替代账本 AEAD/索引密钥。
- 环境变量改动需要重建或重启进程；普通容器 restart 不重新读取 env_file。

只读预检入口：`python3 deploy/services/preflight.py --help`。账本维护进程的 `LEDGER_*` 另见 [Auth 运行手册](../../../databases/auth/README.md)，不与应用启动变量混用。

数据库拓扑在每组in-database.yml的 `ingot.security.ledger.storage-mode` 显式选择standalone/group-replication，DEV/TEST/PROD均可选，不新增普通应用必填环境变量。Auth/IAM异拓扑时在各自service文件覆盖；修改后重建。离线维护进程另显式提供 `LEDGER_STORAGE_MODE`，与目标Auth库一致；配置整理不执行建表或initialize/promote，既有三份增量脚本见Nacos总入口。
