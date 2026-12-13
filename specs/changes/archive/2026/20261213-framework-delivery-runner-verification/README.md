# 交付 Runner 发布前核验

> 状态：cancelled
> 归档日期：2026-12-13

- Change ID 为 `20261213-framework-delivery-runner-verification`，领域为 framework，负责人为交付与 CI 运维。
- 2026-12-13 按用户确认从[环境与交付入口精简](../20261208-framework-delivery-workflow/README.md)拆出。适用于实际承担客户受保护组装的远端 Runner，须在相应环境首次发布前完成。
- [原需求](./REQUIREMENTS.md) · [原设计](./DESIGN.md) · [原核验任务](./TASKS.md)

## 取消记录

2026-12-13 用户确认当前没有可用的 GitLab 环境，取消本次远端专项验收并归档。此前已在隔离检出运行真实 CI 脚本，验证受保护组装、归档复读与离线解密，详见[隔离 CI 与工具身份](../20261208-framework-delivery-workflow/VALIDATION.md#隔离-ci-与工具身份)。实际 Runner 的四项核验均未执行。

原计划由独立变更跟踪实机验收，现将清单移入 [CI 操作手册](../../../../../deploy/release/ci/README.md#实机核验清单)。接入 GitLab 后，仍须在相应环境首次受保护发布前完成核验并由发布负责人确认。

关联提交为 `3b1c6b2e`（交付实现）和 `bb069a93`（隔离验收及本项拆分）。[交付能力基线](../../../../current/framework/release-delivery/SPEC.md#验收边界)已同步核验入口，交付代码和审批流程保持不变。
