# 密钥与凭据

- 只读健康报告选择 `ingotSecretsDev`、`ingotSecretsTest` 或 `ingotSecretsProd`。需要机器可读清单时选择对应的 `ingotSecretsInventoryDev`、`ingotSecretsInventoryTest` 或 `ingotSecretsInventoryProd`。终端用 `./services-env/setup.sh secrets --env test --report` 固定只读报告。省略 `--report` 可能进入交互向导，[日常操作](../../../../services-env/README.md#密钥日常操作)与 Gradle 只读报告分开。
- 按[生命周期基线](../../../../specs/current/security/secrets-lifecycle/SPEC.md)和[运维手册](../../../../docs/guides/deployment/SECRETS-LIFECYCLE.md)核对环境、实例、用途、当前修订、授权和必要复核。签发、站点执行及回执各自验证，失败先核对已有状态再按[恢复手册](../../../../docs/guides/deployment/SECRETS-RECOVERY.md)续办。
- 不把真实材料、授权文件、私钥、口令或运行时输入写入版本库、命令参数、普通包或报告。验证用合成材料和脱敏元数据。隔离模拟通过不能替代站点回执。
