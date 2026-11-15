# 租户端直接切换组织规格

## 入口、候选与落地

租户菜单通过路由进入 `/auth/organizations`，保留离开确认。页面使用账号会话静态守卫，不依赖原组织业务bootstrap或动态菜单；展示当前组织及其他有效组织，支持搜索、分页、返回和退出。当前组织不能作为新切换目标。

`switchableTotal`排除当前组织且不受关键词影响；分页`total`为搜索过滤后的数量。默认每页20条，合法空与依赖故障严格区分。无其他组织时提示“当前没有其他可切换的组织，已返回当前组织”，不创建事务、不签token、不替换Cookie或撤销会话，使用router.replace返回。搜索无匹配仅展示空态并保留选择页。

原组织成员资格失效而账号、token和会话有效时仍可切到其他有效组织。没有其他组织时进入当前组织安全无权限页，提示“当前组织不可访问，且暂无其他可切换组织”，不能恢复失效权限。候选提交前失效时拒绝并刷新列表，按刷新后的候选结果处理。

成功后同源租户标签页进入目标工作台；无工作台权限则首个可访问菜单；无菜单显示稳定空态，保留切换与退出入口。强制改密按账号门禁进入受限流程。

## 浏览器协议

浏览器路径统一增加同源`/api`，响应为既有`R<T>`，新增ID为字符串，时间点为UTC ISO-8601 `Z`。浏览器只携带HttpOnly Cookie，不读取或提交服务端AT/RT。

| 服务端路径 | 职责 |
|---|---|
| GET `/bff/auth/me` | 返回已确认应用身份、公开contextVersion和expiresAt |
| POST `/bff/auth/tenant/organizations/query` | page/pageSize/可选keyword，返回当前组织、候选分页及switchableTotal |
| POST `/bff/auth/tenant/switch-transactions` | tenantId，固定来源与目标的准备事务 |
| POST `/bff/auth/tenant/switch-transactions/{id}/commit` | 空JSON，执行或确认同一切换结果 |
| GET `/bff/auth/tenant/switch-transactions/{id}` | 只读阶段及实际Cookie是否已建立，不签发或续期 |
| POST `/bff/auth/tenant/switch-transactions/{id}/resume` | 空JSON，在恢复窗内补发当前同一结果Cookie |

缺失/无效身份401，资格拒绝403，上下文/事务冲突409，过期410，容量429，依赖不可用503；合法零候选为成功。`BFF_CONTEXT_CHANGED`用于重验实际Cookie，不自动重放业务写请求。

## 认证与派生

查询、准备与提交从当前正式BFF会话取得AT，经Auth验签、issuer、exp/nbf、aud/client/domain校验，并实时核对在线sid、账号、租户、客户端及BFF/Auth会话一致性。服务端确定账号、成员、客户端和管理域，不能凭Cookie存在、sid、事务ID、Inside或浏览器账号信息放行。提交重新验证账号安全状态和目标有效资格，不复用候选页资格。

请求校验应用、绑定、指纹、精确Origin、CSRF及上下文版本；权威状态不可用503，无JWT-only或旧缓存签发。原组织业务成员资格与账号身份分开校验。

Auth以公开事务ID为幂等操作键，固定请求摘要与结果sid，建立新的OAuth授权、sid、AT/RT和OnlineToken，不改旧sid身份或复制原组织权限。目标成员、部门和身份重新解析，沿用目标租户并发策略。切换不计密码登录、不扣宽限次数，单独记录切换审计。

## 提交、截止与恢复

公开阶段为PREPARED、ISSUING、COMMITTING、COMPLETED，另有失败、过期和UNKNOWN。持久租约/fence控制执行，候选未激活不能访问资源。Auth本地事务核对原binding/root/generation/slotEpoch，最多激活一个结果，原子退休来源、推进代次并登记可靠任务；竞争失败和未采用候选回收。调用超时查询原结果，不能重复签发。

新会话绝对截止不超过来源BFF截止与来源Auth凭据链截止的较早值；AT/RT、Cookie Expires、存储到期及后续refresh/恢复都不能延长。事务默认600秒、执行租约30秒、恢复窗60秒，均受来源截止限制；前端确认最多15秒且15次，不重交密码。

登录与组织切换resume统一使用仅BFF可调用的RECOVER_SESSION。Auth在行锁外实时检查账号安全，再于最终事务重新核对凭据证明/代次、正式撤销范围和原操作/绑定/指纹/当前sid/AT/代次/恢复窗/截止；普通READ_SESSION和通用verify不能替代恢复。跨租户改密推进凭据代次后，旧结果即使普通另一租户AT仍有效也不能恢复。注销、新登录或替换后旧结果不能恢复；依赖故障或失败不下发结果Cookie。

## 请求和标签页隔离

租户业务请求携带创建时捕获的`In-Bff-Context-Version`；Gateway在Cookie转Bearer前与权威会话版本核对，不匹配409且不转发。异步准备、重试和响应处理不改绑新身份。

提交前通知同源标签页暂停业务，非敏感事务线索经BroadcastChannel/storage共享。完成后先确认实际me再接纳新身份，推进身份纪元、取消旧请求、清旧身份/Query/菜单/动态路由/KeepAlive/抽屉/草稿，每个标签每代一次bootstrap。恢复可见时同样先确认me；旧响应不回填，旧写操作不重放。bootstrap失败保留新身份并可重试，不恢复旧数据或再次切换；正常零候选返回不做身份切换清理。
