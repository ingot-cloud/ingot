# 网关蜜罐本机验收记录

2026-12-14，按用户委托，在本机完成首次部署场景的功能验收，通过。范围为本次蜜罐功能。没有在现有环境执行配置、迁移或发布操作。

## 验收环境

- 使用 JDK 21 和仓库 Wrapper 编译当前实现，独立启动 Auth、IAM、Gateway、BFF、Security、Member 六个进程。启停验证前后六个 readiness 均为 UP。
- 使用本机已有的 MySQL 8.4、Redis 8.2.0、Nacos 3.1.1 和 MinIO 镜像，各启动一个专用容器，端口只绑定回环。新建四个空库，导入仓库初装 SQL，按 Auth 手册准备空账本并初始化、提升。全程使用临时密码、传输密钥和独立配置。
- 从 DEV_GROUP 样例生成 13 份配置，写入独立 Nacos 实例。两个 HTTPS 入口使用临时证书和本机 Node 反向代理，按仓库同源配置保留 Host、覆盖地址头、去掉 /api。服务走真实发现、会话、授权、Feign、异步队列与 MySQL，浏览器没有模拟 API、注入登录令牌或会话。
- 保持默认登录挑战时，蜜罐启用和停用均实测登录触发 412 和滑块页面。自动登录用例在临时网关关闭交互式挑战后执行，结束前已恢复并重启验证。未在自动化中完成人工滑块操作。使用初装账号完成首次改密和重新登录，另由临时库夹具建立独立权限的测试成员与租户。

## 结果

| 场景 | 实测结果 |
|---|---|
| 默认关闭 | 平台和租户入口访问预留路径均走普通 404，命中数为 0 |
| 启用与投递 | 修改临时 Nacos 并重启 Gateway。两个入口、四个路径、GET、HEAD、POST 均收到空 404 和 no-store。分批的 24 次请求全部写入中心 |
| 上报上限 | 同一网关 25 次并发命中均返回空 404，10 条写入。未改变登录状态或产生蜜罐封禁操作 |
| 来源与字段 | 未配置代理时忽略外部地址头。加入指定直连代理后接受其单个合法地址，经过反代时仅记录反代覆盖后的值。库内核对 GATEWAY、ACCESS、HONEYPOT_HIT、BEST_EFFORT。请求正文、查询、Cookie、账号、用户代理和会话信息未进蜜罐记录 |
| 读取与隔离 | 经真实平台登录查询，首次 35 条按 20 和 15 条读回，同秒多行无重复。增加一次命中及超时窗、其他来源、其他分类、其他事件夹具后仅出现 36 条。缺少配对游标返回 400 |
| 权限 | 单独的蜜罐读取权限及 ALL 可读。仅封禁审计权限及租户域登录请求各返回 403。临时读取授权到期，原会话刷新从 200 变为 403，重新进入不再显示蜜罐面板 |
| 中心故障 | 临时停止 Security，诱饵仍返回空 404。查询经网关返回 500，前端显示错误并清除旧行。服务恢复后重试返回 200。此次中断期间的观察事件未补投，符合尽力投递语义 |
| 停用 | 设为 false 并重启网关后，两个入口均回到普通 404，无新增记录，原有窗口内 38 条仍可分页读取。恢复默认挑战后再分别测试开关和登录，最后恢复关闭 |

独立的 Spring Web DEBUG 日志可记录请求 URI 和查询串。本次使用无敏感信息的测试标记区分原始日志与事件投影。日志管理注意事项见[使用指南](../../../../../docs/modules/security-center/GATEWAY-HONEYPOT.md)。

## 自动检查

- Wrapper 执行 commons、security-event-codes、security-recording、security-event-store-mysql、security-event-transport-feign、security-api、security-provider、gateway、iam-provider 的 test 任务。1,683 项通过，0 失败。event-codes 无独立测试源。另有 49 项 IAM 既有测试依赖专用租户、角色、账本或 MinIO 测试环境及开关，按项目条件跳过，不计为通过。
- 首次运行遇到默认落盘目录不可写和 IAM 测试内存不足。隔离复跑使用临时目录，IAM 测试分配 2 GiB 堆并每 40 个测试类重建进程，未修改生产配置。
- 过滤器测试另覆盖未知入口、原始路径、预检、转发头、队列拒绝和发布异常。查询测试覆盖跨域、空范围、无权限、到期、授权故障、字段白名单及游标。MyBatis 回归验证扩展字段能还原请求方法。
- 最终版 `python3 databases/iam/test_bootstrap_seed.py` 在独立 MySQL 8.4 通过 25 项。核对初装的 ALL、无字段授权、两条菜单关联及最小权限。既有表数断言已按 iam_security_mutation 的实际存在情况修正。
- `python3 tools/iam/generate_database.py --check`、`python3 tools/iam/generate_framework_databases.py --check`、`python3 tools/check_agent_docs.py` 和 `git diff --check` 通过。两仓 API.md 一致。

## 清理和边界

本次 6 个 JVM、临时 HTTPS 代理和测试浏览器均已停止。删除 4 个中间件容器及其卷，种子测试容器已自动移除。与验收前逐项对照，容器 7、镜像 11、网络 5、卷 19，标识集合完全一致。未拉取、构建或删除原有镜像。测试库、登录会话、代理证书、临时密钥、服务日志、浏览器截图与临时构建副本均随隔离环境清理。

本次按用户明确的首次部署范围移除蜜罐增量脚本，保留正式初装投影。已更新三组网关示例、[Nacos 索引](../../../../../nacos/README.md#蜜罐观察)、模块和运维指南。未引入新的工程规则，AGENTS 和技能无需改动。本地验证采用临时反代及证书，不代表目标站点证书、代理、容量、长期运行或正式发布已经验收。独立门禁继续见[发布专项](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md)。

## 2026-12-14 归档复核

- 蜜罐权限更新了 `006_bootstrap.sql`，原交付契约仍保存旧摘要。四库共 15 个来源中仅这一项不匹配，全量标准包会在准备材料时停止。用本机已有的 `mysql:8.4` 镜像和无网络临时库执行 `python3 deploy/release/database/refresh.py`，仅 [IAM 来源摘要](../../../../../deploy/release/database/iam.json)变化。另起隔离实例执行 `--check`，四库通过，表结构和迁移指纹均未变化。
- [初装测试](../../../../../databases/iam/test_bootstrap_seed.py)新增无需 Docker 的 `ReleaseSourceTest`。用修复前的清单复测时准确指出 006 摘要不符，当前清单通过。整套 26 项通过，两个 SQL 生成器的 `--check` 均通过。临时库已清理。[初装说明](../../../../../databases/iam/README.md)已同步目录数量和指纹维护流程。
- 在 JDK 21 上通过仓库 Wrapper 离线执行 Gateway 过滤器、平台授权查询与 MySQL 事件映射三个测试类，12 项通过，无失败或跳过。
- 发布插件 `check` 通过（无 Gradle 单测）。通过临时 Gradle 项目接口夹具调用真实 `ReleaseMaterials.standard` 及 `ImageArchive.scanPublic`，使用仓库中六服务的 TEST、PROD 配置及 SQL。两个环境各 54 个公共文件通过材料准备和扫描，另核对四库初装、契约、蜜罐权限及 Swarm 脚本。未构建或推送镜像，未签收客户交付包。
- 本轮未修改业务代码、API 或 Nacos 配置。双入口实测沿用上文，目标站点和性能仍由[发布专项](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#gateway-honeypot)跟踪。
