# 平台和租户密码登录失败提示

> 状态：completed

- Change ID：`20261212-security-login-credentials-message`
- 领域：security
- 负责人：后端认证模块
- 创建日期：2026-12-12
- 完成日期：2026-12-12

## 目标与范围

账号不存在和密码错误时，提示用户重新输入账号或密码。调整 Auth 公开文案，复用 BFF 与两个管理台的现有展示逻辑。用户已于 2026-12-12 确认文案、适用场景和兼容要求。

[需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [任务](./TASKS.md)

## 验收结论

本地开发环境已生效，验证结果见[验收记录](./TASKS.md)。已更新[凭证安全基线](../../../../current/security/credential-security/SPEC.md)。最终实现与原设计一致。

关联提交为 `fix(security): 明确提示账号或密码错误，避免泄露账号是否存在`，未创建 PR。
