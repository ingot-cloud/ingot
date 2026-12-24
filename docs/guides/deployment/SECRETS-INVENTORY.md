# 密钥和凭据盘点

Setup 统一准备 IAM 与 Member 的[数据库字段密钥环](./FIELD-CRYPTO.md)。新库默认 SM4GCM，可选 AES256GCM。Init 先检查，开启自动备份后两份文件随环境一并加密归档。TEST、PROD 启用加密随包交付后，单机部署会自动安装并按服务只读挂载。

环境负责人在受控准备机运行。查看清单的同事只接收脱敏结果，不能共享准备机账号或原始配置。先选择一套环境，在仓库根目录执行一条命令。

```bash
./services-env/setup.sh inventory --env dev
./services-env/setup.sh inventory --env test --env-root /path/to/ingot-env
./gradlew -q --no-configuration-cache ingotSecretsInventoryProd -PingotEnvRoot=/path/to/ingot-env
```

Windows 用 `services-env\setup.bat inventory --env dev` 或 `gradlew.bat` 的对应任务。在 IDEA 的 **Tasks → ingot** 中双击 `ingotSecretsDev`、`ingotSecretsTest` 或 `ingotSecretsProd` 看摘要。完整盘点的 `ingotSecretsInventoryDev/Test/Prod` 在 **Tasks → other**。如需机器读取 JSON，用 CLI 单独执行，核对退出码后才接收输出。清单含环境结构和实例标识，仅存放在受控台账。

## 如何读报告

`scope=prepared-files` 表示在只读锁内完成 [Check](../../../services-env/README.md) 并对照当前模式下所有服务的生成结果。它不访问业务库、远端 Nacos 或外部签发方。进程直注、实际拓扑和人工维护的凭据需要逐项复核。检查失败时不输出部分清单。先在原准备机单独执行 `check --env <环境>`，不要把诊断输出转发到工单。

| 字段 | 含义与核对方法 |
|---|---|
| `environment`、`incarnation`、`mode` | 对照环境台账、Auth 控制实例和 NEW/IMPORT 来源。不同实例的材料分开登记 |
| `holders` | 按变量列出实际持有凭据的服务。空列表表示本次未分发。相同变量可有服务级覆盖，不能推定各服务使用同一个外部账号 |
| `hmacFromTo` | 每项依次是发送方、接收方。六个服务各向 Auth 发起，另有 IAM 和 Auth 两个独立的 mutation 方向。两端的材料必须匹配 |
| `fieldCrypto` | 按 iam 和 member 列出 scope、文件 active、versions 中的版本和套件、indexId 与 indexSuite。受管实例的实际写版本由签名策略指定。盘点不输出原始密钥、摘要或私有路径。 |
| `ledger` | 当前写入版本、全部历史版本到变量的映射、独立索引引用。保留备份也要登记依赖的历史版本 |
| `h2` | 清单世代、到期时间、活动 kid、全部套件和私钥变量。公钥指纹是 SPKI DER 的 SHA-256。签发端 `local-verified` 表示本机各根私钥对应的公钥与可信根匹配。`external-unverified` 需向独立签发端核对指纹、保管及备份。两者都需独立核对信任来源 |
| `initializationInputs` | 仅指出初始化管理员和平台口令输入是否存在。须向签发方确认使用、改密、退出及历史副本情况 |

## 每个环境的登记模板

复制下列各表到本环境独立受控台账。每行只写元数据或授权系统的记录编号，禁止填口令、令牌、私钥、可还原的配置、含凭据的 URL、口令散列和未脱敏日志。无适用项写明原因，信息不足填“待核实”。个人 DEV 由本人保管，其他环境由指定环境负责人保管。恢复人和复核人分开记录。

| 环境 / 实例 / 站点 | 准备机或托管系统引用 | 保管人 / 授权代理 | 安全负责人 / 隔离执行人 | 恢复人 / 复核人 | 核对时间 UTC / 凭据清单编号 |
|---|---|---|---|---|---|
| … | … | … | … | … | … |

| 用途 / 版本 / 套件 | 是否启用 / 触发条件 | 所有者 / 签发方 | 持有者 / 方向 / 节点 | 保管引用 / 允许操作 | 轮换条件 / 到期 / 历史读取截止 | 丢失影响 / 重登或对账范围 | 复验记录 |
|---|---|---|---|---|---|---|---|
| … | … | … | … | … | … | … | … |

| 恢复点 / 环境 / 实例 | 数据库副本 / 需保留版本 | age 密文编号 / 摘要 | 独立解密身份引用 | 独立策略来源 / 最新修订 / 吊销范围 | 恢复演练 / 复核记录 | 保留截止 / 销毁授权 |
|---|---|---|---|---|---|---|
| … | … | … | … | … | … | … |

每个授权操作另记操作 ID、原因、原版本和修订、目标版本、操作者、复核人、时间、各节点结果、异常、隔离证明、真实业务复验和未确认范围。[恢复与重置规程](./SECRETS-RECOVERY.md)给出了不同事故的处理路径。

## 对照表

盘点时按环境、服务覆盖、签发方、账号、方向和版本拆行。各行的保管引用和实际启用情况由现场补齐。公开信息也要验证来源。

| 用途与依据 | 签发或保管方 → 持有者 | 更换与遗失的影响 |
|---|---|---|
| IAM 与 Member 数据库字段 | 准备机为两个服务分别生成或接管 `field-keys/<服务>.json`，加密交付只含所选服务的文件，单个业务容器只挂载本服务文件 | 登记数据和索引版本、作用域、历史密文与备份依赖。索引钥禁止普通轮换。另验登录、查重、完整手机号和后四位查询 |
| [Auth 账本](../../../databases/auth/README.md) AEAD 环、索引 HMAC | 环境负责人 → 所有 Auth 实例和获授权的离线维护进程 | 旧 AEAD 版本关联历史密文、备份、审计、未决交易及签名私钥。索引丢失需维护换实例和重新登录 |
| JWT 签名与 JWKS | Auth 生成，私钥加密存于 `auth_security_signing_key`。公钥由网关、资源服务及外部验签方使用 | 按 kid 登记签发、验签截止和缓存。外部验签方无回执时标注未知。不可用时核实账本及密钥环 |
| [服务 HMAC](../../../nacos/README.md#服务身份oauth-与账本密钥) | BFF、Gateway、IAM、Member、Security、File 各自与 Auth 共享一项。IAM→Auth、Auth→IAM 再各一项 | 失配影响对应方向，变更结果未知须保留阻断与对账依据。禁止跨服务、方向和环境复用 |
| h2 运行私钥 / 清单根 / 公钥 | 环境签发端 → BFF、IAM、Member 接收运行私钥。根私钥仅签发端持有。浏览器只接收已签清单并使用构建内置公钥 | 登记各 kid、世代、根指纹和前端最低世代。每请求 CEK 仅临时使用，不入备份。根泄露按紧急换根处理 |
| [文件入口与来源](../../../deploy/services/FILE-CENTER.md) | 盘点列出 FILE_ENTRY_AUTHORITY_HMAC_KEY、FC1_KEY_STORE、FC1_STORE_PASSWORD 的运行文件持有者，不输出路径和值。现场另核 Auth 与 File 的入口密钥、私有代理与 File 的 FC1_EDGE_SECRET、IAM 和 Member 分用途回调密钥及各端证书 | 与常规 File 身份分开轮换。核对对端指纹、重载连接、撤销后拒绝和审计脱敏。人工注入项需现场复核 |
| MySQL 应用、管理、迁移、复制与备份账号 | DBA → Auth、IAM、Member、Security、File 各自运行账号。另核 [MySQL 初装](../../../deploy/middleware/mysql/env.example) 和 Nacos 专库、GR、调度库、启用的表空间加密 | 在签发方重置，复验新连接，处置旧连接。核实还原数据库所需的独立解密能力 |
| Redis、Nacos 应用与管理员 | 组件管理员 → 已启用的服务。另核 [Nacos](../../../deploy/middleware/nacos/env.example) 自身鉴权令牌、节点身份键值及数据库凭据，初始化管理员单列 | 逐项确认开关、旧会话失效、节点一致性、配置发布与服务发现。Redis 管理权限和应用权限按实际 ACL 登记 |
| [集中审计](../../../services-env/README.md#可选审计服务) | AUDIT_IAM_KEY 仅 IAM 与 Audit 持有，AUDIT_FILE_KEY 仅 File 与 Audit 持有。审计库账号与口令仅交给 Audit | 核对 holders 和来源投递。LOCAL、OFF 不分发这组材料，保留原实例凭据 |
| MinIO、Druid、调度组件 | MinIO 管理员 → 仅向 File 分配私有桶的应用访问凭据，另核 root。Druid 仅开启控制台的数据库服务。XXL-JOB 等启用后追加账号和执行器令牌 | 在组件侧变更，逐服务重建或更新，复验对象访问、控制台或作业执行。未启用项记录开关依据 |
| [OAuth](../../../databases/init/auth.sql) 与渠道 | 机密客户端原值归客户端，Auth 持有哈希。两个初装 BFF 为公开 PKCE 客户端。供应方 → [IAM](../../../databases/init/iam.sql) `iam_social_config`、[Member](../../../databases/init/member.sql) `member_social_details` 的 `app_secret` | 机密客户端或渠道按应用、租户换发。检查原值所在业务库及备份。禁止把哈希当作可恢复口令 |
| 一次性口令、固定初始密码、密码历史 | 平台初装、IAM 或 Member 身份域 → 授权接收者。另查启用 FIXED 的服务、`iam_member_workbook.password_file`、账号及历史哈希 | 初次使用后改密。一次性文件确认领取和清除，丢失由身份域重置。旧备份中的一次性内容仍需管控 |
| TLS、CI、SSH、镜像库、备份、[age 交付](../../../deploy/release/README.md) | 证书、平台、构建和收件人各自管理。交付与灾备分开登记身份和持有人 | 记录证书、授权与已分发制品范围。收件人更换不能撤回已导出的密钥或历史密文的解密能力 |
| 吊销依据及恢复授权 | 安全负责人独立保管，运维据此核实节点和隔离范围 | 缺少当前可信依据禁止恢复接流，独立保管最新修订和核对记录，不能仅随业务备份回退 |

完成检查时，把逐服务结果同 [Nacos 变量目录](../../../nacos/README.md#完整变量目录)、实际启动输入、外部组件、交付记录、业务库和备份逐项勾稽。实际进程可使用 `check --process-env` 在受控环境单独复核。由业务、运维和安全负责人分别确认差异、补录项和下次复验时间。
