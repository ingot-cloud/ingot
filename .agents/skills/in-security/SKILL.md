---
name: in-security
description: 修改或审查 Ingot 后端 h2 传输加密、同源登录、BFF、组织切换与持久会话账本时使用。资源权限交给 in-iam，站点密钥操作交给 in-deployment。
---

# 传输与会话安全

先核对端点、调用方、可信域和事务阶段。涉及客户端的变更要核实平台、租户两端的请求与失败语义。

- 标记接口、密钥清单、挑战和重试读 [h2 传输](references/transport-crypto.md)。
- 登录、刷新、切换、退出、账本和凭据撤销读 [会话上下文](references/session-context.md)。
- 权限执行另读 [in-iam](../in-iam/SKILL.md)。配置材料、轮换与发布另读 [in-deployment](../in-deployment/SKILL.md)。

验证受影响的框架及服务测试，跨端契约同时核对浏览器调用。测试使用隔离数据和合成材料，日志与报告不得包含凭据、Cookie 或明文口令。
