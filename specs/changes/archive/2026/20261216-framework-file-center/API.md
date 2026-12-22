# 文件中心浏览器接口 · FC1

权威来源为 `ingot/specs/changes/archive/2026/20261216-framework-file-center/API.md`。前端 `20261216-common-file-center` 保留同版副本。P1 至 P4 功能已验收。以下分轮说明保留当时范围，发布门禁另验。P1 基础协议，P2 业务接入，P3 平台管理，P4 扩展。未开放的能力不下发操作入口，调用返回 404。

> **P3-05 第一轮。** 已实施 .1 和 .2，后续任务保留目标契约。[独立入口与列表上下文](#p3-05)保留 FC1 路径和版本，明确已交付会话、挑战及重试边界。两个头像头仅用于默认关闭的实验。当前部署仍见各阶段验收记录。P4 能力不在本轮开放。

## 1. 请求与失败约定

| 下文缩写 | 浏览器实际前缀 | 代理、Gateway 与后端 |
|---|---|---|
| `F` | `/api/file/v1` | 同源反代仅按方法和路径白名单分流。私有入口去 `/api/file` 后直达 `in-service-file` 的 `/v1/**`，无 Gateway 跳转，公网无内部预检、取件或透传路由 |
| `M` | `/api/file/v1/platform` | 同 F，限 PLATFORM，管理权限见第 5 节 |
| `D` | `/files/v1` | 同源 Nginx 专用传输入口，不回落 SPA。私有 PUT 先向 File 做无正文内网预检，许可后再传，预检和正文均不经 Gateway |
| `I`、`U` | `/api/iam/v1`、`/api/member/v1` | Gateway 分别去 `/iam`、`/member`，原服务收 `/v1/**` |

FC1 是新项目唯一协议，前后端和入口按同一版本交付。无需协商头或 URL 兼容分支。对象存储始终私有。浏览器只使用列出的入口，禁止向任一公共前缀暴露 `/inner/**`、`/_ingot_file/**`、`transfer-checks` 或允许客户端指定内部跳转。私有文件的读取、续传及查单每次在线核验，后台管理员身份不替代业务权限。

- 同源浏览器经现有 HttpOnly Cookie、指纹与在线会话链。按部署带 `In-Ca-Sig`，租户固定请求创建时的 `In-Bff-Context-Version`。写操作校验精确 Origin，业务接口不附 BFF 登录专用 CSRF 头。禁止 URL 传身份、表单指定当前租户或信任外来内部头。App 继续原资源服务身份链，与同号后台账号隔离。
- 同源传输入口沿用与 F 相同的身份头，公开发布与分享读取除外。新接口使用 HTTPS，普通 JSON、二进制和流式接口均不标 h2。原业务表单沿用既有标记。成功 HTTP 200、`R<T>={code:"S0200",message,data}`，下表只列 data。二进制成功无 R 外壳。ID、版本均非空字符串，字节数为安全范围内非负整数，摘要为 64 位小写十六进制 SHA-256。时间点输入带偏移、返回 UTC ISO 8601 `Z`，区间左闭右开。
- `?` 表示可省略。PATCH 未给键保持原值，仅注明可清空的键接受 null，空串不能清空。拒绝未知键、重复 ID、未知枚举和越界值。查询未设条件省略。分页 `page=1,pageSize=20`，上限 100，`Page<T>={items:T[],page,pageSize,total}`，total 为十进制字符串，默认按创建时间、ID 降序。
- 新增 JSON 写请求和 DELETE 带 `Idempotency-Key`（一次意图一个小写 UUID，下称 requestId）。绑定身份、域、租户、方法、路径、规范化参数。冲突 409，结果至少保留 24 小时。`GET F/operations/{requestId}` 仅同一操作者且仍有权限可查，返回 `{requestId,state:PENDING/COMMITTED/FAILED,result?,errorCode?}`，result 为原 data 的可见部分，分享查单只返回脱敏记录，不回放链接。未知结果先查原单，禁止自动重放。只读 POST 不传此头。仅字节流 PUT 按会话、分片及摘要幂等，配额 PUT 使用上述 JSON 写约定。第 4 节列出的业务写请求另由各来源服务按同名头管理，不能到 File 查业务结果。无结果的查单返回 404，不代表写入失败。查询路径 id 为字符串，操作号不放在普通文件访问 URL 中。

| HTTP | code | 客户端行为 |
|---|---|---|
| 400 / 415 | `InvalidArgument` / `FileTypeRejected` | 修正参数、文件或真实格式 |
| 401 / 403 | `S0401`、`IdentityInvalid` / `ActionDenied`、`S0403`、`PasswordChangeRequired` | 先排除旧响应，再走宿主会话或权限处理 |
| 403 | `ACCOUNT_LOCKED`、`FORBIDDEN_BLOCKED` | 区分账号锁定与安全策略拦截，禁止更换凭据或转匿名 |
| 404 | `ObjectNotFound` | 不存在、不可见或未绑定统一「文件不存在或不可访问」 |
| 409 | `BFF_CONTEXT_CHANGED`、`RevisionConflict`、`FileInUse`、`FileStateConflict`、`IdempotencyConflict` | 核验身份、刷新版本、提示引用或核对状态与原单 |
| 410 | `FileExpired`、`UploadExpired` | 仅对有权获知的过期资源或过期凭证返回 |
| 429 | `LIMIT_TOO_MANY` | 安全策略限流，保留 Retry-After，不自动重放。容量限流仍用 FileThrottled |
| 412 | `CHALLENGE_REQUIRED` | 仅第 3.1 节定义的可信前置挑战可触发验证，禁止通用重放 |
| 413 / 416 / 429 | `FileLimitExceeded` / `RangeNotSatisfiable` / `FileThrottled` | 缩小批次或文件、校正范围、按 Retry-After 提示稍后再试 |
| 413 | `ThumbnailBatchTooLarge` | 仅批量响应预计超出预算，`data={suggestedMaxItems:number}`，按第 3 节限次拆分。普通 413 不拆分 |
| 503 | `AuthorizationUnavailable`、`FileUnavailable` 或网关 `S0001` | 授权源故障整批拒绝，保留页面，禁止按注销或空数据处理 |

API 与流打开前的失败返回正确 HTTP 和 JSON R，容忍网关无正文错误。私有响应 `Cache-Control: private, no-store`。独立导航返回同状态安全 HTML（401 请登录、403 无权限、404 不可访问、410 已失效、503 稍后再试），其他失败仅提示请求未完成。只有本站返回入口与跟踪号，不回显请求地址。传输中断终止流，客户端按失败处理。

## 2. P1 上传与业务绑定

| 方法与路径 | 请求 | 成功数据 |
|---|---|---|
| `POST F/uploads` | `{purpose,targetId?,filename,contentType,size,sha256?,mode?,policyId?}`，默认 SINGLE，MULTIPART 仅 P4 | `Upload` |
| `PUT D/uploads/{uploadId}` | 单流原始字节，Content-Type 与声明一致，`In-File-Sha256` 为摘要，不接收对象路径 | `{uploadId,size,sha256,state:"RECEIVED"}` |
| `POST F/uploads/{uploadId}/complete` | 单流 `{}` 或 `{sha256}`，分片见第 6 节 | `Upload`，READY 后可提交业务表单，平台独立文件直接 BOUND 并返回 fileId |
| `GET F/uploads/{uploadId}` | 同一上传身份，重核用途 | `Upload`，含传输和登记状态及原声明 declaredBytes:number、declaredSha256:string |
| `DELETE F/uploads/{uploadId}` | 无正文，取消未绑定会话 | `{uploadId,state:"CANCELLED"}`，绑定已提交时 409 |

`Upload={uploadId,purpose,mode,state,expiresAt,maxBytes,receivedBytes,declaredBytes?,declaredSha256?,fileId?,size?,sha256?,contentType?,policyId?,partSize?,parts?,failureCode?}`。uploadId 是单路径段小写 UUID，不能用于下载。上传凭证只接受本协议 UUID。状态 `CREATED → RECEIVED → VALIDATING → READY → BOUND`，另有 `FAILED/CANCELLED/EXPIRED`。VALIDATING 可轮询。单流未绑定由 uploadTtlSeconds 控制（默认 30 分钟），分片由 multipartTtlSeconds 控制（默认 24 小时，见第 6 节），受用途和业务截止限制，不因查询延长。PUT 中断先查询。声明与实际大小、摘要、格式必须一致，同一部分不同内容拒绝覆盖。

| purpose 字面量 | 来源授权 | targetId |
|---|---|---|
| `platform-member-avatar-create`、`tenant-member-avatar-create` | IAM 对应域成员创建与头像写资格 | 省略 |
| `platform-member-avatar-update`、`tenant-member-avatar-update`、`tenant-member-avatar-rejoin` | IAM 对应域资料修改或租户重新加入，重核范围和字段 | 成员 ID 必填 |
| `platform-tenant-logo-create`、`platform-tenant-logo-update`、`tenant-logo-update` | IAM 平台组织创建、修改或租户设置修改 | 平台修改必填组织 ID，其余省略 |
| `application-icon-create`、`application-icon-update` | IAM 平台应用创建、修改及图标写资格 | 修改必填应用 ID，创建省略 |
| `app-user-avatar-create`、`app-user-avatar-update`、`app-self-avatar-update` | Member 后台会员创建、修改或 App 本人资料修改 | 后台修改必填会员 ID，其他省略 |
| `platform-file-upload` | P3 平台 `file-object:upload`，只建平台自有文件。仅该用途可指定 policyId，限 BUSINESS_ATTACHMENT 或 PUBLIC_RESOURCE，默认前者 | 省略，禁止代租户绑定 |

图片上限 5 MiB、最长边 2048、单帧，实际解码验证 JPEG/PNG/WebP。平台独立文件落库默认私有，发布必须走第 5 节独立动作，configure 不能发布。平台首版允许上述图片及 PDF、XLSX，非图片仅下载，单流最大 64 MiB。用途和策略取交集。文件名 1–200 字符，无控制字符或路径。

```json
{"purpose":"tenant-member-avatar-update","targetId":"1001","filename":"avatar.png","contentType":"image/png","size":8192}
```

确认成功后可收到如下响应。

```json
{"code":"S0200","message":"Success","data":{"uploadId":"48dd471b-cc44-4304-a4bf-03b98107c92c","purpose":"tenant-member-avatar-update","mode":"SINGLE","state":"READY","expiresAt":"2026-12-16T08:30:00Z","maxBytes":5242880,"receivedBytes":8192}}
```

表单仅用 `avatarUploadId` 或 `iconUploadId` 绑定新图，字段存在性和 PUT/PATCH 规则见第 4 节。绑定后不同操作重复消费拒绝。

## 3. P1 读取与批量缩略图

`FileRef={refId,version}`。引用绑定来源、对象和字段。version 为内容版本，与管理乐观锁分开。按当前绑定鉴权，拒绝利用文件 ID 或同一对象的其他引用扩大权限。

| 方法与路径 | 请求与权限 | 成功 |
|---|---|---|
| `POST F/thumbnails/batch` | `{refIds:string[],size:"SMALL"/"MEDIUM"/"LARGE"}`，1–50 个唯一引用，逐项要求对应场景读取和图片字段可见 | 200 `multipart/form-data; boundary=…`，见下 |
| `GET F/references/{refId}/preview` | 来源预览权限，可选 size 同上，省略取允许预览的原件 | 仅允许核验过的安全光栅图，inline |
| `GET F/references/{refId}/download` | 来源下载操作、归属及当前任务或对象资格 | attachment，安全 filename 与 filename* |

预览和下载支持同权 HEAD。原件全量 200，单段 bytes Range 返回 206 和 Content-Range，非法或多段 416。每次 Range 重验，不以缩略图权限放行原图。正确 Content-Type、已知时 Content-Length、nosniff。过滤存储厂商响应头及 Location。受保护读取由公共请求层发出，裸 a 或 img 不会携带所需自定义头。

首个表单字段 `manifest` 为 UTF-8 JSON 文本 `{size,items:Item[]}`，按输入顺序每项一次。`OK` 必有 `version,part,contentType,bytes` 和一个同名文件字段，part 为 `p0` 至 `p49`，媒体类型限 image/webp、image/jpeg、image/png。无权、缺失、过期、已换图均返回 `UNAVAILABLE`，个别存储失败为 `TEMPORARY`，均无文件字段和版本。以下分别是请求及响应中的 manifest。

```json
{"refIds":["831001","831002"],"size":"SMALL"}
```

```json
{"size":"SMALL","items":[{"refId":"831001","status":"OK","version":"3","part":"p0","contentType":"image/webp","bytes":4120},{"refId":"831002","status":"UNAVAILABLE"}]}
```

SMALL/MEDIUM/LARGE 最长边 64/128/256。整批含封装最多 2 MiB，SMALL 每张目标不超过 32 KiB。File 先按派生图长度和封装开销检查预算。单项异常、尚未生成或过大标 TEMPORARY，不拖累其余项。总量超出时在取件前返回专码 413，建议条数为 1 至 n−1 的整数。客户端仅对该码按原顺序拆分一次，每个原批最多再发两次，每次不超过建议值，剩余项占位供手动重试。建议非法、单项、普通 413、429、503 或子批失败均停止自动拆分，禁止逐图重试。身份或授权依赖失败不返回部分数据。版本与列表不符丢弃该图并核对业务数据。

50 项超过响应预算时的示例。按建议拆成两批各 25 项，任一子批仍失败即为该批展示占位。

```json
{"code":"ThumbnailBatchTooLarge","message":"本批图片超过响应预算","data":{"suggestedMaxItems":25}}
```

<a id="p3-05"></a>

### 3.1 P3-05 独立入口与头像列表上下文（本轮限 .1、.2）

F、M、D 继续使用本站 HTTPS。站点优先匹配文件路径，任何未登记方法、路径、重复前缀或内部路由不得回落业务 Gateway、SPA 或存储。身份由 File 公共安全组件从原始受信请求恢复。文件失败仍按第 1 节处理。I、U、登录、退出和切换组织仍走原业务入口，受保护文件使用同一份登录状态。平台、租户与 App 不互换凭据。App 沿用 Bearer 和当前 Tenant 约束。无跨域授权、直链或新登录接口。

#### 已交付会话和挑战

后台在登录、恢复或切换后，浏览器先通过原 BFF 调用 `GET /api/bff/auth/me`（网关路径 `/bff/auth/me`），宿主接纳当前身份后再创建受保护文件请求。同一有效身份无需逐批调用 me。File 只读已交付会话，未交付一律 401 IdentityInvalid，无许可且不确认交付。旧响应、登录切换中或注销未决先按宿主核对身份，不允许为完成交付而重放文件请求。租户会话上下文版本缺失或错位为 409 BFF_CONTEXT_CHANGED，权威状态未知为 503。App 沿用 PKCE，无后台 Cookie 交付步骤。

文件前置挑战同时带单一响应头 `X-FC-Challenge: pre-execution`，浏览器只对文件路径校验此头，成员 GET 沿用业务 Gateway 的原挑战契约。禁止把请求端同名头当成证据。PUT 重发前用 GET 同一上传单核对原声明、CREATED、零已收字节及未过期，任一字段缺失或不一致即停止。

文件安全组件在业务处理、发许可、消耗头像标识和写入之前执行挑战。只有经本次可信入口确认的前置拒绝才能返回下列 412，设置 `Cache-Control: private, no-store`。代理只映射受信前置挑战，业务处理阶段、来源及存储异常不得伪装为挑战。其他上游的 412 或不完整的预检回复不得触发重试。适用于控制接口、二进制读和单流 PUT 的无正文预检。HEAD 仅保留状态无响应体，独立导航给同状态安全页，两者都不能自动重试。公开图无交互兜底，命中拒绝策略时不取件。

```json
{"code":"CHALLENGE_REQUIRED","message":"请完成安全验证","data":{"vcType":"image","checkPath":"/vc/image/check","scope":"file-read","scopeParam":"In-Vc-Scope","passTokenParam":"In-Vc-Pass-Token"}}
```

`scope` 为实际策略值，示例不指定默认策略。管理台只接受该结构、受支持的 image、固定相对校验路径和上例两种头名。复用宿主 `GET /api/vc/image` 和 `POST /api/vc/image/check`，验码带 In-Vc-Scope，成功后仅向匹配的原方法和路径带这两个头。验码走业务入口。禁止动态域名、任意头名、将通行证写到 URL、日志或持久存储。通行证只满足挑战，仍需全部身份、权限和容量检查。

| 原请求 | 明确 412 后的处理 |
|---|---|
| 成员 GET、文件 GET、只读 POST | 同一意图至多挑战后重发一次。重验身份纪元、页面、组织版本、取消状态和剩余预算，按原参数重建请求，去掉两个头像头。首个 412 不得输出文件字节。头像原批与子批合计最多三次文件 POST，挑战占用一次名额，子批失败即停。不能重置超时或拆分次数 |
| JSON 写、DELETE、单流 PUT | 禁用通用自动重放。只在可信前置拒绝、确认未执行且用户明确继续时重新构造原意图，至多一次。保持原操作号、参数和版本。PUT 先查原上传状态，核对当前归属、长度、摘要、可传状态及期限，再走完整预检，禁止复用许可。结果未知仅查原单 |
| 挑战取消、失败、再次 412、过期、超时、无交互能力或响应不合法 | 终止本次操作，无自动续发。429、普通 403、409、503 及响应中断不能当作挑战。身份变化使旧验证结果失效 |

#### 可选头像上下文（仅实验组 C）

默认 B 组不签发、不请求、不消费上下文。50 个有效可见头像在同一调度批和字节预算内，正常时列表外只增加一次批量 POST，不额外请求 me、签名或版本。C 仅在两端开启实验后使用下列可选头。异常和限额按前文另计。

| 调用 | 增量请求头 | 成功与限制 |
|---|---|---|
| `GET /api/iam/v1/tenant/members` | 可选 `In-Avatar-Context-Request: SMALL` | 仅租户后台，沿用 page、pageSize、phone、email、departmentId、status 和相同过滤权限。响应仍为 `R<PageResponse<ResourceDetail<MemberRecord>>>`，只使用 `data.items[].record.avatar` 中的可见 FileRef。成功时可带**一个响应头** `In-Avatar-Context`。业务 Gateway 须透传该白名单头 |
| `POST /api/file/v1/thumbnails/batch` | 可选 `In-Avatar-Context`，仅上行原值 | 已登录租户后台、同页同一身份、用途为成员头像 THUMBNAIL、规格 SMALL，1–50 个唯一 refId，可取该页子集。正文、顺序及 multipart 完全沿用第 3 节，响应不回显上下文 |

这两个请求均为普通 HTTPS，无 h2 加密标记，不发 Idempotency-Key。指纹按站点要求携带，租户后台必须提供 In-Bff-Context-Version。批量读取使用 POST，仍校验精确 Origin。仅上述两个位置支持头像扩展头。协议不变更分页默认值、枚举、FileRef、字段省略及明确 null 语义。列表字段隐藏时省略，可见但无图时仍为 null。

**格式与生命周期**

- 请求头可省略。显式空串、重复头、逗号合并值、非法枚举或非法格式返回 400 InvalidArgument。上下文标识为 32 个随机字节的无填充规范 base64url，恰好 43 个字符，大小写敏感。它仅定位 IAM 的短时计算输入，不能证明身份、权限、引用有效性或完成传输。它不进入 JSON、URL、Cookie、Query 键或缓存、持久化、跨页消息、埋点和日志。不得把该值当作 Bearer 或传输许可。
- 未请求、未启用、非目标端、无可见头像、去重后超过 50 个引用、缺完整版本依据或无法签发时，列表照常返回已授权投影并省略响应头。签发可选，绝不因 File、对象存储或优化存储不可用阻塞列表。原列表授权失败仍按原错误返回。相关列表与私有批次响应 `Cache-Control: private, no-store`，代理不得缓存、重放或跨路由复制头。
- 有效期由 IAM 控制，最长 15 秒且不超过各资格最早截止，UTC，右端点不含。一个标识至多一次用于优化。响应头缺失或格式异常时客户端丢弃该头。无标识、新页、超时、重复使用或范围不符时不使用旧计算结果，服务端在同一次读请求内按当前权限完整批查。不得追加换签请求。显式非法身份、主体冲突、上下文版本错误、来源拒绝及授权依赖故障仍按下表处置，不能靠去头重试。
- 仅同批所有项符合条件才附头。跨页合并、非 SMALL、平台、App、其他来源、预览、Range、上传和下载均不附。其他路径不解析此头，不能因此扩大任何权限。一个原批生命周期沿用既有 413 拆分预算，挑战重发、子批及手动重试均无标识且完整复核。51 个可见项按 50+1。页面总数不代表可读数。

| 服务端得到的事实 | 外部行为 |
|---|---|
| 上下文缺失、过期、已用、版本落后、无法证明等价 | 丢弃优化，完整批查后按当前结果返回，不能用旧许可。外部不暴露命中与否 |
| 标识被调换、复制到另一会话或加入额外引用 | 不使用该上下文，不消费别人的标识。只按本次可信身份和当前请求完整批查，未授权项不返回任何字节 |
| 身份已失效、Origin 或动作被拒、强制改密、租户会话版本变化 | 按第 1 节分别为 401、403、403 PasswordChangeRequired、409 BFF_CONTEXT_CHANGED。整批不取件 |
| 已认证且来源明确拒绝某项、引用失效或文件不可见 | 200 清单内该项 UNAVAILABLE，无版本与分片。禁止用 TEMPORARY 暗示无权对象存在 |
| 权威事实读失败、服务验签失败、无法取得完整判定或截止 | 整批拒绝，授权依赖故障 503 AuthorizationUnavailable，入口或文件服务不可用 503 FileUnavailable。无部分正文，禁止降级为公开、原件或旧图 |

**往返示例**（省略原有身份头，随机标识仅示意）

```http
GET /api/iam/v1/tenant/members?page=1&pageSize=50 HTTP/1.1
In-Avatar-Context-Request: SMALL

HTTP/1.1 200 OK
Cache-Control: private, no-store
In-Avatar-Context: AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8
```

列表 JSON 不变。选取可见引用后使用第 3 节的返回清单。第二项如果在两次请求间失权，响应只含第一项的图片。

```http
POST /api/file/v1/thumbnails/batch HTTP/1.1
Content-Type: application/json
In-Avatar-Context: AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8

{"refIds":["831001","831002"],"size":"SMALL"}
```

## 4. P2 业务接入

### 读取与下载

- 初始化、登录后会话、本人资料、列表、详情、嵌套记录、负责人和选择器的 `avatar`、`tenantAvatar`、图片型 `icon` 只返回 FileRef。Iconify 名仍为字符串。字段不可见省略，可见无图为 null。换图生成新 refId，原引用立即失效。业务投影不含存储路径、签名或占位 URL。
- `GET I/tenant/downloads` 和 `GET I/tenant/downloads/{id}` 保持任务分页、详情与 `PENDING/RUNNING/SUCCEEDED/FAILED/EXPIRED`。每条增加 `downloadAvailability:AVAILABLE/PREPARING/UNAVAILABLE/EXPIRED`，仅 AVAILABLE 同时带 `fileRef`。本人、成功、未过期、当前来源允许且登记完成才 AVAILABLE，点击走第 3 节 download 并重验。任务默认保留 7 天。
- 本人有资格且任务生成中或成功待登记为 PREPARING，允许有界轮询。可告知的过期为 EXPIRED。失败、失权、禁用或无法展示的原因统一 UNAVAILABLE，停止轮询。非本人不可见。授权源故障返回 503，不伪装成无权。无单独的链接签发接口。
- 成员和部门工作簿的导入、模板、进度、错误报告、一次性密码沿用业务专用端点及消费限制。通用文件中心不得检索、展示、重放或分享一次性材料及其密文。

```json
{"code":"S0200","message":"Success","data":{"id":"1001","avatar":{"refId":"831001","version":"3"}}}
```

### 业务写入矩阵

下列接口均使用 `Idempotency-Key`，包括未换图的提交。保留原业务响应、必填项、字段权限、版本校验和加密标记。租户新建成员保持 h2 信封，密文解开后校验键和业务意图。同一行方法按顺序对应第 2 节用途，目标从路径、业务 ID 或在线本人上下文复核。表中均为浏览器路径。

| 方法与路径 | 图片位置 | 用途和目标 |
|---|---|---|
| `POST I/platform/members`、`PATCH I/platform/members/{id}` | avatar | platform-member-avatar-create / update，修改指定成员 |
| `POST I/tenant/members`、`PATCH I/tenant/members/{id}`、`POST I/tenant/members/{id}/rejoin` | avatar | tenant-member-avatar-create / update / rejoin，后两者指定成员 |
| `POST I/platform/tenants`、`PATCH I/platform/tenants/{id}`、`PUT I/tenant/settings` | avatar | platform-tenant-logo-create / update、tenant-logo-update，最后一项由当前组织确定目标 |
| `POST I/platform/applications`、`POST I/platform/applications/bundles`、`PUT I/platform/applications/{id}` | icon，组合创建在 application 内 | application-icon-create / create / update，修改指定应用 |
| `POST U/platform/member/user`、`PUT U/platform/member/user`、`PUT U/platform/member/user/{id}/base-info` | avatar | app-user-avatar-create / update / update，修改用正文 id 或路径 id |
| `PUT U/app/user` | avatar | app-self-avatar-update，仅 App 本人，上传不传 targetId |

| 同一 DTO 内的输入 | 创建 | PUT、PATCH、重新加入 |
|---|---|---|
| 原字段与对应 UploadId 都省略 | 无图 | 保持原值，不写图片列、不发解绑事件 |
| 仅 UploadId 为 READY 的 UUID | 绑定 | 替换，原引用和新引用同事务变更 |
| 仅原字段显式 null | 拒绝，未设置应省略 | 上表可写且可空的 avatar/icon 明确清空，有原图才发解绑 |
| 仅 icon 为合法 Iconify 名 | 使用图标名 | 切换图标名，有原图先解绑 |
| 双键同交、重复键、UploadId 为 null、空串、URL、FileRef 或路径 | 400 | 400 |

以上更新入口的图片均设计为可空。清空、替换、图标名都需字段可写，未经授权不得将省略解释成清空。按 JSON 原始键区分缺省与 null，在别名合并前拒绝双键。UploadId 对应同一业务字段掩码。例中省略其余必填业务字段，下列各行对应独立输入。

| 意图 | 组织设置 PUT 图片片段 | 应用 PUT 图片片段 |
|---|---|---|
| 仅改名 | `{}` | `{}` |
| 清空 | `{"avatar":null}` | `{"icon":null}` |
| 换图 | `{"avatarUploadId":"48dd471b-cc44-4304-a4bf-03b98107c92c"}` | `{"iconUploadId":"48dd471b-cc44-4304-a4bf-03b98107c92c"}` |

### 来源业务查单

`GET I/file-operations/{requestId}` 和 `GET U/file-operations/{requestId}` 由原写入服务处理，返回 `{requestId,state:PENDING/COMMITTED/FAILED,result?:{id,version?},errorCode?}`。即使没有 uploadId 或创建响应丢失，也能用提交前保存的 requestId 核对。只允许原域、应用、租户、操作者且当前有资格者查询，结果对象按当前可见性裁剪。无可见记录返回 404，不重放密码、令牌、表单或文件内容。

来源按身份、方法、路径、规范化业务参数（含字段缺省和清空）绑定操作号，至少保留 24 小时。相同号不同意图 409 IdempotencyConflict，同意图重交 409 FileStateConflict 并查单，不能再执行或重发一次性材料。PENDING 有界轮询，COMMITTED 刷新业务数据，FAILED 修正后另开意图。查不到、超时或失权时提示结果待核对，不自动重提、不取消凭证、不用 BOUND 推断业务成功。首次响应丢失的一次性密码走原业务重置流程。

```json
{"code":"S0200","message":"Success","data":{"requestId":"884075b5-d716-4774-acc2-72f094c3890b","state":"COMMITTED","result":{"id":"1001","version":"1"}}}
```

## 5. P3 平台管理

使用应用 `iam-platform` 下的独立资源。表中 `file-object:read` 展开为 `iam-platform:file-object:read`，同资源后续操作沿用该前缀。写入要求本资源 read 及精确操作，内容操作需额外授权。涉及租户记录叠加 `iam-platform:file-object:cross-tenant`、被授组织范围及来源允许的上限。租户筛选参数只能缩小范围。隐藏数据不计入总数或统计。服务端返回 operations 为当前可执行完整权限码数组，提交前重新判断。仅有文件列表权限不能借通用 F 接口读取管理内容。

**高风险操作。** 额外检查 IAM 中同一成员直接获授、有效的普通固定角色分配及其逐操作范围。SYSTEM 的动态 ALL、组、委派或 JWT 权限码均不能充当这份显式授权。原有 SYSTEM 行为和普通本人业务访问保持不变。下列要求逐项相交，无显式授权默认拒绝。

| 场景 | 额外约束 |
|---|---|
| 涉及租户的元数据、统计、日志、配额或操作 | 显式 cross-tenant 的具体组织集合，叠加当前动作范围和来源上限，不接受 ALL 代替组织集合 |
| 平台管理预览、下载、手动永久清理 | 显式 preview / download / purge，内容按具体引用和规格重验，销毁还需无引用、到期和确认 |
| 发布、撤下、代管分享 | 显式 publish / unpublish / file-share:create，发布和代管创建分享另需对应文件 download、detail、references 及来源许可。允许单独授权撤下或撤销 |
| 全局模板、空间配置与空间间搬运 | 显式 file-policy:update 或对应 file-storage 写动作，作用于整个空间或用途时须有对应全局治理范围。普通组织范围不能改全局模板或获知总体影响 |

文件名、所有者、上传者、目标名称、引用数量与搜索能力按来源分别裁剪。keyword 仅匹配可搜索且可见的文件名，不能用隐藏字段参与排序、分组、总数或统计。引用分页另需 `file-object:references`，仅统计可见引用。展示资格不代表有权修改不可见关联。

| 页面 | 浏览器路径 | IAM viewPath | 必须有的读取操作 |
|---|---|---|---|
| 文件管理 | `/platform/settings/files` | `platform.settings.files` | `file-object:read` |
| 文件策略 | `/platform/settings/file-policies` | `platform.settings.file.policies` | `file-policy:read` |
| 存储管理 | `/platform/settings/file-storages` | `platform.settings.file.storages` | `file-storage:read` |
| 分享管理（P4） | `/platform/settings/file-shares` | `platform.settings.file.shares` | `file-share:read` |
| 文件回收站 | `/platform/settings/file-trash` | `platform.settings.file.trash` | `file-object:trash` 和 `file-object:read` |
| 文件操作日志 | `/platform/settings/file-audits` | `platform.settings.file.audits` | `file-audit:read` |

### 文件、引用与生命周期

`FileRow={fileId,version,filename?,contentType,size,tenantId?,ownerLabel?,uploaderLabel?,purpose,storageId,status,policyId,policyVersion,overrides,effectiveAccess,effectiveAccessibleFrom?,effectiveAccessibleUntil?,retainUntil?,createdAt,operations[],restrictionReasons[]}`。租户为空表示平台。purpose 为策略用途，区别于上传动作。status 为 `STAGED/ACTIVE/DISABLED/ORPHAN/TRASHED/PURGING/PURGED`。version 为文件乐观锁，policyVersion 为当前模板版本。列表时间筛选按创建时间，回收站按移入时间，日志按事件时间。路径 id 为对应主键。

- `overrides={access?:PRIVATE/SHARED,accessibleFrom?,accessibleUntil?}` 只含文件级覆盖，缺键表示继承。`effectiveAccess:PRIVATE/SHARED/PUBLIC` 和起止时间是来源、模板、文件、引用取交集后的结果，未限制的起止省略。模板允许 PUBLIC 只表示可发布，未显式发布的独立资源默认 PRIVATE。SHARED 仍需有效分享。PUBLIC 的策略上限不能覆盖显式 PRIVATE。若有 PRIVATE 覆盖，须先按权限清空该覆盖才能另行发布。access 筛选按最终结果。多引用按最严格值汇总，引用级另列。禁用及超出时间窗时一律拒绝内容读取。
- `restrictionReasons` 仅含可公开的枚举 `SOURCE_LIMIT/POLICY_LIMIT/FILE_STATE/TIME_WINDOW/IN_USE/OUT_OF_SCOPE`，无法披露原因时给空数组。operations 为完整码数组，管理内容按钮取文件与所选引用的交集，后端独立校验。管理预览、下载及代管分享要求 references，不能用已知 refId 绕过引用授权。

| 方法与路径 | 操作 | 输入 → data |
|---|---|---|
| `GET M/files` | file-object:read | 分页及可选 `keyword,tenantId,purpose,contentType,status,access,storageId,from,to` → `Page<FileRow>`，排除回收和销毁 |
| `GET M/files/statistics` | read | 同范围与筛选，不分页 → `{count,bytes,uploadedToday,pendingCleanup,asOf}`，计数和累计字节为十进制字符串，今日按 UTC |
| `GET M/files/{id}` | read + detail | → FileRow 加 `{referenceCount?,variants:[{size,bytes}],updatedAt,publicPath?}`，仅有 references 时给可见数量，已发布且有发布或内容资格才给 publicPath |
| `GET M/files/{id}/references` | read + detail + references | 分页 → `Page<{refId,source,resource,targetLabel?,field,effectiveAccess,effectiveAccessibleFrom?,effectiveAccessibleUntil?,boundAt,operations[],restrictionReasons[]}>`，受限名称省略 |
| `GET M/files/{id}/preview`、`GET M/files/{id}/download` | read + detail + references + 对应的 preview 或 download | 必传 refId（含平台自有引用），预览可选 size。重验该引用管理读取资格，响应同第 3 节 |
| `GET M/trash` | read + trash | 同文件筛选分页，仅回收和清理中 → FileRow 加 `trashedAt,purgeAfter,cleanupJobId?` 的分页 |
| `PATCH M/files/{id}` | configure | `{expectedVersion,expectedPolicyVersion,reason,policyId?,targetPolicyVersion?,access?,accessibleFrom?,accessibleUntil?}`，access 只收 PRIVATE/SHARED，三个覆盖键可 null 恢复继承，换模板须带目标版本 → FileRow |
| `POST M/files/{id}/actions` | 按下文动作映射 | `{action,expectedVersion,reason,confirmation?,expectedPolicyVersion?}` → `{fileId,status,version,jobId?,publicPath?}` |
| `POST M/files/batch` | 逐项 delete 或 configure | `{action:DELETE/SET_POLICY,items:[{fileId,expectedVersion,expectedPolicyVersion?}],policyId?,targetPolicyVersion?,reason}`，1–50 项，SET_POLICY 必传 policyId、目标与各当前策略版本 → `{items:[{fileId,ok,status?,errorCode?}]}` |
| `GET M/audits` | file-audit:read | `fileId?,requestId?,actorId?,tenantId?,action?,from?,to?,cursor?,limit?`，limit 默认 20 最大 100 → `{items:[{id,occurredAt,requestId,actorLabel?,fileId?,action,result,reason?}],nextCursor?}` |

`PUBLISH/UNPUBLISH` 对应 publish/unpublish，均要求 read、detail 和 expectedPolicyVersion。仅处于生效时间内、模板允许 PUBLIC、无更严覆盖且 ACTIVE 的平台独立 PUBLIC_RESOURCE 可发布，须通过上述内容及发布授权。成功递增公开版本，发布返回 publicPath，撤下后原路径立即失效。撤下不依赖下载资格。普通 PATCH、批量、切模板、恢复、放宽限制不能触发发布或恢复失效链接。发布中切换为更严格限制须同步作废公开版本。状态与策略版本冲突 409 RevisionConflict。

`reason` 去空白后 1–200 字，不含秘密或换行。`DISABLE/ENABLE/DELETE/RESTORE/PURGE` 操作码后缀为 `disable/enable/delete/restore/purge`，恢复和永久删除另需 trash。DELETE 软删，RESTORE 恢复到禁用，PURGE 仅已到期回收项并要求 `confirmation="永久删除"`，异步返回 jobId。批量逐项原子、按序返回，不因部分失败回滚其他项，整批权限缺失时直接拒绝。

### 策略与存储

`Policy={id,version,name,purpose,access,allowShare,allowedTypes:string[],maxBytes,sizes:string[],uploadTtlSeconds,multipartTtlSeconds?,shareMaxSeconds,retentionDays?,orphanDays,trashDays,operations[]}`。purpose 枚举 `MEMBER_AVATAR/TENANT_LOGO/APPLICATION_ICON/EXPORT_FILE/IMPORT_FILE/BUSINESS_ATTACHMENT/PUBLIC_RESOURCE`。retentionDays 空表示跟随引用。时间与大小均为正整数，禁止分享时 shareMaxSeconds 为 0。`Storage={id,version,name,driver:MINIO/RUSTFS,configRef,status:ACTIVE/DRAINING/DISABLED,usedBytes,quotaBytes?,operations[]}`。configRef 是受管别名，不能传 URL 和密钥。

| 方法与路径 | 权限 | 输入 → data |
|---|---|---|
| `GET M/policies`、`GET M/policies/{id}` | file-policy:read | 分页可按 purpose、keyword 查 → `Page<Policy>`，详情 → Policy 加 `limits`（同策略可配置键的用途上限） |
| `POST M/policies/{id}/preview` | file-policy:update + read | 只读 POST，请求同 PATCH，去掉 reason 和 previewId → `{previewId,expiresAt,affectedFiles,affectedShares,conflicts:string[]}`，两项计数为十进制字符串 |
| `PATCH M/policies/{id}` | file-policy:update + read | expectedVersion、previewId、reason 和至少一个可配置键（除 id、version、purpose、operations），retentionDays 可 null，集合整体替换 → Policy |
| `GET M/storages` | file-storage:read | 分页，status? → `Page<Storage>`，P3 只读，P4 写入 |
| `GET M/jobs/{jobId}` | 原操作和读取权限 | → `{jobId,kind:PURGE/MIGRATE,state:QUEUED/RUNNING/SUCCEEDED/FAILED,processed,total,errorCode?,retryAt?}` |

策略访问模式是上限。PRIVATE 只允许内部授权，SHARED 允许内部授权及显式建立的分享，PUBLIC 仅允许独立公开用途显式发布。降到 PRIVATE 时立即撤销所有对外访问。公开发布在 P3 仅对 PUBLIC_RESOURCE 开启，匿名取件契约见第 6 节。分享能力至 P4 才启用。

影响预览和保存均须全局显式治理资格，先校验范围再计算影响，不返回范围外样本。previewId 绑定主体、模板版本、草稿摘要和影响范围快照，最长 5 分钟。改草稿或过期重新预览。提交重新验权并重算，冲突非空禁止提交，版本或影响变化 409 RevisionConflict。策略收紧立即参与读取判定，分享与公开记录不得因随后放宽而复活。

策略按用途预置多个模板和唯一默认项，文件只可切换同用途策略。模板不含任意脚本。limits 形如 `{accessModes:string[],canShare:boolean,maxBytes,allowedTypes:string[],maxUploadTtlSeconds,maxMultipartTtlSeconds?,maxShareSeconds,sizes:string[],maxRetentionDays?}`，sizes 取第 3 节枚举，媒体类型使用小写 MIME。收紧即时生效，放宽不得自动公开私有对象，不延长已签发分享或已定删除期。多引用的文件不可整体转公开；只允许平台独立公开资源显式发布。

### 第三阶段复审补充契约

- 管理目录、统计、审计、引用及写入分别与实时来源范围相交。不能准确表达的对象范围拒绝该类资源。GET M/files 和 M/trash 的 Page 增加 operations，只有允许平台上传才给完整 upload 码。受限资源不得计入可见引用数。操作资格变化时清除旧选择、弹窗及临时地址。
- 全局模板预览和保存须覆盖每个受影响组织，缺少显式 cross-tenant 时整次拒绝且不透露数量，授权集合变化需重新预览。retentionDays 从文件创建时间起算，历史最低保留锁和新规则取晚，清空或缩短不提前释放。回收站到期和访问过期独立。收紧时间或改私有使公开版本立即失效，等效或放宽配置不能撤下或复活旧地址。
- GET F/operations/{requestId} 对批量提交返回 result={total,success,failed,items}，计数为可见项的整数，items 沿用批量回执且按当前权限裁剪。确定的业务失败可查 FAILED。按当前会话和主体隔离待核对号，禁止重放。作业失败的 errorCode 区分 SourcePending、CleanupBlocked 和 FileUnavailable，分别表示等待来源、需要核对、自动重试。授权记录 AUTHORIZED 不代表传输成功。
- 入口将匿名公开图片与业务下载分开限流，公开文档仍受带宽和并发约束。过载返回 429 及 Retry-After，上传不得自动重新创建会话。
- 业务与管理预览的 size 缺省取原图，只允许单个 SMALL、MEDIUM 或 LARGE。空串、重复、未知规格和下载附带规格均为 400 InvalidArgument。代理的上传鉴权子请求只传长度、类型和摘要等授权信息，原始请求及该子请求按相同的 64 MiB 上限检查，图片、用途和文件策略仍可收紧。
- 管理原件读取的 AUTHORIZED 审计以入口生成的请求号与内网原件传输日志关联，记录响应状态、字节数、耗时和代理完成标记。日志不保存请求 URI、对象键或鉴权材料。代理完成也不能证明客户端已保存文件。
- 浏览器只在当前标签页按账号和登录上下文暂存待核对的 requestId。超时后允许重新进入页面查单。已撤权项目不出现在原单可见项中。可见项合计可能小于初始提交数，客户端不得将缺项推断为失败并重放。

## 6. P4 分享、分片和存储扩展

### 公开资源与分享

只有策略和来源均明确允许的文件才可分享。私有文件须先显式改为 SHARED，禁止以创建分享隐式扩大权限。成员头像、导出和密码文件默认禁止分享。分享还需创建人的来源分享操作，创建者还需该引用当前下载资格。平台代管还需 `file-share:create`、`file-share:read`、`file-object:references` 和第 5 节约束。来源不支持对外分享时拒绝。

| 方法与路径 | 输入及成功数据 |
|---|---|
| `POST F/references/{refId}/shares` | `{expiresAt,reason}` → `{share:Share,path}`，仅首次成功显示 path。截止取文件、来源、策略、指定截止中最早值，超限拒绝并提示 |
| `GET F/shares/{id}` | 仅当前创建者可查自身可见 Share 和撤销版本，不返回 path |
| `DELETE F/shares/{id}` | 有撤销资格的创建者或 `file-share:revoke` + read 的平台管理员。If-Match 带双引号版本，无正文 → Share |
| `GET M/shares` | file-share:read。分页、`fileId?,tenantId?,state?,from?,to?` → `Page<Share>`，禁止返回可用链接 |
| `GET D/public/{publicId}/{version}` | P3 起，仅当前明确发布的版本，匿名重新检查发布状态，安全光栅图 inline，其余 attachment |
| `GET D/shared/{token}` | 独立随机凭证，仅允许当前授权版本的下载。匿名不继承浏览器身份，成功返回 attachment，过期 410、已撤销或未知 404，依赖失败 503 |

`Share={id,version,fileId,refId,createdAt,expiresAt,creatorLabel?,state:ACTIVE/REVOKED/EXPIRED,operations[]}`。path 是同源相对路径，不回传到日志或持久缓存，响应设 no-store 和 no-referrer。结果未知时查操作取得 shareId 后撤销再按需创建，不恢复原凭证。平台独立文件自 P3 创建时即由 File 提供自有引用，详情关联页可查，删除前自动停用该自有引用。它不计入阻止删除的业务绑定数。

### 断点续传与空间

- P4 首批大文件仅对明确开放的 platform-file-upload 非图片用途启用。`POST F/uploads` 选择 MULTIPART，需总摘要。单流上限保持不变。分片 Upload 另含 `size,sha256,contentType,policyId,partSize,parts`。截止为分片用途策略 multipartTtlSeconds（默认 24 小时）与业务截止的较早值，不通过续传延长。默认分片 8 MiB，最多 10000 片且不得超过用途、空间和用户上限。`PUT D/uploads/{uploadId}/parts/{partNo}` 从 1 起，除最后一片外大小固定。字节流带 `In-File-Sha256`。成功 `Part={partNo,size,sha256}`，相同分片重复上传返回同一结果。`GET F/uploads/{uploadId}` 的 parts 为已核验 Part 数组。complete 请求 `{sha256,parts:Part[]}`，升序连续，服务端校验总长度与摘要，取消或过期回收分片和预留。
- `GET F/uploads?mode=MULTIPART&page=1&pageSize=20` 返回 `Page<{uploadId,purpose,filename,contentType,size,sha256,policyId,receivedBytes,expiresAt,state}>`。限当前域、租户、应用及本人仍获授权的未终结分片会话。重开页面由列表找回会话，重新选择文件核对用途、策略、大小、类型和完整摘要，再以详情的已核验分片为准。冲突 409 FileStateConflict，截止后 410 UploadExpired。校验中仅查状态，不能再传片。
- `POST M/storages` 要求 `file-storage:create` + read，输入 `{name,driver,configRef,quotaBytes?,reason}` → Storage。`PATCH M/storages/{id}` 要求 update + read，输入 `{expectedVersion,name?,status?,quotaBytes?,reason}` → Storage。quotaBytes 可 null 恢复站点上限。禁止对仍有对象或未完成任务的空间直接停用。
- `POST M/storages/{id}/migrations` 要求 migrate + read，输入 `{expectedVersion,targetStorageId,reason}` → `{jobId}`。源须 DRAINING，目标不同且 ACTIVE，按第 5 节查询进度，成功前不清源。
- `GET M/quotas` 要求 `file-storage:read`，分页及 `tenantId?,storageId?` → `Page<{id,tenantId?,storageId,version,limitBytes,usedBytes,reservedBytes}>`。`PUT M/storages/{id}/quota` 要求 quota + read，`{tenantId?,expectedVersion,limitBytes,reason}`，无 tenantId 为平台自用，首次版本 `"0"`，返回同一配额行。跨租户需另外授权，不能降至已用与预留之和以下。

## 7. 管理操作示例与联调固定场景

例如 `PATCH /api/file/v1/platform/files/4401` 调整单个文件访问截止，清空开始时间的文件级覆盖，保留所有未编辑配置。

```json
{"expectedVersion":"7","expectedPolicyVersion":"3","accessibleFrom":null,"accessibleUntil":"2026-12-30T18:00:00+08:00","reason":"项目资料开放至验收日"}
```

`POST /api/file/v1/platform/files/batch` 删除两条记录，第二条仍有引用。HTTP 200 表示批次处理完成，各项结果分别判断。

```json
{"action":"DELETE","items":[{"fileId":"4401","expectedVersion":"8"},{"fileId":"4402","expectedVersion":"4"}],"reason":"移除未使用的资料"}
```

```json
{"code":"S0200","message":"Success","data":{"items":[{"fileId":"4401","ok":true,"status":"TRASHED"},{"fileId":"4402","ok":false,"errorCode":"FileInUse"}]}}
```

发布使用 `POST /api/file/v1/platform/files/4405/actions`。配置表单不接受 PUBLIC。撤下用 UNPUBLISH 并附最新文件及策略版本。

```json
{"action":"PUBLISH","expectedVersion":"5","expectedPolicyVersion":"3","reason":"发布站点公开图标"}
```

1. 凭证、原图保留、置空、Iconify、非法字符串及业务引用分别抓取实际请求。不得提交服务器返回的 Ref 作写凭证。
2. 两个有效引用与受限、缺失、过期各一，验证分段顺序、部分降级、无越权字节；关闭授权依赖整批 503。同帧同身份且在预算内的 50 张 SMALL 只有一个缩略图请求。
3. 上传完成、保存、分享、回收及迁移模拟响应丢失，按原 requestId 到对应 File 或来源服务核对。跨租户、切组织、强制改密、撤销、回收站恢复及原件 Range 复测。
4. 以两个实际宿主各核验一轮。普通文件接口与错误页不出现厂商名、桶键、内部许可或存储签名。仅授权的存储管理页面可见 driver。分享凭证只在首次创建响应及持有人主动取件的路径中出现，日志、重定向、错误回显、分析与 Referer 不记录。

### P3 二次复核增补（优先于前文）

- 已过期的公开对象即使延长或清空截止时间也撤销原发布版本，必须重新授权 PUBLISH。同步管理写与终态回执同事务，授权超时整单回滚。重复同键同意图查单，异意图返回 IdempotencyConflict。
- 业务来源同时核对读、写及字段范围，operations 为交集。无法表达的写范围拒绝。引用先按文件、来源、组织及资源过滤，再统计、分页和核对。
- PUT 只有明确收到 429 FileThrottled 才能按 Retry-After 冷却、查到 CREATED 后复用原文件、摘要及幂等键重传。网络未知只查单。原 PUT 的身份是 uploadId 和 In-File-Sha256，创建与确认各自的 Idempotency-Key 不变，禁止自动重建会话。
- GET M/trash 各项增加可选 cleanupJobId，仅当前版本有 PURGE 任务且拥有 trash、purge、来源写范围时返回。GET M/jobs/{jobId} 清理作业查询新增 retryAt（UTC，仅自动重试中返回）。CleanupBlocked 暂停，受限于原权限及版本的回收站 PURGE 可重新发起，启用自动清理时冷却一小时后生成新作业重新核对。禁止把 FAILED 一律显示为终态。

### P3 性能专项 · 2026-12-17

外部 FC1 路径、方法、错误码、加密、上下文版本和时效不变。浏览器仍按当前上下文分组，单批最多 50 个不同引用，拒绝或故障均不得凭历史授权继续取图。入口可以分池，浏览器仍只使用同源 `/api/` 与 `/files/`。禁止前端提供在线核验结果、签名或替代身份。

## P3 授权截止和容量复验

两仓 20261216-framework-file-center 与 20261216-common-file-center 同步。浏览器路径、方法、同源 Cookie、上下文、加密、Range 和错误码不变。每批最多 50 个不同引用，超过按批拆分。授权有效期只在服务间传递，浏览器不持有票据、令牌、来源判定或存储 URL。过期不返回文件，禁止复用前一次成功的图片响应。平台和租户独立复验。生产分页上限不变。

受保护文件控制入口遇到代理 502/504，API 返回 HTTP 503、application/json、FileUnavailable，响应禁止缓存。导航继续显示站内错误页。文件池故障不得跳转到业务 Gateway。批量接口只在当前身份和授权范围内返回允许项。来源的 ALLOW、元数据范围或显式授权缺少截止时间时，服务间调用失败封闭，不能当作长期有效。P3-05 应先准备同版 Auth、IAM、Member、File 和私有代理，确认业务 Gateway 无文件路由且无需部署文件 Gateway，再按第 1 节启用站点入口。

### P3-04 HTTP/1.1 入口过载

同源入口可提前拒绝超出并发预算的缩略图、上传和预览下载。接口沿用 429 FileThrottled、Retry-After 和禁止缓存，缩略图不自动重试。该拒绝不表示授权通过、业务提交或已消费传输凭证。仍按原上传查单规则处理。放行请求和匿名拒绝保持原鉴权与协议。不得以提前拒绝的请求抵扣性能验收负载。

## P3-05.1 / .2 联合补充约定

两宿主及 App 沿用原路径、字段和权限域。确认账号已禁用、身份已失效或实际 AT 已被撤销返回 401 IdentityInvalid（资源认证可返回 S0401）。锁定、强制改密、资源拒绝仍为 403。内部服务认证失败、远端结果不完整或权威状态未知返回 503，禁止以用户身份失效处理，禁止下发文件。前端先过滤旧纪元响应，503 保留当前身份，写入结果不明时查原单。

App 以受信客户端、当前 Bearer 和 Tenant 访问，File 每次向 Member 核对会员状态和当前组织关系，再做资源与字段逐项授权。会员禁用为 401，锁定、强制改密、组织关系失效为 403。未确认身份可用时不签发许可。后台会话不走该分支。

上传单 expiresAt 仅表示单据寿命。每次 PUT 预检重验当前资格，单次许可独立取身份、来源、管理授权、单据及 15 秒的最早截止。到期不接收正文，重新上传须重新预检。客户端不可指定内部截止。

批量头像 413 仅在 ThumbnailBatchTooLarge 且建议合法时拆分。子批协议完整时 UNAVAILABLE、TEMPORARY、列表版本不符只占位该项，不阻断后续子批。整批失败停止。策略影响预览 POST M/policies/{id}/preview 与批量头像均为只读 POST。可信 412 等待期间归还头像并发名额，重发重新排队，核对原身份、组织、页面、取消和原始 2500 ms 预算。原批总计最多 3 次文件 POST、至多一次挑战重发。写入仅凭前置拒绝证明、原意图、原操作号和用户验证后明确继续，未知结果先查单。

## P3-05.1 / .2 二次复审约定

两仓 20261216-framework-file-center、20261216-common-file-center 同步生效。路径、方法、字段、签名、权限域、默认 B、UTC 截止和原始请求预算不变。禁止新增浏览器指定的策略、规则别名或内部身份头。

- R1 文件入口对普通控制、公开、批量、下载及上传预检使用完整有效的策略。已启用策略丢失分组、路径无效、远端规则缺失等无法判定时拒绝，返回 503，不发许可、不输出文件、不触发验证码重试。有效空策略和解析失败分开处理。
- R2 仅权威身份失效返回 401，明确业务拒绝保留 403，来源服务凭据、签名、重放校验失败或响应无法确认时返回 503 AuthorizationUnavailable。503 保留登录和组织，写入未知查原单。账号禁用期间拒绝访问。重新启用后仍验原正式撤销范围、实际 AT、在线会话及当前业务权限。已撤销的会话不可复活，平台变更不扩大为其他租户全部在用 AT 的正式撤销。
- R3 对同一真实 IP 在同一窗口内的 Sentinel 限流违规，File 与 Gateway 共同按 RATE_LIMIT 类别累计，具体规则仍独立限流。达到共同阈值触发原有封禁、事件及过期机制。文件硬额度保持独立。
- R4 人工验码成功即交付结果，动画不得占用重发预算。头像自原批排队起合计 2500 ms，仍受原批次数及单次挑战限制。超时只显示占位，用户可主动刷新发起新意图，全程重验。其他请求同样沿用各自截止。JSON 写及 PUT 验证成功后须明确继续，原键和声明不变，PUT 先查原单再完整预检。
  - 可信执行前 412 拦截首次 POST /api/file/v1/uploads，用户关闭验证或验码后明确拒绝继续，前端仅在本地标记取消，不产生新服务端错误码。不查不存在的单据，不自动重提。
- R5 验证等待仅同一身份纪元、组织上下文和 scope 可合并。逐等待者取消，最后一个退出即撤销排队、在途交互并释放队列。身份变化废弃旧结果，迟到回调不影响后续验证。通行证仅用于匹配的原请求，仍检查当前身份、权限、限额及剩余时间。

### P3-05.1 / .2 第三轮复审约定

- 安全中心快照 version 仍为 long，仅作相等性比较。按完整策略内容生成，含路径分组、名单及生效区间。时间使用 UTC，起点包含，终点不含。启用规则不可解释时拒绝服务，File 返回 503，禁止签发许可或输出文件。
- 仅对契约完整、身份和意图仍匹配的执行前 412，关闭人工验证或验码后明确拒绝继续，才标记本次写入未执行。标记仅在客户端使用。首次建单取消可重新选择，治理写入移除本次待查号。已有上传单保留原号和原文件，明确续办时仅查上传单，核对声明、状态和期限后继续被拦截的步骤。PUT 仅 CREATED 且 0 字节，完成仅 RECEIVED 且长度一致。取消上传单本身被拦截也保留原单。普通中断、超时、身份变化及已发送但未知的写入只核对原操作，不自动重提。
- 相同身份与 scope 的等待者可共享一次验证。每个原请求最多重发一次，服务端逐次核验并原子扣减，余量不足或策略不匹配时按当前规则处理，再遇挑战停止，禁止扩大通行次数。

### P3-05.3 容量与超时

浏览器路径、方法、字段、权限域、加密和 UTC 约定不变。控制面与数据面均不接受浏览器指定内部预算。内部 X-FC-Deadline 为发送端计算的截止毫秒，只能缩短受信通道本地时限。请求在接收前明确因容量被拒绝，返回 429 FileThrottled。统一入口 Retry-After 为 3 秒，File 及受信接收端为 2 秒。独立导航在入口过载时保留 429 与受控 HTML。授权不可确认或已连接后超时仍为 503，已开始传输则中止，不补写成功正文。前端按原身份和操作号查单，禁止把容量拒绝或超时解释为用户退出、验证取消或可自动重建上传。

文件工作域内，File 到 IAM 仅允许 POST `/inner/authorization/snapshot`，Member 到 IAM 还允许 POST `/inner/authorization/v2/evaluate` 和 POST `/inner/tenant/detailsList`。沿用既有内部接口和真实身份，按对端证书及路径准入，要求受信截止、无查询串、正文 1 至 65536 字节。IAM 普通监听拒绝携带文件截止的上述请求。专用调用收到受信 429 FileThrottled 时保持分类，不自动重试。详见[联验记录](./phases/phase-03-management/V4-JOINT.md)。
