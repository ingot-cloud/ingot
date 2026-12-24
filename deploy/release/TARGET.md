# Linux 单机目标实例

首次安装按[审计模式](README.md#审计服务范围)核对七服务五库或八服务六库。两种范围均使用原有 14 个 Data ID。普通安装保持文件入口关闭。启用 FC1 前按全量包中的 `services/FILE-CENTER.md` 核对独立拓扑与双站代理。单独更新 File 不包含初装 SQL，不能用来引入缺失的库或服务。

含 `components.proxy.web` 的交付请在后端就绪后按站点手册 `frontend/README.md` 在 `frontend/` 目录核对入口与清单摘要后执行 `bash deploy.sh install` 首装 HTTPS 入口，后续更新使用 `apply`。运维镜像随包交付或按摘要拉取，前端无需宿主机 Python，再执行前端验收。变更入口和回退时要协调 Nacos、证书与双端版本。

适用于 Linux amd64 / arm64 单机。准备 Bash、GNU 基础文件工具、tar/gzip、Docker Engine 和 Compose v2。Docker Engine 架构必须与主机、服务镜像和包内工具匹配。由同一维护账号操作，安装根目录权限为 `0700`，凭据和回执为 `0600`。首次安装使用全量包。按包内 README 确认已随包提供的组件和由目标方负责的组件。

收到加密交付包时，对照包内 README 和清单 `environmentMaterial.fieldKeys` 核对 IAM、Member 范围。只需另行取得 age 解密凭据，**无需复制数据库字段密钥**。首次使用普通包时请按下文准备外置文件。

集中审计复用 `in-common.yml`。准备与包内 `auditMode` 一致的 `runtime/common.env`，按服务分发受控凭据。首次建库须先准备[维护账号](MAINTENANCE.md#审计库)。中心在实例网络监听 5600，健康检查使用容器回环 6600，均无需发布宿主机端口。

升级到 CENTRAL 时，部署工具先等中心健康再替换来源服务。退出时，等其余服务健康后只移除已核验的本实例审计容器。跨模式回退须整套执行，保留配置版本和数据库。验收时核对 BFF 返回的模式，在 IAM 和 File 各触发一次授权操作，确认 CENTRAL 下可查询且待发表排空，LOCAL 下可按来源查询，OFF 下停止采集。

## 1. 接收并验证归档

从发布方接收原始 `.tar.gz`，再通过独立可信渠道取得整包 SHA-256 和目标环境。以下按 TEST 举例。把变量替换为实际值，`/srv/incoming` 应是维护账号可写的接收目录。

```bash
ARCHIVE=/srv/incoming/ingot-test-release.tar.gz
TRUSTED_SHA256='替换为独立交接的完整 SHA-256'
INSTALL_DIR=/srv/ingot/test
CONFIG_DIR=/srv/config/customer
```

已从可信渠道取得 `receive.sh` 时，用它校验并解包，得到本次解包目录。

```bash
RELEASE_DIR=$(/opt/trusted/receive.sh "$ARCHIVE" "$TRUSTED_SHA256" /srv/incoming)
```

如果现场只有归档和独立摘要，可用以下 Linux 命令。它在摘要匹配后才解包。任一步失败先处理错误，再继续。

```bash
unset RELEASE_DIR
if [[ "$(sha256sum < "$ARCHIVE")" == "$TRUSTED_SHA256  -" ]] &&
  STAGING_DIR=$(mktemp -d /srv/incoming/ingot-release.XXXXXX) &&
  tar -xzf "$ARCHIVE" --no-same-owner --no-same-permissions -C "$STAGING_DIR"; then
    RELEASE_DIR=$(find "$STAGING_DIR" -mindepth 1 -maxdepth 1 -type d -name 'ingot-*' -print)
    printf '已解包：%s\n' "$RELEASE_DIR"
else
    printf '整包校验或解包失败，停止使用该归档。\n' >&2
fi
```

### 已有基础设施时使用独立部署

受保护的客户包也可由独立 Compose 或 Linux Swarm 直接部署服务。在部署机或 Manager 先执行 `"$RELEASE_DIR/deploy.sh" prepare-tools`，然后按已解包目录中的 `services/README.md`「加密交付」执行 `check` 和 `deploy`。两个入口分别使用 `services/standalone-deploy.sh` 和 `services/swarm-deploy.sh`。选择此路径时，后续操作沿用对应入口和同一私有状态目录，跳过下方单机安装步骤。Worker 无需取得交付包、age 身份或字段密钥文件。数据库、Nacos 和其他组件须另行就绪。

## 2. 准备本实例配置

| 包内 README 标记 | 目标机需要准备 |
|---|---|
| `external` | 另行交付与目标实例匹配的 `compose.env`、`runtime/` 和 `nacos/<GROUP>/`。用 `--config-dir` 指向三类材料同处的目录，或放在安装根的 `config/input`。 |
| `PUBLIC_KEY` | 单独取得 age 私钥文件，以 `--identity /受控/私钥` 指定。 |
| `PASSPHRASE` | 单独取得口令文件，以 `--passphrase-file /受控/口令文件` 指定，也可按交互提示隐藏输入。 |

### 字段密钥的安装与核验

- 加密包的 `check` 校验密文、实例、服务范围、作用域及密钥环。检查结束后不保留解密的密钥。`install` 和 `upgrade` 将文件放入 `<安装根>/config/revisions/<版本>/field-keys/<服务>.json`，目录权限 0700，文件 0600。主机上存放的是可供服务读取的明文密钥文件，请保护安装根和备份。无需创建 `/etc/ingot/field-keys`。
- 普通包首次安装时，通过受控渠道将 `iam.json` 和 `member.json` 放到该实例 `compose.env` 中的 `INGOT_FIELD_KEY_DIR`，默认 `/etc/ingot/field-keys`。分实例隔离并确认容器可读。首次改用加密包时保留原容器和挂载文件，先交付相同的原件。工具核对实际只读挂载的文件摘要，不一致时停止。切换成功后再单独安排轮换。
- 容器内统一使用 `/run/ingot/field-keys.json`。IAM 和 Member 各只挂本服务文件，其他服务不挂载。用下列命令核对单个容器的挂载类型、目的路径和写权限，预期为 `bind /run/ingot/field-keys.json false`。不要打印整个 inspect、运行环境或文件内容。

```bash
docker inspect --format '{{range .Mounts}}{{if eq .Destination "/run/ingot/field-keys.json"}}{{.Type}} {{.Destination}} {{.RW}}{{end}}{{end}}' "$CONTAINER_ID"
```

如需指定实例名、维护账号、首次平台账号口令文件或探针时限，从包内 `services/deploy.env.example` 复制一份到安装根，命名为 `deploy.env`，权限设为 `0600`，再填写实际值。不同实例使用不同安装根、`INSTANCE_NAME`、网关端口和隔离的数据空间。安装根默认是 `/srv/ingot/<环境>`，单次 `--install-dir` 优先于 `INGOT_INSTALL_DIR`。在线包首次准备工具前，先在目标主机上登录目标镜像仓库。

## 3. 检查并安装

普通包按下面的示例执行。受保护包在 Check 和 Install 两处使用上一步的解密参数，省略 `--config-dir`。

```bash
cd "${RELEASE_DIR:?请先验包和解包}" &&
./deploy.sh prepare-tools &&
./deploy.sh check --install-dir "$INSTALL_DIR" --config-dir "$CONFIG_DIR" &&
./deploy.sh install --install-dir "$INSTALL_DIR" --config-dir "$CONFIG_DIR" \
  --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256"
```

公钥加密包的首次安装示例中，`IDENTITY` 指向受控的 age 私钥文件。若在安装根 `deploy.env` 中已设 `IDENTITY_FILE`，可省略 `--identity`。口令模式使用 `PASSPHRASE_FILE` 或 `--passphrase-file`。从新包升级时将 `install` 换成 `upgrade`。

```bash
cd "${RELEASE_DIR:?请先验包和解包}" &&
./deploy.sh prepare-tools &&
./deploy.sh check --install-dir "$INSTALL_DIR" --identity "$IDENTITY" &&
./deploy.sh install --install-dir "$INSTALL_DIR" --identity "$IDENTITY" \
  --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256"
```

接收大包前，检查接收目录和临时目录的可用空间。若 `/tmp` 是内存文件系统，建议将 `TMPDIR` 指向独立的磁盘私有目录（权限 0700）。安装、升级在核对归档后释放临时副本，保留交接原件。接收入口保留私有目录，仅为 MySQL 容器单独挂载的公开初始化脚本和 Nacos 表结构恢复可读权限。

冷机先运行 `prepare-tools`。离线包从已校验 TAR 载入工具，在线包按固定仓库摘要拉取。独立 Check 在临时区执行。Install 和 Upgrade 会检查原包、按需载入镜像，并在实例目录建立可续办记录。升级使用解包后的新包运行 `upgrade`、指定原安装根和新归档。普通升级默认复用已生效材料，`--config-dir` 可明确改选。只含中间件或前端的包（范围 `components`）同样用 `upgrade` 安装，它沿用现有服务和实例配置，不接受配置参数，并要求原安装已经验证通过。全新空实例可在 `install` 后加 `--bootstrap`；现场不是全新时仍走分步审批。条件、账本和平台口令见 [完整交付手册](./MAINTENANCE.md)。

| 安装结果 | 后续操作 |
|---|---|
| `pending-external`，退出码 `3` | 运行 `"$INSTALL_DIR/deploy.sh" status` 查看计划。若有组件、DB 或 Nacos 待办，按实际计划执行后重跑安装。若返回 `external.example.json`，提交 `--evidence` 继续。 |
| `pending-acceptance`，退出码 `4` | 按 `acceptance.example.json` 完成列出的检查，再提交 `--acceptance` 继续。 |
| 退出码 `0` | 本次部署完成。运行 `"$INSTALL_DIR/deploy.sh" status` 核对当前记录和服务健康。 |

### 常用参数

| 参数 | 用途 |
|---|---|
| `--archive`、`--sha256` | 安装或升级用的原归档和独立可信摘要。请保留原包直到交接完成。 |
| `--bootstrap` | 只和 `install` 一起使用。中间件、数据库和 Nacos 都是全新现场时一次完成，并在启动服务前处理空账本。 |
| `--install-dir`、`--config-dir` | 目标实例的安装绝对路径，以及普通包的外置配置目录。也可在 `deploy.env` 中设置 `CONFIG_INPUT_DIR`。 |
| `--identity` 或 `--passphrase-file` | 受保护包的独立凭据文件。也可在私有 `deploy.env` 填 `IDENTITY_FILE` 或 `PASSPHRASE_FILE`。 |
| `--evidence`、`--acceptance` | 分别传入当前计划的外部核验和业务验收回执。 |
| `--service`、`--to`、`--plan`、`--approval` | 安装后的日常操作、回退及清理使用。见[日常操作和恢复](#日常操作和恢复)。 |

## 既有基础设施交接

安装计划逐项核对中间件、所选数据库及 Nacos，出现差异时按[完整交付手册](./MAINTENANCE.md)的实际计划号执行。外部设施就绪后，如输出 `pending-external`、`plan` 和 `record`，可在 `releases/<record>/external.example.json` 找到核验模板。环境负责人核对各库实际迁移位点、Nacos 对应 Group / Data ID 的逐项回读摘要、实例与账本状态、备份位置及目标兼容性。填写受控回执中的数据库位点、账本 PREPARE / REQUIRED、compatible、backup、operator、reference 及 expiresUnix（核验失效的 Unix 秒数）。回退 REQUIRED 实例前另行协调 stop-switch 并记录 switchStopped。回执中的目标、快照和计划必须与现场一致。保留签发及复查依据，使用 `--evidence /受控文件` 重跑原命令。外部状态有变化应暂停。

工具在专属实例网络验证连接，宿主机按范围创建或替换服务。健康满足配置的连续次数后返回 pending-acceptance。在 releases/<record>/acceptance.example.json 中核对记录、运行指纹和完整检查列表。执行列出的调用和双端登录、鉴权、注销等业务检查后，负责人填写 operator、reference，再以 --acceptance /受控文件 续办。只有验收通过才切换 current。可同时携带两份已经签发且仍匹配的回执。退出码 0 表示完成，3 表示待外部核验，4 表示待业务验收，其他非零表示失败。所有凭据只用文件传入。

## 日常操作和恢复

从安装根执行 deploy.sh status、logs、start、stop、restart，可用 --service 选择已安装单服务。status 同时显示最近验证通过的整套版本、实际容器、上次操作及待办。原包和解密凭据移走后仍可使用已保存的编排、工具、离线镜像及私有配置。每次替换前保存基线，失败或超时后保持现场。同包、同安装根重跑会在实例锁内核对并继续。

```bash
./deploy.sh rollback
./deploy.sh rollback --service gateway
./deploy.sh rollback --service gateway --to deploy-…
./deploy.sh rollback --plan plan-…
./deploy.sh cleanup
./deploy.sh cleanup --plan clean-…
```

回退和清理都先预览，再显式执行。交互执行须键入完整计划号。自动化可用 --approval 传 0600 的受控 JSON 文件，包括 plan、action（rollback 或 cleanup）、owner（预览输出的实例标识）、operator、reference、expiresUnix。现场、范围或恢复目标改变时重新预览。单服务回退沿历史寻找该服务上一次不同的镜像、编排或配置，保留现场其他服务。历史材料不完整、共享配置冲突或缺少兼容性证明时停止。回退同样需要外部核验、健康与人工验收。

已接管后，普通升级沿用当前密钥。加密升级可加入数据密钥版本，禁止改变原作用域、索引或替换、删除历史数据密钥。回退应用仍使用最新密钥环，包括失败升级中已开始替换的服务。回退前确认旧应用支持全部已写套件与当前策略。目标缺少挂载、密钥损坏或作用域不同均需先恢复匹配材料。应用回退不能撤销换钥或吊销。恢复时按服务核对部署记录中的 `config` 与 `fieldRevision`，两者可能不同。禁止手工覆盖版本目录。

默认保留当前及以前 3 个已验证版本。可在 state/keep/ 下以记录 ID 建立保留标记。清理预览列出可删除的版本和解除全部引用的制品，执行时复算计划。数据、备份、审计及含历史密钥的私有配置版本独立保留。前端 dist 和代理模板随对应 artifacts/<应用包摘要>/frontend 保留，切换证书、上游及代理由目标机运维负责。
