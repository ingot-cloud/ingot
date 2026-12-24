# 完整交付和首次安装

从独立渠道取得归档摘要，按目标机手册接收并运行 check。在安装根准备私有 deploy.env。首次安装使用全量包。install 建立候选和待办。status 输出计划号，完整差异保存在 releases/<部署记录>/。在安装根执行待办命令，成功后重跑 install 或 upgrade。

只含中间件或前端的包（范围 components）用 upgrade 安装。它沿用现有服务和实例配置，要求原安装已经验证通过。包内版本与现场不同的中间件会列入 middleware apply 的计划，审批后执行。

| 操作 | 执行及复验 |
|---|---|
| middleware apply | 按清单顺序准备随包组件。核对实例、镜像和编排，使用独立项目、共享网络和长期目录 data/middleware。离线从留存 TAR 导入。组件变量由目标机 config/middleware/<组件>.env 提供，权限 0600，按组件模板准备。已有组件的版本替换另行审批 |
| db apply | 核对物理实例 UUID、库名、结构阶段和库内历史。在物理库的 MySQL 命名锁中复查并执行。空库需要全量首次安装，切入 CENTRAL 的全量升级也允许按计划新建独立审计库。已有库经结构及必要种子复验后登记基线与已覆盖增量。各库 ingot_schema_history 保留尝试、摘要、授权、UTC 时间和结果 |
| nacos apply | 按 namespace ID、Group、Data ID 比较在用、远端和候选配置。首次遇到已存在且不同的值须逐项审阅。使用 Nacos 3.1 管理 API，在独占窗口保存原值、再次比对、发布和回读内容与类型。受限原值在 backups/<部署记录>/，远端独立改动或共享项越界须先协调 |

~~~bash
./deploy.sh install --install-dir /srv/ingot/test --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256"
# 全新空实例可以一次确认。任一中间件已存在、库不是空库初装，或 Nacos 已有不同配置时，仍退回下面的分步审批。
./deploy.sh install --bootstrap --install-dir /srv/ingot/test --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256"
# 依次使用本次部署每一步实际返回的计划号
/srv/ingot/test/deploy.sh middleware apply --plan "$MIDDLEWARE_PLAN" --approval /secure/middleware.json
/srv/ingot/test/deploy.sh install
/srv/ingot/test/deploy.sh db apply --plan "$DB_PLAN" --approval /secure/db.json
/srv/ingot/test/deploy.sh install
/srv/ingot/test/deploy.sh nacos apply --plan "$NACOS_PLAN" --approval /secure/nacos.json
/srv/ingot/test/deploy.sh ledger apply
/srv/ingot/test/deploy.sh install
~~~

全新实例先启动缺失的随包组件，等 MySQL、Nacos 就绪，再预检全部目标库和 Nacos 差异。只有本次初装的库能自动执行紧随初装的增量。保留的数据目录、存量库迁移、需登记的基线和已有不同配置均要人工核对。中断后使用同一安装根续办，已核验的步骤保留原计划号。遇到分步审批后，重跑 `--bootstrap` 不能替代审批。

随包 MySQL 和 Nacos 都由本次全新安装启动时，在 `deploy.env` 配置 `NACOS_ADMIN_USERNAME=nacos` 和指向 0600 文件的 `NACOS_ADMIN_PASSWORD_FILE`。工具先登录，仅对随包地址 `nacos:8848` 调用首次设置接口，不能重置已有密码。确保运行账号已可读取快照。全新安装可在发布前创建缺失的业务 namespace。外部 Nacos 请事先配置管理员与运行账号权限。

审批文件为 0600 JSON，字段为 plan、owner、action（middleware-apply、db-apply 或 nacos-apply）、operator、reference、expiresUnix 和 backup。backup 填可恢复快照或核实的空库备份引用。Nacos 另填布尔值 exclusiveWindow 并在目标侧实际协调独占。也可使用终端确认。审批依据与步骤结果分别位于 state/authorizations 和 releases/<记录>/。中断先回读现场。部分 DDL 需由 DBA 对照历史、结构与备份修复，重新预览并授权登记实际结果。应用回退保留数据库和账本的真实位点。

各库优先取 DB_<服务大写>_ADMIN_USERNAME 与 DB_<服务大写>_ADMIN_PASSWORD_FILE，其次取 DB_ADMIN_USERNAME / DB_ADMIN_PASSWORD_FILE，最后取运行凭据。Nacos 可覆盖 NACOS_ADMIN_USERNAME / NACOS_ADMIN_PASSWORD_FILE。维护工具使用实例网络。数据库账号须能读取目标库的完整结构。写入还需要建库（仅库不存在时）、建表、迁移、种子及历史权限。

## 审计库

CENTRAL 使用独立库，默认 `ingot_audit`。使用已有 `DB_ADMIN_USERNAME` 和 `DB_ADMIN_PASSWORD_FILE`，也可以按库提供 `DB_AUDIT_ADMIN_USERNAME` 和 `DB_AUDIT_ADMIN_PASSWORD_FILE`。维护账号需要整库核验权限，首次安装还需建库、建表和写入历史的权限。核对 MySQL 连接和证书信任，审计 JDBC 默认启用 TLS，可通过既有 `MYSQL_SSL` 选择与现场一致的设置。

采用 Setup 自动生成账号的加密交付时，初装还需建用户和授权权限。工具只在新库初装时创建该随机账号，授予 `audit_event` 的 SELECT、INSERT、UPDATE、DELETE。已有账号不会重置密码或自动追加权限。外置配置、接管账号或 DBA 代办时，事先准备独立运行账号和相同表权限。直接 Compose 或 Swarm 部署前须完成数据库及 Nacos 准备。

## 账号、账本和业务交接

IAM 初装前，将环境负责人独立交接的每实例一次性平台口令放入受限文件，在 deploy.env 设置 INITIAL_PLATFORM_PASSWORD_FILE。目标端生成 BCrypt 种子并要求首次改密。已有账号保留原密码。两端 OAuth 客户端的 ID、scope 和回调 URI 取本实例的 in-bff-apps.yml。

单机初装与 `ledger apply` 共用验包后的 `services/runtime_env.py`，先读取 `common.env`，再读取 `auth.env`。保留 Setup 生成的引号和转义，勿手工删改受保护配置。MySQL 口令含特殊字符时，旧版账本工具可能把引号当作口令的一部分。请成套重建部署工具与交付包。遇到中断先按交付清单核对所选库的历史、Nacos 回读和账本模式，按原部署记录续办。账本已为 REQUIRED 时保留现状，不重复初始化。

在相关数据库和 Nacos 就绪后，空账本可以由 `./deploy.sh ledger apply` 使用本包已校验的 Auth 镜像执行 initialize 和 promote。也可以由安全负责人按下面的命令自行执行。独立 env-file 提供 LEDGER_STORAGE_MODE、LEDGER_JDBC_URL、LEDGER_JDBC_USER、LEDGER_JDBC_PASSWORD、LEDGER_ENCRYPTION_KEYS、LEDGER_CURRENT_KEY_ID、LEDGER_INDEX_KEY 和 LEDGER_INCARNATION。核对目标、UTC 连接参数、存储拓扑和运行配置。账本维护优先使用 Auth 运行变量 `INGOT_SECURITY_LEDGER_STORAGE_MODE`，再读取服务和公共快照。已有账本沿用既有 incarnation 与历史密钥。账本一旦 REQUIRED，不能用本命令清空。恢复条件见随包 docs/ledger.md。

~~~bash
docker run --rm --pull=never --network "$INSTANCE_NETWORK" --env-file "$PRIVATE_LEDGER_ENV" \
  --entrypoint java "$VERIFIED_AUTH_IMAGE_ID" \
  -Dloader.main=com.ingot.cloud.auth.ledger.LedgerAdministration -cp app.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher initialize
~~~

IAM 或 Member 使用受保护配置时，按目标机手册检查本服务的只读文件挂载和历史数据读取。核对登录名查重、完整手机号和后四位查询。换钥后核对旧数据可读、新数据可写、索引仍匹配。不要在回执中附密钥、个人数据或完整环境输出。

按目标机手册提交外部核验回执。将候选记录中的 frontend/platform、frontend/tenant 和 frontend/proxy 交给站点维护方，配套发布域名、TLS 信任和两端同源 /api、/login/ 路由。前端构建只注入本实例核验过的清单根及最低世代。将快照中标准 Base64 编码的 P-256 SPKI 解码为 DER，核对指纹后按无填充 Base64url 编码到前端信任配置。单端变更同时核对另一端及后端兼容性。通过正式管理入口使用初始平台账号登录并改密，创建演练租户及测试账号，再分别验登录、受保护资源和注销。全部必需项通过后提交验收回执，current 原子切换。

## DBA 或配置平台执行

DBA 先核对物理库的 server_uuid、选定库名及备份。按 db-plan.json 核对 initial-v1 的文件序列和摘要、databases/contracts/<模块>.json 的前后结构，再在同一物理库执行。库内历史的建表定义随包位于 databases/history.sql。外部执行须持有与发布工具相同的 MySQL 命名锁，锁名为 ingot-db- 加小写库名的规范 JSON 字符串（UTF-8）的 SHA-256 前 48 位。先登记 running，再执行并比对完整结构及种子，最后登记 verified、UTC 完成时间、部署/计划 ID、授权引用、source=external 和复验依据。已有完整库可由 DBA 执行迁移后交给 db apply 复验登记。共享物理库按模块依次核验，前一步改变现场时重新预览并审批余项。

Nacos 管理员可按相同 namespace、Group、Data ID 在配置平台备份原值，发布后独立读取内容，核对 UTF-8 字节 SHA-256 及 yaml 类型。目标工具能读取现场时会复查，已经生效的步骤直接跳过。若外部接口或读取权限不可用，计划会列出 external。将独立执行报告挂在本次审批文件的 external.<服务> 下，填写计划给出的 target、verified（逐项对应计划 steps.external）、executor、readback（复验报告引用）、backup、expiresUnix。数据库另填实际 serverUuid 和 schemaHistory（库内历史查询记录引用）。审批人核实报告来源、目标与实际备份后再签发。每次恢复会重试现场读取。已观察到的结构冲突、摘要不符及配置漂移必须先处理现场。

发布机可用 python3 deploy/release/database/refresh.py --check 验证当前结构契约，需要本地已准备好的 MySQL 镜像。测试实例与工具支持的 Nacos 管理接口见 [Nacos 3 管理 API](https://nacos.io/en/docs/latest/manual/admin/admin-api/)。初始平台账号用户名是 `platform`，定义在随包 `databases/init/iam.sql`。口令通过 `INITIAL_PLATFORM_PASSWORD_FILE` 交接，不写进 SQL。
