# IAM 独立测试数据工具

对应 IAM 主 change 的测试数据 D01/D02。首次部署使用正式单文件 `databases/ingot_iam.sql`，本工具通过现行 API 准备独立环境的联调数据。

联调点击步骤与功能说明见 [VERIFICATION-GUIDE](../../../specs/changes/archive/2026/20260912-iam-identity-access-management/VERIFICATION-GUIDE.md)。场景卡见 [TEST-DATA](../../../specs/changes/archive/2026/20260912-iam-identity-access-management/TEST-DATA.md)。

## 命令

```bash
python3 tools/iam/test-data/iam_test_data.py help
python3 tools/iam/test-data/iam_test_data.py prepare --config tools/iam/test-data/config.local.json --run-id demo
python3 tools/iam/test-data/iam_test_data.py build   --config tools/iam/test-data/config.local.json --run-id demo
python3 tools/iam/test-data/iam_test_data.py verify  --config tools/iam/test-data/config.local.json --run-id demo
python3 tools/iam/test-data/iam_test_data.py reset   --config tools/iam/test-data/config.local.json --run-id demo --confirm-reset
```

## 导入前

1. 在已登记的独立 MySQL 实例执行 [ingot_iam.sql](../../../databases/ingot_iam.sql)。脚本会重建固定名称的 `ingot_iam`。IAM 与联调配置须指向同一独立实例。
2. 启动 Auth、BFF、Gateway、IAM 和两个管理台。用默认平台账号完成首次改密，将改密后的口令通过 `IAM_TEST_PASSWORD_PLATFORM_GOVERNOR` 提供给工具。
3. 从 `config.example.json` 创建本地配置，填写独立服务地址、数据库、Redis 命名空间与两个管理台 origin。`registered` 与 `independent` 都须为 true。浏览器登录页位于各自 origin 的 `/login/`。
4. 安装 Python `cryptography`。工具使用独立环境的 Auth password grant，将本环境独立核对过的 `trusted-roots` 公钥列表（标准 Base64 的 P-256 SPKI）写入本地配置的 `h2TrustedRoots`。工具走 Gateway 获取并验签 h2 清单后调用 `/iam/v1`。浏览器另行验证同源登录。工具创建的所有者首次改密后，将新口令留在本地忽略的 secrets 文件。其他身份的一次性口令供后续验收。

### 国密测试客户端

RSA 路径只需要 Python cryptography。若活动套件为 `SM2_SM4GCM`，使用 Node 22 和已安装依赖的可信前端检出构建一次共享模块。以下命令在后端仓库根目录运行，`FRONTEND_CHECKOUT` 指向匹配的前端检出。测试结束后清理生成的模块。

```sh
(
  set -eu
  work=$(mktemp -d)
  trap 'rm -f "$work/crypto.mjs"; rmdir "$work"' EXIT
  export INGOT_H2_CRYPTO_MODULE="$work/crypto.mjs"
  node tools/session-ledger-perf/bundle-crypto.mjs "$FRONTEND_CHECKOUT" "$INGOT_H2_CRYPTO_MODULE"
  python3 tools/iam/test-data/test_iam_test_data.py
)
```

实际联调时在同一子 Shell 内运行所需工具命令。模块路径应为绝对路径。国密封装与解密只通过匿名管道传递内容，不把 CEK、口令或响应明文放入命令参数。根缺失、模块不可用、清单验签失败时停止，收到未经认证的响应时不自动重发写请求。

## 行为

- `prepare`：校验配置，写入 runId、UTC t0、指纹和对象映射。同一 runId 复用清单，不覆盖已有 `objects`。
- `build` 创建或复用账号、A/B 组织、部门、成员、组、共享角色及分配。平台成员用账号 ID，租户成员按夹具手机号关联账号。部门从正式部门树读取，租户分配引用当前 `roleId`，字段策略按成员资源读取。规模、并发和动态期限见 D03。
- 指纹覆盖环境配置和单文件初始化内容。旧清单或内容漂移时，可用新的 runId 或显式重置原清单。重置仅删除运行清单。
- `verify`：核对清单与当前配置、DDL 文件存在；列出 TD 场景编号。不是业务验收。
- `reset`：必须 `--confirm-reset`，只清除该环境该 runId 的清单，不对任意开发库执行 DROP。

登录名：`iam-test-<身份键>`。租户登录 Auth 表单字段为 `org`（组织 ID，见 inventory）。平台治理账号仍是 bootstrap 登录名，不是 `iam-test-platform-governor`。

## P02 浏览器身份池

在已登记的独立环境准备数据，沿用 IAM 工具的配置及平台治理账号。配置 `oauth.redirectUri` 为机密夹具客户端已登记的 HTTPS 回调，`oauth.scope` 默认为 `system`。夹具客户端使用预授权和带 PKCE 的授权码流程。通过 `credentialEnv` 提供治理账号已改密后的口令。

在固定 A 版 `28beaeb11` 上，历史密码预授权会同时核对客户端的 `password` grant。仅对 A 的独立 IAM 造数客户端按该版本契约登记，A、B 的浏览器登录继续通过各自 Gateway 入口。两版分别初始化自身的 IAM SQL，并让造数工具用对应版本的 `databases/ingot_iam.sql` 记录夹具指纹。

```sh
python3 -B tools/iam/test-data/iam_test_data.py performance-build --config "$IAM_TEST_CONFIG" --run-id "$PERF_FIXTURE_RUN"
```

命令用现行 IAM API 创建 20 个租户、20 个平台活跃账号、180 个租户活跃账号和双端备用账号。每个租户分配 9 个初始活跃账号。租户账号各有两个活跃成员关系，独立的组织所有者用于准备数据。同一运行标识复用已登记的对象。导出前完成首次改密，并通过 IAM 引导接口核对每个账号的预期上下文。

输出的私有 `.fixture.json` 可以直接供发压器校验浏览器身份。需要刷新负载时，在本轮使用的独立夹具文件中按 P02 填入正常签发的 RT。测试结束后回收专用环境、清单、口令及导出的夹具。 [会话账本压测工具](../../session-ledger-perf/README.md)

## 测试

```bash
python3 tools/iam/test-data/test_iam_test_data.py
python3 tools/iam/test-data/operation_matrix.py --check
```

更新公开或内部 IAM 契约后，用 `operation_matrix.py` 重新生成 TD 与页面对应表。真实 HTTP 与浏览器结果分别登记在主变更验收矩阵。

## 平台角色分配增量

在已按正式单文件初始化的独立环境运行。治理账号改密后的口令来自环境变量或本地忽略的 secrets 文件。

```bash
python3 tools/iam/test-data/iam_test_data.py refinement-build --config tools/iam/test-data/config.local.json --run-id platform-refinement-20260928
python3 tools/iam/test-data/iam_test_data.py refinement-verify --config tools/iam/test-data/config.local.json --run-id platform-refinement-20260928
```

`refinement-build` 先验证新上下文接口与直接创建/撤销资格，再通过正式接口创建 9 个平台身份：治理管理员、纯受限管理员、兼具两类资格的管理员、两个接收成员、名单外成员，以及业务权限与委派范围完全重合/部分重合/不重合的管理员。创建固定角色版本、允许组与越界组、有效委派和真实派生分配；已有清单对象复用。过期清单需要新 run-id，并按验收步骤重新设置有效期，不能将历史数据的过期当成逻辑失败。

`refinement-verify` 检查独立资格、入口及业务范围、候选边界、来源与授权时间、伪造来源/成员/组/对象/期限、多来源拼接、委派收窄拒绝及无部分保存、他人分配不可读/撤销、人员快捷角色门禁和真实诊断来源。HTTP 报告通过只代表列出的子集；浏览器、多时区、并发锁竞争、委派撤销/到期及组变化仍须执行 PR-A01–PR-A07。

基础构建器已在一次性新库经真实 IAM、Gateway、Auth 和 BFF 验证，包含首次构建、重复构建和清单核对。平台 `refinement-build` 会为执行断言的身份完成首次改密并把新口令保留在本地 secrets 文件。真实新库的重复构建及 `refinement-verify` 27 项 HTTP 断言通过。数据验收与页面证据见[收尾实施记录](../../../specs/changes/archive/2026/20260912-iam-identity-access-management/TASKS.md#本地验收边界)。
