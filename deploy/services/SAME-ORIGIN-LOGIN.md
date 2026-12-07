# 同源双入口部署检查

当前平台端与租户端各自使用同源 `/login/`、管理页面和 `/api`。配置总入口见 [Nacos 手册](../../nacos/README.md)，身份权威与恢复边界见 [账本运行手册](../../databases/auth/README.md) 和 [同源登录基线](../../specs/current/security/same-origin-login/SPEC.md)。

## 配置核对

- BFF/Gateway 加载同一 in-bff-apps.yml，两个 origin、require-https、OAuth client ID/scope/回调按目标环境填写并与 Auth OAuth 注册精确一致。
- Auth 的 ledger 应用映射与 BFF 注册相符；会话权威 callers 是另外一套服务认证，与 OAuth 注册表分开。
- BFF 5400/6400 只供内部链路，Gateway 的 BFF 路由保留 Host；边缘代理保留真实 Host/端口并覆盖不可信转发头。
- TEST/PROD require-https=true，内部认证通道和 CA/信任按部署检查；首次部署核对前端与后端制品版本。
- 敏感认证 Feign context 固定 NONE；可靠事件 spool 与身份账本 outbox 各自保留，不能混用。

## 运行与恢复

1. 按账本手册核对 Auth 九表、IAM 结果表、显式单机或 GR 模式及对应存储条件、UTC/时钟、incarnation、历史密钥及独立服务秘密；初始化/启用属于单独维护流程，不由配置导入代办。
2. 成套准备应用、前端、13 文件和环境；新进程启动前不得先给旧实例推送尚缺秘密引用的新配置。
3. 检查 Auth/IAM readiness、真实新登录/注销、资源鉴权/依赖503、未知结果恢复和原绝对截止。
4. 既有环境更改配置载体不主动注销或换密钥；需要切换版本时排空入口，保留持久账本、历史验签密钥与未决任务。旧 Redis/JWT 不证明身份有效。
5. 回退到完整匹配且已验收的 ledger-compatible 版本；不回滚账本数据、不复活已撤销身份，不按旧 Redis 清理流程推断当前认证有效性。

仓库历史 SQL dump 不用于覆盖实际 Nacos。旧站/旧 Cookie 盘点只有目标确实存在旧系统时才适用，不能作为当前首次部署的必做破坏性动作。

性能专项和目标环境发布验收仍独立阻断正式发布；本配置治理的静态/本机验证不替代真实 CA、长停留/休眠、目标容量与故障验收。
