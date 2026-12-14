# 网关蜜罐设计

## 识别边界

两个反代都把 /api/ 转至 Gateway 并去掉 /api。预留路径无路由，使用前置 WebFlux WebFilter，在路由选择前处理，避免依赖仅对匹配路由运行的 GlobalFilter。先检查开关、方法和原始路径，再用 GatewayBffProperties 与 BffOriginPolicy.match 校验 Host 和端口。只接受单个有效 Host，不读外部应用头、账号、Cookie 或会话。

- `ingot.security.honeypot.enabled` 缺省 false，在各组 in-service-gateway.yml 管理，重启 Gateway 生效。路径固定为 `/.env`、`/.git/config`、`/wp-login.php`、`/phpmyadmin/index.php`。到达网关的 raw path 区分大小写精确匹配，不解码、不展开通配符。只处理 GET、HEAD、POST。忽略查询，不读 body，不匹配则交还原链。
- 命中返回无正文 404，禁止缓存，不设置认证头、Cookie，不进入下游。与登录、挑战、黑白名单、限流和违规升级完全独立。新增真实路由前检查预留路径冲突。
- 公共配置启用 server.forward-headers-strategy=framework。以 Reactor Netty 原始请求的 Host、路径和 connectionRemoteAddress() 核实入口、路径及连接对端，不用框架根据转发头改写后的地址判定代理信任。默认使用连接对端 IP。仅当对端在 `ingot.security.honeypot.trusted-proxies` 显式 IP 列表内且反代覆盖 X-Real-IP 时使用单个合法的 X-Real-IP。多值、非法、缺失回退对端。禁止 DNS、转发链和外部内部头推断，未知地址留空。默认列表为空。

## 事件

定义 SecurityEventCodes.HONEYPOT_HIT、SecurityEventType 和 BEST_EFFORT 默认优先级。Gateway 经 SecurityEventPublisher 发布固定 GATEWAY / ACCESS / HONEYPOT_HIT，明确 BEST_EFFORT，沿用有界内存队列、Feign、中心校验、fw_security_event 幂等入库及现有保留周期。事件使用 occurredAt、appId、clientIp、requestUri（常量路径）、extension.method。请求线程不做远程、写库、落盘或读取正文。每实例每秒最多尝试上报 10 次，超额仅计数，按固定结果计量，不使用 IP 或原始输入做标签。不承诺逐条送达。异常、队列满、记录关闭均返回同样的 404。

## 平台查询与授权

[API.md](./API.md) 是双仓唯一查询契约来源。Security 通过 SecurityEventQueryRepository 固定三项过滤和 UTC 接收时间窗口，禁止请求控制查询域。使用既有 (received_at,id) 游标，传输字符串 ID。仅映射允许字段，校验应用、方法、IP、路径，禁止通用事件和任意 extension 透传。历史封禁接口不变。

通过 IamAction、SecurityResources、平台菜单根及访问防护 ANY 绑定独立只读权限，沿用 @HasAnyAuthority 与 SecurityGlobalAccess.require，明确平台 ALL，无对象候选或可配置字段。历史权限仅对应旧资源。更新 tools/iam/generate_bootstrap.py 和正式生成物。初装使用新权限的正式种子。平台系统管理员沿用动态权限，普通角色显式授权后可读。

## 首次部署、停用和验证

2026-12-14 用户明确系统尚未上线。使用同一版本的 IAM、Security、Gateway 与平台端，从空库初装。网关默认关闭，核对反代、入口与事件投递后开启并重启。停用时关闭并重启，保留已有事件。本次不提供增量脚本或旧系统兼容方案。按[任务](./TASKS.md)在本机独立环境验收，清理临时资源。
