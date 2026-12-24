# 环境准备与核查

- [环境手册](../../../../services-env/README.md)定义私有 `env.gradle`、环境根目录及快照。IDE 使用 Gradle 任务，终端用 Wrapper 或 `./services-env/setup.sh`，Windows 用对应 `.bat`。明确选择 Dev、Test、Prod。
- 只从 `env.gradle` 的 `overrides.AUDIT_MODE` 选择[审计模式](../../../../services-env/README.md#可选审计服务)。保留 `in-common.yml` 的 `${AUDIT_MODE:LOCAL}`。IMPORT 复用已接管的公共模式。CENTRAL 另核对 audit.env、审计库及来源凭据。
- 文件基础开关默认开启。按[本机文件入口](../../../../services-env/README.md#dev-文件入口)核对已启用的服务、私有桶和双站 HTTPS。首次或换根后，在 ingotCheckDev 通过后执行 `python3 -B services-env/dev_file.py trust` 导出 DEV 清单公钥，重启两站。存储凭据只交 File。TEST、PROD 使用[隔离拓扑](../../../../deploy/services/FILE-CENTER.md)和独立材料。
- 复查已有环境使用 `ingotCheckDev` 或 `./services-env/setup.sh check --env dev`，其他环境替换对应后缀和参数。Check 仅核对本机输入与材料，不能证明远端可用。TEST、PROD 的 `-PingotEnvRoot` 或 `--env-root` 指向 test、prod 的父目录。发现缺件先报告，不自动执行 Setup。
- `ingotSetupDev` 生成或更新材料并检查。NEW 用于独立新实例，IMPORT 保留已交接的实例与历史材料。先核对 `initialize`，NEW 且 `apply = true` 会接续初装。IMPORT 需单独执行 Init。
- `ingotInitDev` 按选项操作数据库、Nacos 或账本。先检查[数据库边界](database.md)和[初始化契约](../../../../specs/current/framework/release-delivery/SPEC.md)。Nacos 仅处理目标 Group，差异覆盖要求显式授权及 overwrite。不得提交环境文件、运行配置或真实密钥。
- 修改工具优先用[环境插件的维护验证](../../../../ingot-plugin/ingot-environment-plugin/README.md#维护与验证)，隔离核对首次、重复执行、差异拒绝和中断恢复。
