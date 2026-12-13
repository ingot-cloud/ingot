# 设计

## 现状

- IDEA 的 `ingot` 分组在根工程有 28 个任务，六个服务模块各 27 个，合计 190 个。
- 一次离线交付要碰 `local.gradle`、环境目录的 `env.gradle`、命令行 `-P` 参数和 `deploy/middleware/package-components.sh`。
- 中间件导出脚本只按执行机器的 CPU 架构导出，镜像地址和版本在脚本里出现两次，版本在发布插件里还有一份。
- 打包端和目标机都要求交付包至少包含一个服务。

## 决策

| 编号 | 决策 |
|---|---|
| D1 | 每个环境一个 `env.gradle`。在 `ingotEnvironment` 下新增 `release` 分组，承接原 `local.gradle` 中 `ingotRelease.environments.<env>` 的全部字段。环境 CLI 和发布插件都通过 `LiteralDeclarations` 读取。 |
| D2 | TEST、PROD 的环境目录为 `<环境根目录>/test` 和 `<环境根目录>/prod`。环境根目录缺省为仓库同级的 `../ingot-env`。指定方式按优先级为 `--env-root` 或 `-PingotEnvRoot`、环境变量 `INGOT_ENV_ROOT`、`local.gradle` 的 `ingotLocal.environmentRoot`。DEV 保持 `services-env/env.gradle` 和 `services-env/dev`。 |
| D3 | 环境根目录必须在仓库之外，且与发布输出互不包含。环境目录里有 Setup 生成的实例密钥，放在工作区内会被清理或重新克隆带走。 |
| D4 | `local.gradle` 只保留本机两个位置：`environmentRoot` 和 `releaseOutput`，都可缺省。旧分组 `ingotRelease`、环境变量 `INGOT_TEST_ENV_DIR`、`INGOT_PROD_ENV_DIR` 和参数 `--env-dir`、`-PingotEnvDir` 出现时停止，提示对应的新写法。不做双读兼容。 |
| D5 | `release` 分组只影响镜像和交付任务。Setup 判断"配置与本机输出一致"时不包含该分组，修改后可直接交付。 |
| D6 | 交付内容由 `release.delivery` 决定：`services` 不写为全部六个，写列表为所列服务，写 `[]` 为不带服务；`middleware`、前端目录不写为不带。`-PingotServices` 仍可单次覆盖，新增取值 `none`。 |
| D7 | 服务范围为空时，包范围名为 `components`，包内只有部署工具、所选中间件和前端。此时至少要选一项中间件或前端。目标机 `upgrade` 接受该范围，要求已有已验证基线，服务行沿用上一次记录。`install` 仍只接受 `full`。 |
| D8 | 中间件组件导出改由发布插件完成，任务名 `ingotExportMiddlewareTest`、`ingotExportMiddlewareProd`。编排、环境模板、首次启动脚本和 Nacos 官方表结构作为源文件提交在 `deploy/middleware/<组件>/`。组件名、版本、镜像地址、持久化目录和依赖只写在 `deploy/middleware/components.json` 一处，发布插件的外部组件版本说明也读它。删除 `package-components.sh`。 |
| D9 | 交付任务在选了中间件且未指定 `middlewareDir` 时依赖导出任务。导出目录为 `<发布输出>/components/<组件>/`。目标平台取该环境的 `release.platform`。`component.json` 已有同版本、同平台记录且 TAR 摘要一致时跳过。指定 `middlewareDir` 时按已核验的外部输入处理，不导出。 |
| D10 | `ingot` 分组只保留常用任务。其余任务取消分组，IDEA 中归入 `other`，命令行和 CI 仍可按名调用。带服务名的发布任务删除，单服务交付用 `release.delivery.services` 或 `-PingotServices`。 |
| D11 | 交付预检输出本次服务、中间件、前端和平台。读取的配置文件路径同时打印，便于确认来源。 |

## 配置

环境文件，TEST 和 PROD 位于环境根目录下，DEV 位于 `services-env/env.gradle`。

```groovy
ingotEnvironment {
    // 既有分组：nacos、mysql、redis、minio、overrides、initialize 等

    release {
        platform = 'linux/amd64'              // 缺省 linux/amd64，可改 linux/arm64
        // platforms { gateway = 'linux/arm64' }
        // registry = 'registry.example.com'  // 推送和在线交付使用
        // immutableTags = true               // 仓库已开启标签不可变时填写，推送要求为 true

        delivery {                            // 仅 TEST、PROD
            // services = ['iam']             // 不写为全部，[] 为不带服务
            // middleware = ['mysql', 'redis', 'minio', 'nacos']
            // mode = 'OFFLINE'               // OFFLINE、ONLINE、REUSE
            // customer = 'customer-a'
            // platformDist = '../ingot-admin/apps/admin-platform/dist'
            // tenantDist = '../ingot-admin/apps/admin/dist'
            // proxyDir = '../ingot-admin/deploy/same-origin'
            // middlewareDir = '../verified-components'
            // includeEnvironment = true
            // encryptionMode = 'PUBLIC_KEY'
            // recipientFile = '/data/recipients/customer-a.pub'
        }
        // basePackage、basePackageSha256 仅 REUSE 使用
    }
}
```

本机位置，仓库根的 `local.gradle`，整份文件可以不存在。

```groovy
ingotLocal {
    environmentRoot = '/data/ingot-env'   // 缺省 ../ingot-env，其中固定 test/ 和 prod/
    releaseOutput = 'output/releases'     // 缺省 output/releases
}
```

取值优先级为 `-P` 参数、该环境的 `env.gradle`、缺省值。环境文件不存在时，镜像和交付任务按缺省值执行，CI 只带 `-P` 参数的用法保持可用。`buildId` 和 `batch` 自动生成，不建议写进文件。

## 任务

`ingot` 分组保留：

| 位置 | 任务 | 用途 | 读取 |
|---|---|---|---|
| 根工程 | `ingotSetupDev`、`ingotSetupTest`、`ingotSetupProd` | 生成并检查本机运行文件 | 该环境 `env.gradle` |
| 根工程 | `ingotInitDev`、`ingotInitTest`、`ingotInitProd` | 初始化数据库、Nacos、账本 | Setup 的输出和 `initialize` |
| 根工程 | `ingotPushDev`、`ingotPushTest`、`ingotPushProd` | 构建并推送所选服务镜像 | `release` |
| 根工程 | `ingotDeliverTest`、`ingotDeliverProd` | 生成交付包 | `release` |
| 服务模块 | `ingotAssemble` | 装配该模块的 JAR | — |
| 服务模块 | `dockerPushDev`、`dockerPushTest`、`dockerPushProd` | 构建并推送该服务镜像 | `release` |

取消分组：`ingotCheck*`、`ingotBuild*`、`ingotSave*`、`ingotPackage*`、`ingotPublish*`、`ingotPrepareRelease*`、`ingotPrepareDeliveryInputs*`、`ingotExportMiddleware*`，以及模块的 `shiftDockerfile*`、`dockerBuild*`、`dockerVerify*`、`dockerSave*`、`cleanAll`。

删除：`ingot{Package,Publish,Deliver,PrepareRelease,PrepareDeliveryInputs}<服务><环境>`，共 60 个。

依赖关系：

```text
ingotDeliver<环境>
├─ ingotExportMiddleware<环境>        选了中间件且未指定 middlewareDir
├─ ingotPrepareDeliveryInputs<环境>   includeEnvironment = true 时构建环境工具
├─ ingotPrepareRelease<环境>          输入检查，先于任何镜像操作
└─ 按 delivery.mode
   ├─ OFFLINE → ingotPackage<环境> → 每个所选服务 dockerSave<环境>
   ├─ ONLINE  → ingotPublish<环境> → 每个所选服务 dockerPush<环境>
   └─ REUSE   → 复用已核验标准包

ingotPush<环境> → 每个所选服务 dockerPush<环境>
dockerPush<环境> → dockerVerify<环境> → dockerBuild<环境> → shiftDockerfile<环境> → ingotAssemble → assemble
dockerSave<环境> → dockerBuild<环境>
```

Setup 和 Init 不在交付的依赖链上。只有 `includeEnvironment = true` 时交付要求该环境已完成 Setup。

## 交付场景

| 场景 | `delivery.services` | `delivery.middleware` | 包范围 | 目标机 |
|---|---|---|---|---|
| 首次安装 | 不写 | 所需组件 | `full` | `install`，全新实例可加 `--bootstrap` |
| 更新一个服务 | `['iam']` | 不写 | `update-iam` | `upgrade`，其余服务不动 |
| 更新一个中间件 | `[]` | `['mysql']` | `components` | `upgrade` 后按计划执行 `middleware apply` |
| 只更新前端 | `[]` | 不写，填前端目录 | `components` | `upgrade` |

## 文档

| 文档 | 内容 |
|---|---|
| 根 `README.md`、`README.zh-CN.md` | 快速上手：本地开发、推送镜像、离线交付三个场景，各给步骤和链接 |
| `services-env/README.md` | 唯一的配置参考，增加 `release` 分组和环境根目录 |
| `docs/guides/deployment/SERVER-DELIVERY.md` | 新增。TEST、PROD 共用的端到端手册，PROD 差异单列 |
| `ingot-plugin/README.md` | 任务清单、读取的配置和依赖图，含取消分组的任务 |
| `deploy/release/README.md`、`TARGET.md`、`MAINTENANCE.md` | 改为新的配置写法，补 `components` 范围 |
| `docs/guides/deployment/DOCKER-*.md`、`DOCKERFILE-*.md`、`ingot-plugin/OPTIMIZATION-SUMMARY.md`、镜像插件 README 及示例 | 逐篇核对，过时内容归档或改写 |

## 迁移

- 已有 TEST、PROD 目录：移到 `<环境根目录>/test`、`<环境根目录>/prod`，或把环境根目录指向它们的共同上级。两者原先位于不同磁盘时，需要合并到同一根目录下。
- 已有 `local.gradle`：环境分组的字段移入对应 `env.gradle` 的 `release`，`directory` 改为 `ingotLocal.environmentRoot`，`output.directory` 改为 `ingotLocal.releaseOutput`。
- DEV 无需迁移。

## 实施记录

待核实项的结论：

- `release` 分组不进入 Setup 渲染的输入文件。修改后 Check 仍通过，由 `SetupSmoke.java` 覆盖。
- 导出时先读仓库清单，取目标平台的清单摘要并按摘要拉取，再核对镜像配置摘要等于本机镜像 ID。这样在 arm64 准备机上得到的一定是 amd64 镜像。导出需要按引用保存，过程中临时占用本机同名标签，结束后恢复原标签，原先没有则移除。
- 服务范围为空时，部署工具镜像的平台取 `-PingotPlatform`，其次 `release.platform`，缺省 `linux/amd64`。
- CI 的 `build.py` 只生成 `full` 和 `update-*`，`target.sh` 的审批记录也只接受这两类。`components` 范围不经过 CI，未修改 CI。

实施中补充的决定：

- 发布插件在 Gradle 进程内解析 `env.gradle` 的 `release` 分组，只读这一组。解析错误不回显文件里的值。`release` 中的相对路径以仓库根为基准。
- 交付任务除了依赖导出任务，在组装前还会按本次实际平台再核对一次导出结果。REUSE 的平台来自标准包，只有这时才知道。
- 导出记录包含镜像 ID、TAR 摘要、仓库摘要和平台清单摘要，离线和在线交付共用。
- 目录内的上游镜像不做层内秘密扫描。现有扫描器把上游 Redis 镜像中的 `libgnutls` 判为敏感材料，上游镜像不是本仓库的构建产物，无法修正。它们的身份由清单摘要、镜像 ID 和层摘要确定。`middlewareDir` 提供的镜像只要引用与目录不同，仍然完整扫描。
- 只含中间件或前端的包在目标机复用上一次的服务行和实例标识，要求已有验证过的基线，并拒绝配置参数。
- 修正前一个变更遗留的问题：部署工具镜像的构建上下文缺少 `ledger.py`，交付任务无法构建工具镜像。已补入 `.dockerignore` 白名单和来源清单。
- 已 Setup 的环境目录整体移动后，Setup 报「待确认」并给出 `confirmSource`。写入后重跑即可，实例密钥不变。手册已写明。
- `ledgerMaintain` 移出 `ingot` 分组。

## 2026-12-13 验收修正

- 恢复 D2、D4 的 CI 入口。Runner 文件使用 envRoot 指向环境父目录，拒绝旧 envDir。CI 不负责 components。受保护配置使用的实际工具记录 SHA-256。按用户确认，开发验收运行隔离 CI 组装和交接，远端 Runner 核验独立登记为发布前待验。
- 按 D9、D11 统一目标架构，删除仓库内服务对平台的隐式特例。保留逐服务显式映射。先预检范围、平台、前端与环境，再导出中间件和准备镜像。REUSE 从已核验的原包取得平台，显式空范围不能悄悄继承服务。
- 按 T7 前端交接，以独立核对的环境、最低世代和 P-256 公钥为构建输入。用公开输入生成临时前端检出的 trust.ts。在交付插件按同一份受控输入核验实际打包的 JS 与根集合，留存公开指纹与最低世代。仅交付前端也须核验，不要求 Setup。包含受保护配置时再核对实际快照的根及世代。
- 根工程保留 11 个环境与发布任务。后续已验收的密钥管理另增 3 个只读入口。每个服务模块保留 4 个装配和推送任务，已有代码生成任务独立计数。
- 本机 Docker Desktop 返回 OCI manifest 标识，和 Docker save 中的配置摘要不同。构建记录单独保留本机 ID，制品沿用已有 config digest 契约。核验 TAR、推送清单或上游固定引用时仍须与配置摘要一致。
- 验包时仅恢复 MySQL 容器单文件挂载所需的两个公开文件权限，保持目录和其他文件私有。原归档摘要、文件表与解包副本核对后立即删除临时归档，避免在内存文件系统上占用服务启动所需内存。组件包的首次安装和显式配置冲突在宿主入口就拒绝。
- 镜像配置扫描将键前缀按点分段，保留连字符、下划线和敏感赋值匹配，避免长配置键重复回溯。
