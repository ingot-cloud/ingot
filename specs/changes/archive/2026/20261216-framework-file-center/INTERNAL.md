# File 与业务服务的内部接口

仅供可信代理及受管服务调用。浏览器、公共 Gateway、应用直连端口均不得暴露 `/inner/**`、预检或内部取件路径。业务授权接口与文件事件按来源分开，不能用服务身份代替用户读取资格。

> [P3-05 直连增补](#p3-05)前两项已实施。文件入口使用独立受限身份，原 Gateway 的权限不扩大。本文中的内部路径均不注册到公开路由表。

## 1. 服务身份和 SDK

`ingot-file-api` 提供精简 DTO，`ingot-file-client` 提供 FileClient、FileAccessProvider、事务适配器和事件投递。来源注册表将 purpose、domain、资源键、允许动作、字段与服务发现名显式绑定。首批 IAM、Member 和 File 自有资源。拒绝未注册的组合、浏览器指定的来源与动态 URL。

采用项目内部服务认证和受保护网络，每对调用方/接收方按用途独立密钥。签名覆盖调用方、接收方、方法、路径、请求体摘要、UTC 时间、一次性随机数、传播的身份摘要。验签时间窗 30 秒，窗口内拒绝重放。重试使用新随机数和同一业务操作 ID。用户委托调用保留原有 Bearer 和受签的可信上下文，接收方重新在线认证并核对域、租户、成员、账号类型与应用一致性。系统事件、清理及定时作业仅用各自受限的服务身份。依赖不可用拒绝或待核对，禁止使用旧授权。

内部 JSON 沿用 R 和 [客户端错误约定](./API.md)，额外的身份不匹配返回 403，未知目标返回 404，状态冲突 409。ID 为字符串，时间 UTC Z。下表路径是目标服务实际路径。除二进制外使用 JSON。

### 实时权限与职责

- `ingot-access-control` 增加按请求实时求值方式。File 与 IAM、Member 的文件授权都绕过平台读取热缓存和各类降级。一次批量请求可按相同身份、资源、动作复用求值，逐项计算范围、字段和版本。租户、App 与平台身份分开。会话失效拒绝，依赖超时 503。
- 平台文件操作由 File 调 IAM 的 `POST /inner/file/v1/management/check`，请求 `{requestId,resource,actions[],scopeKind:PLATFORM/TENANTS/GLOBAL,tenantIds?}`。身份由受签委托恢复。返回 `{items:[{action,allowed,explicit,scope,until?}]}`。scope 为 `{kind:PLATFORM/TENANTS/GLOBAL/NONE,tenantIds?}`，TENANTS 只给明确组织集合，传入的组织条件只能收窄。普通范围和高风险显式范围已取交集。服务端据 [API 第 5 节](./API.md) 判断何时还须 explicit，缺项、未知范围或授权源异常不可放行。
- IAM 在原授权约束下按当前成员、固定角色版本、精确操作和有效期核对直接分配，不能从 SYSTEM 聚合后的 ALL 倒推 explicit。高风险动作须可追溯至一条覆盖该动作和目标的有效直接普通分配。沿用 IAM 的授予边界和审计，禁止以自授、组、委派或动态超管扩权满足显式条件。无此分配默认拒绝。全局模板或空间操作必须有对应全域治理授权，文件内容仍须独立授权。客户端无权提交 explicit 或指定当前身份。

## 2. File 调用来源服务

| 路径（POST） | 输入 | 结果与约束 |
|---|---|---|
| `/inner/file/v1/uploads/check` | `{purpose,targetId?,filename,contentType,size}` | `{source,actorKey,ownerKey,resource,resourceTenantId?,field,limits,expiresAt}`。按原始业务场景重验动作、范围及可写字段，来源按身份与业务目标确定归属 |
| `/inner/file/v1/uploads/register` | `{operationId,uploadId,fileId,actorKey,ownerKey,resourceTenantId?,purpose,targetId?,expiresAt,digest}` | 来源在本库唯一登记凭证，返回 `{uploadId,state:READY/BOUND/CANCELLED/EXPIRED,refId?}`。同号异参数拒绝。登记前重新核验，不能续期 |
| `/inner/file/v1/uploads/resolve` | `{operationId,uploadId,intent:QUERY/CANCEL/EXPIRE}` | 同登记结果或 UNKNOWN；与本地绑定共用行锁。取消及到期在来源库写终态，迟到的登记不得复活。无法证明终态时不清理 |
| `/inner/file/v1/access/batch` | `{requestId,action,variant?,avatarContext?,sessionBinding?,items:[{refId,fileId,resource,resourceTenantId?,targetId,field,generation,contentVersion?}]}` | 每组 1–50 项，返回 `{items:[{refId,decision:ALLOW/DENY,until?}]}`。缺项、额外项、重复项、超时或不可信答复按授权故障整批 503 |
| `/inner/file/v1/metadata/scope` | `{requestId,resource,action,tenantIds?}` | `{rules:[{resource,tenantIds?,fields[],searchableFields[],until?}]}`。仅已登记的平台或具体组织范围和字段白名单，不能返回原始 SQL。缺精确规则的资源不开放目录查询 |
| `/inner/file/v1/references/check` | `{fileId,operationId,knownRefs:[{refId,key,generation}],reservationIds[]}` | `{state:IN_USE/FREE/UNKNOWN,refs:[{refId,key,generation}],watermarks:[{key,generation}],pendingUploadIds[],pendingOperationIds[],checkedAt}`，按文件查全量活动和在途事实，返回每个相关 key 含解除墓碑的水位 |
| `/inner/file/v1/artifacts/resolve` | `{operationId,taskId,uploadId,intent:QUERY/CANCEL/EXPIRE}` | `{state:PENDING/COMMITTED/CANCELLED/EXPIRED/UNKNOWN,taskVersion?,refId?,generation?}`，由持有任务行锁的来源裁决，见第 3 节 |

动作 `THUMBNAIL/PREVIEW/DOWNLOAD/MANAGE_PREVIEW/MANAGE_DOWNLOAD/SHARE` 映射到注册的业务场景，不能相互替代。variant 为 SMALL/MEDIUM/LARGE/ORIGINAL，预览未给 size 时按 ORIGINAL 校验，缩略图禁止 ORIGINAL。按目标和字段重建可访问场景，不能凭管理元数据或缩略图资格查看原件。

`metadata/scope` 的 action 取 LIST/DETAIL/REFERENCES/AUDIT。主体的实时操作范围与来源规则在 File 查询前取交集，按 source、resource、组织及字段执行白名单过滤，缺省 tenantIds 仅平台资源。只允许 filename、ownerLabel、uploaderLabel、targetLabel 等已声明可见字段，searchableFields 必须是可见字段子集。来源若有更细对象限制且无法无损表达，拒绝该类目录查询，禁止先分页后过滤。多引用行只投影共同可见字段，引用按各自规则独立裁剪。来源不可用整次 503。统计复用 LIST 规则。无业务来源的独立文件由 File 在本地执行同等审查，不能反向调用自身。禁止把前台正文或文件名传给来源做逐行搜索。

系统分享取件通过专用 `POST /inner/file/v1/shares/check` 带 `{shareId,refId,generation,creatorKey}`，来源从权威数据复核原创建者有效、具备分享与下载权限、当前角色和范围有效、引用及对象未变化，返回 `{allowed,until?}`。代管分享还要检查创建者当前显式授权和引用权限，由系统专用检查按持久化的创建者事实核对，不能伪造该用户的委托会话。不接受匿名传入用户身份，不借用旧会话。未提供检查能力时该用途不允许分享。

来源从本库批量解析引用、当前目标和字段，重新校验目标仍指向相同 fileId 及代次。员工头像结合对应业务的操作、对象范围和字段投影。导出按任务发起人、状态、截止和来源 access.check。无需为不可见对象解释拒绝原因。平台管理检查另用管理授权，未声明跨租户管理内容能力的来源拒绝。禁止循环回调 File 或在序列化器内发 RPC。

## 3. 业务事务与引用同步

### 身份与引用

- `actorKey` 记录本次操作者，上传凭证另绑原始身份和上下文。`ownerKey` 为来源认定的实际文件所有者，不依赖本次操作人。`key={source,resource,resourceTenantId?,targetId,field}` 为稳定业务键。resource 用完整资源键，由来源注册为写入同一字段的唯一规范键，不能由操作域、purpose 或不同读模型改变。平台自有资源使用明确的平台归属，租户对象必带目标组织。
- 创建时目标尚不存在，可先登记受身份和用途约束的临时归属。在来源事务取实际 ID 后确定 ownerKey、key 和归属，File 根据受签事件校验登记用途、原操作者和允许的归属转换，冲突隔离。平台代管组织 Logo 与组织自行维护使用同一组织的同一 key。
- 来源按 key 保留当前行与单调 generation，初值 0。锁定目标后每次有效替换或解除只递增一次。解除保留代次墓碑，再次上传不归零。每条绑定新建 refId。File 对 `(key,generation)`、refId 和 `(source,eventId)` 分别唯一。同一文件多个引用分别计代，不能用操作者、ownerKey 或 fileId 作代次键。

### 表单与业务操作

1. File 分配 uploadId 和 fileId，私有暂存、校验内容后 register。来源库 `fw_file_binding` 按 uploadId 唯一，记录凭证身份、实际或待定所有者、用途、目标、fileId、截止与状态。登记、取消、过期、消费锁同一凭证，先到取消写终态防迟到登记。未确认登记保留文件。
2. [业务写入矩阵](./API.md) 全部入口先在来源登记 `fw_file_operation`，按域、应用、租户、主体和 requestId 唯一，绑定方法、路径、规范化业务参数的带密钥摘要。校验 h2 后取字段存在性，禁止保存请求明文、密文、一次性密码或可重放结果。先短事务持久化 PENDING 与执行租约，重复号只能观察，异载荷拒绝。
3. 业务事务锁定操作行和目标，核对租约代次、业务版本、字段存在性与写资格。缺省不改图，明确清空才解绑。消费凭证时检查 READY、原始身份、目标、用途、截止。任务或表单更新、凭证消费、`fw_file_reference`、`fw_file_outbox` 和 COMMITTED 结果同一事务。创建保存实际对象 ID。禁止持有绑定锁等待 File 确认。
4. 明确回滚后另起事务在原租约条件下记 FAILED，未过期 READY 可由新意图使用。提交结果未知按原号查权威库，PENDING 只等待。修复作业获取同一行锁，确认事务已结束且租约失效后条件终止并递增租约代次，迟到执行者不得提交。查询继续按当前身份和业务授权裁剪。操作完成后至少保留 24 小时，未决不回收。

### 引用事件

`POST /inner/file/v1/reference-events` 由来源提交后投递，消息为 `{eventId,key,actorKey,ownerKey,generation,previousRefId?,current?:{refId,fileId,uploadId?},operationId,occurredAt}`。缺 current 表示解除。回复 `{eventId,state:APPLIED/DUPLICATE/STALE/GAP,appliedGeneration}`。同事件异载荷或同代不同事实拒绝并告警。File 将消费结果、当前引用、凭证状态和代次水位同事务提交。

| 时序 | File 处理 | 来源 outbox 处理 |
|---|---|---|
| 刚好下一代 | 核对 previousRefId，原子替换并返回 APPLIED，再按序处理等待项 | 确认该事件 |
| 缺序 | 保存待补序载荷，返回 GAP 和已应用水位，不增加水位 | 不确认，补发缺失代次后重投原号 |
| 相同事件重投 | 仅已应用返回 DUPLICATE，待补序重新判定 | 仅终态可确认 |
| 落后于水位 | 确认已被相同业务链覆盖后返回 STALE，冲突待核对 | 核对水位后确认，不覆盖较新引用 |
| 超时或未知 | 保持当前状态，不能判定为无引用 | 原号幂等重投、退避告警、双向对账 |

示例，平台将组织 1001 的 Logo 置为第 1 代，租户替换为第 2 代。按 2、2、1、2 到达时，前两次均 GAP，补齐 1 后只保留第 2 代引用。未同步期间来源按当前绑定拒绝第 1 代访问，第 2 代未登记时占位。

### 导出与物理清理

1. 来源按生成尝试固定 operationId，任务、操作号和版本先持久化。`POST /inner/file/v1/artifacts` 传 `{operationId,source,taskId,ownerKey,purpose,filename,size,sha256,expiresAt}`，按服务身份、来源白名单及任务归属登记，返回 `{fileId,uploadId}`。`PUT /inner/file/v1/artifacts/{uploadId}` 以有界内网流校验，返回 `{fileId,state:READY}`。相同操作和摘要重试返回同一结果，异载荷拒绝。
2. 来源将生成成功、任务 SUCCEEDED、引用、操作 COMMITTED 和绑定事件本地原子提交。成功、失败、超时作业及取消必须持同一任务锁，按 taskId、operationId、任务版本及当前运行态条件变更。成功先提交则取消失败，取消先提交则迟到成功失败。自然到期的成功任务另以同一锁转 EXPIRED 并提交解除事件。下载授权每次查来源，登记未达为 PREPARING。
3. 原服务以 `POST /inner/file/v1/artifacts/{uploadId}/cancel` 提交 `{operationId,taskId}`。File 必须调用来源 artifacts/resolve，取消意图请求来源先裁决。COMMITTED 返回 BOUND 并修复延迟事件，来源确认取消才返回 CANCELLED，PENDING、未知或超时返回 UNKNOWN 并保留待核对。已过期任务须等解除同步。失败或失联不能按未收到事件推定可删。禁止业务服务删除存储对象。
4. File 自初装起独占受管对象的物理清理。新绑定必须持有有效预留，按 fileId 与清理互斥，禁止通过裸 fileId 复用。多引用必须逐条登记，最后一条解除前不可清理。清理先在 File 条件登记排他作业，阻止新增预留，再于事务外向所有登记来源核对凭证、操作和引用。仅全部 FREE、水位一致且无 GAP、预留、未决操作、保留锁、在用引用或冲突时，按作业代次和文件版本条件进入 PURGING。任一未知、迟到事件或版本变化都停止清理并复核。删除与搬运互斥，按不可变版本幂等清理，保留墓碑与失败重试信息。

## 4. 代理内部协议

- 读请求仅在 File 控制路由接受服务端签发的 `X-Accel-Redirect: /_ingot_file/read/{nonce}`。nonce 随机、单次、最长 15 秒，不超过各资格最早截止。多实例共享短期指令，绑定本次可信入口请求 ID、站点、主体摘要、方法、版本、Range 及已授权清单。Nginx 覆盖外来请求 ID 和相关头，内部 GET 使用受认证通道，主动清空原 POST 正文和 Content-Length。HEAD 保持无正文。消费失败或超期终止，不把 nonce 当作可转发授权缓存。
- 内部 `GET /inner/file/v1/transfers/{nonce}` 原子消费，批量返回 manifest 与分段，原件只交给第二个受限 internal 存储位置。地址由服务端签给固定上游，内网解析和存储签名仅在可信网络有效。禁止客户端直达或任意二次跳转。失败保留状态码、统一过滤 XML 和存储头；已发字节不再拼错误 HTML。
- P3-05 由受信反代经独立内网监听和双向认证直达 File 的 `POST /inner/file/v1/transfer-checks`。本阶段只开单流 PUT，分片仍关闭。该路由不注册在公网路由表。服务端覆盖外来可信头，绑定可信代理和 File 入口身份、原始方法、规范化路径、站点、Origin、Cookie、指纹、组织版本、长度与摘要。授权子请求无正文，File 复核用途、归属、分片、并发和字节预算。成功只在内网返回一次性许可，原 PUT 附许可到 `/inner/file/v1/transfers/{nonce}`，校验实收字节。任何预检失败均不向上游传正文。
- 代理适配器须能读取预检状态、受限错误体和白名单响应头。仅明确许可才放行。401/403 保持身份语义，409 保留 BFF_CONTEXT_CHANGED 或版本冲突，412 保留受信的 CHALLENGE_REQUIRED 与白名单字段，413/429/503 保留限额、Retry-After 或依赖故障。未识别或超时按 503 拒绝。只按 2xx、401、403 判断的代理配置不足以实现该协议，P3-05 需在新入口实测完整映射。
- 内部标识和存储查询串不写日志。入口模板只对可信控制响应处理内部重定向，其他路由忽略同名响应头。双域名、同 IP 双端口、直连应用容器、额外 TLS 终止层均验证精确 Host、同源限制和内部路径不可达。

## P1 执行与复核细节

1. 接收方先重新认证原 Bearer，使用已认证 Actor 与凭证摘要重建委托签名输入，校验实际路径和原始请求体，随机数只能消费一次。线上注册只允许受管 HTTPS 目的地，明文回环仅供隔离夹具。用户委托与系统事件使用不同密钥。来源按当前映射核对完整业务键、fileId 和 generation。上传声明的 limits.maxBytes 为可接收上限。
2. File 创建会话与写入操作结果同事务。complete 与 cancel 各自以 active_key 保证同会话同类未决意图唯一。60 秒执行租约递增版本，迟到执行者不能推进状态。查单只在原身份实时重验后续办，禁止后台持久化用户凭证。START 尚未执行，VALIDATE 需要重新读取并校验，REGISTER 先向来源核对，只有已通过校验且来源确认 UNKNOWN 才按原登记号补登记。来源已经提交但事件未到时等待事件核对。取消按同号终态核实，绑定优先时不删除。超时作业只终结已过期且未进入登记的本地步骤。
3. 来源消费前按用途注册的 BindingRule 验证来源、规范资源、字段、组织、目标及所有者。创建或推导目标必须显式声明允许的转换。File 在收件时复核。每代独立事务，补序异常后继保留 conflict 标志和告警，不能回滚已提交的前序或越过错误代次。来源保留未确认事件以供复核。

## P2 复审补充约束

- 在上传行上串行领取唯一 `file_put.writer_id`。租约为 120 秒，核对失败按次数退避至最多 64 分钟。到期只授权核对，禁止启动第二个 PUT。写入与取消先后到达均按上传行加锁，再更新写入记录和预留。若存储结果未知，保留 STAGED、reservation 和待核对记录。缺失或摘要不符不能判定为未写入。核实前不得删除。值班人员按告警中的上传号核对写入日志、长度与 SHA-256，恢复存储后由补偿任务再核对，不手工改终态。
- 同实例同时最多 2 次校验。complete、上传状态查询和 File 操作查询都经同一执行入口，繁忙返回 429，已受理的操作保持 PENDING，客户端使用原操作号查询。上传响应的两个字节计数按既有 FC1 样例输出 JSON 数值。
- 仅图片校验通过后登记 `file_image_job`，阶段推进和登记同事务。导出任务不入队。队列满、回源或派生失败都按到期时间重排，首次 30 秒，最多 32 分钟，原件校验失败时本轮只读一次。成功写齐三个版本后删除对应任务。
- `file_reference_conflict` 独立记录键摘要、代次、冲突指纹、首末时间与次数。冲突首次写错误日志，`ingot.file.reference.conflicts` 累计每次拒绝。来源扫描达到 5 次仍未确认的投递并告警。值班人员按键摘要和代次核对来源业务行、引用、原始 outbox 和 File 水位。纠正错误发送方后用原事件号及已确认的原载荷重投，按来源 confirmed_generation、未确认数量和双向差集验收。不同事实不能改写已应用事件或手动推进水位，历史冲突记录保留。

## P3 复审实施约束

metadata/scope 可在一次委托中发送 resources 数组和一个动作，按各资源返回 rules。写动作使用 CONFIGURE、DISABLE、ENABLE、DELETE、RESTORE、PURGE、PUBLISH、UNPUBLISH。未声明的业务管理或不可表达的对象、头像字段范围拒绝，平台不代管租户成员和个人导出。清理签名 references/check 在同一个来源快照内核对凭证、操作租约、任务和事件水位。expireUploadId 仅供服务确认到期的未绑定凭证，不得取消未过期凭证。未知保持预留。导出按来源任务版本终态裁决。

## P3 二次复核执行约束

- metadata/scope 响应规则增加 writable 布尔值，缺省 false，精确到来源、资源和组织。读规则不得推出写权。来源在同一委托内求读写交集，组织 Logo 将只读组织与可写组织拆为互斥集合。平台成员头像还需 UPDATE 的全范围与统一字段编辑权，App 用户需要全局 USER_UPDATE。写操作与查单按本次操作重新求值。file_link_history 在绑定事务中记录规范资源和组织，列表与总数共同使用，返回前再核对绑定业务键。
- file_governance_request 唯一键先占位，冲突按已提交摘要裁决。同步管理的 file_operation 只在本事务内处于 PENDING，不用可接管的 60 秒工作租约。失败回执仅在业务保存点回滚后提交，授权失效、审计异常、版本围栏丢失均不得提交业务写。配置已失效的公开资源撤下旧版本，PUBLISH 生成新地址。
- 导出使用 file_put，SHA-256 核实采用固定缓冲区。派生按文件、规格唯一登记 file_variant_put，关联原件行锁和派生租约，事务外 PUT。取消不得绕开未决写入，租约过期不等于物理写已结束。确认成功或回读长度、摘要一致才解除保护，无法核实保留并继续核对。
- 到期凭证按 file_expiry_check 的 next_check 调度，未尝试优先，每轮最多 50，首次 120 秒，逐步退避至一小时。来源 UNKNOWN 不推断取消。到达销毁提交点之前六次失败保留 CleanupBlocked 历史和版本。自动开关打开时一小时后重新排队，新作业执行完整来源和保留复核。已在 PURGING 的对象不得恢复，继续退避重试。受限于回收站和来源写权限的授权用户可以查看进度及重新发起合规销毁。
- MySQL 驱动使用只读前向流按 policy_files 索引顺序计算摘要。草稿不锁模板，保存重新锁定并复算。只在延长保留时批量更新既有对象，缩短或清空设置不得缩短既有保留锁。扫描仍为线性复杂度，不能从小库测试外推。

## P3 会话核验与分流（P3-04 已测对照组）

以下三节保留改造前约束和性能对照。P3-05 沿用所有校验及截止语义，文件入口调用身份、授权优化和部署路径以文末增补为准。

- 仅服务验签确定为 Gateway 的 `READ_SESSION` 返回内部 `BffLedgerResult.relayIdentity`。同一事务按 Cookie、绑定、当前代次、实际 AT 摘要、撤销范围和数据库时间核对，按摘要回读的会话行与已解码行完整相等才复用解码。Auth 同时验证 JWT 签名、issuer、kid、sid、账号、租户和唯一 audience。指纹、当前上下文与交付确认仍是必要条件。字段不进入浏览器、日志或任何共享缓存。
- 仅当次中继的原请求对象一次性消费身份。凭据、主体、客户端或租户矛盾拒绝，缺失、改写、到期或直接 Bearer 仍走 `/inner/session-authority/access`。File、IAM、Member 独立在线认证。IAM 仅在已验证委托后的同步只读事务中为 `access/batch` 和 `metadata/scope` 同身份复用实时求值，完成和异常均清理。授权过期重查，改密、逐项范围、本人例外、字段及当前引用核对不变。
- 文件侧 Gateway 与业务 Gateway 使用独立实例和连接池，文件池的 `ingot.security.session-authority.base-url` 指向文件侧 Auth。File 的 IAM 来源地址与 File、Member 查询在线授权快照的服务发现均须指向同版本文件侧 IAM，IAM 的 Auth 也随池隔离。所有副本使用相同的实时权威账本、IAM 主库、密钥世代和原有调用方权限。优先更新 Auth，再更新 Gateway 与 IAM，最后切私有入口。禁止故障跨池回退和从延迟副本读取权限。

### P3 截止与凭据白名单

Auth 只为 Gateway READ_SESSION 返回白名单中继，含实际 AT、会话匹配字段、事务与指纹校验字段和在线身份最小投影。BFF 原刷新能力保留。受保护读沿用 Decision.until、Scope.until（UTC Instant），聚合 JWT、在线会话、IAM/Member 实时授权、导出任务、引用、策略与传输时限，取最早截止。来源成功的受保护读取必须给出截止，缺失或不确定时拒绝。票据竞争获取锁后及响应提交或交给内部回源前再次校验。已开始的流不逐块重新授权。

### P3-04 在线核验的取时和复用范围

BFF 中继在同一账本事务内读取已认证的 Cookie、浏览器绑定和会话，按实际 AT 摘要回查凭证、会话和根。根 ID、应用、当前 SID、代次和完整会话行须一致。复核作用域后再读取数据库 UTC 时间，按 Cookie 和绑定中较早的截止时间、会话、根、AT 和交付恢复窗口逐项判定。任一期限缺失或已届满均不得沿用先前读到的身份。资源端仍单独执行实际 AT 在线核验。按 key ID 读取的公钥需要从账本逐次验真，VERIFY 状态按数据库时间检查退役期限。不得将之前请求的时间或结论带入本次。

IAM 过滤器在一条查询里同时验证有效账号、所属域、成员和强制改密标志。租户还必须存在、启用且归属相符。方法执行阶段按原流程重新核验。字段快照仍实际加载资源、规则和上限，无行目标规则时可省去仅用于目标匹配的部门预载，无操作规则时可省去仅用于匹配动作码的重复目录查询。查看者操作限制、范围、默认值和平台上限继续生效。

<a id="p3-05"></a>

## P3-05 文件独立入口内部协议（本轮限 .1、.2）

### 1. 入口与 Auth 的最小权限

| 调用 | 调用方与权限 | 请求及结果 |
|---|---|---|
| `POST /inner/session-authority/file-session`（拟新增） | 仅 File 的 `FILE_ENTRY` 服务身份，精确接收方 Auth，独立密钥、证书和路由白名单 | 仅核验已交付的后台 Cookie 会话。无首次交付、恢复或任意账本命令权限 |
| `POST /inner/session-authority/access`（扩展后台身份投影） | File、IAM、Member 各自 RESOURCE 身份 | 原实际 AT 和 sid 在线认证语义不变，每个资源服务独立执行 |
| `POST /inner/session-authority/bff-command`（原有） | 原 BFF 和业务 Gateway | 不新增 File 权限。File 不得签发、切换、刷新、替换、注销或管理会话，不得借用 Gateway 凭据 |
| `POST /inner/file/v1/transfer-checks`（改路由） | 仅受信文件代理到 File | 无正文子请求。原始请求事实由受信代理重建，成功只返回内部一次性许可 |
| `POST /inner/file/v1/access/batch`（扩展） | 受签 File 委托到注册来源 | 本文「File 调用来源服务」的批量判定，可选标识仅送 IAM 的租户成员头像分组。外部浏览器不能指定来源、动作或 SQL |

**新接口的请求与白名单返回**。内部 JSON，沿用 R。新接口标识均为字符串。UTC 时间右端点不含。请求及返回均禁止日志、链路采样正文、异常回显、缓存和浏览器透传。

```text
FileSessionRequest = {
  requestId, appId, site, originalMethod, originalPath, origin?,
  sessionId, contextVersion?, clientIp, userAgent, deviceFingerprint?
}
FileSessionResult = {
  requestId, appId, domain, clientId, sid, userId, userType,
  tenantId?, contextVersion?, sessionGeneration, accessToken, until
}
```

requestId 为本次内网请求的唯一关联号，不能用作身份或幂等凭据。site、appId、originalMethod、originalPath、clientIp、userAgent、origin、contextVersion 和 deviceFingerprint 按原 BFF 格式，必填条件见下。domain 限 PLATFORM/TENANT，新接口的 userId 与 tenantId 为十进制字符串，转换到资源身份时按原 ID 类型精确校验，userType 沿用权威身份的字符串枚举值，均不经过浏览器。tenantId 和字符串 contextVersion 只在租户域必填，平台域省略。sessionGeneration 为当前已提交会话代次的十进制字符串，区别于引用 generation 和公开 contextVersion。until 为 UTC ISO 8601 Z。拒绝缺失、重复、未知字段和不符合域约束的响应。内网 requestId 与代理 X-FC-Request 由受信服务关联，浏览器不提供。

1. File 入口证书与服务身份分别校验。File→Auth 走认证内网、沿用账本服务签名和防重放，签名覆盖调用方、受众、方法、路径、完整体摘要、时间和唯一 nonce。验签时间窗取现有上限与 30 秒的较小值，跨副本拒绝重放。验签防重放按接收方、调用方、密钥世代和 nonce 原子登记至签名全部可接受时段结束（含允许的未来时差）。登记状态未知拒绝。服务密钥与资源认证、文件代理和来源委托分离。服务权限按角色与接口双向校验，原有通用验签入口也要拒绝 FILE_ENTRY 越权访问 /access 和 /bff-command。Auth 拒绝越角色、跨接收方、非法站点及非文件路径，外部不能直达。sessionId 是当前应用的 HttpOnly 会话 Cookie 值，sid 是权威在线身份标识，两者不得混用。不得传 Cookie 全文、RT、权限列表或自报主体。
2. site 为精确受信的 HTTPS 宿主及端口，originalPath 为规范化的外部文件路径，不含查询或凭据。原始方法含 PUT、HEAD。对上传预检，内网方法为 POST，原始方法仍为 PUT。后台和 App 受保护请求不允许借匿名通道获取许可。站点映射决定 appId、域和 OAuth 客户端。后台 Cookie 模式下只选本站 Cookie，重复同名拒绝，另一应用的 Cookie 不参与认证。非 GET/HEAD 请求必须有准确 Origin，跨域预检不放行。Tenant 头不能选身份，平台不带租户，租户值必须与会话一致。租户要求 contextVersion，与权威事务版本匹配。DEVICE 要求设备指纹，IPUA 按可信链客户端 IP 和 User-Agent 复算，不降级。File 和 Auth 共享校验规则，不把浏览器提供的内部头作为证据。
3. Auth 在同一权威事务内复用 READ_SESSION 的验证步骤，只允许已提交、已激活且已确认交付的当前会话。逐次认证 Cookie、绑定 epoch、宿主、当前根、代次、实际 AT 摘要与会话行、签名、issuer、唯一 audience、clientId、sid、主体、租户、撤销范围、指纹及交付。交付事实必须属于当前根、代次、操作和实际 sid，即使处于恢复窗口也不能把未交付视为有效。最终复核前发生替换、切换、撤销或绑定失效必须拒绝，保留原事务一致性与锁序。请求 DTO 不接受 action、confirmDelivery、sid 等控制字段。禁止调用 confirmDelivery、写交付时间、续期、刷新或推进任何会话行。防重放登记和审计单独处理。以最终数据库 UTC 时间核验所有硬期限。until 取本次最早有效截止。内部返回只含上述字段，实际 AT 只供 File 资源认证和原有受签用户委托。不得把应用 Cookie 传给来源服务。
4. File 对响应来源、requestId、应用、域、客户端、用户类型、租户、上下文版本、会话代次与期限逐项比对，使用实际 AT 独立验签并在线核验，匹配主体后再执行改密、账户、动作与资源校验。可信上下文仅在原请求存活，异步、异常和取消均清理。App 仅走原 PKCE Bearer 资源认证，核对 audience、客户端及 Tenant、会员和有效组织关系，无后台中继。双凭据有歧义时拒绝，认证失败禁止切换到另一身份链。显式发布路径剥离用户凭据，只验当前发布资格。
5. 缺失、未交付或无效会话、令牌或指纹返回 401 IdentityInvalid。越权或错误 Origin 为 403。组织版本缺失或过时为 409 BFF_CONTEXT_CHANGED。可信依赖超时、签名链异常、响应缺字段或不一致不得发许可，调用端按 503 AuthorizationUnavailable 拒绝。内部未授权服务自身请求返回 403，外部不得看到服务身份细节。无响应、502/504 在代理处统一 503 FileUnavailable。写入未决查原单。

**交付和在线身份字段**。原 BFF 及原业务链保留首次交付能力，宿主经 me 接纳身份。File 不得以内部请求补做 me。原 `/access` 继续使用实际 AT 与 sid。配套 Auth 对已认证后台资源调用补充受限响应字段 `sessionBinding:{appId,sessionGeneration,contextVersion?}`，来自本次账本核验的同一根和操作，租户必有 contextVersion，App 不走此扩展。File 将 /access 的身份、sid、投影与 file-session 对照并取最早截止。IAM 的列表和文件委托各自在本次受保护请求内从在线结果取得上述投影和 sid，按实际 AT、clientId、当前账号和成员核对。不得复制浏览器自报值，也不新增前端会话字段。缺少必需的认证字段时 503。仅可选优化所需的材料不全则禁止签发和命中，保留完整实时鉴权。

FILE_ENTRY、RESOURCE、来源委托、系统作业分别配发凭据，按 mTLS 对端、签名调用方、受众与接口联合校验。共享 Auth、IAM、Member 按验证后的直接调用方及委托用途计入文件预算。IAM/Member 为文件来源再次调用 Auth 时使用受限的文件用途 RESOURCE 凭据，与普通业务调用分开。接收端先校验证书、调用方和用途允许列表，再占用对应执行额度，继续核验签名、真实 AT 和用户授权。未知用途、错池、越权或缺少证明不得占用业务保留额度或转普通池。文件调用方本地限额拒绝或接收端明确未执行的容量拒绝为 429 FileThrottled，权限事实不完整、执行超时及结果未知按 503 并核对原单。

**首轮协议落点**。File→Auth 仅向证书校验通过的 HTTPS 目标发一次 POST，连接和整次请求上限分别为 500、1500 毫秒。使用独立 file-entry 密钥及账本签名格式，签名输入含固定 audience=in-service-auth、In-Authority-Nonce 与原始 JSON 字节。Auth 校验对端证书摘要、角色、时间及签名，使用共享 Redis SET NX 登记 62 秒，覆盖正负 30 秒及边界。登记键按受众、调用方与 nonce 区分，轮换也不接受已用 nonce。签名及响应不经浏览器。请求体最多 16 KiB。具体监听与轮换范围见[第一轮记录](./phases/phase-03-management/DIRECT.md)。

### 2. 入口与传输交接

代理双向认证后只对允许的上游和路径重建站点、入口请求 ID、方法、指纹、组织版本、真实 IP 与传输分类。删除入站内部证明、用户 ID、授权上下文、转发链与 X-Accel 系列头。拒绝非法编码、二义路径、重复关键头、长度冲突和越界正文。私有代理至 File 也须在独立受限通道验证对端与入口证明，禁止公开容器端口。控制、预检与消费按方法和路径分别授权，不接受代理调用业务来源或 Auth 内部端点。

单流上传沿用本文「代理内部协议」无正文预检，File 按原始 PUT 重建会话、校验当前上传归属、用途、状态、长度、摘要、并发及预算。

| 内部动作 | 不可省略的约束 |
|---|---|
| 控制与预检 | 建立 mTLS 信任后才由私有代理注入 X-FC-Edge、X-FC-Request、X-FC-Site、X-FC-Method 和入口覆盖的 X-FC-Started（首次到达的 Unix 秒，精确到毫秒）。不得在转发、排队或消费时重置总预算。上传预检另带 X-FC-Upload、X-FC-Type、X-FC-Length、In-File-Sha256 及原始合法身份、Origin、指纹和可选挑战头 In-Vc-Scope、In-Vc-Pass-Token。以 PUT 和校验过的上传 ID 重建原路径，不允许客户端提交任意原始 URL。子请求不得带正文或原请求 Content-Length |
| 预检响应 | 仅 HTTP 200、无正文、唯一有效的 X-FC-Permit（小写 UUID）可进入内部 PUT。即使 2xx，缺失、多值、非法或异常上游也要在放行前转 503。不得只依据 auth_request 的 2xx 判断。拒绝保留契约状态和受限 X-FC-Error、Retry-After 映射，内部头不下发 |
| 预检拒绝 | 同源入口的预检适配器先拦截并校验私有上游的状态、许可、响应头和受限错误 R，校验成功才连接数据上游。412 仅允许公共安全组件前置拒绝，重建 [FC1 第 3.1 节](./API.md#p3-05) 的完整挑战 data。非预期 2xx、重定向、错误载荷与状态矛盾或挑战字段不全一律 503 FileUnavailable，禁止使用裸 auth_request 的 2xx 结论或空许可拼接上游。合法 400/401/403/404/409/410/412/413/429/503 保留对应白名单错误码及必要 Retry-After |
| 消费 | PUT、GET、HEAD 分别直达 `/inner/file/v1/transfers/{nonce}`。PUT 转原类型、长度、摘要与字节流，GET/HEAD 不转身份或原 POST 正文。均重建受信请求 ID、站点、原始方法与所需 Range。授权与消费可在不同副本上完成 |

传输 nonce 必须与本次原请求、站点、主体、上传号或读取清单、版本、方法、Range 和截止匹配。使用整组共享的原子单次消费，最长 15 秒且不晚于任一授权截止，跨副本重放拒绝。排队结束、消费、交付前复核截止、绑定和文件状态。失败不放行字节，已发流中断即终止。每次 Range、HEAD、查单及新读取都重新发起授权。内部跳转只接受受信 File 的固定 internal 前缀，私有存储签名永不下发。

### 3. IAM 成员头像实时批查（B，默认）

File 将同一来源、动作和规格的当前有效项合并为一次受签 `access/batch`。B 不传 avatarContext 或 contentVersion，不依赖优化存储。IAM 在同一主库只读一致性事务内按 refId 集合查询 `fw_file_reference`，按 tenantId 和目标集合批取实际成员头像、任职及范围，按当前身份和动作批量加载角色、组、字段规则、上限和时效。核对业务键、文件、引用代次、实际列及字段可见性，逐项计算本次判定，包含现有本人例外。缺失绑定按 DENY，依赖异常整批失败。File 再核对内容版本、用途及当前策略。逐项不发 SQL/RPC。按本文「File 调用来源服务」返回原结果，无权项无 until，允许项必有本次 until。

请求内按已验身份、资源、精确动作和本次快照复用计算。跨请求最多缓存不可变表达式编译结果，键含租户及完整资源、动作、规则定义的规范摘要、语言与执行器版本。先从主库取得当前定义及全部动态事实，再选择编译产物。限内存、可淘汰、失败时现场编译。禁止存主体资格、成员集合、最终范围、字段判定或 ALLOW。请求结束清除身份和临时视图。B 在完全关闭编译缓存时也必须返回同一结果。

### 4. IAM 租户成员头像上下文（C，可选）

对外见 [FC1 第 3.1 节](./API.md#p3-05)。本节只优化 IAM 的策略编译或等价的不可变计算输入。每一批仍调用来源，逐项重新执行授权。禁止保存上次的 ALLOW、可读对象列表作为直接放行依据，禁止用广播、仅 TTL 或 JWT 权限文本证明新鲜度。

**可行性门禁**。先在 B 实测编译、SQL 与在线核验成本。只有证实仍有可省的重复工作才试 C。当前 FileRef 只有 refId 和 version，成员行版本不可代替文件版本，MVC 请求上下文不提供数据库快照。C 在成员列表明确建立主库一致性只读事务，覆盖权限输入、成员分页、范围和字段投影。过滤不可见项后仅允许一次额外参数化集合查询，按同一租户、成员、资源、字段和 refId 取得 `fw_file_reference` 的 fileId 与 generation。内容版本使用本次投影中与不可变引用一一对应的 FileRef.version。无法证明对应、数量不齐、版本依据缺失时不签发。不得为凑齐可选数据影响 B 的列表可用性，事务失败不得输出未经确认的投影。可选查询须在可隔离的超时和错误边界内，做不到则关闭 C。

**签发**。仅在租户后台成员分页成功、最终字段投影完成且同一读取快照有效时，由 IAM 为可见的 1–50 个不同头像签发一个上下文。只从上述事务已核验的投影与绑定生成，事务成功结束后在独立限时预算内写入上下文，成功才附响应头，不触发 File RPC、存储 GET、逐项 SQL 或额外授权。无法证明列表与 THUMBNAIL 操作使用同一组策略输入时不签发。按请求生成随机标识，以带版本的服务端摘要为索引。IAM 独占短期记录，按命名空间隔离、认证加密、限制条目字节、主体数量和总内存，最迟 15 秒失效。优化存储须支持跨实例原子条件消费，使用有独立连接和内存限额的 Redis 空间，不得淘汰会话或安全策略数据。命名空间绑定短期世代，故障切换、回滚或消费结果不明时停用旧世代，无法证明唯一性时只走完整实时路径。禁止存原始 AT、Cookie、指纹、姓名、手机号或图片内容。缓存写入使用独立有界预算，拥塞即放弃签发，不参与业务提交。

| 必须绑定或验证的事实 | 来源与失效条件 |
|---|---|
| 会话与身份 | 受认证的 sid、应用、主体类型、账号、成员、域、租户、会话代次及上下文版本。按权威身份绑定，无法获得或区分时不启用 |
| 动作与集合 | 固定 IAM 租户成员头像、THUMBNAIL、SMALL、列表快照标识，逐项绑定 targetId、field、refId、generation、fileId、内容版本。不能以相同 fileId 代替引用 |
| 当前授权输入 | 有效账号、强制改密、组织及成员状态、拥有者、任职、部门树、组、角色及直接分配、委派链、权限范围、应用资格、资源动作、字段规则、平台上限、策略定义和代码版本。包含新增、清空、删除、撤销和集合成员变动 |
| 有效窗口 | UTC 签发时间、最早到期和下一次定时生效边界。签发后不得滑动续期。优化截止不充当新的授权截止 |

**核验**。File 先按本次身份和当前目录批量重建绑定，按来源分组。仅当整个请求符合场景时，将标识作为可选 avatarContext 传给 IAM，同时为该分组每个 item 附加当前 `contentVersion:string`。C 的签名请求体另含 `sessionBinding:{appId,sessionGeneration,contextVersion,sid}`，仅源自上述认证结果，IAM 与本次在线结果逐字段比对。实体不一致拒绝，不能转无标识请求。B 省略整个扩展。contentVersion 对应 FileRef.version，其他组省略。avatarContext 为外部约定的 43 字符标识，sessionBinding、contentVersion 与 avatarContext 同时出现且均进入服务签名，仅限 IAM 租户成员 THUMBNAIL/SMALL。按白名单单独反序列化扩展，先验签再提取原绑定元组，禁止把可选版本字段并入旧 Item 的数据库行相等比较。不得透传整个外部请求头。会话代次、应用与组织上下文从受签委托和实际 AT 在线身份核对，不能用浏览器填写的版本直接签发。IAM 在一次受验证的用户委托和当前只读事务中执行以下步骤。

1. 独立在线认证，重新读取权威可用状态、作用域、资格边界和当前对象引用。按主库同一快照批量核对全部请求项，匹配分组、身份和无重复子集。与来源读取权限无关的投影或结果不能混用。由服务端会话和成员身份确立应用及组织版本，如现有受签委托未携带这些事实，必须先补齐并绑定到实际在线会话，未经核实不得启用优化。任何版本依据必须证明覆盖全部依赖，包括角色撤销、部门转移和只增不改的新拒绝规则。本轮用完整授权输入按类型和稳定顺序规范化后的带密钥摘要，区分缺失、空值和空集合，绑定定义版本及时间边界。禁止依赖最大时间戳、行数、版本求和、异步投影或只读副本证明一致。
2. 仅版本闭合且全部匹配时，可复用不可变的策略解析或编译结构。主体及集合核对后，以匹配记录版本原子取用，跨副本最多一个请求命中，身份不符不能消费别人的记录。其余请求在同一批内走实时全量求值。缓存只提供可选输入，缺失、过期、竞争失败、无法证明等价或缓存不可用时放弃优化。记录认证失败须告警并隔离该记录。若实时权威依赖也异常则整批 503，禁止从缓存授予任何权限。
3. 对每个引用独立执行当前操作、目标范围、本人例外、字段可见性、引用代次和有效期判定。返回本文「File 调用来源服务」原逐项结果，ALLOW 必须具有本次计算的 until。File 校验结果集合一一对应，逐项与当前文件状态、用途、发布限制、策略及最早有效截止求交，再进入一次性传输。无权与已换图同形，未知或不完整授权不发许可。每一项都应与同一事实下强制实时路径等价。
4. 本优化不跨库写入，不持有跨服务事务锁，不改变来源库绑定、代次、发件箱、补偿与清理裁决。不同库独立复核，不宣称分布式快照。签发、消费或失效失败不得推进引用水位、延长文件期限或改变资源状态。

### V1 上传授权与服务错误

来源 uploads/check 成功必须提供 expiresAt（UTC Instant），仅代表本次主体在该资源及字段的授权截止。IAM 汇总实时权限计算，Member 核对本人和实际在线 AT，平台取管理权限截止。许可按最新结果求交，缺失、过期或身份不符拒绝。单据寿命独立。/access 仅可信成功响应的空身份表示当前 AT 无效，调用方身份拒绝与响应异常按服务不可用处理。IAM snapshot 仅在服务身份已通过、权威计算明确拒绝用户时，以 HTTP 200 和失败信封 IdentityInvalid、空数据表示身份失效。服务 HTTP 401/403、网络故障和畸形响应统一按 503 处理。发布时先更新来源与 Auth，再启用新 File，禁用明文远程来源。

App 入口额外使用受签 `POST /inner/file/v1/app/status`，仅 Member 接收。复用现有来源签名、实际 Bearer 与 Tenant、时间戳及共享 nonce。正文为空对象，服务端按已认证身份读取账号和组织关系。仅 HTTP 200 成功信封且 source=member、actorKey 与本次一致时读取 status。ACTIVE 继续逐项授权，INVALID 返回 401，LOCKED、CHANGE_PASSWORD、NO_TENANT 返回 403。来源不可用、未知枚举、服务身份错误返回 503。无跨请求缓存。该调用纳入后续 Member 接收侧预算。平台代会员上传使用管理动作实时决策与在线身份的最早截止。

### P3-05.1 / .2 二次复审

仅已通过服务签名、时间窗、nonce 和主体委托校验的来源请求可用 HTTP 200、code=ActionDenied、success=false 且无数据表达明确业务拒绝。来源 HTTP 401/403、无效信封及未知错误按 503，禁止依据 HTTP 状态推断最终用户失效。App 状态和身份权威契约不变。升级顺序为来源后 File，混合期无法确认的拒绝按 503 处理。Gateway 与 File 共享真实 IP 的 RATE_LIMIT 违规计数键和临时封禁键，保持原窗口、阈值与首个封禁事件。
