# 服务器交付手册（TEST / PROD）

交付 File 前按[文件中心部署与回退](../../../deploy/services/FILE-CENTER.md)核对服务范围、私有桶、受信入口和两个站点。仅交付前端 dist 或启动基础服务不会启用 FC1。

**从一台准备机生成交付包，传到服务器，用包内脚本部署。** TEST 和 PROD 的步骤完全相同，本页用 TEST 举例。做 PROD 时把任务名里的 `Test` 换成 `Prod`，把目录 `test` 换成 `prod`。

本机开发环境（DEV）不走这条路，见[环境准备手册](../../../services-env/README.md)。

## 一眼看懂

| 步骤 | 在哪里做 | 做什么 | 入口 |
|---|---|---|---|
| 1 | 准备机 | 填写这个环境唯一的配置文件 | `<环境根目录>/test/env.gradle` |
| 2 | 准备机 | 生成环境材料并检查 | `ingotSetupTest` |
| 3 | 准备机 | 生成交付包 | `ingotDeliverTest` |
| 4 | 服务器 | 验包、检查、安装 | 包内 `deploy.sh` |
| 5 | 两边 | 以后只交付改动的部分 | 改 `env.gradle` 的 `release.delivery`，再跑 `ingotDeliverTest` |

IDEA 用户在右侧 **Gradle → ingot → Tasks → ingot** 双击任务。终端用户在仓库根执行 `./gradlew <任务名>`，Windows 用 `.\gradlew.bat`。两种方式读的是同一个 `env.gradle`，所以双击任务不需要再传参数。

## 准备机需要什么

- JDK 21、Git、Docker 和 Buildx。用 `docker info` 确认 Docker 可用。
- 准备机和服务器的 CPU 架构可以不同。例如在 Apple 芯片的 Mac 上为 amd64 服务器出包。
- 能访问镜像仓库 `docker-registry.ingotcloud.top`，并已 `docker login`。交付任务从这里拉取基础镜像和中间件镜像。
- 做 PROD 时使用干净的 Git 检出，工作区有未提交改动会被拒绝。

## 1. 填写 env.gradle

TEST 和 PROD 的配置放在仓库之外的环境根目录，缺省是仓库的同级目录 `ingot-env`：

```text
ingot-workspace/
├── ingot/                 ← 本仓库
└── ingot-env/             ← 环境根目录（缺省位置）
    ├── test/env.gradle
    └── prod/env.gradle
```

第一次直接运行 `ingotSetupTest`。它会创建 `ingot-env/test/env.gradle` 模板并提示「待填写」，此时 Gradle 显示失败是正常的。

想把环境根目录放到别处，在仓库根新建 `local.gradle`（[模板](../../../local.gradle.example)），内容只有一行有效配置：

```groovy
ingotLocal { environmentRoot = '/srv/ingot-env' }
```

目录里的 `test`、`prod` 子目录名保持不变。临时切换可用 `-PingotEnvRoot=<目录>`。

下面是一份首次交付的完整示例：新建实例，服务器是 amd64，四个中间件随包交付。把 `CHANGE_ME` 换成实际值。

```groovy
ingotEnvironment {
    mode = 'NEW'
    nacos { serverAddr = 'nacos:8848'; username = 'CHANGE_ME'; password = 'CHANGE_ME' }
    mysql { host = 'mysql'; username = 'CHANGE_ME'; password = 'CHANGE_ME' }
    redis { host = 'redis'; password = 'CHANGE_ME' }
    minio { endpoint = 'http://minio:9000'; accessKey = 'CHANGE_ME'; secretKey = 'CHANGE_ME' }

    release {
        platform = 'linux/amd64'      // ARM 服务器填 linux/arm64
        delivery {
            middleware = ['mysql', 'redis', 'minio', 'nacos']
            customer = 'customer-a'
        }
    }
}
```

上半部分是服务运行时连接的地址和账号。随包中间件在服务器实例网络里的名字是 `mysql`、`redis`、`minio`、`nacos`，所以示例这样填。服务器已有自己的中间件时，填它们的实际地址，并从 `middleware` 里去掉。`release` 分组决定出什么包，全部字段见[配置参考](../../../services-env/README.md#release)。

首次交付在同一份 `env.gradle` 里按[审计模式](../../../services-env/README.md#可选审计服务)设置 `overrides.AUDIT_MODE`，省略 `release.delivery.services`。核对[全量包范围](../../../deploy/release/README.md#审计服务范围)和运行材料。启用文件专用入口时再按[文件中心手册](../../../deploy/services/FILE-CENTER.md)生成对应隔离拓扑。

## 2. 生成环境材料

运行 `ingotSetupTest`。看到「已完成」后，`ingot-env/test/` 下会有以下材料。

| 材料 | 用途 |
|---|---|
| `compose.env` | 服务器编排使用的变量 |
| `runtime/` | 当前模式各服务的运行变量 |
| `field-keys/` | IAM、Member 的私有文件。加密随包按服务自动选取，普通包初装另行投递 |
| `nacos/TEST_GROUP/` | 14 份要发布到 Nacos 的配置 |

同一目录的 `secrets.json` 和 `field-keys/` 都要纳入[成套备份](./SECRETS-RECOVERY.md)。丢失后无法重新生成同一套密钥。

只改 `release` 分组不需要重跑 Setup。改了上半部分的接入信息才需要。

## 3. 生成交付包

运行 `ingotDeliverTest`。它按 `release.delivery` 的内容依次完成：

1. 导出所选中间件：按 `platform` 从仓库拉取镜像并保存。同一版本、同一平台已经导出过就跳过。
2. 构建所选服务的 JAR 和镜像，导出为 TAR。
3. 构建部署工具镜像。
4. 组装并校验交付包。

结束时输出两行，这就是要交给运维的东西：

```text
制品 output/releases/test/<版本>/<构建编号>/amd64/offline/full/deliveries/customer-a/<批次>/ingot-….tar.gz
SHA-256 <64 位摘要>
```

**把 `.tar.gz` 和 SHA-256 分开交接。** 摘要通过另一个可信渠道给到运维，用来确认包没有被替换。

运行材料有两种交付方式，二选一：

| 方式 | 准备机 | 服务器 |
|---|---|---|
| 单独交接（缺省） | 把 `ingot-env/test/` 下的 `compose.env`、`runtime/`、`nacos/TEST_GROUP/` 通过受控渠道传给运维 | 放在同一个目录，安装时用 `--config-dir` 指向它 |
| 加密随包 | 在 `delivery` 里加 `includeEnvironment = true` 和 `recipientFile = '<对方公钥文件>'` | 安装时用 `--identity <私钥文件>` |

**推荐加密随包。** 全量交付自动带上 IAM、Member 的[字段密钥](./FIELD-CRYPTO.md)，只选 IAM 时仅带 `iam.json`。单机部署和[独立 Compose](../../../deploy/services/README.md#加密交付)验包解密后按实例保存，独立 Swarm 在 Manager 上创建 Docker Secret。容器仅能只读挂载自己的文件，Worker 无需手工接收密钥。首次使用普通包时，另行受控投递对应文件到 `compose.env` 指定的 `INGOT_FIELD_KEY_DIR`，默认 `/etc/ingot/field-keys`。

加密随包的细节见[受保护的客户配置](../../../deploy/release/README.md#受保护的客户配置)。

## 4. 在服务器上安装

服务器需要 Linux、Bash、Docker Engine 和 Compose v2，架构与 `platform` 一致。不需要源码、JDK 或外网。

下例使用普通包。**加密随包时**，把 `check` 和 `install` 两处的 `--config-dir "$CONFIG_DIR"` 换为 `--identity "$IDENTITY"` 或 `--passphrase-file "$PASSPHRASE_FILE"`。也可在 `deploy.env` 预置 `IDENTITY_FILE` 或 `PASSPHRASE_FILE` 后省略配置和解密参数。参见[单机示例](../../../deploy/release/TARGET.md#3-检查并安装)。

```bash
ARCHIVE=/srv/incoming/ingot-….tar.gz
TRUSTED_SHA256='独立交接的 SHA-256'
INSTALL_DIR=/srv/ingot/test
CONFIG_DIR=/srv/config/test          # 放 compose.env、runtime/、nacos/TEST_GROUP/

# 摘要一致才解包
[[ "$(sha256sum < "$ARCHIVE")" == "$TRUSTED_SHA256  -" ]] && tar -xzf "$ARCHIVE" -C /srv/incoming
cd /srv/incoming/ingot-…/

./deploy.sh prepare-tools
./deploy.sh check   --install-dir "$INSTALL_DIR" --config-dir "$CONFIG_DIR"
./deploy.sh install --install-dir "$INSTALL_DIR" --config-dir "$CONFIG_DIR" \
  --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256" --bootstrap
```

`--bootstrap` 只用于全新的空服务器：中间件、数据库、Nacos 配置和账本一次完成。使用前要准备好这些文件，模板都在包里：

| 文件 | 来源 | 说明 |
|---|---|---|
| `$INSTALL_DIR/config/middleware/<组件>.env` | 包内 `middleware/<组件>/env.example` | 每个随包中间件一份，权限 `0600`。账号口令要和 `env.gradle` 上半部分填的一致 |
| `$INSTALL_DIR/deploy.env` | 包内 `services/deploy.env.example` | 权限 `0600`。至少设置 `INITIAL_PLATFORM_PASSWORD_FILE`，指向平台管理员的初始口令文件 |

本次全新安装同时启动随包 MySQL 和 Nacos 时，可在 `deploy.env` 设置 `NACOS_ADMIN_USERNAME=nacos` 和 `NACOS_ADMIN_PASSWORD_FILE`，指向另行交接的 0600 文件。使用随包地址 `nacos:8848` 时，工具可完成首次管理员设置并创建缺失的业务 namespace。已有管理员密码不会被重置。也可先通过控制台完成设置并核对运行账号权限，再重跑原 `install` 命令。详见[初装与维护](../../../deploy/release/MAINTENANCE.md)。

服务器不是全新时去掉 `--bootstrap`。安装会停在待办上，用 `"$INSTALL_DIR/deploy.sh" status` 查看计划，逐项确认后重跑。

| 退出码 | 含义 | 下一步 |
|---|---|---|
| `0` | 完成 | `"$INSTALL_DIR/deploy.sh" status` 核对服务健康 |
| `3` | 等待外部核验 | 按 `status` 给出的计划处理，再重跑原命令 |
| `4` | 等待业务验收 | 完成列出的检查，用 `--acceptance` 重跑 |

完整说明见包内 `docs/target.md` 和 `docs/maintenance.md`，仓库里对应[目标机手册](../../../deploy/release/TARGET.md)和[完整交付手册](../../../deploy/release/MAINTENANCE.md)。

## 5. 以后的更新

首次交付带上全部内容，之后只交付改动的部分。每次只改 `env.gradle` 里 `release.delivery` 的两行，再运行 `ingotDeliverTest`。

| 场景 | `delivery` 写法 | 包里有什么 |
|---|---|---|
| 首次交付 | 不写 `services`；`middleware = ['mysql', 'redis', 'minio', 'nacos']` | [当前审计模式的全部服务](../../../deploy/release/README.md#审计服务范围)、四个中间件、初装 SQL |
| 只更新 IAM | `services = ['iam']`；去掉 `middleware` | 一个服务镜像 |
| 更新 IAM 和 Gateway | `services = ['iam', 'gateway']` | 两个服务镜像 |
| 只更新 MySQL | `services = []`；`middleware = ['mysql']` | 一个中间件，不构建任何服务 |
| 服务和中间件一起更新 | `services = ['iam']`；`middleware = ['mysql']` | 两者都有 |
| 带上前端 | 按[目标前端构建](../../../deploy/release/README.md#目标前端构建)准备一端或两端 dist、`proxyDir` 和 `frontendTrust` | 前端构建产物和代理模板 |

不想改文件时，可以在命令行临时覆盖：

```bash
./gradlew ingotDeliverTest -PingotServices=iam
./gradlew ingotDeliverTest -PingotServices=none -PingotMiddleware=mysql
```

服务器上用新包执行 `upgrade`。普通包可沿用已生效的配置与已接管的密钥。加密包在下面的 `check` 和 `upgrade` 两处都使用初装时的解密参数或 `deploy.env`。首次接管外置密钥时请保留原容器，先交付相同文件，待接管成功后再轮换。

```bash
./deploy.sh prepare-tools
./deploy.sh check   --install-dir "$INSTALL_DIR"
./deploy.sh upgrade --install-dir "$INSTALL_DIR" --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256"
```

没有包含在更新包里的服务和中间件保持原版本。只含中间件或前端的包要求服务器上已有验证过的安装。准备时关闭 `includeEnvironment`，选择 OFFLINE 或 ONLINE，升级时省略配置和解密参数。升级中间件版本时，改 [deploy/middleware/components.json](../../../deploy/middleware/components.json) 里的版本和镜像，提交后再出包；服务器上已有组件的版本替换会单独列成计划，审批后才执行。

## 推送到镜像仓库

不出离线包、只把镜像推到私有仓库时，用 `ingotPushTest`，或在某个服务模块下用 `dockerPushTest`。它读取同一个文件的 `release.registry` 和 `release.platform`，并要求声明 `immutableTags = true`。DEV 的推送用 `ingotPushDev`，配置在 `services-env/env.gradle` 的 `release` 分组。

## 常见问题

| 现象 | 处理 |
|---|---|
| 「待填写」并显示 `BUILD FAILED` | 首次运行创建了模板。按提示的路径填写 `env.gradle` 后重跑 |
| 找不到 `env.gradle` 或用了缺省值 | 交付任务开头会打印 `TEST 发布选项 <路径>`。路径不对时检查 `local.gradle` 和 `INGOT_ENV_ROOT` |
| `--env-dir`、`-PingotEnvDir`、`ingotRelease` 已停用 | 按[迁移表](../../../services-env/README.md#test-和-prod)改成环境根目录的写法 |
| 无法读取中间件的仓库清单 | 先 `docker login docker-registry.ingotcloud.top`，并确认该版本的镜像存在 |
| Docker Desktop 上本地 ID 和包内 `imageId` 不同 | 本地 ID 可能指向镜像清单，包内记录配置摘要。使用当前插件即可自动核对。旧版首次导出报“镜像配置摘要错误”时，按[镜像摘要说明](../../../deploy/release/README.md#docker-desktop-上的镜像摘要)检查并重试。 |
| `没有 linux/arm64 的镜像` | 仓库里的中间件镜像缺少这个架构，需要先把对应架构的镜像推到仓库 |
| PROD 提示需要干净的 Git 检出 | 使用已提交且工作区干净的检出，暂存的改动也会触发拒绝 |
| 推送提示需要标签不可变保护 | 在仓库开启标签不可变后，在 `release` 里填 `immutableTags = true` |
| IDEA 的 ingot 分组里找不到某个任务 | 分组只放常用入口。其余任务在 **Tasks → other**，清单见[任务说明](../../../ingot-plugin/README.md#任务一览) |
