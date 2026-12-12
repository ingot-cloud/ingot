# 任务

| 状态 | 任务 | 验收 |
|---|---|---|
| 完成 | T1 共用初装脚本 | `InstallScripts` 读取 `databases/init` 的四份 SQL；Member 不含测试用户；Auth 不含旧客户端；IAM 口令改为会话变量；全量包读取同一批文件。单元测试和发版插件编译已通过。 |
| 完成 | T2 DEV 数据库初始化 | 可按库选择；空库初装、一致跳过、其他拒绝；DEV 缺省平台口令，TEST/PROD 不缺省。选择和指纹有单元测试。尚未连接真实 MySQL。 |
| 完成 | T3 DEV Nacos 发布 | 创建缺失 namespace 和 Data ID；一致跳过；不同则拒绝，除非 overwrite。客户端已接入命令。尚未连接真实 Nacos。 |
| 完成 | T4 DEV 账本 | 空账本 initialize 后 promote；已是 REQUIRED 则跳过；秘密不出现在命令行。Gradle 任务已注册。尚未对真实账本执行。 |
| 完成 | T5 服务器账本与 bootstrap | `ledger apply` 使用 Auth 镜像；`--bootstrap` 只自动处理全新现场。计划判断有单元测试。尚未在目标机演练。 |
| 完成 | T6 中间件组件 | `deploy/middleware/package-components.sh` 生成 MySQL、Redis、MinIO、Nacos。MySQL 首次启动只建账号、Nacos 官方表和空业务库。镜像 TAR 在有 Docker 的机器上导出。 |
| 完成 | T7 操作说明 | setup 帮助、环境手册和交付手册能找到上述入口。 |
| 完成 | T8 初装 SQL 改为四份完整文件 | `databases/init` 只有四份空库脚本。旧导出移到 `databases/archive/exports`。生成检查和 `InstallScripts` 测试通过。未对真实 MySQL 重跑。 |

不提前修改 `specs/current/`。T1 至 T4 用单元测试和 CLI 测试验证投影、选择和拒绝。连接真实 MySQL 或 Nacos 的演练在本机具备实例时补记，不把未运行的演练写成通过。

## 2026-12-12 传输加密 h2 交接

- [ ] T3、T5 实例验收时，核对目标实例准备出的 `in-security-crypto.yml`、签名清单及进程变量。按 `kid` 给 BFF、IAM、Member 分发匹配的私钥，其他服务及公共环境不得收到。只发布公开配置，禁止发布占位符、根私钥或其他实例材料。
- [ ] 在实际 Nacos 上验证首次写入、一致重跑和冲突拒绝。再次执行不能静默换钥。恢复时用配套快照、版本映射及材料，核对三服务实际加载的世代和活动 `kid`。

`20261211-security-transport-crypto-h2` 已覆盖隔离初装、按套件生成和本地校验。这里保留真实初始化流程和目标实例的验收，沿用现有状态。
