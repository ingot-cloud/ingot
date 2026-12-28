# 数据库初始化与框架建表脚本

Setup 统一准备 IAM 与 Member 的[数据库字段密钥环](../docs/guides/deployment/FIELD-CRYPTO.md)。新库默认 SM4GCM，可选 AES256GCM。Init 先检查，开启自动备份后两份文件随环境一并加密归档。TEST、PROD 启用加密随包交付后，单机部署会自动安装并按服务只读挂载。

空库初装按[初始化序列](init/sequence.json)和[审计模式](../services-env/README.md#可选审计服务)选库。`LOCAL` 和 `OFF` 准备 IAM、Auth、Member、Security、File，`CENTRAL` 全量初装另含 [Audit](init/audit.sql)。DEV 初始化和交付插件共用这套脚本，目标库由执行器创建并选中。平台口令和两个 BFF 客户端的 ID、回调、scope 由执行器写入会话变量。已有库的结构变化仍走各自的 `migrations`，不要重复执行初装文件。

初装前可在仓库根目录运行 `python3 deploy/release/database/refresh.py --check` 核对全部六份结构契约（含可选审计库）。程序使用本地 MySQL 8.4 镜像启动临时无网络实例。修改 File 初装 SQL 后，使用 `--database file` 单独生成 [File 结构契约](../deploy/release/database/file.json)，审查来源与表结构变化后再核对全部契约。指纹更新不执行存量库迁移。

[ingot_iam.sql](ingot_iam.sql) 仍会删除并重建固定库名 `ingot_iam`，只用于明确要清空该库的手工重建。默认 platform/11111111，首次登录强制改密。空库初装文件本身不保存口令；DEV 未填写平台口令时，执行器才使用这个默认值。

框架表以`fw_<能力域>_`标识所属能力，IAM自有表以`iam_`标识。建表定义由实际执行SQL的library维护。数据库位置由消费服务的DataSource决定：同一框架表可以分别存在于IAM和Member自己的库中，不代表有一个统一的framework数据库。

## 依赖库与脚本对应关系

| 引用的library | 建表脚本 | 表 | 部署到哪里 |
|---|---|---|---|
| ingot-security-account-adapter | [schema.sql](../ingot-framework/ingot-security/ingot-security-account/ingot-security-account-adapter/src/main/resources/sql/ingot-security-account-adapter/schema.sql) | fw_security_account_lock_state | 使用MySQL账号锁定适配器的服务库；当前IAM、Member |
| ingot-security-credential-data | [schema.sql](../ingot-framework/ingot-security/ingot-security-credential-data/src/main/resources/sql/ingot-security-credential-data/schema.sql) | fw_security_password_history | IAM 密码历史 |
| ingot-security-credential-data-legacy | [legacy-expiration.sql](../ingot-framework/ingot-security/ingot-security-credential-data/src/main/resources/sql/ingot-security-credential-data/legacy-expiration.sql) | fw_security_password_expiration | 独立旧实现和存量回退，IAM 首装不加载 |
| ingot-security-event-store-mysql | [schema.sql](../ingot-framework/ingot-security/ingot-security-event-store-mysql/src/main/resources/sql/ingot-security-event-store-mysql/schema.sql) | fw_security_event | 装配MySQL事件Store的服务库；当前IAM、Member、Security |
| ingot-id | [schema.sql](../ingot-framework/ingot-id/src/main/resources/sql/ingot-id/schema.sql) | fw_id_leaf_alloc | 存在DataSource并自动装配BizGenerator的服务库；当前IAM、Member |
| ingot-audit | [outbox.sql](../databases/audit/outbox.sql) | fw_audit_outbox | IAM、File 各自的业务库，集中模式使用 |
| ingot-file-client | [file-binding.sql](../ingot-framework/ingot-file-client/src/main/resources/file-binding.sql) | fw_file_operation、fw_file_binding、fw_file_reference、fw_file_outbox、fw_file_source_request、fw_file_nonce | IAM、Member 各自的业务库 |

以上脚本随library打包在各自的`classpath:sql/<module>/schema.sql`（例如`sql/ingot-security-account-adapter/schema.sql`），源码路径也可直接执行。它们只按`IF NOT EXISTS`建表并设置UTC，不创建/删除数据库、不执行USE、不删除旧表、不写入样例账号或运行记录。已经存在的表不会被自动改名或升级。

独立接入某个library时，在消费服务的数据库执行对应脚本，例如：

```sh
mysql --host=127.0.0.1 --user=root --password --database=your_service_db < ingot-framework/ingot-security/ingot-security-account/ingot-security-account-adapter/src/main/resources/sql/ingot-security-account-adapter/schema.sql
```

不只检查直接依赖，也要检查传递依赖和实际装配：account-adapter会传递引入MySQL事件Store。密码策略/凭证核心库本身不等于credential-data，只有引用数据实现才需要其两张表。ingot-id在存在DataSource且未替换BizGenerator时会自动初始化Leaf，即使主要使用雪花ID，也需要号段表。上传暂存由 File 独立管理，IAM 和 Member 只保留业务绑定与事件。

## 已有服务初始化入口

| 服务 | 空库初装 | 已包含的框架表 |
|---|---|---|
| IAM | [init/iam.sql](init/iam.sql) | 账号锁定、密码历史/过期、安全事件、Leaf、文件凭证与事件 |
| Member | [init/member.sql](init/member.sql) | 账号锁定、安全事件、Leaf、文件凭证与事件 |
| Audit（仅 CENTRAL） | [init/audit.sql](init/audit.sql) | 集中事件与归档，只在独立审计库执行 |
| File | [init/file.sql](init/file.sql) | 独立文件元数据、上传、引用、派生、事件、下载凭据、导出预留及私有导入文件到期记录 |
| Security | [init/security.sql](init/security.sql) | MySQL安全事件表 |
| Auth | [init/auth.sql](init/auth.sql) | OAuth注册客户端由Auth自有JDBC仓储维护，属于宿主表，不是上述框架共享表 |

各初装文件都在执行器已经选定的库中使用。不要把所有服务的表放进 IAM 库。使用这些入口后，不需要再逐份执行已包含的 library 脚本。Auth 账本表、IAM 已登记的增量仍在初装后按 migrations 执行。

框架DDL唯一来源和服务投影记录在[framework-tables.json](framework-tables.json)。维护命令：

```sh
python3 tools/iam/generate_database.py
python3 tools/iam/generate_framework_databases.py
python3 tools/iam/generate_framework_databases.py --check
python3 tools/iam/generate_database.py --check
```

共享表定义不在服务初装文件中独立维护；生成器从 library 同步到 `init/member.sql`、`init/security.sql` 和 `init/file.sql`。这三份文件的自有表和正式种子直接在文件里维护。IAM 修改 `databases/iam/` 后重新生成 `init/iam.sql`。Auth 直接维护 `init/auth.sql`。旧导出在 [archive/exports](archive/exports/README.md)，不参与初装。

## 不需要额外关系库表的依赖

- security-account-core、security-credential、security-recording提供核心用例/契约；数据库实现见上表，不能仅因引用核心库就自动安装全部共享表。
- event-store-log写日志；event-transport-feign上报远端；Redis相关实现使用Redis，不需要在本地创建fw_security_event。
- ingot-download要求宿主实现DownloadTaskStore。IAM的适配器使用iam_download_task，随IAM初始化；其他宿主按自己的存储实现建表，框架不硬编码统一表名。
- ingot-social-common/wechat通过SocialDetailsProvider读取宿主配置。IAM的iam_social_config和iam_account_social_binding属于IAM自有存储；Member的member_social_details和member_user_social属于Member。
- ingot-dict-client通过字典查询端口/远端API消费字典，不自带字典数据库。IAM的iam_dictionary支持平台、租户和应用作用域。
- authorization-server的当前授权及consent实现使用Redis；OAuth客户端表由Auth的RegisteredClientRepository宿主实现负责，不额外创建oauth2_authorization或consent表。
- XXL Job、Nacos等中间件有自己的数据库和安装脚本，属于中间件部署，不属于消费业务库的library表。

## 历史脚本与升级边界

原顶层 `databases/migrations/` 的 Core/PMS、Member 和 Security 升级及回滚 SQL 已移至[历史迁移归档](archive/migrations/README.md)。当前空库初装按上面的 `init/` 入口执行。归档 SQL 和旧版 [ingot_core.sql](archive/exports/ingot_core.sql) 对应各自的历史版本。

IAM 旧库补丁和离线演练结构分别见 [iam/migrations](iam/migrations/README.md) 和[可选历史 DDL](iam/legacy/README.md)。旧补丁只适用于匹配的库结构，保留现有数据并升级到新表名须单独设计迁移。

本轮不创建兼容旧表名的视图或双写。首次部署需同步使用匹配的新版本应用和初始化文件；已有旧名表不会因为library脚本的IF NOT EXISTS而自动转换。

## 审计升级与回退

新环境执行 [Setup、Check 和 Init](../services-env/README.md#可选审计服务)。IAM 和 File 初装包含共享待发表，只有 CENTRAL 使用。已部署环境先停写和暂停归档，备份后执行下表中尚未完成的步骤。使用发生错误即停止的客户端，执行前核对当前库名。

| 目标库 | 存量升级 | 回退时的保护 |
| --- | --- | --- |
| IAM | [041 基线](iam/migrations/041_platform_audit_retention.sql) 后执行 [042 分域保留](iam/migrations/042_tenant_audit_retention.sql)，再执行 [待发表](audit/outbox.sql) | [042 回退](iam/migrations/042_tenant_audit_retention.rollback.sql) 有租户归档时由约束拒绝，先按数据保留要求处置 |
| File | [001 基线](file/migrations/001_audit_retention.sql) 后执行同一份 [待发表](audit/outbox.sql) | 与 IAM 一样保留未投递事件 |
| Audit | 仅 CENTRAL。可用 Init 单独准备。手工建库时执行 [事件表](init/audit.sql)，复用初装定义 | 停止中心，保留库表与历史记录 |

切回 LOCAL 或 OFF 无需删表。需要撤销空表时，在确认所有实例停写后分别使用 [待发表回退](audit/outbox.rollback.sql) 和 [中心表回退](audit/center.rollback.sql)，非空时脚本拒绝执行。审计不自动跨库迁移。旧库的历史记录仍需按原计划管理。

### 统一平台审计菜单

既有 IAM 库在 042 之后，先发布支持文件操作者解析的 IAM、BFF 和支持单来源的管理台，再执行 [043 统一审计菜单](iam/migrations/043_unified_audit_menu.sql)。平台治理或文件审计有任一读取权限即可进入，操作权限和历史日志不变。刷新登录会话加载新菜单。新装库已包含该布局。旧版管理台回退前，既有升级库先执行 [043 回退](iam/migrations/043_unified_audit_menu.rollback.sql) 恢复独立入口。

### 组织操作审计

空库初装和手工重建均预设“安全与合规 → 组织操作审计”。已有库按 [044 升级说明](iam/migrations/README.md#044-组织操作审计) 更新原租户菜单、资源与查看操作的默认名称。路由、权限码和可查记录范围不变。
