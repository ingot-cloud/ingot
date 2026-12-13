# 任务

| 状态 | 任务 | 验收 |
|---|---|---|
| 完成 | T1 共用初装脚本 | `InstallScripts` 读取 `databases/init` 的四份 SQL；Member 不含测试用户；Auth 不含旧客户端；IAM 口令改为会话变量；全量包读取同一批文件。单元测试和发版插件编译已通过。 |
| 完成 | T2 DEV 数据库初始化 | 可按库选择；空库初装、一致跳过、其他拒绝；DEV 缺省平台口令，TEST/PROD 不缺省。选择和指纹有单元测试。已在隔离 MySQL 上验证单库、四库、重跑、拒绝路径及口令约束。 |
| 完成 | T3 DEV Nacos 发布 | 创建缺失 namespace 和 Data ID；一致跳过；不同则拒绝，除非 overwrite。客户端已接入命令。Nacos 3.1.1 上 13 项首次写入、重跑、冲突拒绝及显式覆盖均通过。 |
| 完成 | T4 DEV 账本 | 空账本 initialize 后 promote；已是 REQUIRED 则跳过；秘密不出现在命令行。Gradle 任务已注册。真实 Auth 库空账本和 PREPARE 续办均到达 REQUIRED，重复执行跳过。 |
| 完成 | T5 服务器账本与 bootstrap | `ledger apply` 使用 Auth 镜像；`--bootstrap` 只自动处理全新现场。计划判断有单元测试。已在全新 Linux arm64 实例自动安装，并复验 ledger apply 返回 skip。 |
| 完成 | T6 中间件组件 | 组件导出已由交付工作流的 `ingotExportMiddlewareTest/Prod` 接替，覆盖 MySQL、Redis、MinIO、Nacos。MySQL 首次启动只建账号、Nacos 官方表和空业务库。镜像 TAR 在有 Docker 的机器上导出。 |
| 完成 | T7 操作说明 | setup 帮助、环境手册和交付手册能找到上述入口。 |
| 完成 | T8 初装 SQL 改为四份完整文件 | `databases/init` 只有四份空库脚本。旧导出移到 `databases/archive/exports`。生成检查和 `InstallScripts` 测试通过。已对真实 MySQL 8.0.44 重跑。 |

T1 至 T4 的投影、选择和拒绝路径由单元测试、CLI 测试和隔离实例演练覆盖。

## 2026-12-12 传输加密 h2 交接

- [x] T3、T5 实例验收时，核对目标实例准备出的 `in-security-crypto.yml`、签名清单及进程变量。按 `kid` 给 BFF、IAM、Member 分发匹配的私钥，其他服务及公共环境不得收到。只发布公开配置，禁止发布占位符、根私钥或其他实例材料。
- [x] 在实际 Nacos 上验证首次写入、一致重跑和冲突拒绝。再次执行不能静默换钥。恢复时用配套快照、版本映射及材料，核对三服务实际加载的世代和活动 `kid`。

`20261211-security-transport-crypto-h2` 已覆盖隔离初装、按套件生成和本地校验。真实初始化、部署和恢复结果见[实例验收](./VALIDATION.md)。

## 2026-12-13 实例验收与回归

使用本机隔离 Linux 实例验收，测试后清理临时材料。沿用 D1–D9 和交付工作流已替换的入口。

- [x] T2、T8 按服务解析真实连接，验证单库、四库、种子、幂等、无关表拒绝和口令限制。
- [x] T3、T4 验证 Nacos 及账本真实初始化、续办和拒绝路径。
- [x] T5 验证全新中间件未启动时的引导顺序，逐库判定初装资格，混合存量迁移及配置冲突均保留审批。
- [x] 使用交付 T7 的全量包安装与单服务更新复核服务器路径，记录证据、差异和清理结果。
