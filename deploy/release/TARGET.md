# Linux 单机目标实例

P4 适用于数据库、Nacos、缓存等设施已准备好的 Linux amd64 / arm64 单机。目标需要 Bash、GNU 基础文件工具、tar/gzip、Docker Engine 与 Compose v2。由同一维护账户执行，安装根 0700，凭据和回执 0600。先在独立渠道核对交付环境及整包 SHA-256，再解开来自可信发布方的归档。首次操作前从原归档核对解包入口。主机保管 Registry 登录信息。

```bash
RELEASE_DIR=$(/opt/trusted/receive.sh application.tar.gz "$TRUSTED_SHA256" .)
cd "$RELEASE_DIR"
./deploy.sh check --install-dir /srv/ingot/test --config-dir /srv/config/customer
./deploy.sh install --install-dir /srv/ingot/test --archive ../application.tar.gz --sha256 "$TRUSTED_SHA256" --config-dir /srv/config/customer
/srv/ingot/test/deploy.sh status
```

安装根默认取 /srv/ingot/加环境名，单次 --install-dir 优先于 INGOT_INSTALL_DIR。不同实例应使用不同根、INSTANCE_NAME、网关端口、数据空间与隔离的外部环境。普通包默认从 config/input 取 compose.env、runtime 和对应 Nacos Group，可设置 CONFIG_INPUT_DIR。受保护包从 --identity 或 --passphrase-file 读取独立凭据；口令模式在交互终端也能隐藏输入。deploy.env 的字段见随包 services/deploy.env.example。核验语法及权限后按字面值读取设置。

独立 check 在临时区检查，冷工具缓存时返回缺项。prepare-tools 显式载入已校验的离线工具或按仓库摘要拉取。安装和升级会自动准备工具。仅兼容单一原生架构的计划可以在本机执行。升级使用新包入口运行 upgrade，普通包默认复用当前已生效材料，--config-dir 可明确改选目标配置。

## 既有基础设施交接

P5 包先逐项核对中间件、四库及 Nacos，出现差异时按[完整交付手册](./MAINTENANCE.md)的计划号执行。外部设施就绪后，命令以 JSON 输出 pending-external、plan 和 record，并在 releases/<record>/external.example.json 生成核验模板。环境负责人核对四库实际迁移位点、Nacos 对应 Group / Data ID 的逐项回读摘要、实例与账本状态、备份位置及目标兼容性。填写受控回执中的数据库位点、账本 PREPARE / REQUIRED、compatible、backup、operator、reference 及 expiresUnix（核验失效的 Unix 秒数）。回退 REQUIRED 实例前另行协调 stop-switch 并记录 switchStopped。回执中的目标、快照和计划必须与现场一致。保留签发及复查依据，使用 --evidence /受控文件 重跑原命令。外部状态有变化应暂停。

工具在专属实例网络验证连接，宿主机按范围创建或替换服务。健康满足配置的连续次数后返回 pending-acceptance。在 releases/<record>/acceptance.example.json 中核对记录、运行指纹和完整检查列表。执行列出的调用和双端登录、鉴权、注销等业务检查后，负责人填写 operator、reference，再以 --acceptance /受控文件 续办。只有验收通过才切换 current。可同时携带两份已经签发且仍匹配的回执。退出码 0 表示完成，3 表示待外部核验，4 表示待业务验收，其他非零表示失败。所有凭据只用文件传入。

## 日常操作和恢复

从安装根执行 deploy.sh status、logs、start、stop、restart，可用 --service 选择已安装单服务。status 同时显示最近验证通过的整套版本、实际容器、上次操作及待办。原包和解密凭据移走后仍可使用已保存的编排、工具、离线镜像及私有配置。每次替换前保存基线，失败或超时后保持现场。同包、同安装根重跑会在实例锁内核对并继续。

```bash
./deploy.sh rollback
./deploy.sh rollback --service gateway
./deploy.sh rollback --service gateway --to deploy-…
./deploy.sh rollback --plan plan-…
./deploy.sh cleanup
./deploy.sh cleanup --plan clean-…
```

回退和清理都先预览，再显式执行。交互执行须键入完整计划号。自动化可用 --approval 传 0600 的受控 JSON 文件，包括 plan、action（rollback 或 cleanup）、owner（预览输出的实例标识）、operator、reference、expiresUnix。现场、范围或恢复目标改变时重新预览。单服务回退沿历史寻找该服务上一次不同的镜像、编排或配置，保留现场其他服务。历史材料不完整、共享配置冲突或缺少兼容性证明时停止。回退同样需要外部核验、健康与人工验收。

默认保留当前及以前 3 个已验证版本。可在 state/keep/ 下以记录 ID 建立保留标记。清理预览列出可删除的版本和解除全部引用的制品，执行时复算计划。数据、备份、审计及含历史密钥的私有配置版本独立保留。前端 dist 和代理模板随对应 artifacts/<应用包摘要>/frontend 保留，切换证书、上游及代理由目标机运维负责。
