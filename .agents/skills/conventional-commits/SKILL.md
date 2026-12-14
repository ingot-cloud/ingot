---
name: conventional-commits
description: 为 ingot 后端起草、改写或检查中文 Conventional Commits 提交信息，或执行明确要求的 Git 提交。
---

# 后端提交信息

按用户指定的差异或当前变更起草。仅要文案时给出可直接使用的消息，不暂存、不提交。当前变更可用 `git status`、`git diff`、`git diff --cached` 区分，近期风格参考 `git log`。

## 格式

遵循 [Conventional Commits 1.0.0](https://www.conventionalcommits.org/zh-hans/v1.0.0/)，强制条款优先。标题为 `type(scope)!: 中文说明`，scope 和 `!` 按需使用。英文冒号后一个空格，中文单行说明对象和动机，尽量在 50 字内，保留完整语义，末尾无句号。不堆文件名或写「更新 SPEC」等笼统标题。

- 按主要意图选一个小写类型。新功能或 API 用 `feat`，修复用 `fix`。其余限 `docs`（文档或规格）、`style`（纯格式）、`refactor`（重构）、`perf`、`test`、`build`（Gradle、插件、依赖）、`ci`、`chore`（Nacos 快照、SQL 脚本或工具维护）、`revert`（正文或 `Refs:` 指明被撤销提交）。
- 单一模块或领域可用一个小写名词作 scope，如 `oss`、`cache`、`iam`。跨域或标题已明确时省略。
- 标题未涵盖的动机、风险或迁移另起正文，段落间空一行。尾注用 `Token: value`。破坏性变更至少用 `!` 或 `BREAKING CHANGE:`，需调用方迁移时两者都用。

```text
feat(security)!: 凭证策略统一从策略中心读取

BREAKING CHANGE: 移除 local 模式，调用方须改用 remote 并保证策略中心可达。
```

## 执行提交

只提交授权范围，排除私有环境文件、密钥和无关改动。无关意图拆分，明确要求合并时选主类型。核对暂存差异，用 HEREDOC 传完整信息，不用多个 `-m` 拼接。禁止 `--no-verify` 和强推，未经授权不 amend。提交后用 `git status` 核对。
