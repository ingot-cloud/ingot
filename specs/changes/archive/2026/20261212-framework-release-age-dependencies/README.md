# 交付加密工具依赖升级

> 状态：completed

- Change ID：`20261212-framework-release-age-dependencies`
- 领域：framework
- 负责人：发布工具维护者
- 创建日期：2026-12-12

## 目标和边界

按用户要求处理剩余 17 条发布工具依赖告警，更新准备机和 Docker 构建契约。保留既有的 age 文件格式、交付流程及接收方凭据。

[需求](./REQUIREMENTS.md) · [设计](./DESIGN.md) · [任务](./TASKS.md)

## 本地复核

- GitHub #112 至 #128 中，有 13 条的修复下限为 v0.52.0，2 条为 v0.45.0，另外两条分别为 v0.35.0 和 v0.31.0。v0.61.0 已超出这 17 个受影响范围。与[旧登录工程下线](../20261212-security-retire-auth-login/README.md)合计覆盖本批 93 条。尚未修改远端默认分支或告警状态。
- 用 Go 1.27.5 运行 `go mod tidy -diff`、`go mod verify`、`go vet ./...`，构建 darwin/arm64、linux/amd64、linux/arm64。逐一通过 `go version -m` 核对实际 x/crypto v0.61.0，三个依赖树均未引入 SSH 包。
- 官方 age 1.2.1、1.4.0 均通过 `verify-age.py` 的 X25519、口令、损坏密文、错误凭据、格式和权限测试。新版 keygen 默认生成混合密钥，测试按工具支持情况显式选择 X25519。两个模式均与旧依赖编译的工具双向读写通过。
- 交付脚本测试依赖 Python 3.11+、Linux、Bash 及 GNU 工具。首次在 macOS 的 Python 3.9 和 BSD 工具下运行不满足条件。在临时 ARM64 部署工具容器中补齐 Bash、GNU tar 和 coreutils，以 Python 3.12.16 重跑 `deploy/release/tests/test_*.py`，21 项全部通过。
- Docker Buildx 从本次 Dockerfile 构建 linux/arm64 和 linux/amd64 镜像。逐个从镜像读取二进制，核对 Go 版本、架构和 x/crypto。容器断网运行，两种凭据均通过与旧工具的双向互读检查。临时镜像、容器、测试凭据和工作目录按本次验证范围清理。
- [目标机离线演练](../../../active/20261208-framework-delivery-workflow/TASKS.md)仍由 T7 跟踪。未向客户发包或更改已有交付物。

## 完成记录

- 完成日期：2026-12-12。
- 关联提交为 `build(release)!: 升级交付加密工具链以修复依赖安全告警`，未创建 PR。
- 更新的能力基线：[当前规格](../../../../current/framework/release-delivery/SPEC.md)。
- 设计差异：无。验收范围为开发基线，未向目标环境发布。
