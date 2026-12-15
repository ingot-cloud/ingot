# JWT 签名密钥平台接口

安全中心仅 PLATFORM，菜单 security.jwt.keys，路由 /security/jwt-keys。浏览器 /api/auth/platform/jwt-keys，反代去掉 /api，网关 /auth/platform/jwt-keys 及其子路径去掉 /auth，直接到 Auth。沿用同源 Cookie 及业务接口的 CSRF 防护。网关对 Cookie 写请求校验精确 Origin，BFF 认证专用的 X-CSRF-Token 不附加到本接口。使用标准 R<T> 和普通 JSON，不接收私钥或策略文件，不另启 h2。时间点 UTC ISO Z，ID 字符串。应用 platform-security，资源 jwt-key，操作码 platform-security:jwt-key:read、:rotate、:revoke。写入同时要求读取和对应操作实时授权。

- GET 根路径，read。返回 {managed:boolean,mode,keys:KeyInfo[],operations:Operation[]}。managed 保留实际策略接入状态。mode 为 DIRECT（直接执行）、APPROVAL（独立签批）、READ_ONLY（要求签批但未接入）。旧服务缺 mode 时仅 managed=true 沿用签批，其他情况只读。未知或矛盾的组合不可直接操作。
- KeyInfo 为 {kid,status,expiresAt,retireAfter}，状态 SIGNING / PREPARED / VERIFY / REVOKED / RETIRED。时间可空，待启用不计寿命。Operation 为 {requestId,mode,action,kid,targetKid,status,requestedAt,expiresAt}，mode 按登记时记录，旧记录缺省 APPROVAL。action 为 rotate / revoke，targetKid 可空。状态 PENDING（等待签批）、REPLACING（已吊销，等待补钥）、APPLIED（本站已执行）、CONFLICT、EXPIRED。最多返回最近 20 项，expiresAt 仅对签批展示为申请截止。APPLIED 不代替其他节点或外部缓存确认。
- POST /rotate 或 /revoke。请求 {requestId,kid,reason,mode?,expectedStatus?,confirmation?}。requestId 为客户端一次生成的小写 UUID，kid 为展示的实际版本，原因去两端空白后 1–200 字符，不含换行或秘密。客户端不得选择执行方式。DIRECT 必须回传 mode=DIRECT、原状态 expectedStatus，输入“确认轮换”或“确认吊销”。签批沿用旧请求，吊销必须输入“确认吊销”。普通轮换仅对 SIGNING，吊销仅对 SIGNING 或 VERIFY。直接成功返回 R<Operation> 的 APPLIED，紧急吊销补钥尚未完成可返回 REPLACING。签批成功登记为 PENDING。
- GET /operations/{requestId} 查原操作。相同请求幂等，结果未知只查原单。未认证 401，越权或只读 403，非法输入 400，找不到操作 404，模式、版本或幂等冲突 409，策略或账本异常 503。不泄露底层细节。签批模式工单 evidence 填 requestId，old 填 kid，rotate 的 new 必须填 targetKid。签发端在有效窗口内签批，独立操作人身份复核沿用受管流程。
