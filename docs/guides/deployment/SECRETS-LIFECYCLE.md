# 受管站点的凭据轮换、吊销和恢复

本手册供环境负责人、安全复核人、签发方和站点运维使用。先完成[资产盘点](./SECRETS-INVENTORY.md)和[恢复演练](./SECRETS-RECOVERY.md)。下文在仓库根目录执行，示例使用 test。个人 DEV 使用独立的 dev 目录和身份。共享 DEV、TEST、PROD 各自固定站点公钥、授权人、实例和消费者清单，禁止共享准备目录。

## 准备签发材料

使用 JDK、Python 3、cryptography 和 PyYAML。在受控机器上分别准备只允许相应账号访问的目录。POSIX 目录用 0700，文件用 0600，Windows 使用等价的账户 ACL。不要把私钥、审批请求、原始日志或环境文件添加到 Git 或应用镜像。

| 位置 | 用途及访问方 |
|---|---|
| `INGOT_SECRETS_HOME` | 签发端读取 `site.json` 及 32 字节 Ed25519 `policy.key`，写入内容寻址的 `state-*.json` 和 `policy.json`。历史状态是审计依据 |
| `INGOT_SECRETS_CHECKPOINT` | 与签发端备份和部署包分离的最新 `latest.json` 及串行写锁。由唯一受控签发进程提交。独立备份并限制回滚权限 |
| `INGOT_SIGNING_KEY` | 单个签名人的私钥路径。操作人、复核人、各节点分别持有自己的密钥。清单 P-256 根另存 |
| `INGOT_SECRETS_REQUEST` | 当前操作的 JSON 请求文件。参数只传动作与环境。请求中禁止填写凭据和可用于猜测凭据的摘要 |

在每名持有人的机器上设置私钥路径后运行 `python3 -B services-env/lifecycle_sign.py generate`。新密钥只创建一次，标准输出是 Base64 DER 公钥。策略签发密钥亦按此生成，路径指定为签发目录的 `policy.key`。复核公钥后写入站点清单。镜像摘要从审核过的实际制品取得。`services-env/test_lifecycle.py` 的 `site_fixture` 展示完整的合成结构，仅供隔离测试。

- `scope` 为 `环境:实例`，`instance` 填原实例标识。`anchor` 填策略公钥，`keys` 从身份名映射到独立公钥。`operators` 与 `reviewers` 分列操作和复核身份。`batchMax` 为经过负载测试的每批上限，账本硬上限 1000。未核实的外部 JWKS 消费者保持 `unknown`。
- `rules` 的每个用途填写 `active`、`suite`、`nodes`。列出包括备用实例、读写端及后台进程在内的必要消费者。JWT 用 `jwt / RS256`，起始版本填真实 kid。账本用 `ledger / AES256GCM-1`，索引用 `index / HMAC-SHA256`。传输用 `h2 / RSA_AES256GCM` 或 `SM2_SM4GCM`，另填 `generation`。外部凭据用 `external-名称 / issuer`，列出签发方与业务方。HMAC 首次迁移用 `hmac-调用方 / HS256-v1`，版本固定为 `v1`。对应方向见下表。
- `deploy` 从节点 ID 映射到 `name` 和 `images`。`name` 是 Compose 服务名，`images` 从完整 `仓库@sha256:摘要` 映射到实测能力数组。至少包含 `policy-v1` 和该节点需要的每项 `用途/套件`，如 `jwt/RS256`。回退镜像也要逐一验证。
- 站点输入的摘要绑定已提交状态。不要覆盖已登记的站点文件或重建旧环境的检查点。变更信任根或拓扑时，先隔离，复核原台账再交接。私有站点目录、独立检查点与必要数据副本均须进入灾备演练。

仅首次建站运行 `services-env/setup.sh bootstrap --env test`。之后用 `status` 查询。Windows 用 `setup.bat`，Gradle 可用同一动作的 `ingotSecretsStatusTest` 等任务。签发端至少每 20 秒执行一次 `publish` 并同步到节点。以首次成功读取为起点持续监控，进程每秒重读，签名自签发起 60 秒失效。只拷贝旧文件不能延长租约。签发端停机后停止受影响业务，恢复时先查独立检查点和时钟。提交中断后重新执行 `publish` 可从最新已提交状态生成投递件。

## 向导与站点调度

完成上述一次性建站后，操作人、节点和签发机在各自受控环境运行。站点已有调度可接入下列单次命令，不需要常驻进程。使用 Python 3.9+、cryptography 和 PyYAML。各角色只配置所需变量。

### 先配置一次投递

1. 签发机设置 `INGOT_SECRETS_HOME` 和 `INGOT_SECRETS_CHECKPOINT`，使用真实绝对目录。预建独立交换目录和每个部署节点的公开策略目录，彼此不得嵌套。交换目录只传签名工单和回执，可由站点的受控同步通道传递。保持工作文件名和内容不变，确保各账号可读自己的文件。不要把交换目录、签发目录或签名私钥挂载进业务容器。
2. 在签发机运行 `./services-env/setup.sh secrets --env test`，选择 `8 → 2`。按提示填写目录，按节点选择实际部署的镜像摘要，输入 `configure test`。也可直接运行 `python3 -B services-env/secrets_ops.py configure --env test`。工具把站点摘要、目录和镜像写到签发目录的 `automation.json`。镜像更新后重做此步。若同时有本机准备材料，向导会比对实例标识。
3. 先运行一次下面的 `sync`。核对节点目录内的 `latest.json`、`policy.json`、更新时间和访问权限。检查签发目录中的 `overlay-节点名.json` 后按原流程部署。仅交付本次成功生成且通过准入的覆盖文件。调度每 20 秒调用一次 `sync`，监控退出码和从签发至节点生效的耗时。单节点失败时仍尝试其他节点，失败返回非零。检查超时立即排查或隔离，60 秒租约保持不变。

```bash
python3 -B services-env/secrets_ops.py sync --env test
```

### 轮换、吊销和续办

- 操作人在受控签发环境临时指定自己的 `INGOT_SIGNING_KEY`，进入向导，选 `5` 轮换或 `6` 吊销。选用途、填工单号、核对真实旧版本、新版本、节点和窗口。工具从签名检查点读取修订、生成操作号和待签内容。确认 `rotate test` 或 `revoke test` 后登记并执行。不要在输入框填写秘密。应用材料按下文逐用途预装或禁用。
- 节点签名环境配置自己的 `INGOT_SIGNING_KEY`、`INGOT_SECRETS_NODE`、`INGOT_SECRETS_EXCHANGE` 和独立固定的 `INGOT_TRUST_SCOPE`、`INGOT_TRUST_ANCHOR`。从向导选 `7` 或调用 `python3 -B services-env/secrets_ops.py ack --env test`。先按工单核实每项检查，填证据编号并输入 `ack test`。工单按策略短租约刷新，回执须在签名后 60 秒内送达。超时请重验后重签。节点不需要策略私钥。
- `sync` 校验计划摘要、阶段、签名、时间和当前修订。准备回执齐全才切换，业务确认齐全才完成。吊销直接更新策略，仍跟踪拒绝或独立隔离证明。文件写入、镜像准入和业务验证分开记录。签发机选 `7` 查看缺失节点、输入操作号续办。调度不会自动启动仅登记的计划。没有配置投递时按下文使用原命令。签名工单仅用于轮换与吊销，恢复、重置、销毁和隔离证明保留独立复核流程。
- 站点策略摘要可用 `python3 -B services-env/secrets_ops.py summary --env test` 只读查看。中止自动化前先恢复人工续签与投递，保留最新独立检查点。操作记录和已收回执按站点审计要求归档。

### 平台 JWT 工单

1. 先升级 IAM 以及已使用的独立签发端，既有 IAM 库按[增量迁移说明](../../../databases/iam/migrations/README.md)执行 `040_jwt_key_management.sql`。本次无需变更 Auth 表结构。混合版本期间将 `ingot.security.jwk.prepare-before` 设为 `0s`，所有 Auth 升级后再按[运行配置](../../modules/authorization-server/JWK-CONFIGURATION.md)开启预生成及可选集群通知。网关与页面就绪后再给指定管理员授权。要求独立签批的站点在升级前统一设置 `ingot.security.jwk.require-approval=true`，未接入受管策略时只读。已受管站点强制走签批。
2. 平台操作者必须具有 `platform-security:jwt-key:read` 以及相应的 `rotate` 或 `revoke` 权限。超时或断线按原操作号查询，避免另起工单。
   - **直接执行**为普通部署默认方式。管理员核对密钥 ID、填写原因并输入对应确认文字后立即执行，无需后续签批。仅一把密钥时普通轮换自动生成新密钥，旧密钥保留验签。紧急吊销禁用当前和备用密钥，再生成新密钥。若显示 `REPLACING`，原密钥已吊销，核对账本与密钥生成服务，后续签发可完成补钥并更新原工单。历史版本单独吊销不会换掉当前密钥。按第 5 步核验结果。
   - **独立签批**需记录申请返回的 `requestId`、动作、`kid` 和轮换的 `targetKid`。申请 24 小时内有效，登记时不改变密钥。继续按第 3、4 步处理。
3. 独立签发人先核对环境、账本实例、实际版本及变更原因。通过上述向导选择 `5` 普通轮换或 `6` 紧急吊销，用途选 `jwt`。旧版本填 `kid`，工单号填平台 `requestId`，轮换的新版本必须填平台 `targetKid`，不能接受向导另行生成的默认值。平台工单号和签发端生成的操作号分别留存。策略和节点按上文投递，签发私钥始终留在受控环境。
4. 轮换需要完成准备回执。吊销在签发端激活后直接发布拒绝策略。Auth 每 5 秒检查本地已验签授权，核对工单及实例，执行后平台状态为 `APPLIED`。普通轮换保留旧令牌验签，紧急吊销当前密钥时同时废弃其备用并生成全新密钥。仅吊销历史密钥不会替换当前密钥。受影响的登录可能需要重新认证。新密钥生成失败时保持吊销，排查后在有效期内续办。
5. `APPLIED` 只表示当前账本已处理，继续核验各节点签发、网关、资源服务、JWKS 缓存、拒绝结果与外部消费者，受管站点收齐确认回执。`PENDING` 时核对签名计划、投递和时限，`CONFLICT` 或 `EXPIRED` 时核实当前实际状态及已发布的策略后再决定是否重新规划。平台无法访问时可用下文离线维护入口。回退先暂停平台写入、核实在途计划，再关闭预生成及通知。保留最新吊销策略、签名记录和审计证据，禁止回滚安全状态。

### 单独授权 h2 续签

在独立签发机按下文准备 `operation=manifest` 的配置文件和可信记录，设置 `INGOT_H2_CONFIG` 为该文件的绝对路径。前次签发记录须含 `bindings`，首次建立绑定或换根换钥用原签发流程。使用最新已投递的公开策略与对应检查点。向导 `4` 可明确确认 `renew test` 手动续签。经授权后才在该私有配置中加入 `"autoRenew": true`，由签发机独立调度 `python3 -B services-env/secrets_ops.py renew --env test`。到期条件为已签发 14 天或剩余不超过 7 天，重复运行不增加世代。核对记录文件中的新 `manifest`、`generation` 和 `roots`，再交付公开材料并核验三服务。调度不会换根、切换活动 kid 或直接发布 Nacos。

## 计划和回执

1. 运行 `status` 查当前修订。下例演示签名前的计划结构，时间字段为 UTC Unix 秒。替换示例中的实际站点、修订、过期时间和唯一操作号。
2. 由操作人运行 `python3 -B services-env/lifecycle_sign.py operator plan.json request.json`。`restore`、`reset`、`destroy` 还要求另一位授权复核人签署完全相同的原始计划，并把其输出对象放入请求的 `review`。将请求文件路径交给签发端，执行 `plan`。核对返回的计划摘要。
3. 用 `{"id":"op-01"}` 作为请求，执行 `rotate`、`revoke`、`retire` 或 `restore`。销毁使用 `retire` 入口与 `destroy` 授权，强制重置使用 `restore` 入口与 `reset` 授权。吊销立即提交，其他动作先进入 `prepare`。只生成计划不会改变业务版本。
4. 每个节点签署回执。填写 `actor`、`plan`、`phase`、`revision`、`time`、`ref` 和 `checks`。`plan` 使用 `status` 输出的摘要。`ref` 指向保存在受控台账的实测记录。操作人不能代签。回执须在 60 秒内交回。把签名工具输出对象放入 `{"id":"op-01","receipts":[]}` 的数组后执行 `resume`。查看 `missing` 逐个补齐。重复提交相同计划或操作号不会重复切换，冲突须重新规划。计划过期未激活时可另立新计划。
5. `prepare` 需要 `preinstalled`、`readable`。切换后的 `confirm` 需要 `business`。吊销另需 `rejected`。失联节点先摘流、停任务和隔离网络，由独立复核人签署该节点的 `["isolated"]` 回执。外部凭据额外核验 `issuer`、`old-disabled`、`sessions-closed`。恢复和重置核验 `impact`、`checkpoint`、`incarnation`。退役和销毁均需 `online-zero`、`backup-zero`、`pending-zero`、`audit-clear`、`corrupt-zero`。未取得真实证据不得签署。系统记录授权和外部处置回执，签发方负责实际停用、销毁和会话清退。

```json
{"scope":"test:sim","actor":"operator","action":"rotate","id":"op-01","purpose":"hmac-iam","revision":0,"old":"v1","new":"v2027","suite":"HS256-v2","until":1800000600,"expires":1800003600,"evidence":"ticket-01"}
```

## 分发与回退

在受控分发机执行 `python3 -B services-env/lifecycle_delivery.py delivery.json`。`operation` 为 `project`。填写 `site`、`policy`、`checkpoint` 的独立可信文件路径，以及 `node`、`image`、`folder`、`output`。`folder` 是空的节点专用绝对目录，`output` 写入 Compose 或 Swarm 覆盖文件。分发程序不能用业务包内自带的检查点。续签、吊销都要向每个节点重新投递。用 `operation=deliver` 更新已挂载的目录，不等待镜像上线或新版本替换。目录中只有公开快照及检查点，设置运行用户只读权限。容器运行账号必须能读取原子替换后的文件。Swarm 先在所有可调度主机准备相同路径及权限。

部署及回退均用原编排文件加生成的覆盖文件，先执行 `docker compose -f base.yml -f overlay.json config` 或 `docker stack config -c base.yml -c overlay.json`。检查最终镜像、环境和只读目录。旧镜像、旧格式或历史解密能力不足时停止。重新创建受影响容器，不能只重启。普通进程按覆盖文件注入 `INGOT_TRUST_SCOPE`、`INGOT_TRUST_ANCHOR`、`INGOT_TRUST_FILE`、`INGOT_TRUST_CHECKPOINT`。这四项必须由可信部署控制。未受管的原实例保留旧行为，已受管站点必须从部署权限上禁止移除覆盖文件或绕过投递检查。

## 各用途操作

| 用途 | 操作与退出证据 |
|---|---|
| JWT | `new` 使用全新小写 UUID。已签发的 RS256 令牌保留至实际过期及宽限。调用账本维护的 `jwt-rotate` 或 `jwt-revoke`，`LEDGER_JWT_KID` 为被替换或被吊销的真实 kid，`LEDGER_JWT_LIFETIME` 与 `LEDGER_JWT_GRACE` 按站点原配置填写 ISO Duration。到期轮换抢先完成时读取实际 kid 重新规划。检查签发、缓存验签、JWKS、网关及资源服务 |
| HMAC | bff、gateway、iam、member、security、file 到 Auth 各有一把常规密钥。file-entry 另按[文件入口清单](./SECRETS-INVENTORY.md)单独核对，不能复用 file 的密钥。`auth-mutation` 为 Auth 到 IAM，`iam-mutation` 反向。新版本分别用 `INGOT_MAC_<调用方 UTF-8 小写十六进制>_<版本 UTF-8 小写十六进制>` 注入两端，值为独立随机密钥的 Base64，至少 32 字节。先装接收能力及材料，确认后改发 `HS256-v2`。`until` 规定上一版的绝对截止时间，不得晚于计划过期。泄露时按方向立即吊销 |
| 数据库字段 | `field-iam` 与 `field-member` 使用 AES256GCM 或 SM4GCM。先用 [Setup 预装](./FIELD-CRYPTO.md#密钥策略与轮换)，按服务重新生成[加密交付包](./FIELD-CRYPTO.md#test-和-prod-加密交付)并升级。[独立部署](../../../deploy/services/README.md#加密交付)也要先预装、确认所有副本就绪，再单独激活。外置部署按节点分发后重建容器，核验新旧密文同读。受管节点收齐准备回执后按用途签发新版本。吊销后验证拒绝，密钥留存与在线解密许可分开 |
| 字段索引 | `fieldindex-iam` 与 `fieldindex-member` 使用 HMAC-SHA256。禁止普通轮换。索引材料被吊销时先停用相关服务并核查恢复条件 |
| 账本 | 新版加入 Auth 加密密钥环并保留旧版。轮换填写 `limit`。`ledgerMaintain` 的 `references` 统计每个物理表的封装版本。`rewrap` 每次只处理 `LEDGER_TABLE` 指定表的 `LEDGER_BATCH` 条旧密文。逐批记录 changed、conflicts、invalid，暂停即停止调用。冲突重新读。损坏行先隔离，必要时用 `LEDGER_SKIPPED` 跳过已记录的故障数量继续排查，最后归零全量复核。对备份副本独立运行统计。被吊销的历史钥匙只可在隔离换写进程中读取。在线和备份、未决交易、审计、损坏行未全部销账前不得销毁 |
| 账本索引 | 禁止普通轮换。停所有旧节点，在签名恢复或重置计划中填写不同的 `targetInstance`。受管维护进程指定 `LEDGER_OPERATION_ID`，按[恢复手册](./SECRETS-RECOVERY.md)执行新实例维护，复核旧凭据拒绝、新登录与未知交易 |
| 外部组件 | 双账号先验证新权限、迁移连接、锁定旧账号、关闭旧连接。单凭据在维护窗口换发，重新建立连接并验证旧连接和旧凭据失败。OAuth 只交付一次新秘密，数据库保存哈希。公开客户端继续 PKCE。age 必须清点历史包，旧身份仍可解密已分发给它的副本 |

账本维护使用 `./gradlew :ingot-service:ingot-auth:ingot-auth-provider:ledgerMaintain -Pledger.operation=references` 等入口。连接、索引、实例及加密材料只通过原有维护环境注入。维护记录与发行业务分离保存。

## h2 签发端

### 仓库初装模板

仓库 `nacos/{DEV,TEST,PROD}_GROUP/in-security-crypto.yml` 只作为初装输入。Setup 为新实例单独准备材料。不要用模板根替换任何已交付的信任根，也不要把本节工具用于准备目录或站点。已有实例走[原签发端续签](#单独授权-h2-续签)或个人 DEV 向导。

在后端仓库根目录使用 Python 3.9+、PyYAML 和 cryptography。只读检查只需公开文件。续签在受控 POSIX 签发机上逐组执行，示例选 DEV，另两组分别指定 `test`、`prod`。

```bash
python3 -B services-env/h2_templates.py status
python3 -B services-env/h2_templates.py renew --env dev
python3 -B services-env/h2_templates.py status
git diff --stat -- nacos/*_GROUP/in-security-crypto.yml
./gradlew :ingot-framework:ingot-security:ingot-security-crypto:test --tests '*DeployedKeySetTest'
```

签发满 14 天或剩余不超过 7 天时，`renew` 在锁内核对初装占位、环境、原双根、活动 kid、套件、传输公钥及已登记清单。只更新同一载荷的世代与时间并重新双签，世代加一，有效期 30 天。未进入续签窗口时重复执行不会改动文件。过期来源仅在双签、全部绑定和独立记录一致时可用于补签，公开检查始终按当前时间严格验签。核对差异只含 `key-set`。工具不会换根、生成丢失的材料、发布 Nacos 或提交 Git。

每组按 `~/.ingot/` 下的相对路径保管，`<env>` 取小写。签发账户独占目录 0700 和文件 0600，禁止链接。签发、灾备和最新检查点分权保管，另存到独立设备。

| 路径 | 用途 |
|---|---|
| `h2-template-issuer/<env>/` | `roots.json` 保存两把 P-256 PKCS8 Base64 的 JSON 数组，`recovery.recipient` 仅为该组灾备公钥 |
| `h2-template-checkpoints/<env>/` | `record.json` 为最新签发记录，`issuer.lock` 为互斥文件，`backup.json` 单独登记密文摘要、收件人指纹与根指纹。每次签发后独立保存最新记录 |
| `backups/h2-templates/<env>/` | age 加密的根备份。只含初次登记信息和该组签发材料，不包含运行私钥或后续世代 |
| `recovery-identities/h2-templates/<env>.agekey` | 各组独立 X25519 恢复身份。由灾备保管人分开离线保管，日常续签无需读取 |

先提交检查点，再原子替换 YAML。若两步之间中断，修复写入条件后重跑同一命令，仅当文件正好是记录中的直接前一代时才补写已签清单。发现其他分歧先停写，禁止删记录重建或回退检查点。

恢复须按[隔离恢复流程](./SECRETS-RECOVERY.md)在新目录进行。先用独立登记的 SHA-256 核对密文和收件人。用 `ingot-age decrypt PUBLIC_KEY` 传入身份**文件路径**，从标准输入读密文，将输出直接写入权限 0600 的新文件。该模板包是 JSON，核实 `scope` 为 `template:<env>` 和 `recipient` 指纹，从 `keys` 导出根数组，逐把重算 SPKI 指纹并与登记和当前双根比对。包内 `initial` 只能用于核对初次签发。另取最新独立签发记录并核对世代、绑定和双签，确认未吊销后才可恢复。缺最新记录、来源不明或疑似泄露时停止并单独处理。

### 已有环境切换传输套件

从 `RSA_AES256GCM` 切到 `SM2_SM4GCM`，或从国密切回 RSA，都按[传输密钥轮换](../../../specs/current/security/transport-crypto/SPEC.md#密钥与清单)处理。首次部署另见 [h2 双套件初装](../../../services-env/README.md#h2-双套件初装)。以下为正常轮换，泄露处置见下文。

1. **预装新密钥**。为目标套件分配新 `kid` 和独立密钥对。在 BFF、IAM、Member 的每个实例注入新私钥，并保留旧私钥。环境变量变化后重建进程或容器。按 [Nacos 配置](../../../nacos/README.md)核对每个 `kid` 的套件、公钥和私钥变量引用。根私钥只留在签发机。
2. **签发新清单**。受管站点按 `h2` 用途轮换，先取得三个服务的预装回执。计划填写高于历史世代的 `generation`，`until` 等于最后一份以旧 `kid` 为活动版本的清单过期时间加 300 秒。续签不修改此截止。新清单中目标 `kid` 为唯一的 `active`，旧 `kid` 在过渡期保留为 `accept`，供仍持有旧清单的客户端使用。
3. **同步发布**。在 `in-security-crypto.yml` 的 `ingot.security.crypto.hybrid` 下成套发布 `active-kid`、已签的 `key-set`、匹配的 `key-pairs` 和 `trusted-roots`。受管站点同步投递签名策略。策略与清单的活动版本不一致或清单低于策略要求的世代时，服务会拒绝新的标记请求。逐实例确认加载成功再接流。
4. **验证实际请求**。在平台端和租户端各做一次主动登录。核对前端从 `GET /api/crypto/public-keys` 验签得到的活动 `kid`、套件和世代，确认登录请求的 `In-Crypto-Kv` 对应新 `kid`，响应能通过认证并解密。接着验证 IAM、Member 的标记接口。仅看到 `In-Crypto-Md=h2` 无法判断使用了哪套算法。

前端已支持两套算法，原有信任根和最低世代要求不变时，切换套件无需重新构建。调整内置信任根或最低世代时按[目标前端构建](../../../deploy/release/README.md#目标前端构建)重新交付。需要切回时仍要签发更高世代的清单，禁止恢复旧清单或启用已吊销的版本。

### 签发输入与换根

签发机的同一投递工具使用 `operation=manifest`，另填 `record`、`roots`、`pairs` 和 `clients`。记录文件首次从已核验的现行清单导入 `scope`、`roots`（公钥数组）、`generation`、`issued`、`expires`、`active` 和已有双签开始时间 `dual`。`roots` 输入文件单独保存 P-256 PKCS8 Base64 数组，`pairs` 只含各 kid 的 `suite` 与 `public-key`。输出为公开紧凑 JWS，记录文件保留已签清单、版本绑定及续签时间。

每 14 天续签，最长效期 30 天，服务在剩余 7 天和 1 天告警。正常换根先交付能读双签的客户端，确认 `dualReady`，同一载荷由旧根和新根双签至少 30 天。确认 `oldExited` 后才可切成新根单签。泄露时先吊销原传输版本并隔离旧客户端，换根、换钥、提高前端最低世代，以 `compromised=true` 与已验证的 `clients.minimum` 直接签发新根单签。过期或已泄露的密钥不得用旧备份重新启用。
