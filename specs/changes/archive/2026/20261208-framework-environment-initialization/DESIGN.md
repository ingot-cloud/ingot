# 设计

## 决策

| 编号 | 决策 |
|---|---|
| D1 | 空库初装执行 `databases/init/{iam,auth,member,security}.sql`。IAM 文件由 `databases/iam/` 和框架 `schema.sql` 生成，口令是会话变量。Auth、Member、Security 各维护一份完整初装 SQL。发版插件和 DEV 都通过 `InstallScripts` 读取这四份文件。已有库仍执行各自 migrations，不把这些增量提前写进初装文件。 |
| D2 | DEV 执行器放在环境 CLI，使用 MySQL Connector/J 和 JDK HTTP。不要求 DEV 安装 Docker 或 Python。 |
| D3 | `setup` 默认仍只写本地文件。`initialize.apply = true` 且模式为 NEW 时，Setup 成功后执行同一初始化。其他模式打印 `init` 命令。 |
| D4 | 结构判断只读：无库或无表则初装；表集合与 `deploy/release/database/*.json` 的最终指纹一致则跳过；其余拒绝。不写 `ingot_schema_history`，避免 DEV 摘要和交付包基线摘要不一致。交付工具仍可按现有规则登记。 |
| D5 | 平台口令在执行 IAM 初装前用 BCrypt 写入会话变量 `@ingot_platform_hash`。两个 BFF 客户端的 ID、回调和 scope 取已生成快照的 `in-bff-apps.yml`。 |
| D6 | Nacos 使用 3.x Admin API：登录、列出并创建 namespace、读取和发布配置。地址取运行文件里的第一个 `NACOS_SERVER_ADDR`。 |
| D7 | DEV 账本通过 `gradlew --no-daemon` 调用 Auth 模块的 `ledgerMaintain`，秘密只进子进程环境。服务器账本使用已校验的 Auth 镜像和 `LedgerAdministration`。 |
| D8 | `./deploy.sh install --bootstrap` 向维护容器传入 `INGOT_BOOTSTRAP=1`。仅当没有已验证基线，且中间件为缺失、数据库步骤只含初装、Nacos 差异的原值为空时，自动按本次现场执行。否则仍停下等待原审批。通过后、启动服务前对空账本执行 initialize 和 promote。 |
| D9 | 中间件组件由 `deploy/middleware/package-components.sh` 产出，目录布局沿用现有 `component.json`。MySQL 首次启动只建账号、Nacos 库表和空业务库。业务种子仍走 db apply 或 DEV init。 |

## 配置

`env.gradle` 增加可选分组。库列表可以是逗号分隔字符串，也可以是字面量列表。

```groovy
initialize {
    databases = ['iam', 'auth', 'member', 'security']
    nacos = true
    ledger = true
    apply = false
    overwrite = false
    // adminUsername = 'root'
    // adminPassword = ''
    // platformPassword = ''
}
```

`apply` 只在 NEW 的 Setup 结束后生效。`overwrite` 只允许覆盖已经不同的 Nacos Data ID。管理账号缺省时使用 MySQL 运行账号。

## 命令

| 入口 | 行为 |
|---|---|
| `setup.sh init --env dev\|test\|prod` | 读取该环境已生成的运行文件和快照，执行 initialize 分组 |
| `ingotInitDev` / `ingotInitTest` / `ingotInitProd` | 同上 |
| `setup.sh` 且 NEW、`apply = true` | 准备完成后执行初始化 |
| `deploy.sh install --bootstrap` | 全新实例一次确认 |
| `deploy.sh ledger apply` | 对当前安装记录的空账本执行 initialize、promote |

TEST、PROD 的初始化仍使用各自 `--env-dir`。没有运行文件时要求先 Setup。

## 回滚

初始化不提供自动删库。失败或拒绝后保留现场，由操作者用自己的备份恢复。`--bootstrap` 中断后重跑原命令；已经写入且指纹一致的步骤会被跳过，不一致的步骤退回审批。账本一旦 REQUIRED，仍按现有账本手册回退，不能用本命令清空。

## 兼容

现有 `setup`、`check`、交付包的逐步 `db apply` / `nacos apply` 语义不变。未填写 `initialize` 的环境文件行为与现在相同。组件包仍是交付时的可选项。

## 2026-12-13 实例验证细节

- D2、D4 按服务读取合并后的运行变量。MySQL 并非六个服务的公共依赖，不能只从 common.env 读取地址。
- D8 先核对随包组件，缺失的依赖就绪后才能探测其库和配置。数据库和配置两类计划均须先检查再执行。每个待写库都必须从 initial-v1 开始，只能跟随同库必需的增量。已完成的步骤按现场复核，未知现场停止自动执行。
- 交付工作流已将 D9 的脚本替换为 Gradle 组件导出任务，TEST 和 PROD 使用环境根目录和固定子目录，命令参数为 `--env-root`。
