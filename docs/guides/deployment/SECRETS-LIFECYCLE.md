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
| HMAC | bff、gateway、iam、member、security 到 Auth 各有一把密钥。`auth-mutation` 为 Auth 到 IAM，`iam-mutation` 反向。新版本分别用 `INGOT_MAC_<调用方 UTF-8 小写十六进制>_<版本 UTF-8 小写十六进制>` 注入两端，值为独立随机密钥的 Base64，至少 32 字节。先装接收能力及材料，确认后改发 `HS256-v2`。`until` 规定上一版的绝对截止时间，不得晚于计划过期。泄露时按方向立即吊销 |
| 账本 | 新版加入 Auth 加密密钥环并保留旧版。轮换填写 `limit`。`ledgerMaintain` 的 `references` 统计每个物理表的封装版本。`rewrap` 每次只处理 `LEDGER_TABLE` 指定表的 `LEDGER_BATCH` 条旧密文。逐批记录 changed、conflicts、invalid，暂停即停止调用。冲突重新读。损坏行先隔离，必要时用 `LEDGER_SKIPPED` 跳过已记录的故障数量继续排查，最后归零全量复核。对备份副本独立运行统计。被吊销的历史钥匙只可在隔离换写进程中读取。在线和备份、未决交易、审计、损坏行未全部销账前不得销毁 |
| 账本索引 | 禁止普通轮换。停所有旧节点，在签名恢复或重置计划中填写不同的 `targetInstance`。受管维护进程指定 `LEDGER_OPERATION_ID`，按[恢复手册](./SECRETS-RECOVERY.md)执行新实例维护，复核旧凭据拒绝、新登录与未知交易 |
| 外部组件 | 双账号先验证新权限、迁移连接、锁定旧账号、关闭旧连接。单凭据在维护窗口换发，重新建立连接并验证旧连接和旧凭据失败。OAuth 只交付一次新秘密，数据库保存哈希。公开客户端继续 PKCE。age 必须清点历史包，旧身份仍可解密已分发给它的副本 |

账本维护使用 `./gradlew :ingot-service:ingot-auth:ingot-auth-provider:ledgerMaintain -Pledger.operation=references` 等入口。连接、索引、实例及加密材料只通过原有维护环境注入。维护记录与发行业务分离保存。

## h2 签发端

正常切换先取得 BFF、IAM 和 Member 的预装回执。计划填写高于历史世代的 `generation`，`until` 等于最后一份以旧 kid 为活动版本的清单过期时间加 300 秒。续签不修改此截止。签发机的同一投递工具使用 `operation=manifest`，另填 `record`、`roots`、`pairs` 和 `clients`。记录文件首次从已核验的现行清单导入 `scope`、`roots`（公钥数组）、`generation`、`issued`、`expires`、`active` 和已有双签开始时间 `dual`。`roots` 输入文件单独保存 P-256 PKCS8 Base64 数组，`pairs` 只含各 kid 的 `suite` 与 `public-key`。输出为公开紧凑 JWS，记录文件保留已签清单、版本绑定及续签时间。向三服务交付清单和匹配的信任根，私钥只留在签发机。

每 14 天续签，最长效期 30 天，服务在剩余 7 天和 1 天告警。正常换根先交付能读双签的客户端，确认 `dualReady`，同一载荷由旧根和新根双签至少 30 天。确认 `oldExited` 后才可切成新根单签。泄露时先吊销原传输版本并隔离旧客户端，换根、换钥、提高前端最低世代，以 `compromised=true` 与已验证的 `clients.minimum` 直接签发新根单签。过期或已泄露的密钥不得用旧备份重新启用。
