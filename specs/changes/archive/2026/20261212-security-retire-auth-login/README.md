# 下线 Auth 独立登录页

> 状态：completed

## 元数据

- Change ID：`20261212-security-retire-auth-login`
- 领域：security
- 负责人：Auth
- 创建日期：2026-12-12

## 目标与范围

按用户明确要求移除已停用的 authorization-view/login 工程及 Auth 登录页，暂不提供 /oauth2/login。保留[管理台同源登录](../../../../current/security/same-origin-login/SPEC.md)和内部授权码流程。

## 工件

- [需求](./REQUIREMENTS.md)
- [设计](./DESIGN.md)
- [任务](./TASKS.md)

## 2026-12-12 验证记录

- 隔离构建 Auth Boot JAR 并检查内容，未包含旧模板、静态资源、表单控制器或 Thymeleaf。三套环境的 Auth YAML 解析和公开路径核对通过。
- Auth 179 项通过，8 项因未启用 MySQL GR、只读实例、Nacos 或集群专项条件跳过。包括启动三个实际 Auth 进程的故障转移测试在内，已执行用例无失败。BFF 44 项、授权服务器框架 62 项通过。未开展浏览器端到端联调。
- 新增安全链测试验证未登录访问旧页和默认页均返回 401，旧表单无 CSRF 令牌返回 403，合法授权请求缺少身份返回 401，非法参数返回 400，退出成功返回 200 并清理 Cookie。以上均无登录跳转。
- 远端开放告警中，76 条来自已在工作区删除的 yarn.lock。其余 17 条涉及发布工具的 golang.org/x/crypto。核对三个目标的 Go 依赖树均不含 SSH。远端状态需在合入默认分支后复核。
- 临时测试数据库、Redis、Auth 进程和构建副本已清理。未变更运行环境。

## 完成记录

- 完成日期：2026-12-12。
- 关联提交为 `fix(auth)!: 下线旧登录页，避免授权请求跳转到失效入口`，未创建 PR。
- 更新的能力基线：[当前规格](../../../../current/security/same-origin-login/SPEC.md)。
- 设计差异：无。验收范围为开发基线，未向目标环境发布。
