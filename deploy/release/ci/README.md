# CI 发布与运维交接

独立 Compose 与 Swarm 可直接接收流水线生成的受保护客户包。选择归档交接后按[独立部署说明](../../services/README.md#加密交付)在目标机或 Manager 验包和部署，解密身份由目标端保管。原有 CI 远程部署作业仍使用单机 `deploy.sh`。

发布人先选 TEST 或 PROD、在线或离线、标准包或客户包，再决定由谁部署。GitLab 示例默认结束于归档。构建机用 JDK 21、项目 Wrapper、Docker CLI 和 Buildx。构建器须支持所选架构。流水线辅助脚本使用 Python 3.11+。目标机沿用 Linux、Bash、GNU 基础工具和 Docker Compose v2，SSH 路径另需 OpenSSH 服务。[制品和组件选项](../README.md) · [目标机手册](../TARGET.md)

带受保护配置的组装作业使用准备机上的 `ageTool`。按[构建与更新说明](../README.md#受保护的客户配置)核对该文件和标准包内解密工具的版本。

## 接入 GitLab

在项目的 CI 配置中显式引入模板。模板使用 build、test、deploy 三个阶段，项目自定义 stages 时保留这三个阶段的顺序。普通提交执行无凭据的检查。通过 Run pipeline 或受控 API 发起发布，PROD 还要求受保护分支或标签以及 Gradle 的干净检出检查。项目管理员限制可设置任意流水线变量的人员。向普通发布人开放时，在项目入口把下表字段映射为受限的 pipeline inputs，或由受控 API 逐项校验后发起。执行器路径、凭据及 GitLab 预定义变量由管理员管理。[模板](./gitlab.yml) · [GitLab 作业配置](https://docs.gitlab.com/ci/yaml/) · [受保护环境](https://docs.gitlab.com/ci/environments/protected_environments/)

```yaml
include:
  - local: /deploy/release/ci/gitlab.yml
```

| 发起参数 | 取值及效果 |
|---|---|
| INGOT_ENV | 必选 test 或 prod |
| INGOT_ACTION | 默认 package，生成离线标准包。publish 推送并生成在线标准包。deliver 加入客户材料 |
| INGOT_MODE | deliver 可选 OFFLINE、ONLINE、REUSE，默认 OFFLINE。其他动作留空 |
| INGOT_SERVICES | 按逗号分隔填写 auth、bff、file、gateway、iam、member、security，CENTRAL 还可选择 audit。默认按[审计模式](../README.md#审计服务范围)全量，REUSE 留空继承原范围。单填 file 生成 update-file，首次装机及切换模式使用全量包 |
| INGOT_ENABLE_SSH | 显式设为 true 才显示手动 SSH 作业 |
| INGOT_TARGET、INGOT_DEPLOY_ACTION、INGOT_TICKET | 目标清单标识、install / upgrade / status、目标机审批号。只查询状态时可省略审批号 |

| Runner 标签 | 受控输入和权限 |
|---|---|
| ingot-check | 读取检出并运行标准库测试，无发布凭据 |
| ingot-build | 构建依赖和基础镜像读取，写独立发布凭据目录 |
| ingot-publish | 另有指定镜像仓库的推送凭据、不可变标签或独占写入策略 |
| ingot-assemble | 读取选定的客户组装输入，REUSE 可只读已核验的标准包。直接 OFFLINE 组装也需构建能力 |
| ingot-publish-assemble | 仅直接 ONLINE 客户组装同时使用发布和客户输入权限 |
| ingot-archive | 只读发布凭据和本次 GitLab 中转制品，写长期存储 |
| ingot-deploy | 只读独立凭据、长期制品、目标清单和该目标的 SSH 文件。目标机自行持有解密和维护凭据 |

除 ingot-check 外，每个 Runner 同时登记表内角色与环境标签 ingot-test 或 ingot-prod。每个 Runner 只服务一个环境。将 PROD Runner 设为项目专用的 protected Runner，仅接收受保护分支或标签。按角色和环境只挂载所需目录，将部署密钥进一步限定到目标。Docker 构建 Runner 应与普通贡献者的检查作业隔离。GitLab 原生环境审批可作为额外的部署控制。PROD 的目标端审批仍绑定独立审批人和具体制品。

### Runner 配置

`INGOT_PROOF_DIR` 是独立的受控发布凭据目录，构建作业按环境和项目、流水线、作业组合标识独占登记。下游只读挂载。它与 GitLab 中转文件、长期制品存储分开交接。`INGOT_STORE_DIR` 是归档作业可写、部署作业只读的长期文件存储。示例要求同一文件系统内支持临时目录和原子改名。可在归档作业替换存储适配器对接对象存储，保留按逻辑标识拒绝覆盖、传后读取校验和精确版本登记。在线镜像的保留策略同时覆盖回退和灾备窗口。

`INGOT_PROFILE_DIR` 默认为 /etc/ingot-ci/profiles。按环境设置 package.json、publish.json 或 offline.json、online.json、reuse.json。最后三个文件供相应的 Deliver 模式使用。项目管理员安装配置文件并控制读取权限。下面的路径和标识需换成项目实际值。

```json
{
  "basePackage": "/materials/ingot-2.0.0-test-full-arm64-offline-build17.tar.gz",
  "basePackageSha256": "<独立渠道登记的标准包 SHA-256>",
  "customer": "alpha",
  "deliveryBatch": "alpha-001",
  "includeEnvironment": true,
  "envRoot": "/materials/alpha",
  "recipientFile": "/materials/alpha/recipient.agepub",
  "ageTool": "/opt/ingot/ingot-age"
}
```

`envRoot` 必须是环境根目录的绝对路径，示例读取 `/materials/alpha/test/env.gradle`。旧的 `envDir` 会在调用 Wrapper 前被拒绝。受保护组装须在 Runner 配置里显式启用 `includeEnvironment`。构建作业解析指定的 `ageTool` 或 PATH 中的 `ingot-age`，把实际绝对路径交给 Wrapper，在构建前后核对 SHA-256，摘要记在 `output/ci-build.json` 的 `ageToolSha256`。首次使用该环境的 Runner 进行受保护发布前，完成[实机核验清单](#实机核验清单)。仅含组件的包由准备机生成，CI 不接受空服务交付。

选择 IAM 或 Member 时，受保护组装自动包含准备机该环境 `field-keys/` 下的对应文件。Runner 须能按原权限读取完整的 Setup 结果，禁止把字段密钥放入 CI 变量、日志或明文制品。目标机 `deploy.env` 使用原有的 `IDENTITY_FILE` 或 `PASSPHRASE_FILE`，无需为每个服务维护额外的复制任务。

Package、Publish 可配置 platform、registry、immutableTags。客户组装可追加 middleware、middlewareDir 和 frontend。口令模式使用 encryptionMode=PASSPHRASE 及 passphraseFile。环境文件、私钥和口令只通过对应准备机或目标机受限文件提供。跨准备机搬移配置时，将 env.gradle 的 importDir 等受控来源映射到该机可读的挂载点。迁移来源时按环境手册核对来源确认值，对准备副本运行 Setup，再用组装账户运行只读 Check。把需要长期留存的输入放在受控目录，临时凭据随作业回收。示例只上传发布目录中的指定文件。

### 实机核验清单

接入 GitLab 后，按发布环境和工具镜像分别执行并留证。本机隔离演练可用于验证脚本，实际 Runner 的身份、权限和工具来源须在组装账户下核实。

- [ ] **确认执行环境。** 记录 GitLab 项目、受控分支或标签、提交、Runner 身份、账户和架构。检查配置挂载及权限，确认 `envRoot` 指向 `test`、`prod` 的父目录，发布凭据目录与中转制品、长期存储相互隔离。
- [ ] **核对加密工具。** 在实际组装账户下定位 `ageTool` 或 PATH 中的 `ingot-age`。对该文件执行 `go version -m` 并独立计算 SHA-256。按平台与编译器对照受控构建清单和 [go.mod](../tool/age/go.mod)，确认摘要与同一作业 `output/ci-build.json` 的 `ageToolSha256` 一致。
- [ ] **验证组装和归档。** 使用专用测试凭据在实际 Runner 运行受保护组装和归档，复读归档并核对大小与摘要。REUSE 还须核对原标准包版本、架构和工具来源。在目标平台核实包内工具身份，离线解密并校验逐文件摘要。演练不向客户发包。
- [ ] **留证并清理。** 登记流水线及作业号、环境、提交、架构、工具链与模块版本、工具及制品摘要和结果。清理本次作业的测试数据、临时镜像、容器和凭据，由发布负责人确认。记录中不得包含凭据、私有配置、解密明文或业务数据。

任一项未通过或证据不完整时，暂停该环境的受保护发布。全部通过后仍须遵守既有发布审批流程。

### 前端交接

相邻前端项目的 build-admin-platform、build-admin 分别产出 apps/admin-platform/dist 与 apps/admin/dist，当前作业制品保留 1 小时。发布人选择确切项目、作业 ID、提交和版本，在过期前转存所选 dist 和对应提交的同源代理目录，也可交接已核验目录。由前端发布方在来源侧运行下列命令，把结果通过独立渠道写入组装配置。三个目录各算一次。普通文件按相对路径排序，身份包含路径及原始字节。

```sh
python3 deploy/release/ci/build.py tree-sha256 /materials/frontend/job-317/dist
```

前端发布方先按[目标前端构建](../README.md#目标前端构建)生成对应环境的公开信任输入。组装账户从独立渠道取得策略 JSON，在客户配置顶层填写 `"frontendTrust": "/materials/alpha/frontend-trust.json"`。通用构建产物不能直接用于目标交付。

容器交付从前端流水线转存完整 pack 或 push 目录，在受控组装配置顶层设置 `webBundle`（绝对目录）、`webSha256`（独立核准的 web.json 摘要）和 `frontendTrust`。不要同时提供 frontend。OFFLINE 配 pack，ONLINE 配 push。部署作业按随包 `frontend/README.md` 使用前端提供的 `frontend/deploy.sh` 另行管理入口，目标私钥只保留在现场。

沿用独立 dist 时，在客户配置的 frontend 对象中以 platform、tenant 指定一端或两端，再指定 proxy。每项均含 directory、version、source、sha256。source 可使用项目、提交和作业组合标识，如 admin-job317-a54ef83。组装作业先复制到私有快照，核对独立摘要后传给 Gradle。release.json 同时记录所选来源和摘要。已选作业过期或目录缺失时，恢复确切版本或取得新版本并重新登记。

## 交付与补传

| 路径 | 发布及交接 |
|---|---|
| S01 本机在线 | 运行 `./gradlew ingotPublishTest`，需要定向更新时追加 `-PingotServices=gateway`。将本次 result.json 对应的归档及独立摘要交给可拉取镜像的目标机 |
| S02 CI 在线 | 手动选择 test、publish 及服务范围。归档后可选启用 SSH 升级。目标机按镜像摘要拉取，运维复核其他服务及网关调用 |
| S03 本机离线 | 运行 `./gradlew ingotDeliverTest -PingotDeliveryMode=OFFLINE` 并提供所选组件、前端及保护配置。内网携带最终包和独立交接的摘要、凭据，以可信 receive.sh 接收 |
| S04 CI 离线 | 用 package 生成并归档标准包，另一准备机用确切路径和独立摘要执行 Deliver REUSE。为不同客户选用相应材料和交付批次，保留相同原始构建编号和应用摘要 |

构建成功时在 `output/ci-transfer/` 只留下选中归档、可搬移的 result.json 和脱敏 release.json。直接 Deliver 默认交接客户包。本机 Wrapper 的原始输出仍遵循发布目录契约。中转 result.json 的 archive 使用本目录文件名，消除构建机路径依赖。一次源码重建分配新的 ci-项目-流水线-作业编号，补传使用原构建的结果。

归档作业检查本次流水线的独立凭据，写入按环境、版本、构建、平台、方式、范围及客户批次唯一的位置，复读大小与摘要后输出 ci-archived.json。GitLab 中转示例保留 7 天。将项目、实例及反向代理的单次制品大小上限设置到可容纳最大交付包，长期存储保留期由项目按恢复窗口设置。私有标准包的可信摘要和客户解密凭据另行交接。[GitLab 作业制品](https://docs.gitlab.com/ci/jobs/job_artifacts/)

| 现场状态 | 处理及重试 |
|---|---|
| 构建或部分推送失败 | 检查始终保留的 ci-build.json。images 中 started 表示推送已开始、远端结果待核，verified 表示已回读对应摘要。记录还包含任务、范围、准备作业提交和失败阶段。按仓库策略协调重建编号 |
| GitLab 中转或长期上传失败 | 保留原包和独立凭据。中转仍可读取时只重试 archive。若 Runner 仍留有原件，可按原流水线编号运行下列归档命令。已过期且找不到原件时重新构建并登记新编号 |
| 同名制品、摘要或大小冲突 | 保留现场，复核发布记录、存储和取件版本。相同的完整记录重复归档会核验原件 |
| SSH 中断 | 从部署 Runner 运行 status 核对已验记录、已验制品摘要、各服务运行与健康状态及当前待办。若目标已完成，核对目标机历史并登记原记录。若计划未结，按当前计划重新授权并重试，作业会先检查是否需要补传 |
| pending-external（3）、pending-acceptance（4） | 目标部署命令分别返回 3 和 4。GitLab 将两者记为失败作业，Shell executor 的日志可能统一显示 exit status 1。读取 ci-deployment.json 的 status 和 deploymentExitCode 区分待办，归档状态独立保留。按目标机记录完成维护或业务验收，重试原制品和原计划 |
| 健康失败或恢复 | 保留未结记录，检查实际容器、配置、备份和上一已验版本。回退、清理、SQL、Nacos、账本由运维独立授权。[目标机操作](../TARGET.md) · [首次安装与维护](../MAINTENANCE.md) |

```sh
python3 deploy/release/ci/handoff.py output/ci-transfer "$INGOT_PROOF_DIR" "$INGOT_STORE_DIR" test "ci-$CI_PROJECT_ID-$CI_PIPELINE_ID"
```

## 可选 SSH 部署

1. 部署 Runner 挂载 `INGOT_TARGET_DIR/<环境>/<目标>/`（默认根 /etc/ingot-ci/targets）。target.json 含 host、port（整数）、user。identity 是专用私钥，known_hosts 按实际主机和端口预置经独立核对的公钥。同一个安装实例使用一个稳定的目标标识。仅授权已登记的目标。脚本禁用代理转发、交互认证和自动接受主机密钥。
2. 目标机由管理员从可信来源独立安装本目录 target.sh 和上级 receive.sh 到同一目录，只给部署账户读取和执行权限。每个目标使用受限 SSH key，配置目录、审批和 SSH 授权由独立管理员维护。发行账户仅能触发固定的状态、接收和部署操作。示例授权行如下，须替换公钥。

   ```text
   restrict,command="/opt/ingot-ci/target.sh /etc/ingot-ci/platform-test" ssh-ed25519 <专用部署公钥>
   ```

3. 目标配置目录的 target.tsv 只有一行，五列依次为目标标识、test/prod、实例名、绝对安装根、绝对暂存根，使用 Tab 分隔。安装根可取 /srv/ingot/test 或自定义路径（支持空格）。暂存根由部署账户持有，权限 0700。安装根 deploy.env 的 INSTANCE_NAME 与清单一致，缺省实例名为 ingot-环境。按目标机手册准备配置或解密凭据。
4. 审批人在目标配置目录放置 `approvals/<发起用户>/<审批号>.tsv`。一行十二列依次为环境、实例名、安装根、install/upgrade、scope、整包 SHA-256、当前已验记录或 none、当前未结 plan 或 new、发起用户、审批人、过期 Unix 秒、变更单号。标识使用英数及受支持的点、横线、下划线。第一笔新计划使用 new。已有未结记录时查询 status 取得原计划，在新审批中明确绑定。PROD 需独立审批人。部署账户只读审批目录。以下示例在审批方运行，目标、到期时间和摘要由实际变更单提供。

   ```sh
   printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
     test ingot-test /srv/ingot/test install full "$TRUSTED_SHA256" none new \
     alice reviewer "$EXPIRES_UNIX" CHG-317 > /etc/ingot-ci/platform-test/approvals/alice/CHG-317.tsv
   ```

5. 在审批的作业中启用 SSH，核对 ci-archived.json、独立凭据和长期存储原件。目标机先核对审批和传输摘要，再用可信 receive.sh 解包，对照环境和范围。新包的 `--ci-approval` 在部署锁内校验当前基线、计划、实例和审批有效期。普通本地部署继续用原入口。早期制品可按原手册人工部署，启用受控 SSH 安装或升级须选包含本次审批接口的包。
6. 首次安装或升级出现待办时，先按实际计划处理。运维可把已独立签发的外部核验或业务回执分别放在同一审批旁的 `<审批号>.evidence.json`、`<审批号>.acceptance.json`，权限限制给相关人员。重试仍由部署器按目标、计划、有效期和运行指纹复验。流水线不得代填真实业务检查。SSH 作业不开放任意远端命令。

手工发布人将归档的逻辑位置、来源构建、SHA-256、环境、客户批次、部署记录和未结项交给运维。前端静态目录、代理模板、证书和两端业务账号由相应负责人接收。在双端登录、授权、注销达到验收条件后提交回执，由目标机切换 current。
