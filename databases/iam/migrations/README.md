# IAM 已有库升级补丁

原databases/iam根目录的007–011保留文件名迁入本目录；新建库使用001–006及manifest，不能把本目录全部执行。下表仅说明已有库何时需要补齐，实际执行仍由运维明确选择目标库。

| 文件 | 执行前提 | 新建库对应来源 |
|---|---|---|
| [046_account_grace.sql](046_account_grace.sql) | 完成 045，按 [P2 手册](../../../tools/iam/password-grace.md) 先扩展再对账。保留旧表和索引。 | 001 和密码历史 schema |
| 045_account_security.sql | 已有 039 和框架锁状态、凭据表，见 [045 升级说明](#045-账号安全)。 | 框架 schema |
| 044_tenant_operation_audit.sql | 租户审计仍使用“组织授权审计”预设名称。见 [044 升级说明](#044-组织操作审计)。 | 006 |
| 040_jwt_key_management.sql | 平台安全中心已有根菜单时，在已选中的 IAM 库增补 JWT 密钥只读菜单和三项操作。可重复执行，已有角色按需发布新版本。回退时禁用菜单和操作，保留授权与审计记录。 | 006 |
| 007_member_export.sql | 还没有iam_member_export表；一次建表。 | 004 |
| 029_member_workbook.sql | 还没有iam_member_workbook表；一次建表。 | 004 |
| 030_download_task.sql | 还没有iam_download_task表；一次建表，回退用030_download_task.rollback.sql。 | 004 |
| 031_department_workbook.sql | 还没有iam_department_workbook表或department:export操作；一次建表并补操作与治理模板授权，回退用031_department_workbook.rollback.sql。 | 004/006 |
| 008_platform_accounts_menu.sql | 历史目录缺少全局账号菜单；按该补丁原菜单约定补齐。 | 006正式菜单 |
| 009_tenant_plan.sql | iam_tenant尚无plan_id列；一次ALTER。 | 001 |
| 010_assignment_audit_index.sql | 分配审计索引缺失；重复执行会检查并跳过。 | 004 |
| 032_authorization_audit_cursor_index.sql | 授权审计缺少按操作者、按对象的租户时间索引；在线新增，重复执行会检查并跳过，回退用032_authorization_audit_cursor_index.rollback.sql。须先于IAM游标分页版本执行。 | 004 |
| 033_remove_directory_browse.sql | 已有库仍有普通通讯录菜单、directory/directory-policy/policy 资源或 DIRECTORY 策略检查；按编码删除并收紧检查，可重复执行。新建库使用004/006，不执行本补丁。 | 004/006 |
| 034_resource_field_policy.sql | 已有库的字段策略仍是一租户一行并带场景列；按租户成员回填资源、去掉场景，并把菜单改为字段策略。可重复执行。新建库使用002/004/006，不执行本补丁。 | 002/004/006 |
| 035_tenant_workbench_first.sql | 租户工作台仍在一级导航末尾；仅将工作台根目录排序设为0并递增版本，可重复执行。完成后重新加载菜单；回退时恢复留存的原sort_order并递增当前version。 | 006 |
| 036_member_platform_application.sql | 新增 App 用户管理应用、三资源、二十操作及菜单。停写备份并在执行脚本的连接中选中 IAM 库，见 [036 执行方式](#036-app-用户管理应用)。完成后同批发布 IAM、Member 和平台前端并刷新授权与路由缓存。回退执行对应 rollback SQL，保留授权引用。 | 006 |
| 037_tenant_assignment_list_index.sql | 执行脚本的连接选中 IAM 库。在发布分配列表后端前在线添加覆盖索引，支持重复执行。回退用 037_tenant_assignment_list_index.rollback.sql，保留分配数据。 | 003 |
| 038_social_config_global_scope.sql | 已有 IAM 库的社会化配置租户列为非空。先放开列约束，再部署新 IAM，保留现有记录。见 [038 执行方式](#038-平台全局社会化配置)。 | 005 |
| 011_delegation_duration_mode.sql | 委派表仍是旧LIMITED结构、尚无assignment_duration_mode列；一次ALTER。 | 003 |
| 015_menu_advanced_configuration.sql | iam_menu 尚无 hidden/is_cache/props/route_params 列；一次 ALTER，保留现有数据。 | 002 |
| 014_platform_member_contacts.sql | 平台成员尚无phone/email列；停IAM写入后一次增加并从账号回填，后续不再同步。 | 001 |
| 016_field_access_control.sql | 资源仍有sortable/缺mask、角色字段与FIELD默认版本仍为旧JSON，或租户策略缺operation_rules；保留数据并转换，支持重跑。 | 002/004/006 |
| 017_role_revision_application.sql | 角色版本缺名称、备注、独立元数据锁，或缺持久版本应用任务表；只增加列、表及索引，支持重跑。 | 002/003/004 |
| 018_authorization_audit_menu.sql | 两域授权审计菜单仍使用旧名称；仅调整名称，可重复执行。 | 006 |
| 020_platform_capability_completion.sql | 平台能力补齐：新增安全应用、迁移六资源十六操作及八个页面，保留 ID/固定授权；先停写备份。 | 006 |
| 021_tenant_live_authorization.sql | 当前角色授权结构扩展；仅已有库。 | 002/003 |
| 022_tenant_live_authorization_constraints.sql | 当前角色分配约束；正转换成功后安装。 | 003 |
| 024_department_leaders.sql | 新增负责人关系及独立维护操作；不回填角色或分配。 | 001/006 |
| 023_tenant_members_departments_menus.sql | 组织管理下「成员与部门」收成目录，下面挂「成员」「部门」两个子页面；重挂父级、补菜单与操作关联。 | 006 |
| 019_root_menu_icons.sql | 正式应用一级目录的icon为空；仅补齐空图标，可重复执行并保留自定义图标。 | 006 |

014执行顺序为迁移→后端→前端；仅用于缺少两列的已有库，不能重复执行或用于新建库。DDL自动提交；若在DDL后中断，保持服务停止，确认列已新增后单独完成脚本回填语句。回退应用前冻结平台成员联系资料编辑，保留新增列和备份，不将独立联系资料写回账号。已有库禁止用完整初始化SQL替代迁移。

保留原补丁语义，不将不同库状态下的ALTER拼成统一升级。011发布顺序仍为DDL→全部IAM节点→前端，回退前处理UNLIMITED委派和长期分配。

补目录/菜单可按最新006执行，但不会向已有固定治理版本追加新操作；新增治理操作通过显式发布、分配新版本获得。业务数据和授权配置不通过完整ingot_iam.sql重建。

## 036 App 用户管理应用

默认 IAM 库名为 `ingot_iam`。部署若自定义了 IAM 数据源库名，使用实际库名。停写备份后，从仓库根目录执行完整脚本。

```sh
mysql --default-character-set=utf8mb4 --database=ingot_iam < databases/iam/migrations/036_member_platform_application.sql
```

使用图形客户端时，在执行文件的连接中选择 IAM 库，或在文件首行加入 `USE ingot_iam;`。用 `SELECT DATABASE();` 核对目标库，返回 `NULL` 时首个 `DROP PROCEDURE` 会报 1046。选中目标库后从头执行。预演在同一连接先执行 `SET @iam_member_dry_run=TRUE;`，同一连接正式重跑前设置为 `FALSE`。

## 038 平台全局社会化配置

备份并在维护窗口中显式选定已有 IAM 库。用 `SHOW CREATE TABLE iam_social_config` 核对现有结构，租户列须为原版 `bigint unsigned NOT NULL` 或已升级的同类型可空列。发现其他结构漂移时先停止升级并核对。然后执行：

```sh
mysql --default-character-set=utf8mb4 --database=ingot_iam < databases/iam/migrations/038_social_config_global_scope.sql
```

DDL 自动提交，仅放开列约束，可重复执行。先执行增量，再发布 IAM。现有非空租户值不变，新建的平台全局配置保存为 NULL。应用回退时保留可空列。若还需恢复非空约束，先在停写状态下确认没有 NULL 记录；若已有全局配置，保留该列约束以保留记录。新库直接使用正式初始化文件。

## 平台字段模型直接替换

平台资源字段策略专用012/013迁移已删除。框架尚未投产，不保留旧平台模型运行时兼容。新建库使用最新权威DDL及正式初始化；本次用户明确要求保留既有数据时，使用下述016离线转换公共字段契约。上述其他补丁不受此决策影响。

015 发布顺序：增量 DDL → IAM 节点 → 管理台。已有路径不改写，旧菜单默认不隐藏、不缓存、不透传；回退应用时保留新增列。该脚本仅执行一次，不用于新建库。

## 016 公共字段契约升级

本次用户要求保留已有测试身份及授权数据，新增离线契约转换；不恢复012/013专用模型，不增加旧协议运行时兼容。006的已有记录仍然跳过，不能替代016。

停止全部IAM节点及其他目标库写入，备份整个所选IAM库，停机至少30秒使字段分层缓存到期。确认库名后执行（连接凭证按本机配置提供；不要使用`--force`忽略SQL错误）：

```sh
mysql --default-character-set=utf8mb4 --database=ingot_iam < databases/iam/migrations/016_field_access_control.sql
```

该脚本不写死库名、不执行006、不删除业务身份或分配、不追加操作授权；需要CREATE ROUTINE、ALTER、CREATE及DML权限。它将资源sortable移除并补PHONE/EMAIL/ALL脱敏、补平台只读时间能力，转换所有角色固定版本及所有FIELD默认版本，补operation_rules并移除旧editable列/约束。保持可见性、角色ID/版本ID/固定版本引用、原角色操作范围及租户隐私目标规则。既有自定义角色不自动获得新时间字段权限，原MASKED字段的不可编辑保持关闭；筛选由原目录声明、实际绑定及完整查询范围FULL门禁继续约束。

原租户编辑规则的目标范围与新版全局操作规则不能完全等价。仅原FULL/可编辑且目标为ALL或空范围的MANAGEMENT规则允许迁移为UPDATE可编辑，其他规则对同一查看者关闭编辑；不从行级规则新增CREATE授权。原查看者成员/部门及下级标志完整转换。原规则与转换结果留存于`iam_field_access_016_legacy_rule`，执行结果第二个结果集列出需要重新配置的有限目标规则；管理员在新字段策略页面审核后再调整。DIRECTORY可见性保留且不转编辑授权。

同批部署新IAM、SDK消费服务及前端，迁移完成后启动全部节点，再验证资源列表、成员context、角色读取及租户策略保存。SQL直接转换冻结版本的数据格式，停机期间完成，不能一边运行旧节点一边迁移。重复执行不改已有新JSON、不重复追加操作规则；留档表验收前保留。

数据转换处于一个事务内，异常会回滚；DDL会自动提交，不能整体ROLLBACK。中断时保持服务停止，修正原因后完整重跑；整体回退需要恢复迁移前数据库备份并回退整批应用。不要用`ingot_iam.sql`回退，它会重建并清空业务表。

隔离验证：`python3 databases/iam/test_field_access_migration.py`，只使用自动清理且不联网的MySQL容器，不连接已有库。

## 017 角色版本信息与批量应用

适用于已完成现有 IAM 契约升级的库，MySQL 8.0.16 及以上。备份并明确选择目标库后执行；连接凭证使用本机配置，不用 `--force` 忽略错误：

```sh
mysql --default-character-set=utf8mb4 --database=ingot_iam < databases/iam/migrations/017_role_revision_application.sql
```

脚本需要 CREATE ROUTINE、ALTER、CREATE 权限，增加 `iam_role_revision.version_name/remark/metadata_version`、分配查询索引及 `iam_role_application_task/item`。历史权限 JSON、角色和版本 ID、系统版本号、分配和范围不改写；未命名版本继续显示 vN。DDL 自动提交，中断后修正原因再完整重跑。006 是目录初始化，不能补齐这里的表结构。新建库使用 `databases/init/iam.sql`，或在明确要清空固定库名时使用生成的 `ingot_iam.sql`，不再执行此补丁。

发布顺序为数据库增量 → 全部后端节点 → 前端。不要在旧表结构上先启动新后端。新接口沿用现有角色更新和分配升级资格，不需要向治理角色自动追加操作授权。

回退前先停止新任务确认入口，并在所有 IAM 节点设置 `ingot.iam.role-applications.worker-enabled=false`，重启配置生效后确认旧进程全部退出、当前批次事务已结束。由运维在备份后将剩余 RUNNING 任务标记 PAUSED，清除租约并递增任务乐观锁；记录回退原因，保留已提交明细、所有新增表列及审计，然后回退应用。关闭浏览器不会停止任务，不得依赖租约到期代替停止全部领取器。需要恢复已经完成的授权调整时，使用新应用流程选择原固定版本与范围，不直接修改历史版本或删除任务记录。

隔离验证：`python3 databases/iam/test_role_revision_application_migration.py`。测试使用自动清理、无网络的 MySQL 8.4 容器，验证重复迁移保留数据以及同一角色最多一个 RUNNING 任务；不连接现有库。


## 018 授权审计菜单名称

`018_authorization_audit_menu.sql` 将平台和组织的同一授权审计菜单名称改为“授权审计”，可重复执行。仅更新限定应用与路由的 name，不改权限、路径或历史审计，无结构迁移。新库种子已包含新名称。按目标库执行该脚本后重新 bootstrap/登录加载菜单；回退名称可分别恢复平台“事件与审计”及租户“审计”。审计格式兼容由新后端读取和写入代码完成，无需修改历史记录。

## 019 一级目录 Iconify 图标

适用于 `iam-platform`、`iam-tenant`、`platform:develop` 三个正式应用的9个一级目录。按应用编码、路由名、`parent_id IS NULL` 与 `kind = 'DIRECTORY'` 定位，只填充NULL、空字符串或纯空格的icon，保留已有图标、子菜单、其他应用、路径及权限关联。实际补齐的菜单version递增一次，重复执行无额外修改。图标均来自两管理台已离线打包的ep集合。

确认目标库并留存目标菜单原始icon/version后执行：

```sh
mysql --default-character-set=utf8mb4 --database=ingot_iam < databases/iam/migrations/019_root_menu_icons.sql
```

完成后重新bootstrap或登录加载菜单。需要回退时按菜单ID恢复留存的原始icon，并递增当前version；不重建数据库。新建库使用最新006或完整初始化文件，已有库不能用完整初始化文件代替本补齐脚本。定向隔离验证使用 `python3 databases/iam/test_bootstrap_seed.py BootstrapSeedTest.test_root_menu_icons BootstrapSeedTest.test_root_menu_icon_patch_is_scoped_and_preserves_custom_icons`。


## 020 平台能力与页面归属

本补丁仅用于已有 IAM 库；新库使用最新001–006或初始化 bundle，不重放所有补丁。停止所有写入并完整备份目标库，禁止 mysql --force。脚本输出页面新增/迁移清单及资源移动 ID；应用域、重复资源、路径/注册键冲突、未知操作、跨应用自定义菜单关联会 SIGNAL，整笔业务更新回滚。临时外键桥接不关闭检查，普通角色与固定版本不变。

先用同一脚本预演（事务最后回滚），再检查清单执行：

```sh
{ printf 'SET @iam_capability_dry_run=TRUE;\n'; cat databases/iam/migrations/020_platform_capability_completion.sql; } | mysql --default-character-set=utf8mb4 --database=ingot_iam
mysql --default-character-set=utf8mb4 --database=ingot_iam < databases/iam/migrations/020_platform_capability_completion.sql
```

直接切换新 URL，不注册旧入口。发布顺序：备份停写→补丁→同批部署 IAM/Security/两管理台→广播授权失效、至少等待30秒并重新 bootstrap。回滚停止新版写入，按备份和输出 ID 恢复目录及菜单操作关联并回退应用，不重建库、不改历史角色版本；升级后已新增业务写入时先审查备份恢复范围。

隔离验证：`python3 databases/iam/test_capability_migration.py`，使用无网络自动清理 MySQL 容器，不访问现有库。脚本由 `tools/iam/generate_database.py` 生成；`--check` 同时检查种子、迁移和 bundle。

## 023 成员与部门拆为目录下的两个子页面

适用于已有「成员与部门」单页菜单的 IAM 库，也兼容曾把「成员」「部门」直接挂在组织管理下的中间态。新增目录 `org.iam.members.root`（`view_path=layout.simple`），把 `org.iam.members` 收成「成员」、补齐 `org.iam.departments`「部门」，并改挂到该目录下。目录绑定 `member:read` 与 `department:read`，成员页只保留 `member:read`。用户组、组织设置仍挂在组织管理下，排序回到 2、3。按应用编码和路由名定位，不改已有菜单主键。可重复执行。

确认目标库并留存目标菜单后执行：

```sh
mysql --default-character-set=utf8mb4 --database=ingot_iam < databases/iam/migrations/023_tenant_members_departments_menus.sql
```

完成后重新 bootstrap 或登录加载菜单。新建库使用最新 006 或完整初始化文件，已有库不能用完整初始化文件代替本补齐脚本。回退时按菜单 ID 恢复原名称、父级、排序与 `iam_menu_action`，并删除部门页与「成员与部门」目录。

## 025 组织成员选择器姓名搜索能力

仅将 `iam-tenant/member` 目录中 `displayName.filterable` 补为 true，并在实际变化时递增资源版本；按字段 key 定位，不依赖 JSON 数组顺序，可重复执行。不改通讯录、平台资源、角色/分配、历史默认策略版本或租户字段规则。该值是已接入能力上限，普通用户仍需字段策略允许筛选且整个查询范围内姓名完整可见。真实拥有者也受平台显式操作上限限制。

已有库执行 `025_member_picker_name_filter.sql`，与含 `OrganizationMemberNameFilter` 执行清单的后端同批部署；广播既有配置失效或等待最长元数据缓存窗口后验证。未补齐目录或清单时继续拒绝姓名筛选。新库使用最新006/bundle。回退应用时可保留目录能力，由旧清单继续收紧；若回退目录，将该字段 filterable 恢复备份值并递增资源版本。不要重建现有库，也不要通过删除字段筛选门禁解决403。

## 026 字段说明升级

`026_schema_comments.sql`只补齐或完善63张表的中文COMMENT。脚本及`026_schema_comments_baseline.json`固定在027/028之前的版本，生成入口只校验其摘要，不按最新DDL重写。完整保留该版本的类型、可空性、默认值、生成表达式、自增属性及约束。框架共库表仍归各框架模块所有。

先完成目标库到026基线的既有升级（尚未执行027/028），备份后选择维护窗口、停止写入并禁止并行DDL。使用mysql客户端可读取的连接配置文件；不要把口令放入命令行或报告。下面的数据库名只是明确选库的示例：

```sh
# 全部表只读结构核对，不创建任何数据库、不执行ALTER
python3 tools/iam/schema_comments.py --database ingot_iam --defaults-file /absolute/path/mysql-client.cnf
# 同样先完成全量核对，再执行注释ALTER
python3 tools/iam/schema_comments.py --database ingot_iam --defaults-file /absolute/path/mysql-client.cnf --apply
```

026预检读取SHOW CREATE，对比固定历史基线；当前最新结构另保存在schema_structure.json，不参与026匹配。历史脚本摘要不匹配时拒绝运行。预检仅忽略COMMENT、自增高水位、无语义的约束排序，以及MySQL MODIFY后ASCII检查常量的等价字符集引导符（_utf8mb4/_ascii）；不忽略列字符集、COLLATE、非ASCII文字或表达式变化。缺表、缺列、类型/默认/生成列/约束/索引漂移或历史脚本摘要不匹配时，在任何ALTER之前退出。不会自动补结构，不操作清单外表，不依赖默认数据库，不关闭外键。已在隔离MySQL 8.0.44和8.4验证。其他MySQL版本产生的未识别结构差异也保守拒绝，需先在对应隔离版本核对，不能跳过预检。

MySQL DDL不具备整批事务回滚，ALTER可能等待元数据锁；失败后按错误处理再重跑，不使用`--force`。已完成的注释不影响应用回退；如需恢复旧注释，应从先前版本权威源在隔离库生成并验证专用脚本，禁止重建目标表。

开发期刷新结构快照使用`python3 tools/iam/refresh_schema_snapshot.py`，只启动本地已有`mysql:8.4`镜像的无网络、无端口、无卷临时容器，结束清理；它不接受实际数据库连接。正常生成和`--check`不启动MySQL。历史迁移脚本原样保留，新库依然只按manifest构建。


## 027/028 接收成员主键与密码历史索引

027为`iam_delegation_recipient_member`新增非自增id，应用统一用IAM Leaf/IdType.INPUT；保留原关系唯一键、生成列、外键及身份检查。028删除`password_history.idx_user_id`，保留原自增主键、`uk_user_sequence(user_id,sequence_number)`及`idx_created_at`。删除已通过隔离MySQL 8.0.44/8.4三态对照；合成负载及执行计划见[验证记录](../../../specs/changes/archive/2026/20261020-iam-recipient-primary-key-password-index/VALIDATION.md)，不代表生产容量测量。

新库使用最新manifest/bundle，跳过026/027/028。已有库尚未补注释时先按上一节在026基线执行026；027之后不要重放026。不要直接导入027/028或回退SQL：统一工具先核对两表完整定义及Leaf表定义，缺表、约束/类型/索引漂移、缺少iam发号标签、ID异常或号段溢出时，在任何DDL前退出。

先备份目标库，停止全部IAM节点及其他目标库写入，禁止并发DDL。连接文件须为mysql客户端可读配置，显式选库，不把口令写在命令行：

```sh
# 只读预检，不预留ID，不执行DDL
python3 tools/iam/schema_key_upgrade.py --database ingot_iam --defaults-file /absolute/path/mysql-client.cnf
# 备份并停止全部写入后执行；标志表示操作者已完成停写检查
python3 tools/iam/schema_key_upgrade.py --database ingot_iam --defaults-file /absolute/path/mysql-client.cnf --apply --writers-stopped
```

工具需目标库SHOW/SELECT、ALTER、CREATE ROUTINE/ALTER ROUTINE/EXECUTE、CREATE TEMPORARY TABLES及UPDATE权限。027先添加可空id，再锁定`biz_leaf_alloc.biz_tag='iam'`，按待填行数N原子预留`[原max_id, 原max_id+N)`，高水位与ID填充同事务提交，最后收紧非空并建立主键。仅增加iam发号高水位，不修改其他标签；空表不消费号段。新ID不是时间或业务顺序。两表业务字段及数据量不变。

MySQL DDL会自动提交，不能整体ROLLBACK；新增主键涉及重建，需按实际表量预留维护窗口。中断后保持停写，修正错误再完整重跑：工具识别原结构、可空id中间态、已完成结构及索引已删除状态；已填ID不重新分配，号段不重复消费。工具显式禁止force及自动重连。完成后重启全部新后端（丢弃旧进程发号缓存），验证委派创建/更新、跨租户拒绝、密码历史读取/覆盖/删除。无前端/API升级，不运行006重写业务授权。

**回退必须先停止全部新写入，不能只回退应用。** 旧代码不填写非自增id。完整备份后使用同一工具恢复索引、删除新增主键及id，再启动旧后端：

```sh
python3 tools/iam/schema_key_upgrade.py --database ingot_iam --defaults-file /absolute/path/mysql-client.cnf --rollback --writers-stopped
```

回退预检拒绝新增id外键引用或其他未知结构；保留原唯一键、外键、CHECK及全部关系/密码历史，**永不降低Leaf高水位**。回退可重跑，重新升级从新的高水位预留。若维护期间已有不在本方案内的DDL，先核对并制定专项处理，不能绕过预检。026注释无需随结构回退撤销。

隔离演练：`python3 tools/iam/test_schema_key_upgrade_mysql.py`；通过`IAM_SCHEMA_MYSQL_IMAGE`选择本地已有8.0.44镜像。索引验证入口`python3 tools/iam/verify_password_history_index.py --output /absolute/path/evidence.json`只启动无网络临时容器，不接受业务库连接。

## 039 安全变更持久结果

[039_security_mutation_result.sql](039_security_mutation_result.sql) 为幂等增量建表，不修改账号数据。上线前先迁移，再协调部署IAM/Auth安全账本协议；结果不确定时保留阻断和重试。兼容回滚保留该表与Auth操作记录，不提供删除表或清除阻断的回退SQL。一次性重新登录及完整验收要求见[组织切换归档变更F08-C02](../../../specs/changes/archive/2026/20261112-security-tenant-organization-switch/IAM-MUTATION-FENCE-REVIEW.md)。

## 041 平台操作审计

[升级脚本](041_platform_audit_retention.sql) 在暂停所有旧版写入时执行。脚本新建归档表和分配来源表，按旧审计回填，并更新平台审计菜单名称。请核对平台分配与来源记录的覆盖率，检查原有本人授权排除和创建人显示。已有操作记录不在升级期间删除。使用 [恢复脚本](041_platform_audit_retention.rollback.sql) 前请阅读[保留与回滚说明](../../../nacos/README.md#平台操作审计与文件日志)。

## 042 租户审计保留期限

在 041 之后执行[升级脚本](042_tenant_audit_retention.sql)。分开核对平台与租户的归档范围。仅在满足[数据保护条件](../../README.md#审计升级与回退)时执行[回退脚本](042_tenant_audit_retention.rollback.sql)。

## 043 统一平台审计菜单

在 042 之后按[发布顺序](../../README.md#统一平台审计菜单)执行[升级脚本](043_unified_audit_menu.sql)，刷新会话后在「平台操作审计」核对已授权来源。回退旧管理台前先按该说明执行[菜单回退](043_unified_audit_menu.rollback.sql)。

## 044 组织操作审计

空库使用正式种子，无需应用本补丁。已有库在 043 后，先备份 IAM 的 iam_menu、iam_resource 和 iam_action 相关记录，选中目标库执行 [044 升级](044_tenant_operation_audit.sql)，再刷新租户登录会话。

只更新 iam-tenant 下 org.iam.authorization.audit 菜单、authorization-audit 资源和 iam-tenant:authorization-audit:read 操作的原预设名称。新名称分别为“组织操作审计”“组织操作审计”“查看组织操作审计”。自定义名称、路由、授权关系与日志保持原样。只有实际改名的记录递增版本，重复执行无额外变动。

需要恢复已升级的标准名称时执行 [044 回退](044_tenant_operation_audit.rollback.sql)。若升级前已有同名定制，请对照备份仅恢复本次修改的记录。

## 045 账号安全

先核对 039、账号域策略、同名列和索引、既有超阈未锁账号及迁移窗口。按实际阈值和窗口人工核查异常行，禁止推测来源租户。先对旧 IAM 库执行 [045](./045_account_security.sql)，旧 Member 库单独执行 [001](../../member/migrations/001_pending_auto_lock.sql)。新装库已含这些结构，不重放。DDL 分步提交，失败时按实际结构续做。

切换期间暂停登录、二次确认及账号安全写入并排空在途异步通知。先让所有读取方识别待处理状态、升级 Auth 错误处理，再整体切换 IAM 写入和补偿实例。切换完成才恢复流量。禁止混跑不认识待锁状态的旧包。回退保留兼容结构与补偿能力，[回退检查](./045_account_security.rollback.sql)只读，不可通过清列、删行、伪造截止时间或清 Redis 恢复准入。尚无完成本轮验证的旧回退包时保持维护窗口，修复后再开放。

## 047 安全变更回收确认

已安装 039 的存量库核实 045 待锁引用索引和当前备份，再执行一次 [047](047_security_retention.sql)。同一个 ALTER 新增可空 UTC 微秒列 `auth_retain_until` 和 `ix_mutation_confirmed(status,auth_retain_until,id)`。先核对同名列和索引是否存在，结构不同暂停迁移。新装 001 已含这两项，无须重放 047。验证迁移前后总量和各状态分布不变，历史未确认列仍为空。不能按 created_at、原 deadline 或租约推算确认时间。

IAM 先部署确认接收端，验签后核对 Auth 实例、原请求、终态和 fence，锁内排除账号待锁引用。首次确认冻结 updated_at 作为本地确认基准，重试保持原绝对截止或延长。只有超出约定且无引用的终态可删。PREPARED、APPLYING、缺行、未确认或待锁记录不作推断。未知结果继续走原收敛流程，确认接口不创建意图。部署和暂停要求见 [Auth 保留手册](../../auth/README.md#可靠投递和保留)。回退保留扩展结构和已确认时间。

<a id="member-version-index"></a>

## 048 租户成员版本覆盖索引

初装 001 已包含。需要保留数据的已有测试库在核对 047 后的表结构、备份和建索引所需空间后，选定 IAM 库执行 [048 增量](048_member_version_index.sql)。同名同定义跳过，定义冲突时停止检查。该脚本只补索引，不写成员数据。用 `SHOW INDEX FROM iam_tenant_member` 核对 `idx_iam_tenant_member_version` 的顺序为 `tenant_id, version`。完整会话的 COUNT、SUM、MAX 保持原算法，InnoDB 的二级索引已包含主键 ID。

回退应用时可以保留该索引。确需恢复原结构时，核对备份并确认该库原先没有此索引后再执行 `ALTER TABLE iam_tenant_member DROP INDEX idx_iam_tenant_member_version`。移除会恢复原扫描开销，使用对应旧版结构指纹复验。

<a id="member-name-index"></a>

## 049 租户成员姓名覆盖索引

初装 001 已有 `idx_iam_tenant_member_name (tenant_id, display_name)`。需要保留数据的已有测试库在确认 048 后的结构、备份、建索引空间和维护窗口后，选定 IAM 库执行 [049 增量](049_member_name_index.sql)。同定义跳过，同名定义不符会失败。检查 `SHOW INDEX FROM iam_tenant_member` 中的列顺序、可见性和完整列长度，拒绝前缀截断。脚本只增加索引，成员、字段策略及角色不变。

包含搜索仍须在租户内匹配姓名，索引包含 InnoDB 主键，可减少回表。更新姓名和创建成员会增加索引维护成本。回退应用可保留索引。若确需恢复旧结构，确认旧备份无此索引并先回退应用，再执行 `ALTER TABLE iam_tenant_member DROP INDEX idx_iam_tenant_member_name`，用旧版结构指纹复验。
