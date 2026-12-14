---
name: in-security
description: 修改或审查 Ingot 后端 h2 传输、同源登录、BFF、组织切换和会话账本。
---

# 传输与会话安全

按端点、调用方、可信域和事务阶段选择参考。跨端变更核对平台、租户两端的实际请求与失败语义。

- 标记端点、清单验签、挑战和重试查 [h2 传输](references/transport-crypto.md)。
- 登录、刷新、切换、退出、账本和凭据撤销查[会话上下文](references/session-context.md)。
- 涉及资源授权查 [in-iam](../in-iam/SKILL.md)，涉及站点材料、轮换或发布查 [in-deployment](../in-deployment/SKILL.md)。

结果未知时核对原事务，禁止自动重放业务写入。用隔离数据和合成材料验证受影响的框架及服务，跨端契约另验浏览器调用。日志与报告不得包含凭据、Cookie 或明文口令。
