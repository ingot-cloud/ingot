# 历史导出

这些文件是过去从库里导出的快照，不参与空库初装，也不要拿来覆盖现有环境。

| 文件 | 原先用途 |
|---|---|
| [ingot_auth.sql](ingot_auth.sql) | Auth 客户端表导出，含已停用的旧客户端 |
| [ingot_member.sql](ingot_member.sql) | Member 导出，含测试用户 |
| [ingot_security.sql](ingot_security.sql) | Security 导出，含本机地址白名单 |
| [bff_client_init.sql](bff_client_init.sql) | 双入口 OAuth 客户端模板，回调写死在文件里 |
| [ingot_nacos_config.sql](ingot_nacos_config.sql) | Nacos 配置库导出。配置真源是仓库 `nacos/` |
| [ingot_core.sql](ingot_core.sql) | 旧版 Core/PMS 初始化 |
| [ingot_test_demo_data_scope.sql](ingot_test_demo_data_scope.sql) | 旧数据范围示例 |

当前空库初装使用 [databases/init](../../init/)。IAM 若要删除并重建固定库名 `ingot_iam`，仍使用生成的 [ingot_iam.sql](../../ingot_iam.sql)。
