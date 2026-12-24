# 数据库操作边界

先读[数据库入口与脚本归属](../../../../databases/README.md)，确认服务、实例和目标库。区分三种操作。

- 空库初装通过 Init 选择目标，使用 [初装序列](../../../../databases/init/sequence.json)中所选库的 SQL 和对应增量。CENTRAL 全选基础库时自动加入审计库，单库选择不扩展。结构已匹配则跳过，未知结构停止。TEST、PROD 初装 IAM 须提供私有平台口令。空账本按 [Auth 账本手册](../../../../databases/auth/README.md)处理初始化和提升。
- 存量库先核对现有结构、适用迁移、批准范围、备份和回滚条件。按服务 migrations 路径执行，不重复导入初装 SQL。IAM 参照[增量迁移](../../../../databases/iam/migrations/README.md)。不得以手工补写历史状态绕过校验。
- `databases/ingot_iam.sql` 会删除并重建固定库。仅用于明确要求清空该目标库的手工重建，不能作为日常初始化或故障恢复步骤。

涉及 File 时按[文件中心部署与回退](../../../../deploy/services/FILE-CENTER.md)核对独立库、IAM 与 Member 来源表、私有桶和双站代理。

在隔离实例验证空库安装、重复执行、正确版本升级、数据保留、异常结构拒绝及回滚。未实际验证的目标环境单独记录。
