# IAM 与 Member 数据库字段加密

本版用于新库首次部署。已有明文库不要运行初装脚本或直接切换新版服务。数据库备份和密钥环分别保管。业务服务、获准的内部 RPC 以及已下载文件仍能接触原值，继续执行访问控制、日志脱敏和下载授权。

## 准备与启动

在 [env.gradle](../../../services-env/env.gradle.example) 的 `ingotEnvironment` 内按需配置。全新 NEW 实例默认选 SM4GCM，可省略整个分组。选择 AES 时把 `suite` 改成 `AES256GCM`。无需单独运行 Python 生成命令。

字段加密与 [h2 传输套件](../../../services-env/README.md#选择与切换加密套件)独立，这里只填对称加密套件，不填 `SM2_SM4GCM`。已有密钥环按[密钥策略与轮换](#密钥策略与轮换)操作。

```groovy
fieldCrypto {
    suite = 'SM4GCM'
}
```

| 入口 | 处理范围 |
|---|---|
| `ingotSetupDev`、`ingotSetupTest`、`ingotSetupProd` | NEW 首次生成，IMPORT 成套接入。写入私有文件后检查，已开启自动备份时再加密备份。重复运行复用原材料 |
| `ingotCheckDev`、`ingotInitDev` 及 Test、Prod 同名任务 | Check 只读，Init 在连接数据库或 Nacos 前先检查。密钥缺失、权限过宽、手改、作用域或历史不匹配时停止 |
| `ingotSecretsDev`、`ingotSecretsInventoryDev` 及 Test、Prod 同名任务 | 显示本机文件版本和脱敏清单。按服务核对数据密钥版本、套件、作用域和索引版本。受管站点另验已签发策略与节点回执 |

1. 选择环境和独立数据库，核对 [NEW 与 IMPORT](../../../services-env/README.md)。初次准备时保持 `initialize.apply` 关闭。默认作用域为环境名、冒号及环境实例标识 `incarnation`。受管站点若另有已登记实例名，在首次准备时显式设置 `fieldCrypto.scope`，与 `INGOT_TRUST_SCOPE` 保持一致。作用域参与密文认证和索引计算，投入使用后不可更改。
2. 在后端根目录执行 `./gradlew ingotSetupDev`。IDEA 双击同名任务，终端也可用 `./services-env/setup.sh setup --env dev`。两个服务分别生成独立的 d1 数据密钥和 i1 索引密钥。DEV 位于 `services-env/dev/field-keys/`，TEST、PROD 位于各环境目录下的 `field-keys/`。Unix 目录 0700、文件 0600，Windows 使用受限 NTFS 权限。不得手改，禁止把内容放入环境变量、Nacos、数据库、前端、普通包或源码。
3. DEV 的 `runtime/iam.env` 和 `runtime/member.env` 及 IDEA 运行项分别注入本机 `INGOT_IAM_FIELD_KEYS` 或 `INGOT_MEMBER_FIELD_KEYS` 绝对路径，另有 `INGOT_FIELD_SCOPE` 用于在空库启动前校验实例。命令行进程加载 common.env 和本服务的文件。原有手工 DEV 启动若未传路径仍读用户主目录下的 `ingot-fields-dev`，接管后使用生成的启动项，避免继续读取旧副本。
4. TEST、PROD 通过[加密交付](#test-和-prod-加密交付)自动安装字段密钥。首次使用普通包或外置编排时按下文准备外置文件。
5. 完成备份和[受管策略](./SECRETS-LIFECYCLE.md)核对后，按[初装说明](../../../databases/README.md)建库。先启动 IAM 和 Member，验证登录和权限，再发布匹配管理端、清理旧缓存并接流。仅 IAM 固定种子 900001 的 platform 登录名可在首次启动前为明文。IAM 对这条记录做条件更新，重启不会重复处理。两服务启动检查首条账号密文和登录名索引。空表无法证明历史密钥正确。
6. 接流前失败时隔离新实例，核查材料与库版本后重试。接流后仅允许回退到可读全部已写套件、遵守最新吊销策略且使用相同索引钥的版本。不要执行历史明文夹具、旧迁移或旧服务写入。

## TEST 和 PROD 加密交付

1. 在准备机运行对应环境的 Setup 和 Check。开启 `release.delivery.includeEnvironment = true`，按[构建手册](../../../deploy/release/README.md#受保护的客户配置)配置 age 收件人公钥或独立交接口令。接收方可以解密本批次全部所选服务的密钥，打包前核对授权范围。
2. 执行 `ingotDeliverTest` 或 `ingotDeliverProd`。全量包在 `protected/environment.tar.age` 中包含两个文件。单服务 IAM 或 Member 仅包含该服务文件，其他服务不携带。整包摘要、解密身份分开交接，保留独立灾备。
3. 在目标机按[单机手册](../../../deploy/release/TARGET.md#2-准备本实例配置)执行 `prepare-tools`、`check` 和 `install` 或 `upgrade`。无需再传输两份 JSON。密钥明文留在安装根下私有的 `config/revisions/<版本>/field-keys/`。IAM 和 Member 各自只读挂载一个文件到 `/run/ingot/field-keys.json`。环境变量记录路径和作用域，Nacos 不保存字段密钥。检查挂载只读、登录、历史密文回读、查重和手机号尾号查询。
4. 已接管的实例在普通升级中沿用现有密钥。只更新 IAM 不触及 Member。应用回滚继续使用最新密钥环，失败升级已开始替换的容器同样处理。恢复时核对服务记录中的 `fieldRevision`，不得直接拿旧应用包中的密钥覆盖当前材料。

**独立 Compose 和 Swarm** 同样执行以上准备和验包步骤，随后改用[独立脚本](../../../deploy/services/README.md#加密交付)的 `check` 和 `deploy`。Compose 按摘要写入私有文件，Swarm Manager 创建版本化 Docker Secret。两个服务的容器内路径保持一致。部署时按服务核对共享配置、实例、固定索引和历史版本，先预装再激活。已核验兼容的应用回退用 `rollback --service iam` 或 `rollback --service member` 并指向原状态目录。独立脚本不自动接管外置实例。

普通包初装或使用外置编排时，通过受控渠道把对应文件投递到每个候选节点。目录取 `compose.env` 中的 `INGOT_FIELD_KEY_DIR`，默认 `/etc/ingot/field-keys`，同机多实例分开。核对文件、UID 与版本。首次从单机外置挂载切到加密交付时，保留原容器及原文件并先交付相同内容，接管成功后再安排轮换。

## 接管已有密钥

- 已运行过旧版 Setup 且独立保管了两份密钥的环境，保持原模式和原作用域。先核验数据库归属、原文件和备份，在原 `ingotEnvironment` 中加入下例，替换为实际值。来源目录不能在托管目录内。不要用其他环境的新密钥补缺。
- 首次接入其他准备机的环境使用 IMPORT。默认使用 `runtime/` 同级的 `field-keys/`，分开放置时填写 `sourceDir`。非默认作用域需显式填写。导入不沿用其他机器的绝对路径，保留原密钥。来源变化先逐项核对再确认。历史版本或索引被删除、替换时确认摘要也不能放行。

```groovy
fieldCrypto {
    scope = 'dev:local'
    sourceDir = '/absolute/path/to/ingot-fields-dev'
}
```

接管前先关闭自动初装。执行 Setup 后逐文件比较原件与托管件，核对盘点并验证历史密文可读、登录和查重。NEW 接管成功后移除 `sourceDir`，保留 `scope`，重跑 Setup 并备份。IMPORT 保留全部来源。托管输出缺件时从匹配的完整备份恢复，禁止删除清单或生成同名新钥。

## 备份与恢复

在 `./services-env/setup.sh secrets --env dev` 的选项 8 中指定独立 age 收件人和备份目录，可开启自动备份。选项 2 立即备份，选项 3 隔离恢复。首次建库及每次预装、切换后均应核实新的恢复点。归档同时包含两份密钥环和准备清单，数据库、外部来源、恢复身份和最新吊销依据分别保管。详见[恢复手册](./SECRETS-RECOVERY.md)。

旧版准备归档不含字段密钥。另行恢复原有 `fields.tar.age` 时先核对独立登记的摘要，在隔离目录内完成解密和校验，只取原 `iam.json`、`member.json`，再按上节接管。恢复后核对实际登录、旧数据解密、索引和新写。仅恢复数据库不能找回密钥。

## 密钥、策略与轮换

私有 JSON 的 `scope` 使用 dev、test 或 prod 加冒号和实例标识，受管时须和 INGOT_TRUST_SCOPE 相同。`domain` 为 iam 或 member。`keys` 按版本存放 suite 和标准 Base64 编码的 key，AES256GCM 为 32 字节，SM4GCM 为 16 字节。`active` 指定未受管实例的写版本，`indexId` 和 `indexKey` 是独立的索引版本和 32 字节原始密钥的标准 Base64 编码。版本限 1 至 64 位 ASCII 字母、数字、下划线或短横线，每版只绑定一个套件与一份材料。不得复用旧版本号。

受管站点在签发清单配置四个用途。每个用途覆盖相应全部消费节点，镜像能力声明加入下表的用途和套件组合，如 `field-iam/SM4GCM`。签名策略决定活动版本和读权限，受管时文件里的 active 不能覆盖策略。

| 用途 | 初始版本 | 套件 |
|---|---|---|
| field-iam、field-member | d1 | AES256GCM 或 SM4GCM |
| fieldindex-iam、fieldindex-member | i1 | HMAC-SHA256 |

### 从 AES 切换到 SM4

假设当前写版本为 `d1`，`d2` 从未使用。在最初以 NEW 模式生成密钥的准备机上，保留原有 `scope`，在 `fieldCrypto` 中设置下面两项。反方向切到 AES 时，目标套件填 `AES256GCM`，同样选用未使用过的版本号。不能直接更改使用中版本的套件。

```groovy
suite = 'SM4GCM'
stageVersion = 'd2'
```

1. **预装**。运行 Setup 为两个服务分别添加 `d2`，保持 `d1` 活动、原索引及全部历史不变。同一版本再次 Setup 会复用原值。备份后重新生成对应服务的加密交付包并升级。外置模式分别投递后重建容器或重启进程。确认每个读者均能读取两种版本。IMPORT 接收原准备机的新快照和密钥，核对变更后重新 Setup，不自行生成。
2. **激活**。受管站点通过[签名向导](./SECRETS-LIFECYCLE.md)分别切换 `field-iam` 和 `field-member` 并核对回执。策略过期或吊销会阻断相关操作。未受管实例在确认双读后移除 `stageVersion`，改填 `activeVersion = 'd2'`，保留目标 `suite`，重新 Setup、备份并再次交付生效版本。移除版本声明不会删除已保存的密钥。
3. **验证**。在 IAM 和 Member 分别用授权测试数据验证旧记录可读。检查新写入的受保护字段，其密文前缀应与目标套件和版本一致，本例为 `F1.SM4GCM.d2.`。确认重启和恢复后仍能解密、检索和查重。只记录套件、版本及验证结果。历史行不会自动重写，应用回退后也要能读取切换后写入的密文。

按每版数据密钥跨节点累计写入量安排轮换，随机 IV 的 GCM 加密次数必须低于 2^32，计入重试和测试，调用量由站点跟踪。所有在线数据、历史副本、待处理任务和备份仍涉及旧版时保留旧钥。索引密钥及作用域必须稳定，本版不提供在线重建索引和批量换写工具。

`services-env/field_keys.py` 仅保留给独立离线准备场景。不要把它的输出覆盖到托管目录，也不要在同一实例同时用两个工具分配同一版本。

## 持久化约定与验收

- 引入 ingot-data-mybatis，在服务内注册一个使用本域 FieldCrypto 的 FieldCryptoInterceptor。实体的 String 或 byte[] 属性加 `@EncryptedField`，主键为 id，按租户的记录用 `tenantRequired = true` 并同时查询 tenantId。主键由业务提前填入，或由 Long 类型的 ASSIGN_ID 生成。每次写入从新 IV 产生 F1 封装，绑定环境、服务、表、列、租户和行 ID。列宽预算包含头、IV、认证标签与 Base64URL 膨胀。
- 等值字段声明 searchable 和对应 Idx 属性，数据库列名为原列名加 _idx。尾号另用 lastFour、Last4Idx 和 _last4_idx。索引摘要仅用于检索，同域的重复值和尾号分组会暴露频次。登录只接受完整值，命中后复核解密结果。Member 管理端仅接受 11 位手机号或 4 位尾号。账号候选按完整登录名精确匹配。原密码继续哈希。
- 普通实体写入和实体结果映射由插件处理。条件、Wrapper 更新分别用 FieldBindings 的 eq、in、lastFour 和 set，显式限定真实归属及主键。清空要同步清索引。原生 SQL、标量、别名投影、游标、Map 和自定义回调不能依赖自动处理。具名投影用 index、read 并核对授权范围。不得开启打印参数值的 SQL 日志。
- IAM 渠道 app_secret 的平台列表仅返回 secretConfigured，创建必填，修改时缺省保留，显式 null 或空白拒绝。授权内部客户端按原契约获取。Member 当前通过 IAM 取配置，自有渠道表仅设密文约束。IAM 导入导出的工作簿、错误报告和一次性密码文件在数据库中为密文字节，仍执行原有领取、清除和过期语义。
- 在隔离机器预备本地 mysql:8.4 镜像与 Gradle 依赖，执行 `python3 tools/iam/test_field_crypto_mysql.py`。工具仅使用新容器的回环随机端口、临时账号和合成数据。现场额外核验实例与备份密钥目录隔离、权限、密钥计数、最大工作簿与 MySQL 包大小、故障切换和恢复，不留任何密钥或业务原值到报告。

## 敏感副本与诊断

- 微信小程序注册保留自定义昵称，昵称缺失或与授权手机号相同则生成随机昵称。账号列展示规则不变。手动在昵称等自由文本中输入其他敏感值仍会原样保存。
- 会话撤销和会员管理按用户、操作人 ID 追踪。登录防护上报维度、计数和时限，省去账号和扩展中的登录名。既有日志、安全事件、锁定记录及离线副本不做批量清洗。
- IAM 与 Member 停用框架的 Druid SQL 输出和 MyBatis 参数日志。其他服务的框架 Druid 过滤器仅输出参数化的预编译模板和耗时，不再展开 JDBC 绑定参数。注册、登录和验证码等日志不输出原账号、验证码或初始口令。默认短信和邮件实现仅提示配置真实发送器，无法从日志领取验证码。
- 常规初装使用 SQL 平台种子，原口令策略保持不变。仅在显式启用 ingot.iam.bootstrap.enabled、无平台成员且需要生成新平台账号时，将初始口令写入 ingot.iam.bootstrap.initial-password-file。默认位置为服务账号主目录下的 .ingot-iam-initial-password。使用私有目录中的绝对路径及支持 POSIX 权限的文件系统，以 0600 权限排他新建，路径冲突或无法安全写入时终止。运维领取后立即删除并改密。若事务未提交，核对数据库状态与遗留文件，禁止直接重复使用。
