# 内部后台同源登录规格

## 入口与职责

平台固定为 `platform-admin / PLATFORM`，租户固定为 `tenant-admin / TENANT`，使用各自内部 OAuth 客户端。每个 origin 提供 `/login/`、管理路由及同源 `/api`。支持不同域名，或同一 IP 的两个 HTTPS 端口；两个 origin 必须不同。`require-https=false` 只允许 loopback 开发。

浏览器只部署 `apps/admin-platform` 与 `apps/admin`。旧 `/auth/start`、`/auth/complete`、`/oauth2/challenge` 页面仅在当前 origin 清理参数并引导至 `/login/`。不提供旧浏览器 ticket 兑换、四站兼容、跨域准备、对外 OAuth2/OIDC 或 SSO。BFF 内部授权码与 PKCE 保留。

Auth 不提供独立登录页、默认登录表单或表单认证。原 `GET /oauth2/login`、`POST /oauth2/form` 和专用静态资源均已下线，旧地址按普通受保护路径处理。合法的内部授权码请求缺少预授权身份时返回 401，不保存登录回跳请求。参数错误走 OAuth 协议错误处理。Auth 自身退出成功时清理会话和 Cookie 并直接返回 200，管理台仍使用下表的 BFF 退出接口。

Gateway 按可信 Host、scheme、端口匹配注册表；剥离外部应用身份与旧主机角色头，只注入当前 `In-Inner-Bff-App-Id`。BFF 不采纳浏览器提交的 appId/domain/clientId 或回跳 URL，未知入口及应用不匹配拒绝。

## 接口与正常流程

下表为服务端路径，浏览器增加当前 origin 的 `/api` 前缀，`{entry}` 只取 `platform` 或 `tenant`。

| 方法与路径 | 行为 |
|---|---|
| POST `/bff/auth/csrf` | 同源自举；有效绑定/CSRF复用，失效时建立匿名绑定 |
| POST `/bff/auth/{entry}/transactions` | 用户点击后创建本次 LOGIN 事务，不返回登录地址 |
| POST `/bff/auth/{entry}/login` | whole HYBRID 提交事务及凭证；平台/单组织直接完成，多组织返回候选 |
| POST `/bff/auth/tenant/select` | 在本事务候选内选择，Auth 重新校验当前资格，直接设置正式 Cookie |
| GET `/bff/auth/{entry}/transactions/{id}` | 只读阶段、期限及本次结果是否已建立；不签 Cookie、不续期 |
| POST `/bff/auth/{entry}/transactions/{id}/resume` | 仅异常恢复，重新发送同一当前有效结果的 Cookie |
| GET `/bff/auth/me` | 按当前 Cookie、代次和权威 sid 核对应用身份 |
| DELETE `/bff/auth/logout` | 持久撤销当前应用原root，禁止旧结果恢复；200不发正式/绑定Cookie删除，不影响另一应用 |

普通访问登录页可以执行一次 me；无会话留表单，有会话进入 bootstrap。无进行中事务时，停留或恢复焦点不创建事务、轮询或心跳。正常提交为 csrf → transactions → login →（多组织 select）→ 本次事务 GET → me → IAM bootstrap，各步骤一次。事务恢复刚得到的同一完成结果可用于一次确认，仍须检查本次 Cookie 与 me。

平台不返回租户候选。租户零候选失败，单候选仍完整校验，多候选在同页选择。强制改密先进入受限流程，不能提前加载业务；无授权菜单显示稳定空态。

## 状态、期限与并发

事务使用 LOGIN、AUTHENTICATING、SELECT_TENANT、COMMITTING、COMPLETED 及失败/结果不确定状态。默认事务期限600秒，从创建开始；选择期限还受 Auth 返回的真实预授权截止约束，缺失/非法截止不猜测为有效。

默认完成恢复窗口60秒、正式会话配置期限7200秒、每绑定最多5个未终结事务。Auth 的自身期限仍生效；GET 不延长这些期限。前端不确定结果查询总预算15秒，最多15次，不盲目再次提交密码或选择；仅本次完成且 Cookie 未建立时允许一次 resume。

绑定、事务、root、正式会话、token登记、代次、交付及可靠清理由Auth持久安全账本管理；BFF/Gateway通过受认证的session-authority访问，不从旧Redis状态补造身份。详见[账本规格](../session-ledger/SPEC.md)。

同一操作固定结果sid和摘要，由持久租约/fence控制执行；候选未激活不能认证，Auth原子提交后才写Cookie。旧来源CAS、旧worker和已撤销事务不能覆盖新代次。正常完成及完成结果快速返回也重验凭据/账号/当前结果；外呼失败不能借“已完成”跳过门禁。

登录和组织切换resume统一严格RECOVER_SESSION，在IAM账号检查后最终复验凭据代次与正式范围，不退回普通READ_SESSION或通用verify。首次合法Cookie持久确认交付；已交付会话不因恢复窗结束失效，未采用/未交付候选可靠回收。丢响应查询同一持久结果，不重签。

注销请求捕获原contextVersion和Cookie证明，错位绑定仍须验证原归属；迟到旧注销不能影响新root。200仅确认持久撤销，不发送正式/绑定Cookie的Set-Cookie；旧Cookie按原截止自然过期，新登录覆盖。网络未知/503保持待确认并暂停本地业务，重试原意图，不当作注销成功。

## Cookie 与安全边界

HTTPS 使用 `__Host-IN_PLATFORM_SESSION/BINDING` 与 `__Host-IN_TENANT_SESSION/BINDING`；loopback HTTP 去掉 `__Host-`。统一 HttpOnly、Path=/、SameSite=Lax、无 Domain；HTTPS 使用 Secure。匿名绑定与正式 sessionId 分离。

同 IP 不同端口会收到两套 Cookie，只按当前应用名称和 appId/domain/代次/sid验证身份；不读取或清理另一应用。不同名称避免覆盖，不提供按端口的发送隔离；两个端口须属于同一可信部署。

写接口校验精确 Origin、JSON 和 CSRF；csrf 自举只豁免 CSRF 本身，不豁免同源检查。读取校验绑定/会话及同源来源。不开 credentialed CORS，不从 query/Referer 覆盖非法 Origin。指纹按配置 DEVICE 或 IPUA 固定执行，DEVICE 缺头拒绝，不逐请求降级。匿名认证路径不继承旧 Bearer。

错误区分凭证失败、403来源/绑定、410过期、409处理中/结果不可恢复、429容量和503依赖故障。503不伪装过期、不自动撤销旧身份；切换期间401先结合待处理事务和实际me确认，真正失效才清理并进入表单。日志与 API 不暴露密码、Token、sid、PKCE、Auth Cookie、CSRF或正式 sessionId。时间点使用带时区 ISO-8601，响应 UTC Z。

## 浏览器身份与部署

提交、选择、恢复、确认、进入、退出及导航合并在途操作。公开登录页独立渲染，不受身份/权限 KeepAlive key 重挂；受保护页面在重验/退出期间暂停，清旧菜单、缓存和表单后才进入新身份。旧请求准备、响应及重试受身份纪元约束，不能回填或退出新身份。

租户切换组织进入独立`/auth/organizations`，以当前token证明账号身份，建立目标新会话及权限；平台无切换。无其他组织友好replace返回且不改会话；详细规则见[组织切换](../tenant-organization-switch/SPEC.md)。普通退出清深链，本地真正401保留安全深链。注销未确认时保持pending并暂停业务，新身份确认、焦点重验和通知都先由宿主接纳实际me；不同origin不共享通知。

BFF 和 Gateway 共用 `in-bff-apps.yml`。核对目标环境的两个 origin、HTTPS、OAuth 回调与 Auth 注册和 issuer。Auth 的 `in-service-auth.yml` 保留退出与错误处理，移除旧登录页模板、资源映射及 `/static/**`、`/favicon.ico` 放行项。

两前端、反代与七服务（Gateway、BFF、Auth、IAM、Member、Security、File）按[配置地图](../config-governance/SPEC.md)协调发布。文件请求另走[专用入口](../../../../deploy/services/FILE-CENTER.md)。回退时核对匹配的制品、配置、账本实例、密钥及撤销记录，不恢复作废身份或旧 Redis 权威协议。旧前端缺 contextVersion 时拒绝租户业务转发并要求刷新。

[实际 PROD 发布验收](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#nacos-prod)核对远端配置、CA/SAN、双端业务与恢复。真实休眠和[性能验收](../../../changes/active/20261031-security-same-origin-release-acceptance/TASKS.md#ledger-performance)仍按各自任务执行，正式发布门禁保留。
