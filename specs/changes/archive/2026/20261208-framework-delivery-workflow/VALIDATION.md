# 环境与交付入口验收

2026-12-13，在 macOS arm64 的隔离 TEST 检出和断开外网的 Linux arm64 Docker 实例完成复查。以下为开发验收。按用户决定，实际 GitLab Runner 另列为[发布前待验](../../../active/20261213-framework-delivery-runner-verification/TASKS.md)。未向客户或外部镜像仓库发布。

## 配置、任务与制品

- Gradle Wrapper 8.14.5、JDK 21。环境 CLI 共 24 项，21 项通过，3 项 Windows 专用测试在 macOS 跳过。环境、装配、发布三个插件的 `validatePlugins` 通过。Linux 下 `python3 -B -m unittest discover -s tests` 30 项和 `tests/nacos-recovery.py` 4 项通过，含接收目录权限、空范围、计划、CI 参数和交接重试。
- 缺省路径、旧写法拒绝和仅修改 `release` 沿用 T1、T2 的脚本验证。复查了无 local.gradle 的首次模板生成、独立根目录的 TEST Setup、PROD 缺省六服务 amd64、环境文件和命令行的范围与平台覆盖。核对 `ingotPublishTest` 及 `ingotDeliverTest` 的任务图。
- 用 `:tasks --group ingot --all` 区分根任务与带模块路径的任务。根工程 11 个环境与交付入口，另有后续新增的 3 个只读密钥入口。六个服务各 4 个装配与推送任务，IAM、Member、Security 另有代码生成任务。没有隐藏独立能力的入口。
- `verify-images.py`、`verify-mixed.py`、`verify-reuse.py` 通过。覆盖独立版本、混合架构、失败重试、推送中断、错误材料、长配置键、摘要与路径篡改。REUSE 显式空范围被拒。带 Redis 的错误 ONLINE 前端在首次 Docker 调用前被拒。
- 在 arm64 准备机交付 amd64 Gateway、部署工具和 Redis 8.2.0。逐一读取 TAR 中的配置核对架构和摘要。ONLINE 通过只绑定本机回环地址的 Registry 推送服务与工具，复核固定清单与 Redis 上游摘要。第二次导出命中缓存，REUSE 在禁止 Docker 调用时仍成功。离线、在线、复用、双端前端及 MySQL 组件包均经 `verify-package.py` 核验。
- 临时前端检出根据独立策略构建平台端和租户端。重建共享包和主题，前端共享包 19 项单测通过。两端实物通过交付检查，错误环境、世代、未授权根、嵌入私钥和缺少策略均被拒。额外用高于快照世代的前端验证受保护导出在镜像操作前拒绝。未改动前端仓库。
- 历史登录与回退证据见[实例验证](../20261208-framework-environment-initialization/VALIDATION.md)，包含 h2 清单、双端登录、仅 IAM 升级、业务复验及整套回退。

## 隔离 CI 与工具身份

从 `34a2b1f3` 的临时检出同步工作区实现，测试配置为新建的单机 TEST，独立临时凭据。实际执行 `deploy/release/ci/build.py`、Wrapper 的 Deliver REUSE 和 `handoff.py`。两次作业各重复归档一次，重复读取的大小和摘要一致。分别解密两份制品，核对原标准包绑定、13 项 Nacos、配置与逐文件摘要。

| 对象 | 核验结果 | SHA-256 |
|---|---|---|
| 准备机和隔离组装账户 | darwin/arm64，Go 1.26.0，两个 ci-build.json 均与独立核算相符 | `72c582233c28675afddd1a033706ad7570c45d030a9874d702f005b2356ffca3` |
| 断网目标包内 ingot-age | linux/arm64，Go 1.27.5，按 tools.tsv 对应镜像复读 | `5180169ec2b29277fdda84b938785d16ada65e72ea1aa27b015299d8bdf4dc1b` |
| 全量离线标准包 | ingot-check-ejsamfvh-fixed | `cc05017422c9812be277f87536d0f19666443292bd1dc958dfe569662271f3aa` |
| 受保护全量交付包 | ci-8-13-14，安装及升级基线 | `070153458821d82554af3689a8d905c6b7d62c33da8ac2554964eee83a5b3a87` |
| 受保护全量交付包 | ci-8-13-15，最终组装和交接回归 | `7afc0fdb9d5b6539d7872ea4f988b8128be4c6defaacf479110f1cc585558dc0` |
| 仅 MySQL 的交付包 | ingot-check-ejsamfvh-update | `6c6fe32165c570fe55e079d481bcd711ffbf321b1bf431a1fa814a9bbad54793` |

准备机运行 `go mod verify`，两端以 `go version -m` 确认 filippo.io/age v1.2.1 和 golang.org/x/crypto v0.61.0。作业号为隔离输入。远端 Runner 需按其实际平台、编译器和受控构建清单独立比对。

## 真实 MySQL 单组件升级

1. 初装经独立接收脚本验包。首次启动发现私有 umask 导致 MySQL 进程读不到初始化文件，修正后从空目录重跑。另一次首次启动期间，内存盘上的大包副本导致 Nacos 被系统终止。将校验完的临时副本移到磁盘，启动 Nacos 后按原计划续办。最终组件包使用校验后立即释放副本的入口。
2. 基线 `deploy-a7808f86d6d64137b6fdb6b5` 包含六服务、MySQL、Redis、MinIO、Nacos 和双端前端。验证四库 9 条历史均为 verified、13 项 TEST_GROUP 摘要、REQUIRED 账本和真实备份。六服务全部健康，平台与租户的网关 CSRF 均成功。
3. 插入隔离测试标记。组件包内无服务镜像，首次安装和显式配置均被拒绝。在已验证基线上通过 check，升级返回仅含 MySQL 的维护计划。对五库及标记库重新备份，使用绑定该计划的隔离审批执行 middleware apply，随后续办 upgrade。
4. 新记录 `deploy-2caa4eda45aa409c848db186`。逐个比较十个容器的 ID 和 StartedAt，仅 MySQL 被替换。六服务记录逐项相同，健康检查通过。数据库标记保留，四库迁移状态、Nacos 摘要、账本和两个入口的 CSRF 请求复验通过，未结计划为空。

本次组件测试沿用 MySQL 8.0.44，验证同版本重新交付及审批替换，不涵盖跨版本迁移。外部核验使用隔离实例的实际读回和备份。业务验收回执为测试夹具，未在这轮重复登录、授权和注销。完整双端业务验证沿用此前 T7 记录。

## 文档和清理

已复核 AGENTS、部署技能、环境模板、配置参考、任务说明、交付与接收手册。更新部署技能的交付指引，AGENTS 无需调整。验收不保留测试归档、凭据、明文配置或数据库备份。

清理按开始时快照逐项比对。容器 7、镜像清单 11、卷 19、网络 5、构建缓存 34、镜像锁 17，前后标识集合完全相同。按构建时间与上下文路径删除 52 条测试构建记录。清理临时检出、凭据、包、测试数据和新增构建输出，未执行全局清理。
