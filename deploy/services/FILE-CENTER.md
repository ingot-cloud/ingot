# 文件中心部署与回退

适用于新库和已完成同版初始化的实例。三组 Nacos 默认启用 FC1、业务接入和平台管理。完整交付须同时准备隔离拓扑、应用密钥、证书和同源代理。普通编排缺少专用入口。仅为显式关闭文件能力的隔离场景同时覆盖 FC1_ENABLED、FC1_BUSINESS_ENABLED、FC1_MANAGEMENT_ENABLED 为 false。关闭时依赖图片写入的表单可能返回 503，导出产物也无法登记。开放这类业务前须完成双站联验。

## 选择交付物

| 场景 | 准备与核对 |
| --- | --- |
| 首次装机 | 标准包省略服务选择，核对 manifest.json 的 scope 为 full、auditMode 与运行环境一致。LOCAL、OFF 为七服务五库，CENTRAL 为八服务六库。CENTRAL 显式只选七项会得到局部包。按 databases/init/sequence.json 逐库核对 SQL 和 contracts。安装按包内 docs/target.md 执行 |
| 仅更新 File | 已有同版库和兼容服务时选择 `-PingotServices=file` 或 `INGOT_SERVICES=file`。核对 update-file、镜像、File 结构指纹、Nacos 要求和运行模板。更新包的 Compose 仅含所选服务，不可用于生成完整拓扑 |
| 直接部署 | 源码执行 `bash deploy/services/package.sh /受控目录/services.tar.gz`。该包只提供编排和工具。镜像、初装 SQL、Nacos、运行文件、证书和 Web 包分别交付。按[部署入口](./README.md)核对普通 Compose 或 Swarm |
| 启用 FC1 | 从同版完整编排另建受控 Compose 目录，按下文生成隔离拓扑。普通 install、Swarm、单个 run-file.sh 和仅带前端 dist 的同源模板均不配置私有文件入口。不要在相同端口和卷上同时运行两套编排 |

原有六服务环境缺少 File 时，先核实五库基线、字段引用、IAM 正式资源、存量对象和全部调用方。原六项合选是增量包。禁止在已有库重放初装脚本，禁止把原对象路径当成引用。没有可验证的升级路径时保持入口关闭，另行制定数据迁移与恢复计划。

本版修正了 IAM 的 iam_platform_member、iam_tenant、iam_tenant_member 三张表的头像列注释。列类型未变，MySQL 结构指纹和初装来源摘要随之更新。保留旧库时先核对实际结构和历史，遇到差异按数据库维护流程复核，不得手填历史或跳过校验。

## 准备持久数据与运行配置

1. 按交付序列初装，CENTRAL 还需独立审计库和专用账号。File 使用独立库名和最小授权账号，默认库名为 `ingot_file`。核查 file_upload、file_reference、来源事件表和 IAM 正式授权目录，确认账本就绪。备份全部启用的数据库、对象和密钥版本，记录恢复点。
2. 确认 profile、namespace、配置与发现 Group 一致。核对 14 个 Data ID，File 依次导入 in-common、in-bff-apps、in-security-gateway、in-database、in-security-policy、in-service-file 对应的 yml。运行目录含 common.env 与每个已启用服务的专用文件。CENTRAL 另核对 audit.env 和 IAM、File 各自的来源凭据。直部署需提供 FILE_VERSION、资源限制和卷，按实际镜像和主机核定。普通 File 为 5500，管理探针为 6500，仅限内网。
3. 分开准备常规 File → Auth 的 FILE_AUTHORITY_HMAC_KEY、文件入口专用的 FILE_ENTRY_AUTHORITY_HMAC_KEY、私有代理与 File 的 FC1_EDGE_SECRET。按来源和用途分发 IAM、Member 的请求、事件及产物等密钥。敏感材料不进清单、镜像、版本库或日志。不要输出完整 Compose 展开结果。
4. 按 File 配置预建私有桶（FC1_BUCKET 默认 ingot-private），核对 HTTPS 存储端点和最小读写删除权限。存储账号仅下发给 File。成员、部门工作簿和错误报告使用同一私有桶的专用前缀，IAM 加密并按任务校验，24 小时后拒读并回收。初始密码仍由 IAM 一次性发放。禁止公开桶。各 File 副本使用同一套别名、驱动、桶映射和容量上限。

## 核对拓扑并接入两站

在完整编排目录（交付包的 services/ 或直接部署包解包根）执行。使用 Python 3.10+、PyYAML、Docker Compose v2。以下为 TEST 示例。先在受控目录复制 file-topology.example.json 为 plan.json，为每个启用的服务填入实际镜像摘要，替换 group、布局、CPU、连接和内存预算。样例中的占位符不能部署。

全量包中的样例已按模式生成。源码或直接部署工具包使用基础样例，CENTRAL 将 `audit` 的镜像摘要和连接池上限分别填入 `images.audit`、`pools.audit`，与其他服务使用相同格式。模式只在 `env.gradle` 的 `overrides.AUDIT_MODE` 选择，清单不再填模式。生成器按服务清单冻结拓扑，`--check` 核对实际展开的运行材料。切换模式时使用同一实例的新全量包及匹配的 Setup、Check 结果，重新生成拓扑。

```sh
work=/srv/ingot/file-test
snapshot=/srv/ingot/env/test/nacos/TEST_GROUP
runtime=/srv/ingot/env/test/runtime
python3 -B preflight.py --group TEST_GROUP --config-dir "$snapshot" \
  --env-dir "$runtime" --compose-env "$work/.env"
python3 -B file_topology.py "$work/plan.json" "$work/staged"
```

生成目录须为新路径。按[接收端隔离清单](./README.md#fc1-接收端隔离和布局清单)准备 staged/.env、运行文件、持久卷、信任链、各端证书与对端指纹。显式设置 INGOT_SERVICE_ENV_DIR 指向同一运行目录，或按模板放置 staged/services-env。只向需要的服务提供密钥。实验性的 mysqlGroups 依赖同版源码的 Nacos 模板，常规交付省略。不要叠加旧 file_pool.py 模板。

```sh
python3 -B file_topology.py "$work/plan.json" "$work/staged" --check "$snapshot"
```

- 先核对静态发现、私网 DNS、存储、账本与证书。CENTRAL 先在业务侧启动并核验 ingot-audit，再启动来源服务。独立部署时验证 File 主机能经业务内网访问 AUDIT_ENDPOINT。standard 和 enhanced 使用 staged/all.yml，independent 分机使用 business.yml、file.yml。选定编排后由部署方执行对应的 `docker compose -f <文件> up -d --wait`。独立布局先确认业务接收端就绪。预检不验证真实网络、资源用量或数据库实例身份。
- 生成器为 Auth、File 接入文件通道，为 IAM、Member、File 接入业务来源。核对专用 mTLS 监听 Auth 5543、IAM 5546、Member 5547、File 控制 5544 和数据 5545。只允许约定的调用方。普通 Gateway 不传输文件，故障不得回退业务端口。
- 先按同版 Web 交付包说明渲染私有代理，核对副本数、存储地址、证书和 proof.inc。再配置两站共用的 nginx.fileCenter，加载 njs 和配套外层模板，检查 `nginx -t`。浏览器同源访问 /api/file/v1/ 和 /files/。核对 HTTPS Origin、站点身份、挑战范围与双向认证后再开放管理台。匿名分享路径、请求头及签发响应不可进入日志或追踪。

## 按需开放并验证

| 能力 | 顺序与验收 |
| --- | --- |
| 基础业务 | 先验两站登录、头像替换与清空、切换组织后的旧引用拒绝、本人导出与下载、部门导入及错误报告。仅授权身份能读，断开文件入口时拒绝取件 |
| 平台管理 | 先就绪 File，再启动 IAM 并刷新会话。按权限核对一级「文件中心」下的文件管理、文件策略、存储管理、文件回收站和分享管理。文件日志从「平台操作审计 → 文件中心」及文件详情的「操作记录」查看。验证系统超级管理员可查看平台成员头像记录、配置文件策略，并在空间功能开启后管理空间与配额。另验内容访问、跨组织、迁移等操作缺少单独授权时仍被拒绝。未开启分享时隐藏分享页，无可见子页时隐藏目录，测试策略预览、回收、恢复为停用和审计。FC1_AUTOMATIC_CLEANUP 独立控制，验证保留期和来源确认前保持关闭 |
| 空间与迁移 | File 先配置受管别名和桶、FC1_SPACE_LIMIT_BYTES，再开 FC1_SPACES_ENABLED。核对已用、预留和归属限额。开启 FC1_MIGRATION_ENABLED 前验证同端点同驱动、排空源、目标可写、双份容量和回切方案 |
| 分片 | 开启空间后，核实代理时限、主库报文及暂存容量能承载 8 MiB 单片，再启用 FC1_MULTIPART_ENABLED。用允许的 PDF 或 XLSX 验证中断续传、取消和预留释放 |
| 分享 | IAM 和 File 同版同步开启 FC1_SHARING_ENABLED。升级前停签发并核对、撤销存量分享。用测试引用验证首次复制、匿名取件、撤销和失权拒绝，结束后撤销测试分享 |

对需要滑块的写入，验码后取消应无写入，明确继续后只提交一次。结果不明先按原操作号查单。保留脱敏的版本、范围、调用结果、授权拒绝和回退记录。目标环境的容量、持续负载、故障演练及正式放行需要独立验收。

## 故障与回退

- 启动失败先核对实际 profile、Nacos 导入、File 库、信任链和 readiness。入口失败逐段查外层、私有代理、控制与数据监听、来源核验和存储权限。限流按提示等待，超时先查原单。
- 暂停新增、迁移调度、清源及自动清理，等待在途任务退出，核查已排队作业、保留期、预留和审计。先停签发与匿名入口，撤销需失效的分享。单关开关不会永久撤销链接。
- 核对源与目标摘要、映射和双份容量。保留已迁移对象及凭据，按已验方案反向迁移或恢复可写空间与限额。成套回退入口、两宿主、服务和配置，复验旧凭据拒绝与正常登录。不得删除卷、重建现有库或切回存储直链。
