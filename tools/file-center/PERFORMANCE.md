# P2 本机联验

仅在隔离站点运行，使用合成数据。入口固定在本机 19504 端口。此工具不创建登录身份，不修改授权策略，不接受任意站点地址。压测过程中不要用相同账号再登录，替换会话会使样本无效。

## 准备

- 按两个 change 的 P2 接口部署全新双宿主、Nginx 文件入口、Gateway、BFF、Auth、IAM、File、Security、Member、MySQL、Redis、私有对象存储。管理端口只绑定回环地址，Auth、IAM、Gateway、File 的 Actuator metrics 分别使用 19520、19521、19523、19526。Gateway 文件路由 ID 为 `fc1-file`。
- 使用本人有成员读取、头像字段及成员导出权限的租户测试账号。通过上传和建员流程准备至少 51 张不同图片，第一页必须正好 50 项且都有头像。为首位所有者也绑定一张。浏览器像素核验使用首像素互不相同的 64 × 64 PNG，避免缩放混色。低命中测试需保证不同图片的总字节超过缓存容量。准备该账号可下载的已确认工作簿任务，保留发布前的原始字节。
- 安装 Python 3.12、aiohttp、psutil。以 `umask 077` 创建临时目录并设为 `FC2_DIR`。目录包含 `certs/ca.crt`、原件 `synthetic.xlsx`、七个 Java 进程的 `服务名.pid` 和 `tenant-client.json`。仅使用一次性测试会话，文件权限 0600。字段为 `origin`（https://tenant.localhost:19504 或 https://127.0.0.1:19504）、`cookies`（每个值是一项 name=value 的对象）、`sig`（与登录时相同的 In-Ca-Sig）、`version`（当前 contextVersion）。使用与登录相同的 User-Agent `IngotFc2/1.0`。不上传目录、会话或原始日志。
- 默认单文件下载时间上限 65 秒。5 个独立槽位，每路按 8 MiB/s 节流。压测前核对任务寿命、会话有效期、系统休眠设置和试验机器的网络预算。

## 逐成员内容核对

在隔离目录中创建权限 0600 的 `avatars.json`，以合成成员 ID 为键。每项包含 `name`（唯一显示名）、`refId`、`version`（字符串）、`pixel`（首像素的四个 RGBA 整数）与 `sha256`（SMALL PNG 的小写十六进制摘要）。浏览器执行时设置 `FC2_AVATARS="$FC2_DIR/avatars.json"`。两个脚本共享同一映射。

1. 上传前存下每个合成成员 ID 与其输入图片，创建后保存引用。逐个核对声明的 targetId、引用和 SMALL 派生图。先比较独立原始夹具和 SMALL 的完整 RGBA，再将其编码字节的摘要写入映射。不得从待测页面直接生成预期对应关系。
2. 压测逐页校验展示名、成员 ID、引用及版本，逐批校验 manifest、分片名、长度、类型、摘要，无多余分片。浏览器还逐行核对可见姓名与实际像素。调换两行的预期像素或摘要必须失败。换图后重新生成映射。
3. 空闲及混合窗口分别查看 `ingot.file.thumbnail.gets`（前台缩略图读取）、`original.gets`（补偿读取原件）、`generated` 和 `generation.failures`（后三项同一前缀）。记录 MinIO 收发字节和采样时间，小量协议流量与对象读取分列，计数器缺失或重置时判定测量无效。

## 低命中和双向网络采集

- 长测设置 `FC2_AVATAR_PAGES=4`。预先准备 4 页各 50 个不同且已生成的头像，跨页也须唯一。只在隔离 File 将缓存设为 1 MiB。使用下方 trial 命令，预热和混合按页轮换，业务分页仍请求第一页，默认 1 页可复验热组。根据实际 gets 和 hits 判断命中情况。先完成构建、回归和故障测试，避免与对照组争用 CPU。
- 可选 `FC2_CONTAINERS` 设为当前隔离容器名前缀，格式为 ingot-verify- 加 10 位十六进制小写字符。edge、minio 容器需支持读取 /proc/net/dev。networkBytes 按 eth0 在每段开始前和排空后取差，含协议、启动和收尾流量。不能用该值替代稳态客户端下载吞吐或物理网卡实测。
- fileBytesPeak 取约每秒一次的 File 堆、缓存内容字节和组装预留峰值。需要开放隔离管理端点上的 jvm.memory.used、ingot.file.thumbnail.weight 和 ingot.file.thumbnail.reserved。若指标不存在，不能按零占用通过验收。

## 执行

在后端根目录执行。TASK 是该租户的下载任务号，报告名不能重复。每段写作 场景/秒数/每个业务接口每秒请求数。计时从计划到达开始，下载流式读取，结束时排空已启动的请求并校验 SHA-256。吞吐只算窗口内消费的正文，下载请求与校验数包含排空期。先运行短对照，可单独查看大文件与头像的影响。

```sh
python3 tools/file-center/verify_limits.py "$TASK"
sleep 3
python3 tools/file-center/measure.py short "$TASK" warm/60/2 base/60/2 large/60/2 photos/60/2 mix/60/2
python3 tools/file-center/measure.py trial "$TASK" warm/300/2 \
  base/900/2 mix/900/2 base/900/2 mix/900/2 base/900/2 mix/900/2
```

- `verify_limits.py` 用配套站点模板和足够大的原件（本次约 96 MiB），在空闲入口发起 6 路请求并保持成功响应不读，检查 5 路通过、额外请求限流、API 和导航响应、匿名拒绝、HEAD、两项普通业务和 50 张图片。取消后校验 Range 前 1024 字节。与正常性能场景分开运行。
- `downloadFirstByteMs` 为成功开始读正文的首字节分布，包含排队。`verifiedBySlot` 为每路完整摘要匹配数。`streamSamples` 为每秒采样到的已收首字节、尚未完成消费的路数分布，包含客户端限速等待，不代表服务端瞬时连接数。`downloadMiBps` 为窗口内正文吞吐。逐路检查，避免因拒绝、欠载或少跑一路而误判改善。
- base 仅成员页与 bootstrap，large 叠加下载，photos 叠加每秒 10 批 50 项 SMALL，mix 与 warm 同时叠加两项。重复同一集合测热缓存。冷批应另外重启独立 File 或使用全新的已生成集合，分别核对对象 GET。不要把冷批和热批混为一组。
- `$FC2_DIR/报告名.jsonl` 每段一行。latency 为 P50、P95、P99、最大值（毫秒），results 按 HTTP 状态分桶，errors 记录内容校验、业务或连接错误。下载失败不进入成功耗时，必须单独检查。metrics 为计数差值。samples 按约 1 秒记录各服务 RSS MiB、线程数、进程 CPU 百分比和缩略图队列。采样峰值不能证明硬上限。用同轮 base 比较 P95，逐轮查看 5xx 与 429，不合并分位数。中断、会话失效、缺轮、断流或内容不符须保留失败结论。
- 浏览器单测在前端仓库运行 `node scripts/verify-file-center-iam.mjs https://tenant.localhost:19504 10`。先设置 `FC2_LOGIN_FILE` 指向仅当前用户可读、含 username 和 password 的临时合成账号 JSON。浏览器真实登录，测试站点需要与其配套的公钥和登录流程。首图从成员响应结束起算，使用图片加载后两次绘制回调近似可见时间。
- 对象回收检查单独运行。相同站点和账号，设置 `FC2_RESOURCES=1`，把轮数改为 20。限首屏 20 项、切到 50 项均有头像且没有其他动态图片的专用夹具。脚本跟踪本页创建和撤销的对象 URL，每五轮及最后一轮强制 GC 后采集 JS 堆和 DOM 节点数，回到 20 项并进入工作台后复核释放。强制 GC 会干扰时间测量，不混入正式性能轮次。
- 低命中补测另用 200 个成员、4 组不同的 50 个 SMALL 引用，循环每 100 ms 调用同站批量接口，共 900 批。先用默认容量，再只在测试 File 把 `ingot.file.thumbnails.cache-mib` 调到 1，重启后预热 10 批。先核实 `cached` 和 `gets` 指标确实出现淘汰与回源。比较窗口首尾 `gets`、`hits`、`failures`，采集 `active`、`queued`、`inflight`。记录逐批响应分片和耗时，复原容量。计入批量接口对照，不计入首图或业务混合长测。
- 结束后只保留脱敏统计，清除本次专属环境、临时密钥、数据目录和会话。正式容量与目标部署的独立门禁仍需按 P2 TASKS 逐项核对。

诊断组可在秒数和业务到达率之后指定单路 MiB/s（2、4 或默认 8），末尾追加 `/stagger` 可错峰启动。下载请求数包含提前启动的槽位，消费字节数只计稳态窗口。

```sh
python3 tools/file-center/measure.py isolate "$TASK" \
  base/120/2 large/120/2 photos/120/2 base/120/2 photos/120/2 large/120/2 base/120/2 large/120/2 photos/120/2
python3 tools/file-center/measure.py rate "$TASK" \
  base/96/2 large/96/2/8/stagger large/96/2/4 large/96/2/2 mix/96/2/4
```

浏览器夹具若需选择组织，在账号 JSON 增加 tenantName。可设置 `FC2_DOWNLOAD_FILE` 指向合成原件，确保「我的下载」首个可下载项为此大文件。脚本会用浏览器私有目录文件句柄接替系统文件选择器。页面流式写入结束后，测试代码读取已关闭的文件核对摘要。单独检查失败时的断流、取消和错误展示。

## P3 两身份混合负载

在同一隔离目录中另外准备仅本人可读的 platform-client.json。使用本机 19503 真实平台登录的 origin、cookies、sig，不复用租户会话。将 synthetic.pdf 通过平台上传为独立私有资源，测试使用 64 MiB，保留文件 ID。四页 200 个不同有效头像来自真实租户成员，事先核对成员、引用、版本和派生图 SHA-256。测量前后记录 MySQL 的 Innodb_row_lock 系列计数。结果文件不能复用同名。

```sh
export FC3_MANAGEMENT=1 FC2_AVATAR_PAGES=4
python3 tools/file-center/measure.py p3 "$FILE_ID" warm/30/2 base/90/2 mix/90/2/8/stagger
export FC3_PUBLIC_IMAGE="$PUBLIC_PATH"
python3 tools/file-center/measure.py more "$FILE_ID" warm/25/2/8/stagger mix/90/2/8/stagger base/90/2
python3 tools/file-center/measure.py final "$FILE_ID" warm/20/2/8/stagger base/60/2 mix/60/2/8/stagger
```

PUBLIC_PATH 是另行显式发布的合成图片相对路径，保留 public.png 做摘要校验。传入时 warm 与 mix 叠加每秒 2 次平台目录和 5 次匿名取图。各客户端独立连接池，禁止重定向，匿名取图不携带登录凭据。下载前检查已登录与匿名 HEAD，下载完整读到末尾，对比每次长度和摘要。混合窗口与本轮基线的两个业务 P95 分别比较，增幅须不超过 10%。核对错误数为零、各槽完成数总和与 200 响应数一致、IAM 批次与头像请求一一对应。预热单列，不计入结论。清除隔离环境前仅保留脱敏汇总。

## P3 分项与时序对照

沿用上面的本机夹具，先确认 200 个头像和原件摘要。业务请求使用独立连接池，单项、组合、前后基线保持登录主体、数据范围、业务频率和监控不变。每次运行指定新的结果名。

```sh
python3 tools/file-center/measure.py split "$FILE_ID" warm/25/2/8/stagger \
  base/60/2 photos/60/2 large/60/2/8/stagger directory/60/2 public/60/2 \
  pair/60/2/8/stagger mix/60/2/8/stagger base/60/2
python3 tools/file-center/measure.py reverse "$FILE_ID" mix/60/2/8/stagger base/60/2 shift/60/2
python3 tools/file-center/measure.py rate "$FILE_ID" fresh/35/2 base/35/10 mix/35/10/8/stagger base/35/25 mix/35/25/8/stagger
python3 tools/file-center/verify-management.py
```

- pair 仅头像与原件。mix 另含目录和公开图片。directory 和 shift 固定每秒 2 次目录，将其计划发送时刻从每周期第 75 ms 改为第 325 ms。fresh 每次业务请求新建连接。固定到达率为每个业务接口每秒请求数，慢响应不减少计划请求。
- latency 含计划时刻到校验结束。stagesMs 各段独立统计调度延迟、发送到响应头、读正文、解析核验，分位数不能相加。connections 记录业务连接新建和复用。server 是 IAM 与 Auth 计时器的窗口增量，totalMs/count 只能算均值。窗口首尾可按 window 关联代理的固定类别、状态、总耗时和上游耗时，严禁记录原始地址、凭据或响应。
- 过载脚本仅在隔离新库执行，会新建 4 份合成 PDF 和 1 张图片，需显式发布及文件治理权限。校验 429 的错误码和 Retry-After、查原单、同一上传续办及最终绑定。旧地址验证分别覆盖到期后延长与清空，最后并发提交相同治理意图并核对回执。测试结束销毁隔离实例。

### 区分轻载与文件竞争

将外部活动作为独立变量，业务保持各 2 次/秒，每个窗口重建同规格客户端。先跑 base，再分别叠加定时器、静态页面 HEAD、独立 MySQL 连接的 SELECT 1（各 25 ms 一次），以及一个只在内存中循环计算 1 MiB SHA-256 的本机进程。后者用 base、mix、mix、base 复核竞争。隔离环境可用以下命令逐窗执行，每窗限制 60 秒，文件流量按前述方式错峰。只向本机测试环境施压。

```sh
for item in hotA:base/60/2 hotB:mix/60/2/8/stagger hotC:mix/60/2/8/stagger hotD:base/60/2; do
  python3 -c 'import hashlib,time
buf=bytes(1024**2)
end=time.monotonic()+90
while time.monotonic()<end:
    hashlib.sha256(buf).digest()' &
  helper=$!
  python3 tools/file-center/measure.py "${item%%:*}" "$FILE_ID" "${item#*:}"
  kill "$helper" 2>/dev/null || true
  wait "$helper" 2>/dev/null || true
done
```

窗口前后对指定 JVM PID 取用户与内核 CPU 秒差值，按库取 performance_schema.events_statements_summary_by_digest 的 COUNT_STAR 和 SUM_TIMER_WAIT 差值，另记全局 Innodb_row_lock_waits 和 Innodb_row_lock_time。CPU 秒包含同进程后台任务。库级语句计时不含驱动与网络。统一活动条件再解释相对增幅，不从本机数据推断生产频率、调度策略或容量。

## 第三阶段独立文件池

同一浏览器站点、用户和入口证书。私有反代 `@FILE_GATEWAY@` 只指向文件专用 Gateway 池。业务和文件 Gateway 不得共用 JVM，两个 Auth 服务均接同一主账本，两个 IAM 实例用同一 IAM 主库。File 的来源地址、授权快照服务发现、Member 的 IAM 发现、文件侧的在线核验地址需一起分流。所有实例单独配置安全事件 spool 目录，使用相同认证规则、调用方身份、加密代次、撤权及防重放机制。按峰值预留连接数和 CPU，不能仅依赖容器名称区分资源。分组后还要检查业务侧 `/access` 调用是否仍随文件流量放大。

设置 `FC3_SPLIT=1`。沿用端口顺序 Auth、IAM、BFF、Gateway、Security、Member、File，再依次为文件侧 Auth、IAM、Gateway。仅在本机回环开放 19520–19529 的 Actuator，原生与容器同时存在时 `FC3_NATIVE=1` 改用 19720–19729。两个入口和业务到达计划保持不变。该模式的 samples 和 peaks 按堆 MiB、活跃 JVM 线程数、进程 CPU 比例乘可见核心数记录，与普通 psutil 模式 RSS 的口径不同。共享网络命名空间时不要把同一块网卡累计数归到两个服务。计数器重启、登录更换或引入构建任务后整组重测。

### 文件专用数据库与双口径验收

只有 File 自有库使用单独的 MySQL 实例和 I/O 预算，通过 File 的 MYSQL_HOST 与 MYSQL_PORT 选择。文件侧 Auth、IAM、Member 和 File 按 [Nacos 说明](../../nacos/README.md)启用有界预编译。使用[部署预检](../../deploy/services/README.md)核实静态分流，另查实际连接及授权调用差分。固定同一调度背景与版本。每组一个持续循环计算 1 MiB 固定字节串 SHA-256 的后台进程，直到该组所有基线和压力窗结束。禁止同时构建或登录。

业务客户端使用独立进程、连接池和事件循环。latency 从计划发起到校验完成，actualMs 从调用 HTTP 客户端到响应体读完，均记录 P50/P95/P99/最大值，单位 ms。分别以最近前后两个同频、同时长基线计算增幅，每一项都要求不超过 10%。另取两个服务侧分布，不把计时器均值当作 P95。在临时目录准备以下文件，运行中禁止轮转。

- gateway.times 由业务入口 Nginx 只记录两个业务路由的 `$uri $upstream_response_time`，单位秒，覆盖 Gateway 及上游。iam.times 为业务 IAM Tomcat 的 `%U %D`，单位微秒。禁用缓冲，不得含查询串、头或身份。两者均需能按路径后缀区分成员和初始化，每窗样本必须与客户端相符。
- directory.json 保存当前平台目录 pageSize=50 的完整 data。public.png 与公开图内容一致。单独保管身份、头像、目录和公钥材料，禁止提交。campaign.json 记录本组来源和条件，例如以下合成配置。入场前对照实际驱动、端点和服务配置，脚本对元数据、两份会话、目录、头像、公开资源和下载内容取摘要，检查跨窗一致性。

```json
{"driver":"MINIO","cache":"hot","tenantId":"810000","pool":"isolated","fileDatabase":"dedicated","server":"MySQL8.4;Redis7;MinIO","connection":"keepalive","cpu":"one continuous SHA-256","JDK":21,"cacheMiB":128,"topology":"local-split"}
```

```sh
export FC3_NATIVE=1 FC3_SPLIT=1 FC3_MANAGEMENT=1 FC2_AVATAR_PAGES=4 FC3_PUBLIC_IMAGE="$PUBLIC_PATH"
python3 tools/file-center/measure.py isolated "$FILE_ID" $(python3 tools/file-center/campaign.py main)
python3 tools/file-center/measure.py repeat "$FILE_ID" $(python3 tools/file-center/campaign.py repeat)
python3 tools/file-center/assess.py "$FC2_DIR/isolated.jsonl" "$FC2_DIR/repeat.jsonl"
```

macOS 独立调度组在上述两次 measure 前统一设置 `export FC3_FILE_BACKGROUND=1`。业务压测进程由普通优先级 forkserver 创建，文件客户端及采样由后台父进程执行。平台和租户 HTTPS 入口独立进程，平台入口与私有 mTLS 代理后台运行。调度、实例配额、连接策略在所有基线和压力窗保持一致，必须检查到达率及完整吞吐。此项不提供硬件隔离保证。

主组预热 60 秒，每档先依次做头像、下载、目录、公开图、头像加下载和全混合，插入基线后逆序，最后再次基线。25 和 2 档每窗 60 秒，10 档 35 秒。再做 25 档 35 秒双混合前中后对照。下载为 5 路 64 MiB、每路 8 MiB/s，稳态合计 39–41 MiB/s，各路都须完整校验至 EOF。四页共 200 张不同的 64×64 图，每秒 10 批。默认缓存热窗不回源。另在 File 重启后、预热前运行 `python3 tools/file-center/cold.py "$FILE_ID"`，核对首次请求的 50 个真实 GET、内容和在线授权，低命中组用相同图片和到达率、1 MiB 缓存，更新 campaign.json 的 cache 为 low 和 cacheMiB 为 1，至少一半缩略图必须实际回源。新组用新报告名，验收加 `--cache low`。RustFS 另组执行，指定 `--driver RUSTFS`。各组单独判定，不允许选择有利窗口、合并分位、丢弃失败、降压或在组内改变调度。

只适用于本夹具。每个业务请求在主池对应一次 BFF 命令、一次资源服务在线核验。每批头像、目录页、平台原件下载在文件池分别对应 3、8、13 次资源服务及来源链在线核验。公开图只复核发布与当前状态。按实际传输计数校验批次、下载和公开图之和。来源拓扑、授权动作、测试账号或目录范围变化时，重新核对计数含义，不能把固定数量作为生产授权规则。

### Linux CPU 隔离与同负载复验

只在授权的本机合成环境运行。使用 cgroup v2 与 PSI，配置独立内存上限，按机器拓扑选择不重叠的 CPU 集合。单机示例把 campaign.json 的 topology 替换为以下对象，数组值是逻辑 CPU 编号。单独记录实际 JDK、JVM 参数、部署版本和容器限制。

```json
{"business":[0,1,2],"authority":[3],"files":[4,5,6],"filedb":[7],"storage":[8],"fileLoad":[9],"businessLoad":[10],"background":[11]}
```

隔离实例统一使用一个随机前缀，格式为 fc3- 加 8 至 24 位小写字母或数字。按 isolation.py 的 SERVICES 表为每个实例添加后缀。业务 Auth、IAM、BFF、Gateway、Security 和租户入口同组。文件池含 Member、File、文件侧 Gateway、Auth、IAM、私有代理及平台联验入口。权威主库与 Redis 只保留一份实时事实，文件库独立。bg 是持续执行 SHA-256 的单独进程。所有容器都要能读取自身 cgroup 文件。业务和文件服务的 Actuator 位于 19520 至 19529。站点、服务和压测容器可共用隔离网络命名空间以使用回环地址。目录及身份文件权限分别为 0700、0600。禁止向发压容器挂载 Docker 套接字或数据库凭证。

load 容器只分配两组发压 CPU 的并集。配置 FC3_PIN=1、FC3_SPLIT=1、FC3_MANAGEMENT=1、FC2_AVATAR_PAGES=4、FC3_PUBLIC_IMAGE 和 FC2_DIR。不设置 FC3_NATIVE 或 FC3_FILE_BACKGROUND。先按上节执行空缓存检查。主序列和复测使用同一份 campaign 与身份。两个进程分别在事件循环启动前绑定 CPU，在每窗开始、结束核验实际亲和性。每秒读取一次虚拟机全局 procs_running 和 CPU PSI some 累计值，前者包含正在执行的任务，后者是有可运行任务等待调度的墙钟时间。不能据此推断物理核心频率。

由宿主机取前后快照。使用 db_waits.py 时只给监测进程传入 FC3_MONITOR_USER 与 FC3_MONITOR_PASSWORD，使用仅有 USAGE 的专用实验账号访问本机 19640 的 MySQL。每两秒取全局行锁累计等待、运行线程和运行时长。只计算窗内首末样本差分，边缘时间不插值。启动前确认停止标记不存在，报告路径不可覆盖既有结果。

```sh
cd tools/file-center
python3 isolation.py "$PREFIX" "$DIR/campaign.json" > "$DIR/before.json"
python3 db_waits.py "$DIR/stop" > "$DIR/waits.jsonl" &
monitor=$!
# 在 load 内执行上节两条 measure 命令，依次完成 main 与 repeat
touch "$DIR/stop"
wait "$monitor"
python3 isolation.py "$PREFIX" "$DIR/campaign.json" > "$DIR/after.json"
python3 assess.py "$DIR/isolated.jsonl" "$DIR/repeat.jsonl" --cache hot --isolation "$DIR/before.json" "$DIR/after.json"
```

低命中使用另一套文件路径并传入 --cache low。快照检查配置值与有效集合、实例标识、重启、OOM、节流及累积计数变化。记录内存、交换区及触碰上限次数，峰值另看 JVM 时序。实际授权计数、命中率和吞吐仍按原门槛。首末核验不能发现期间短暂改动，联验时须冻结部署。容器绑定不能隔离宿主机其他进程、共享缓存、磁盘、网卡或物理调度器。

### 隔离组完整复核

Linux 发压容器使用 Python 3.13+ 和 timerfd。campaign.json 增加 `"clock":"CLOCK_MONOTONIC timerfd"`、`"authHeapMiB":448`（按实际 -Xmx 设置）。先执行真实平台与租户登录，触发 Auth 的 User-Agent 规则初始化，核对登录后的堆余量。原始数据目录内把公开图相对路径单独存为 public-path。两组保持同一身份、内容、JVM 参数和实例，只有 File 按顺序重启切换 128 和 1 MiB。热、低命中两份 campaign 的差异仅限 cache 和 cacheMiB。

分别以 hot、low 为文件名前缀保存主序列 .jsonl、复测 -repeat.jsonl、冷读标准输出 -cold.json、资源快照 -before.json 和 -after.json、主库监测 -waits.jsonl。身份资料、原始夹具和最终 campaign.json 留在原始目录。复核命令在 tools/file-center 下执行。

```sh
python3 pack_isolated.py "$DIR" "$NEW_REPORT_DIR"
python3 accept_isolated.py "$NEW_REPORT_DIR"
```

打包工具反算两组指纹，核对逐窗主库采样覆盖和 GC 计时，移除秒级样本，保留分位、计数及峰值。输出目录必须为新路径。只处理本夹具生成的数据，分享前复查脱敏。复核程序核对两组冷读、拓扑、实例、时序、原始矩阵与双口径，同一窗口同时违反多条也不能被平均抵消。单组 assess 只用于定位。

### P3 正常业务连续性

使用隔离的双站点和上述测量夹具，设 FC3_SPLIT=1、FC3_MANAGEMENT=1 和 FC2_DIR。目录中的 download 仅放本人有权访问、单引用的 64 MiB 测试文件 ID。确保业务网关关闭文件路由且可读取指标。按以下顺序单独运行，不与固定计数的性能窗重叠。

1. 在测量端运行 `python3 verify_continuity.py healthy`、`python3 verify_limits.py "$(cat "$FC2_DIR/download")"`。前者校验成员、初始化与完整头像批次，后者同时使用平台下载和租户读接口。后者仍支持原 P2 单身份配置。
2. 只在可销毁实验站点，分别暂停专用文件网关、暂停 File、停止 MinIO。在对应状态下分别运行 `python3 verify_continuity.py gateway`、`python3 verify_continuity.py file`、`python3 verify_continuity.py storage`。驱动端用退出清理确保每次恢复服务，再跑 healthy。脚本自身不改变服务状态。
3. 同时在独立组织做新登录和读写。另设专窗运行混合读写，用时间戳核实重叠。额外调用会改变计数，禁止用其作为标准性能窗或调整原有校验器。浏览器脚本、同源排队与失效场景见[前端复测步骤](../../../ingot-admin/specs/changes/archive/2026/20261216-common-file-center/phases/phase-03-management/CONTINUITY.md)。结果及独立回放见[连续性记录](../../specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management/CONTINUITY.md)。

#### 慢响应和共享资源采样

批次专用入口和内部读取各自限制上游无响应等待。暂停文件 Gateway 或 File 后，verify_continuity.py 除拒绝语义外还检查单调时钟耗时小于 2500 ms。分别检查 50 个真实引用、恢复、故障期间新登录和第二组织写入。六批并行原始请求是绕过调度的边界探针，多标签页使用正式调度器，分开判定。

在隔离实验网络内给 db_waits.py 额外设置 FC3_SHARED_STATS=1 时，同一采样进程每两秒在业务主库读取 performance_schema 全局 SELECT 计数与总耗时，向固定回环 19634 上的专用 Redis 读取 INFO commandstats。只留累计计数，按每窗相邻采样差转换为单次均值（微秒）。SQL 全局统计包含监视查询，Redis 含 INFO 等其他命令。缺失和倒退不按零处理。数据库与 Redis 指标只用于定位，不能代替任何客户端和服务端分位数，也不能用于推算网络等待。监测进程与发压同机时保持 CPU 分区一致。

#### HTTP/1.1 连接饱和复验

在最外层 http 配置中只加载一次前端 `deploy/nginx/file.h1.conf`，再给两个站点配置同版本 `file.locations.conf`。专用网关暂停时仅运行前端故障探针，先禁用再恢复 HTTP/2，每次由 Chrome 记录协商结果。核对快速限流与慢故障的独立数量、协议和耗时，查看首个业务请求发送前等待及全部 20 次业务完成时刻。原始六批探针绕过宿主调度，不能代替四标签页演练。

另在网关正常且平台入口使用 HTTP/1.1 时，从前端根目录执行 `node scripts/verify-file-connections.mjs`。FC2_DIR 指向上述受限目录，FC3_LOGIN_FILE 为平台合成账号文件。需要同一私有附件、download 和 synthetic.pdf。五路浏览器下载保持在途，额外批次被限流，业务继续读取。取消后核对 206 和原件头部。登录会更新会话，故障探针、平台探针和登出复验均须与固定性能窗分开。

固定矩阵继续使用原 HTTP 客户端、原到达率、错峰下载、SHA-256 校验与双口径。该客户端不会生成浏览器专用 Fetch Metadata，不能将其当作真实浏览器连接饱和实验。任何缺失的批次、授权、吞吐或业务调用都须单独报告，禁止把快速拒绝当作有效负载。共享机器按实际 CPU 分区记录结果。

可在双站点 campaign.json 另设 `"fetchMode":"cors"`，给已登录的两个 HTTP 客户端附加 `Sec-Fetch-Mode: cors`，让五路下载也走浏览器 Fetch 的组合限额。仅用于复现入口分类，实际浏览器连接仍由 Chrome 另测。该选项进入清单指纹及报告，两组必须相同。若只运行 `warm/60/25/8/stagger` 和 `campaign.py repeat`，只算专项补测，不能替代完整矩阵。

### JVM 线程调度诊断

只在固定矩阵之外使用。先预热，确认应用线程池稳定。宿主运行 `python3 tools/file-center/scheduler.py "$prefix"`，参数是授权实验容器前缀，例如 fc3- 后接 8 位小写字母或数字。看到 READY 后在另一终端运行一窗独立诊断负载，完整收尾后在首个终端回车。对前基线、混合和后基线分别取样，不记录进程参数、线程名称和标识。

工具在六个 JVM 的 PID 1 读取 Linux /proc 调度累计值。按线程 ID 和启动时刻配对，集合变化或计数回退就废弃该段并排查原因。端口、容器布局或线程名称变化时先核实映射。业务侧取 IAM 和 Auth 的 Tomcat 工作线程、网关 Reactor HTTP 线程，文件侧取 File 工作线程及文件 IAM 和 Auth 端口线程。后两组受 Linux 线程名称长度限制，包含监听和轮询线程。

cpuMs 为线程实际运行时间之和，waitMs 为可运行但等待 CPU 的累计时间，waitUsPerSlice 为总等待微秒除以调度次数，空闲时为 null。每段包含客户端初始化、下载错峰及收尾，比较总量要同时检查 seconds 和工作量。它们不能表示请求分位数、物理核心频率或虚拟机外的调度。诊断期 JFR 和数据库采样也不得加入正式验收窗口。

### P3-05.3 成员写入定向复核

[成员写入记录](../../specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management/V4-WRITES.md)的两组定频窗和一组串行对照可离线复算。只使用 Python 3 标准库。每次读一个完整序列，不合并两种网关缓存配置。该工具不会发起业务请求，也不替代 P3-05.7 的矩阵复核。

```sh
P=specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management
python3 tools/file-center/assess_writes.py "$P/v4-writes-short.jsonl"
python3 tools/file-center/assess_writes.py "$P/v4-writes-default.jsonl"
python3 tools/file-center/assess_writes.py --serial "$P/v4-writes-serial.jsonl"
python3 -m unittest discover -s tools/file-center -p 'test_assess_writes.py'
```

定频每行一个窗口。按序存储 create、receipt、list 各 120 条，列顺序见脚本 FIELDS，均为毫秒。auth 是普通 Auth 两次处理时长，gap 是二者间隔，snapshot 是间隔内匹配的远程策略处理时长。无法配对时对应分段为 null，保留原请求。lanes 按下载路数记录每次已验证的 64 MiB 传输起止，相对首个到达计划计毫秒，含窗前起流和窗后收尾。system 为窗口资源采样汇总。listBytes 为浏览器看到的列表 transferSize 去重值。串行每行 12 条 chain，每条依次为三步首尾差和三个调用的实际时长。

数值分位按 P50、P95、P99 输出。stability 标记最差的相邻基线差异，pairs 的 over 按每侧单独判定是否超过 10%。区间、分段和串行中位数只用于排查。校验失败会中止，成功输出报告代表数据可计算，仍须逐项查看基线、增幅、流量和测试范围。

### P3-05.3 查单分段复核

[查单链路记录](../../specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management/V4-RECEIPTS.md)采用两个独立的前后基线对。复核只需 Python 标准库，已用 Python 3.9 和 3.12 复算。下方全量工具测试还包含使用 `zip(strict=True)` 的调度用例，需要 Python 3.10 及以上，本轮使用 3.12。

```sh
P=specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management
python3 tools/file-center/assess_receipts.py "$P/v4-receipts.jsonl"
python3 -m unittest discover -s tools/file-center -p 'test_*.py'
```

- 窗口顺序固定为 b1、b2、b3、load1、b4、b5、load2、b6，网关 TTL 为 5m / 30m。原七窗复核仍使用自己的顺序。原字段见上节。
- trace、sql 和 receipt 按查单计划序号一一对应。每条 trace 按 BFF 鉴权、访问凭据校验、IAM 全段排列。各段按 assess_receipts.py 的 FIELDS 依次为相对浏览器调用的起点毫秒数、连接器调度、服务耗时、线程 CPU、借用次数及耗时、数据库命令次数及驱动耗时、Redis 等待次数及耗时、MySQL 执行、表锁、SELECT 执行、最慢单条语句的执行耗时。除起点和计数外单位均为微秒。
- sql 采用相同的三段顺序，逐命令存储驱动和 MySQL 端的微秒数。采集时用 match_receipt_sql.py 核对连接、调用顺序和时间边界，拒绝多个候选或事件复用。未匹配时服务端字段记 null，不删除请求。原始连接号、绝对时刻和服务日志不入仓。
- 输出 trace 下的 all 和 tail 分别统计全窗和每窗 HTTP 最慢 7 条。时长统一转为 ms，n 为该项配对数。IAM 全段包含访问凭据校验。线程 CPU、驱动与执行时间会重叠。先逐请求计算差值再取均值和 P95，追踪结果只用于诊断。

### P3-05.3 账号与突发负载复核

使用 Python 3.12，在后端仓库根目录执行。两个输入均已脱敏，不含原始标识、绝对时间、连接号、地址或凭证。

```sh
phase=specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management
python3 tools/file-center/assess_receipts.py "$phase/v4-accounts.jsonl"
python3 tools/file-center/assess_bursts.py "$phase/v4-bursts.jsonl"
python3 -m unittest discover -s tools/file-center
```

- 账号组延用八窗查单格式。前五窗由同一账号分别登录平台和租户，后三窗只更换平台账号。account 标识分组。callbacks 按查单序号存响应收完到 XHR DONE、DONE 到 loadend、loadend 到业务 Promise 返回、返回到验证完成的微秒数，以及是否存在 In-Crypto-Md、与校验区间相交的长任务数。四段之和应与原 verify 一致，允许 3 µs 取整误差。统计计划最慢七条时始终使用同组下标。旧跟踪文件不含两个新字段，复核口径不变。
- 突发试验按 peak、uncached、before、mix、after 排列。前两组保留原预算和浏览器缓存诊断，后三组共用调整后冻结的预算。每组 30 秒，成员分页和初始化各 25 RPS，每隔 5 秒各加 5 次。rows 存 40 ms 时隙、追加序号、接口（0 分页、1 初始化）、计划到发起和完成的微秒数及校验结果。network 独立记录接口和相对窗口零点的资源开始、发出和响应结束微秒数。首轮未采 Resource Timing，不能推断按时到达。downloads 存路号、相对起止毫秒、HTTP 状态、长度和摘要校验结果。
- plan.slots 为每个接收端的 Q、R、H、F，单副本。pools 按进程记录相对时间毫秒及各项的区间末在用量、区间内峰值、次数。无事件且无占用的项省略。dispatch 和 acquire 的峰值为微秒。all.pending 含交给执行器后尚未开始的 SocketProcessor，包含正常线程调度。job、other 的独立峰值之和只用作保守上界。system 记录采样位置和主机、容器与共享服务计数，累计量已去掉起点。检查 issues 及业务到达量，不能只看退出状态。单机诊断不替代 V3/V5 的固定窗口、冷读、列表联动、各档配对和正式复验。

### P3-05.4 实时批查复核

```sh
python3 tools/file-center/assess_avatar_batch.py specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management
```

- v2-batches.jsonl 按旧制品、关闭跨请求复用、开启跨请求复用排列。每组预热后 12 轮，交替正反序，每轮请求 1、10、50、乱序子集 7 项。order 和 digest 分别为引用顺序与逐项派生图摘要序列的整体摘要。所有响应先按独立文件库的派生图摘要、资源版本、媒体类型、长度、分片与清单核对。脚本复核样本等价性和计数。first 和 total 为毫秒，cpu、elapsed、readNs、parseNs 为纳秒，sql 保存脱敏命令类别及 MySQL 端微秒。SQL 按专池连接、授权开始与结束区间和执行顺序关联，同一事件不得复用。表名取语句的第一个 FROM 或 INTO，仅用于分类。
- v2-display.jsonl 记录 40 轮真实 Chrome 切页，从成员列表收完到每张 Blob 图片触发 load 的毫秒数。delta 为窗口前后计数差，依次为列表、File 控制、IAM 批查、内部消费、派生 GET、命中、失败、原件 GET 和驻留数量。每轮逐项核对 50 个显示名、Blob 内容和独立摘要。冷读前调用隔离 File 实例已有的 evict，下一轮不清缓存。离线脚本分别报告首图与末图 P95，需检查 over。

### P3-05.7 直连 B 复核工具

原 campaign、measure、cold、assess 和 pack_isolated 用于原 Gateway 架构 A。直连 B 使用 direct_campaign.py 中的 FC1-B-1。固定与联动两组分别生成，热和低命中各 51 窗。额外的同速成员 GET、独立 2 RPS 正反序两轮、冷读、稳定性和专项不能拼入原 102 窗。独立专项的编排名见 special()，负载和验收以两仓 ACCEPTANCE 中 V5 为准。

```sh
python3 tools/file-center/direct_campaign.py
python3 tools/file-center/direct_slo.py baseline.jsonl --deployment standard
python3 -m unittest discover -s tools/file-center
```

- direct_measure.py 私有目录 输出文件 只采同源 HTTP/1.1 的纯业务探针。先登录本机合成站点。目录与身份文件权限分别 0700、0600。目录内 ca.crt 为实验 CA，headers 为登录后的平台外租户请求头 JSON，仅有 Host、origin、referer、cookie、user-agent、in-ca-sig、in-bff-context-version。rows 为四页顺序的成员数组和租户字符串组成的二元数组，成员行依次为 ID、引用、版本、名称。所有身份及映射仅在本机临时保存。固定背景、拓扑、配置、制品、初始数据和独立资源采样由外部夹具冻结。单独执行该命令不满足矩阵验收。
- 业务原始窗逐行保存 seq、rate、seconds 和 observations。每条观察依次为计划序号、接口编号、HTTP 状态、内容通过标志、计划到发起、连接池等待、发起至响应头、发起至收完、计划至校验完成。时间为整数纳秒，接口 0、1 分别为成员与初始化，错开半个周期。首窗为预热，后续依次三次 25×60、2×60、10×35、25×35。direct_slo.py 输出各阶段 P95、P99，按同长相邻窗给出原值差、变化率和双向最大差。五秒不重叠计划块，左右各自有放回抽样 1000 次，种子 20261219，取变化率百分位区间。相邻差超过 10% 返回非零。区间不替代逐窗判定。
- direct_cold.py 私有目录 输出文件 仅用于一台空缓存 File 独占的 19620–19626 回环管理端口布局。另需 avatar.json，以合成成员编号索引 name、version、refId、sha256。先从独立夹具核对 200 个派生摘要，再验证首批响应和受理计数。冷窗没有其他业务时读取共享端计数器差值，不能用此方法拆分混合窗口的调用者。
- direct_counts.py 对固定夹具的 T、D、L、P 分别核对控制、file-session、在线访问、来源和字节消费，额外核实业务、网关与 BFF。direct_pack.py 从每档的 manifest、cold、before、after 和 baseline、main、pair1、pair2 读取冻结信息与逐请求证据。前四项为 JSON，后四项为 JSONL。--linked 要求同速真实列表及逐项对应的可见集。direct_isolation.py 的采集仅支持独占的 fc3- 前缀 Linux cgroup v2 环境。保留上游按受信请求关联的归属证据，缺少请求、角色或计数时不可从计划填充。该工具只复核时延、计数和拓扑，不能单独证明授权等价、全部资源、正式性能或阶段通过。

#### 混合短窗诊断

只用于合成数据、独立账号、受控私有桶和本机回环双宿主。运行前禁止其他发压、重新登录和业务写入。目录与引用在六个窗内保持不变。JVM、部署布局、配置指纹与受信侧计数由测试方独立保存。

```sh
python3 tools/file-center/direct_pilot.py "$FC2_DIR" /private/path/new-run.jsonl
python3 tools/file-center/assess_pilot.py /private/path/new-run.jsonl --cache hot
```

- 采用 direct_measure.py 的临时目录。额外准备平台头文件 platform，使用本机 19503 的平台会话，平台身份允许缺省租户上下文版本。url 是有权按引用下载的合成 PDF 相对路径，pdf.sha256 是 64 MiB 原件摘要。public-path 与 public.png 分别为本机合成公开图片相对路径及预期字节。directory 为平台文件目录 pageSize=50 的已核验 data 对象，avatar.json 见冷读要求。图片与文件路径仅在授权隔离环境生成和使用，不得提交本机目录。
- 单实例布局为应用管理端口 Auth 19620、IAM 19621、File 19623 走 HTTPS，Gateway 19626 走回环 HTTP。第一次 File 请求前若 http.server.requests 尚未注册，先确认普通监听根路径拒绝，确认缓存仍为空再测。不能用丢失的计数器冒充零。
- 业务、文件和固定计算背景各占一个进程，业务两接口各 25 RPS。预热 60 秒，再做 5 个 35 秒前后对照。混合窗的五路下载错开 1.6 秒，按窗内实际 bytes 计算 MiB/s，跨窗响应继续核对完整长度和摘要。联动诊断在两条命令均加 --linked，每秒额外 10 次真实 GET，按序号配对该页可见集，POST 由独立定时器触发，未及时就绪算漏发。禁止失败重试、跳过或更换有利的基线。诊断输出不含凭据。
- 拆分诊断在已测混合预热的同一组实例上另存新文件。发压和判定命令均加 `--components`。依次为基线、头像、下载、目录、公开图和基线，每窗 35 秒，两业务接口仍各 25 RPS。仅供判断哪类流量值得单独追踪。原预热失败继续保留，不能用拆分结果补齐混合窗、替换正式配对或批准切流。
- 拆分组基线不稳时，发压与判定均加 `--recovery`，独立采集各 25 RPS、35 秒的连续三个无文件窗。相邻两对中任何一项波动超过 10% 均不能恢复验证。不得拿这三个窗替换原始基线。
- 各接口已产生服务端计数时，发压可加 `--http` 额外记录 serverMs。每类为请求次数、合计毫秒数，须与独立计数的增量一致。接口有嵌套和并行关系，不可将均值直接相加或用作 P95。已存档的额外采样位于 v3-resources.json 的 http 字段。
- assess_pilot.py 核对独立聚合计数、各响应校验、错峰五路与吞吐、时延和两侧基线。control 只计头像控制，directory、original 单列，authorityTotal 为业务与文件的共享在线校验。timingUs 依次记录类别、序号、相对计划发起和验证结束的微秒数。联动 POST 的计划时刻固定比对应 GET 晚 95 ms。列表验证超过该时限、序号重复、漏发或逐秒并发采样缺失均按失败处理。缺样、错误、时延超限或基线不稳时返回非零。失败记录仍保留。诊断没有按受信链路给每个 RPC 归属，不能用它替代 direct_pack.py 或正式的 V1–V5。

#### Linux 分区诊断和稳定性复算

只在本机独占的隔离组执行。使用 Linux、cgroup v2 和带 timerfd 的 Python 3.13 或更高版本。发压和背景容器共用单调时钟。发压容器能从回环访问两个测试站点和单实例管理端口。CA 文件仅信任本次测试，证书必须匹配 127.0.0.1。夹具目录和账号文件不进入报告。

1. 将 manifest 中的 topology 单独写为 layout.json。business、authority、files、filedb、storage、fileLoad、businessLoad、background 都是互斥的 CPU 编号数组。load 容器的有效集合须等于两个发压组的并集，bg 容器只用 background。服务分配见 direct_isolation.py 的 assignments。
2. 在 bg 容器启动下列第一条命令。进度目录只允许 bg 写入，load 只读。每 512 个 1 MiB 块原子更新一次，含随机运行标记、实际绑定、块数和 CPU 时间。发压时检查采样未过期，父进程和子进程分别绑定，按绝对单调时间调度。未提供分区时沿用旧诊断的本进程组计算背景，不能和分区结果混算。
3. 宿主机按第二条命令采集前快照。在 load 容器执行第三条。命令结束后无论成功失败，宿主机再次执行第二条，将结果另存为 after.json。将两份对象分别放入 resources.json 的 before 和 after 字段。窗口之间可以另存 samples，每个采样区间都应位于压力窗以外，N 个窗共用 N+1 份快照。用最后一条命令复算。

```sh
python3 direct_affinity.py /layout.json /sampling/now
python3 tools/file-center/direct_isolation.py "$PREFIX" manifest.json > before.json
python3 direct_pilot.py /fixture /out/baseline.jsonl --layout /layout.json --progress /sampling/now --http --stability
python3 tools/file-center/assess_pilot.py baseline.jsonl --cache hot --stability --resources resources.json
```

`--stability` 对应一个 60 秒业务预热和四组各三个独立基线。只比较组内连续两窗。联动组须在采集和复算时同时加 `--linked`。每窗保留所有接口计数。分区证据不全、窗口重叠、背景进程更换、绑定不一致、服务重启、CPU 限流或采样异常时不能通过。即使稳定性合格也不能替代压力配对。已有非分区记录仍用原命令复算。

分区采集仅对独立管理客户端设置每个端口一个连接，防止同端口并发抓取指标占满本机转发器的监听队列。业务请求、文件负载和 H1 准入探测使用各自的原连接设置。不得把管理端口限制应用到真实负载上。

可选 samples 的 start 和 end 使用 Unix 秒。角色键与服务快照一致。逐角色读取 cgroup v2 的 cpu.stat、cpu.pressure 的 some total、io.stat 各设备字节合计，读取 /proc/net/dev 的收发字节、丢包及 /proc/net/netstat 的 ListenDrops、ListenOverflows。此格式适用于单业务网卡、load 共享 edge 网络的布局。回环只计在 edge 下，同一网络命名空间的监听计数不能相加。gc 中每个服务记录 jvm.gc.pause 累计次数和累计毫秒。db 和 rd 分别来自主库 SHOW GLOBAL STATUS 和 Redis INFO stats，所需字段见 direct_telemetry.py。窗口差包含监控、调度间隔和跨窗下载收尾。不能用它反推某个请求的排队时间。

#### H1 头像准入单项

热缓存准备完成后，以同一合成租户会话在独占站点运行 `python3 direct_admission.py /out/h1.jsonl --fixture /fixture --layout /layout.json`。先四批，再五批，收完后单批。每次都发送真实 50 引用请求。五批占满 H1 长流总额但只超过头像四批限制。只在这个独立的边界测试中预期一次前置 429，禁止并入 V3 健康窗。

测试入口只记录拒绝的时间、固定分类、状态、总耗时、上游响应时间、建连时间、响应头时间和 limit_conn_status。将该轮所有头像 429 行原样保留，格式为 `$msec photo $status $request_time $upstream_response_time $upstream_connect_time $upstream_header_time $limit_conn_status`。不得写入 URI、查询参数、头、身份或凭证。按 `python3 tools/file-center/direct_admission.py h1.jsonl --rejections h1.log` 复核轮次、并发、内容、错误码、入口未转发和独立接收计数。缺少入口记录时不能仅凭总量差判定限流位置。

### 直连 B 接收端 CPU 和排队诊断

只在独占的 Linux 测试容器使用。该探针会扰动接收端，须另跑不加载探针的完整序列。先冻结 [接收端清单](../../deploy/services/README.md) 的 receiverLogging、制品、CPU 分区、负载和 JDK 参数。对照日志时只切换 Auth 和 IAM，检查实际 SQL 日志及各类级别，不能把不同运行组拼入正式结果。

在本目录使用 JDK 21 构建，BYTE_BUDDY 指向已核验的本地 byte-buddy-1.17.8.jar。每次建立独立输出目录。

```sh
set -eu
work=$(mktemp -d)
mkdir "$work/classes" "$work/diag"
cp "$BYTE_BUDDY" "$work/diag/buddy.jar"
(cd "$work/diag" && printf '%s  buddy.jar\n' 2b5ddc8c1f4234bdb7cb45338a8e10a13e0e3ca473e91d5d821d681127ea8ba1 | shasum -a 256 -c -)
javac -cp "$work/diag/buddy.jar" -d "$work/classes" probe/ReceiverProbe.java
printf 'Premain-Class: probe.ReceiverProbe\nClass-Path: buddy.jar\n' > "$work/agent.mf"
jar cfm "$work/diag/receiver.jar" "$work/agent.mf" -C "$work/classes" .
```

把 diag 只读挂到两个测试容器 /diag，启动参数加 `-javaagent:/diag/receiver.jar=isolated`。仅适用本机实验的 Tomcat 线程命名及文件专口 Auth 19605、IAM 19628。须能读 /proc/thread-self/schedstat，输出为新建的 /tmp/receiver.tsv。先完成真实合成身份登录和夹具预检。停流排空、等至少一秒并确认记录数稳定，再记两个文件各自起始行偏移。运行 direct_pilot.py 后同样排空等待，取起始偏移以后的全部行。独立核对每个路由和接收端计数。偏移不明、缺行、负值、业务与文件串池、无法区分监听端口均不得推断为零等待。

```sh
python3 direct_receiver.py windows.jsonl auth.tsv iam.tsv --tail
```

支持按行读取 .tsv.gz。每行依次为处理开始时的 Unix 毫秒、固定路由类别、从执行器提交到工作线程开始、同步服务总时长、线程 CPU、线程可运行等待、借用连接总时长、借用次数。时长均为纳秒，复算输出 P50、P95、P99 毫秒及次数。调度包括唤醒，不含代理或 TLS。CPU 及可运行等待是 Linux 调度累计值的两次读取之差，可能包含边界记账偏差。连接借用含校验和驱动开销。各段会嵌套，禁止相加或直接相减推导 SQL 耗时。

可选 --tail 只接受同一 Linux 时钟的固定组，按客户端 HTTP P95 分层。对每次实际发起至收完的区间两端各留 1 ms，按相同业务路由寻找 IAM 开始时间。只统计双方都唯一的候选，列出命中 n 和该层总数 total。重叠多的慢请求容易缺配，禁止外推。这不证明正式请求关联，不能构造 direct_pack.py 的 requests。文件拒绝或内容失败的原始窗口、资源和入口记录一并保留，用 assess_pilot.py 独立判定。

逐窗准入检查在 direct_pilot.py 和 assess_pilot.py 两端都加 `--gates`。仅适用 Auth、IAM、Member 各单实例且没有其他文件流量的隔离组。管理端口依次为 19620、19621、19622。在每个压力窗前及所有响应收完后读取 ingot.file.receiver 的 accepted、rejected、aborted、expired、peak 和 active。沿用独立的管理客户端，同一端口串行读取。receiverGates 保存两个原始快照，前一窗尾和后一窗首必须相同。peak 为进程累计高水位，两侧 active 均须为零。只有边界之间的 accepted、rejected、aborted 和 expired 差值可归到这一采样区间。

按隔离站点实测的 B 路径，Auth 文件接收增量须等于文件会话数加共享在线核验中扣除业务的次数。IAM 除头像来源外另有文件调用，专口接收数不得少于实际头像批查。不需要文件授权的窗口三个专口接收增量均为零。拒绝、取消、超时、重置、缺指标或未排空都保留为失败，不能把入口 429 算作接收端拒绝。旧组不加此参数仍可按原条件复核。新采样不能代替带有受信关联的逐次核验。

### IAM 文件授权专用实例诊断

在增强版采样清单与前后快照使用 `"iamFile":true`，保留原业务 IAM 的 19621 管理转发，另将文件 IAM 管理转发到 19630。仅在私有测试网络提供。直连诊断的 direct_pilot.py 加 `--http --gates --iam-file`，复算 assess_pilot.py 加 `--gates --iam-file`。部署按 deploy/services/README.md 的增强版 IAM 专池段落核验。采样清单的布尔标志和部署预算对象各有用途，不混用。

两份 IAM JAR 的 SHA-256 必须相同，实例标识不同，前后 CPU 集合、实例、负载拓扑和每窗边界完整。资源材料中 jars 和每次 samples 的 gc 均须另列 iam-file。准入和头像批查读专池，分页与初始化读业务实例。反方向的 businessBatch、fileMembers、fileBootstrap 每窗必须都是整数零。混用共享与专池证据、反向流量、缺采样、状态码或内容错误均拒绝。没有逐请求材料的诊断不能进入正式矩阵。

专用合成夹具准备完毕后停掉其他流量。健康时执行 `python3 direct_iam_fault.py "$FIXTURE" before`，仅文件 IAM 停机后把最后一个参数改为 `offline`。原实例恢复就绪后先执行 `prime` 核对首批，再执行 `restored`。工具只访问固定回环合成站点，不负责启停。首批前新进程可能没有 HTTP 指标。prime 要求新进程批查累计恰好一次，业务实例批查零增量，核对完整内容。其余每阶段检查两批 50 项的完整内容或拒绝、八次成功业务响应和独立计数。停机时 batch 取业务实例，必须为零。停机前后另核对实际进程、网络、证书与主库连接。

本组逐类实测后，在专池健康诊断中额外核对三端准入次数。令 T、D、L 为成功的头像批、目录页和完整下载数。Auth 为 `4T+9D+14L`，文件 IAM 为 `2T+6D+10L`，Member 为 `D+2L`。公开图不新增三端授权。该核对只适用于这里的身份、数据和调用路径。不同夹具需重新校准。

### Auth 与 IAM 双专池

仅用于独占、增强版合成诊断。按部署说明核对主库和 Redis 总量、普通发现、证书与角色。前后分区快照的 `iamFile` 与 `authFile` 均须为 true。四个接收实例互异，按 Auth 和 IAM 分别核对同版 JAR。保留 IAM 文件指标 19630，文件 Auth 管理端口为 19631，普通 Auth 仍为 19620。只在测试网络内转发。压测与复算都指定 `--gates --iam-file --auth-file`，采集端另外指定 `--http` 及原分区参数。不得将诊断专池数据混入共享版窗口。

- 两端各自读取 access。业务增量须与业务 BFF 接收量一致，文件增量须与夹具一致。业务 file-session 和文件 bff-command 的增量均为 0。文件实例不可读时不得填补缺失指标。
- 每个窗间边界记录四个实例的 GC、资源和 `mysqlRoles`。主库须启用 performance_schema 与按来源汇总，同一组内保持地址唯一且稳定。使用 `direct_telemetry.mysql_snapshot(addresses, query)`，传入角色到地址的映射及执行只读查询、返回原始列序列的函数。映射仅在采集进程内使用，禁止将地址、连接信息、SQL 或凭据写入证据。该方法检测空闲连接。按来源缓存的累计计数仅在独占且无地址复用时可比较。实例重建后开始新组。
- 在专用测试 JVM 上按上节构建探针，启动参数改成 `-javaagent:/diag/receiver.jar=isolated-jdbc`。原有 8 列后追加驱动纳秒、命令数、在线身份查询纳秒、查询次数。采集前排除夹具记录并等候刷盘。按四个实例分别导出。使用 `direct_receiver.py windows.jsonl auth.tsv.gz iam.tsv.gz --dual --auth-file auth-file.tsv.gz --iam-file iam-file.tsv.gz` 复核。该模式不推断跨服务配对。原 isolated 模式和历史证据保留原格式。
- 单停文件 Auth 的专项使用 `direct_iam_fault.py "$FIXTURE" before --auth-file`，依次切换 offline、prime 和 restored。停机时缺席的是文件 Auth，业务端会话请求及缓存读取须为 0，文件返回统一 503。重启后先核实首批一次会话和三次在线核验，再核对恢复后的两批字节及八次业务。该脚本只发请求并核对计数。

### 隔离诊断的启动和低频定时器

沿用增强版双专池合成站点、固定热缓存、业务与文件发压分区及固定背景。以下采集命令仅在本机隔离发压容器运行。每次必须指定尚不存在的输出文件。采集使用 `--launch` 或 `--collect`，复核时省略这两个开关。

本机固定热缓存组从就绪检查直接进入原短窗。先按上文核对空闲入口、身份、独立接收计数、业务及真实文件可访问性。下列命令仅使用本机专用合成身份。禁止在生产入口执行。真实探测失败时停止启动，保留当次失败和日志。

```bash
python direct_readiness.py /out/startup.jsonl --launch /out/pilot.jsonl
python direct_readiness.py /out/startup.jsonl --replay /out/pilot.jsonl
```

- `--launch` 在同一进程串联三档准备、完整 60 秒预热和原五个 35 秒窗口。加 `--warm-only` 可以独立检查冷启动至完整预热，结果不能用作六窗验收。两份输出均须全新。后续完整测试必须重新开始。任一档失败中止，不重试、不放宽入口并发、不跳过预热。
- 每档按内容、绝对请求数、缓存、分区、七个 JVM 的 process.start.time、业务与文件累计计数以及三个接收端边界检查。全部排空，且跨档计数连续，才能继续。未开放这些管理指标的入口不能执行本诊断。入口重启及 CPU 放置另由 direct_isolation 前后快照核对。
- `--replay` 复核准备到预热的连续性，不会发起压力。窗间资源采样以准备组的最后一次快照作为压力组的第一个边界。后续压力数据仍要独立用 assess_pilot 及相同的参数判定。以下旧命令保留给分步检查和未分档对照。

- `python direct_readiness.py /out/startup.jsonl --collect` 依次检查两个接口各 5、10、25 RPS，头像 2、5、10 批/秒与目录 1、2、2 次/秒，公开读取固定 5 次/秒。检查无下载，失败保留在原文件。通过后仍需按原命令单独运行完整预热与连续窗口。
- `python direct_readiness.py /out/pilot.jsonl --diagnose-warm` 只读固定引用预热首窗。定时请求的 outcomes 与 timingUs 使用相同的请求类型和序号，后两列为状态码和入口标记。网络异常无 HTTP 状态时记 0，复核失败。仅在隔离入口的本地并发拒绝分支设置 `add_header X-Fc-Lab-Busy edge always;`，上游不得生成该标记。入口同时按请求类型记录最终状态、请求耗时、上游耗时、`$limit_conn_status` 和 `$upstream_status`。标记只能辅助诊断。有标记时交叉检查入口日志，缺标记不能证明拒绝来自上游。客户端重叠数按同一类型的实际起止时间计算，不能当成入口并发数。禁止记录请求内容、地址、凭据和响应正文。
- `python direct_wakeup.py /out/dispatch.jsonl --collect` 在同一业务发压分区依次执行默认、提前、提前、默认四个独立 60 秒窗。每接口 2 RPS，不加文件流量。仅专用 wake-early 窗提前 8 ms 触发定时器，在原定时刻之前循环让出事件循环。保持计划起点、校验和 HTTP 计时，另计进程 CPU。检查四窗完整性、逐次状态、绑定、背景、服务端计数和文件准入连续性。不能替代原 13 窗稳定性测试或正式补测。


### 固定负载的 CPU 分项复核

使用独占 Linux 双专池，六个应用容器中 PID 1 分别为被测 Java 进程。每个资源边界从 cpu.stat 额外读取 user_usec、system_usec。对 direct_cpu.ROLES 的各角色，使用同一容器内 `sh -c` 执行 direct_cpu.PROBE。将其标准输出直接交给 `direct_cpu.snapshot(raw, aliases[role])`，只把返回值写入该角色的 threads 字段。aliases 初始为每个角色一个独立空字典，在该组的全部边界间保持且不落盘。采样必须在相邻窗口间完成，不在请求处理过程中采集。原始进程信息和连接标识不入库。

```bash
python direct_cpu.py /out/pilot.jsonl /out/resources.json
```

容器 CPU 使用微秒。存活且两端可比较的线程按类别累计运行与可运行等待纳秒、调度次数、迁移次数、自愿和非自愿切换次数。HTTP 包含连接器和事件循环，不能据此将计算时间全部归入单个业务方法。起止间创建或消失的线程及类别变化单列，窗内完整创建又退出的线程不在两侧快照中。容器总量包含后台任务、采集开销和窗间间隔，不能与线程统计相加，也不用于修正 P95。

与分档启动配套时，给 direct_cpu.py 同时传入 `--startup /out/startup.jsonl --boundaries /out/startup-stats.jsonl`。它将复核启动交接、两组共用边界、全程实例及 CPU 放置，只汇总原压力窗口。

### 混合负载的 JVM 抽样

仅在另起的隔离诊断组使用 JDK 21。将 [hot.jfc](./probe/hot.jfc) 只读挂入六个应用，按启动时长预留录制时间。例如本机使用 `-XX:StartFlightRecording=name=hot,filename=/tmp/hot.jfr,settings=/tmp/hot.jfc,delay=45s,duration=450s,disk=true,maxsize=48m`。保留相同 CPU、连接池、门禁及完整预热和压力窗口。录制完成后，将每个容器的文件放入外部私有目录，按 gateway、auth、iam、auth-file、iam-file、file 加 .jfr 命名。原文件和编译目录只在本机短期保留，不归档原始栈。以下命令从后端仓库执行，PRIVATE 为该私有目录，WINDOWS 为本组原始 JSONL。

```bash
python3 - "$WINDOWS" > "$PRIVATE/windows" <<'PY'
import json, sys
for index, row in enumerate(map(json.loads, open(sys.argv[1]))):
    assert row["seq"] == index
    print(*(round(x * 1000) for x in row["window"]))
PY
java tools/file-center/probe/CpuSamples.java "$PRIVATE/windows" "$PRIVATE"
```

按压测墙钟毫秒半开区间归类，排除窗间采集、预热后的下载收尾等时间。要求每个进程的 CPULoad 首末时间覆盖全组、各窗有采样且未见 DataLoss。每个栈只按自顶向下首个匹配的包分类，未命中归入 other，缺栈归入 unknown。输出按窗、服务和组件汇总的执行样本数、分配样本数及分配权重字节。归类偏向栈顶库，不能识别每次请求的来源或完整调用链。样本频率、采集停顿和可采样线程都会影响分布，不可折算成精确 CPU 时间、调用次数或计费流量。

### 单机两版 B 组复测

按[已确认的性能标准](../../specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management/SINGLE-HOST-SLO.md)逐侧复算。标准版两端 P95 均不得超过 40 ms，压力相对单侧基线的增量不得超过 5 ms 与基线 25% 中的较大值。增强版对应 30 ms、3 ms、20%。均用整数纳秒判断。相对增幅超过 10% 仍提示，前后基线或连续基线差超过 10% 仍判不稳。原有 10% 压力判据限于旧记录。不得从两个档中择优。

每个缓存和列表组合依次采集冷读、连续基线、准备和原完整预热及主测、两个独立低频轮次。下例是标准版热缓存固定引用。增强版在所有命令上用 `--deployment enhanced`，在 direct_pilot 和 assess_pilot 额外加 `--iam-file --auth-file`。联动组在 direct_pilot、direct_readiness、assess_pilot 和 single_host_matrix 加 `--linked`，四页预热始终使用原固定夹具。每次换用新目录，保留失败原件。

```bash
python direct_pilot.py /fixture /out/stable.jsonl --stability --deployment standard --gates --http --layout /layout.json --progress /sampling/now
python direct_prime.py /fixture /out/pages.jsonl --deployment standard --cache hot
python direct_readiness.py /out/ready.jsonl --launch /out/matrix.jsonl --matrix --cache hot --deployment standard
for round in 1 2; do
    python direct_pilot.py /fixture "/out/pair$round.jsonl" --supplemental "$round" --deployment standard --gates --http --layout /layout.json --progress /sampling/now
done
python assess_pilot.py /out/matrix.jsonl --matrix --deployment standard --cache hot --gates --resources /out/matrix-resources.json
python single_host_matrix.py "$ARCHIVE" --deployment standard --cache hot
```

连续纯业务基线约 12 分钟，长于头像缓存 10 分钟的空闲过期时间。完成基线后单独再读四页并逐批复核第二遍的命中档、身份核验和授权计数，再进入三档准备。不在压力窗间穿插额外请求。

单组压缩档案包含 cold.jsonl、pages.jsonl、placement.json、ready.jsonl、ready-stats.jsonl，以及 stable、matrix、pair1、pair2 的 .jsonl 和 -resources.json，各自追加 .gz。准备末端与矩阵首个资源快照须相同。placement 记录部署档、缓存档、制品指纹和实际放置。标准版用共享 Auth、IAM 和独立文件库名。增强版使用双专池和独立文件数据库。两轮补测不得复用同一时间段。加 `--detail` 输出原始计时的各窗 P95、P99 及分块区间。仅通过本机性能复算仍不能证明逐请求授权关联、故障恢复、正式镜像或发布验收。旧版 `direct_replay.py` 保留原口径。

### 本机指令、访存与调度对照

只用于双专池 B 诊断。保留原固定 / 真实列表联动、两档缓存、双侧四项 P95 和全部失败。就绪后在同一进程接原矩阵，不能只截取其中一段。每轮补测另存 15 窗，需同配置已就绪、凭据覆盖全程、压力组之间无并发。轮次由调用方登记，实际以原始时间段和采集边界区分，不能将一份材料重复使用。启动准备仍按原三档固定引用，不纳入 51 窗。示意命令以隔离测试容器内的固定热组为例，低命中用 `--cache low`，真实联动在矩阵、补测及对应复算均加 `--linked`。需另启既有独立资源采集器和固定背景，保存首尾隔离材料、启动和每窗资源快照、Jar 摘要。启动和压力共用一次交接快照。

```bash
python direct_readiness.py /out/hot-ready.jsonl --launch /out/hot.jsonl --matrix --cache hot
python direct_pilot.py /fixture /out/hotpair1.jsonl --supplemental 1 --auth-file --iam-file --gates \
    --http --layout /layout.json --progress /sampling/now
python direct_pilot.py /fixture /out/hotpair2.jsonl --supplemental 2 --auth-file --iam-file --gates \
    --http --layout /layout.json --progress /sampling/now
python assess_pilot.py /out/hot.jsonl --matrix --cache hot --gates --auth-file --iam-file --resources /out/hot-resources.json
python assess_pilot.py /out/hotpair1.jsonl --supplemental 1 --cache hot --gates --auth-file --iam-file --resources /out/hotpair1-resources.json
```

- 在 Mac 上用 `cc -O2 -Wall -Werror probe/HostCpu.c -o /tmp/fc-host` 编译，`/tmp/fc-host "$VM_PID" > host.jsonl` 仅读取已核实的本机实验虚拟机，约 10 Hz。核对进程生命周期、计时开销、墙钟相对单调钟漂移、最大采样间隔和累计值连续性。以原压力时窗内首末两次完整采样做差，保留实际覆盖时长。使用 Mach 时间基转换，分别报告整台 VM 的 CPU、runnable、P 分量、周期和指令。P 是系统返回字段。CPU 时间分量不能定位物理核，runnable 与 CPU 的差不能归给特定请求，周期除以 CPU 纳秒只表示观测比值。
- 在 Linux arm64 上用 `cc -O2 -Wall -Werror -pthread probe/WorkingSet.c -o /tmp/fc-set` 编译。仅在已批准的本机分区内执行。独立的 `calibrate` 在 vCPU 2 重复 12 次，每次循环 5 亿次，每次 4 条汇编指令，扣除相邻空闲段等时估计值，检查 VM 级计数的量级与噪声。只在单列的诊断组开 `sample`，轮换 vCPU 0、2、3、6。每次分别执行 65,536 次整数运算循环和三组各 4,096 次依赖读取。随机链步幅单位为 64 字节，覆盖 16 KiB、2 MiB、32 MiB。记录线程 CPU 时间及墙钟时间，按核、工作集计算每步纳秒。各组轮换先后次序。
- 另在无应用压力的时段启动 `sample`，确认已采样后在 vCPU 4、5 开 `control`。两个线程按每 8 ms 工作 4 ms 的计划执行，依次空闲、小、大、大、小、空闲，各 24 秒。核对实际 CPU 时间、跳过次数与顺序，比较中间 22 秒。两种干扰的迭代数随访存耗时变化。访存耗时还受核型、TLB、内存、调度等因素影响，不能推算硬件缓存未命中率。不得把主动探针混入矩阵或补测。
- 三种模式分别把标准输出重定向到下述文件。先启动宿主计数，最后停止，保留完整首尾。复算使用 Python 3.12，依赖与原诊断一致。压缩证据按组由 `direct_replay.py` 复核，超限或未完成返回 1，异常退出需核对原料和汇总。只读复算不改变正式验收器。

```bash
python direct_host.py idle-host.jsonl --calibration idle-set.jsonl
python direct_host.py profile-host.jsonl --windows profile.jsonl --probes profile-set.jsonl
python direct_host.py contention-host.jsonl --control contention-control.jsonl --probes contention-set.jsonl
python direct_replay.py "$R" profile
python direct_replay.py "$R" hot --matrix
python direct_replay.py "$R" hotpair1 --supplemental 1
```

### 单机功能与容量抽样

`--sample` 是独立的 20 秒联动基线、20 秒全混合和 20 秒联动基线。两接口各 25 RPS，不替代预热、51 窗主测、连续基线或两轮独立补测。采集如遇漏发、授权不符、拒绝或校验错误须停下保留记录。抽样不授权进入 P4。

```bash
python direct_prime.py /fixture /out/pages.jsonl --deployment enhanced --cache low
python direct_pilot.py /fixture /out/sample.jsonl --sample --deployment enhanced --linked --auth-file --iam-file --gates --http --layout /layout.json --progress /sampling/now
```

标准版用 `--deployment standard`，去掉两项专池开关。增强版使用 `direct_iam_fault.py` 的 `--auth-file` 或 `--dual-iam`，每次仅停对应的专池，执行 before、offline、prime、restored 四个阶段。脚本只探测隔离测试站点。不可用时检查文件错误体、普通业务状态和分端计数，恢复后核对首批授权与图片摘要。

在后端仓库根目录核对当次材料。先验证校验清单，以下复算已完成的标准版低命中抽样。复算增强版热组时替换目录、缓存和部署档并补齐两个专池参数。增强热组按时延判定会退出 1。完整长测诊断用 `single_host_matrix.py` 指定相应目录，不能把中断或抽样送入完整矩阵。

```bash
e=specs/changes/archive/2026/20261216-framework-file-center/phases/phase-03-management/v3-single-host
(cd "$e" && shasum -a 256 -c SHA256SUMS)
a="$e/sample/standard-low"
python3 -B tools/file-center/assess_pilot.py <(gzip -dc "$a/sample.jsonl.gz") --sample --deployment standard --linked --cache low --gates --resources <(gzip -dc "$a/resources.json.gz")
```
