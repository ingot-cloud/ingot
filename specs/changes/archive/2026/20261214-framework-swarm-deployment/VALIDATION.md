# 2026-12-14 隔离验证

## 结果

- 旧脚本在模拟同名明文、仅相似名称、创建失败三种情况下均继续提交。现有代码精确匹配名称并回读身份，遇到同名明文和创建失败时阻断。只有相似名称时按缺失处理，先创建再核对。
- 在 `deploy/services` 运行 `python3 -m unittest test_swarm_deploy test_preflight`，12 项 Swarm 和 10 项环境用例通过。含只读检查、节点角色、地址和令牌、先检查所有服务再滚动、错误传播、临时材料清理以及三档模板的 Docker CLI 离线渲染。
- 在 `services-env` 运行 `test_setup` 中的 `ProdImageMemoryTest` 以及 `SetupTest` 的 Swarm 插值与预留、单机包装、两种编排与旧目录、交付排除本地状态、TEST/PROD 目录迁移和回退，共 7 项通过。
- 通过 `package.sh` 生成临时独立包并解压，使用本机 Docker CLI 29.9.3 连接临时 Unix Socket 模拟引擎。只读检查只有 HEAD/GET。模拟首次部署收到一次加密业务网络创建和六次服务创建，六个服务引用目标网络，临时环境正确传递且未被输出。
- `./gradlew --offline --max-workers=2 -p ingot-plugin/ingot-release-plugin check` 编译与插件校验通过，插件未设 Gradle 单测。已更新标准包清单及混合包集成夹具，未运行会构建并操作真实镜像的整套混合包测试。
- 三个 Bash 入口语法、`python3 tools/check_agent_docs.py` 和 `git diff --check` 通过。部署说明同步更新。AGENTS、in-deployment、三档资源样例和单机入口无需调整。未修改 current 或其他变更的验收状态。

## 后续验收

以上使用合成材料，没有初始化或加入真实节点。目标集群须验证 Linux 节点间加密、入口及反代链路、网络隔离、节点资源、镜像可达、策略挂载、服务收敛和回退。真实登录及性能验收仍遵循[发布专项](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md)。

## 2026-12-14 第二轮隔离集群验证

在独立 Lima 目录中运行 Ubuntu 24.04 ARM64、Docker Engine 29.9.3，使用仓库独立部署包、合成环境和轻量 HTTP 镜像。测试进程按槽位独占测试锁，保留原健康检查端口。未读取或更改已部署的站点。

- **容量**　1 Manager + 1 台 4 核 8 GiB Worker 使用 4c8g 的原始资源值，6 个服务各 1/1，预留合计 3 核、6 GiB。Gateway 扩至 2 再缩至 1 成功。增加竞争负载后同样扩容被拒绝。16c32g 在此 Worker 上被拒绝，未提交。再加入 8 核 14 GiB Worker 后，生产模板 12 个副本均运行，预留合计 10.5 核、19 GiB。复查没有重复计费。
- **入口**　默认明文 ingress 被拒绝，未创建缺失业务网。仅在空的临时集群中人工准备自定义名称的加密路由网格。替换后观察到成员不同步，出现过服务就绪而 Manager 入口不可达。仅在测试虚拟机内恢复 Docker 成员连接后再测，脚本增加本地端点及 Peers 数量检查，不自动处理集群网络。恢复后从 Manager 的 7980 到 Worker 探测 10 次成功，出站观察到 50 个 ESP 包、0 个裸 UDP/4789 包。切换到仅业务网模式后，服务及端点无发布端口，三台主机均无 7980 监听，Manager 上的业务网探测服务仍可通过 ingot-gateway:7980 访问。
- **更新**　六服务 12 个任务全部更换，更新均为 completed。Gateway 保留生产 30 秒间隔与 60 秒观察期，其他五服务在临时副本编排中仅将间隔和观察期缩为 1 秒与 5 秒。重启期间 Gateway HTTP 轮询 1,018 次，零失败，覆盖四个新旧任务。并发再次提交重启在 IAM 尚未完成时被拒绝。两份 Gateway 曾同在一个 Worker，未证明主机容灾。
- **回归**　Swarm 与环境预检 31 项、services-env 相关 9 项通过。JDK 21 离线执行环境插件 validatePlugins、:cli:test、:cli:installDist 和发布插件 check 通过，发布插件无 Gradle 单测。SetupSmoke.java 在隔离工程中通过。验证 4 核预留传递、16 核双副本、可选预留覆盖、非法值阻断、迁移与恢复、独立包清单。指引和脚本语法检查见最终记录。
- **边界**　未执行真实 Java 服务、登录、TLS 反代、持久卷故障恢复、跨公网、正式性能或客户交付混合包测试。目标环境需要单独验证防火墙、路由网格、负载、镜像、真实健康探针和跨节点 spool 恢复。未变更 current 或独立的正式发布门禁。
- **最终核对**　三个 Bash 入口语法、`python3 tools/check_agent_docs.py` 和 `git diff --check` 通过。已更新部署指引、环境手册、模板和随包清单。AGENTS 及本地技能入口无须修改。已移除测试栈和业务网，两个 Worker 离群，三台虚拟机、临时镜像、工具与目录均已删除，宿主 Docker Desktop 仍为 inactive。

## 2026-12-14 归档复核

- 重跑 `test_swarm_deploy` 与 `test_preflight` 共 31 项，通过。`services-env` 的 8 项定向回归通过，覆盖 JVM 预算、TEST/PROD 材料、单机与 Swarm 入口、内存预留、随包排除、旧目录及迁移回退。三个 Bash 入口语法通过。
- 用 `package.sh` 创建并解压临时独立包，比对两份 Bash 入口、三个 Python 工具与六服务编排，运行随包帮助成功。发布插件的六服务全量公共材料检查在 IAM 摘要修复后通过，详见[两环境复核](../20261214-security-gateway-honeypot/VALIDATION.md#2026-12-14-归档复核)。
- 本次没有重新创建集群。隔离集群结果沿用第二轮，原有 AGENTS 与技能仍适用。真实 Java 服务、TLS 入口、节点故障和卷恢复等由[目标环境验收](../../../active/20261031-security-same-origin-release-acceptance/TASKS.md#swarm-deployment)承接。
