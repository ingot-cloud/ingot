# 实施与验证任务

当前为 implementing。2026-12-11 用户确认开始实施。编号对应[验收标准](./REQUIREMENTS.md)。

## 实施任务

| 任务 | 依赖 | 完成条件 | 验收 |
|---|---|---|---|
| [x] T01 核对交叉规格 | 无 | 密钥生命周期文档中的 HYBRID 条款继续指向本变更，没有恢复 `h1` 或固定传输密钥。若对方评审又改回旧句子，先停下来重新对齐 | A02 |
| [x] T02 协议向量 | 无 | 按[协议第 12 节](./PROTOCOL.md)生成 RSA 与国密的正反向量，并注明生成工具版本。向量进测试资源，不进规格正文。2026-12-11：`h2/vectors.json` 含两套套件的空明文和 JSON 明文，生成器写明 JDK 21.0.9 / BouncyCastle 1.80。反例在 `H2NegativeVectorTest`、`KeySetManifestTest` 和前端 `vectors.test.ts` | A06 |
| [x] T03 套件与清单 | T02 | 服务端按 `kid` 选择套件，完成解包、HKDF、AEAD 和 JWS 校验。BouncyCastle 为直接依赖。坏快照不覆盖上一份；首次失败拒绝启动 | A06、A07、A08 |
| [x] T04 过滤器与防重放 | T03 | 标记接口按协议顺序处理，两个方向都加密。nonce TTL 不短于两倍时钟偏差，且不改变 `@Idempotent`。存储不可用时拒绝 | A01、A03、A05 |
| [x] T05 删除旧模式并改标记接口 | T04 | 删除固定密钥、字段级、URL 参数和“只加密 data”。需求表里的接口只保留 `@InCryptoHybridContext`。`MemberUserPasswordDTO` 的字段注解删除 | A01、A02 |
| [x] T06 配置、预检与泄露材料 | T03 | 三个环境的加密配置改为新 `kid`、清单和网关前缀。准备工具与预检按套件校验。已跟踪的 Nacos 导出不再含可导入私钥或固定传输密钥。三个环境共用变量名 `CRYPTO_HYBRID_PRIVATE_KEY_H2`，材料各自不同 | A08、A10 |
| [x] T07 调用方 | T04、前端加密包 | Python 测试客户端、会话账本压测打包和同源登录浏览器脚本改为 `h2`。模块 README 与协议一致。浏览器脚本已改完。2026-12-11 前端生产构建对夹具 BFF 通过；真实管理台仍未执行 | A01 |
| [x] T08 国密接线 | T02、T03 | SM2 包裹和 SM4-GCM 使用协议规定的长度与 AAD。提供方只在国密运算上显式指定 | A06 |
| [x] T09 配置治理登记 | T06 | `in-security-crypto.yml` 新增和删除的键已写入配置治理的 CONFIGURATION-MAP、ENVIRONMENTS 和 INVALID-CONFIGS。不改那份变更的验收状态 | A08 |

## 验证任务

| 任务 | 证据 | 验收 |
|---|---|---|
| [x] V01 向量互操作 | 服务端 `H2ProtocolVectorTest` 和前端 `vectors.test.ts` 加载同一份 `h2/vectors.json`。2026-12-11 两边都通过。通过和拒绝的条目见下方清单 | A02、A06 |
| [x] V02 标记接口回归 | 过滤器和当前口令接口覆盖双向加密、重放、认证前失败和认证后异常。`MarkedEndpointEncryptionTest` 覆盖账号创建、重置口令、清除应用、成员创建和转移所有者；`BffLoginEncryptionTest` 覆盖平台和租户登录；`AppUserEncryptionTest` 覆盖 Member 用户 GET。每组都断言搬移密文、改查询串、重放，以及认证前损坏不消耗 nonce。前端写请求不自动重试已有拦截器测试。2026-12-11 三组测试通过 | A01、A03、A04、A05 |
| [ ] V03 链路 | 同源 nginx 到网关、服务和浏览器。记录入口路径、原始查询串，以及内网链路是否已有独立保护。2026-12-11 未执行 | A09 |
| [ ] V04 换钥演练 | 隔离环境完成换 `kid`、切换套件、回滚清单和根密钥双签。记录在途请求、`accept` 窗口和写请求没有自动重放。2026-12-11 未执行 | A07、A11 |

阶段进入条件和回退见[交付计划](./phases/DELIVERY.md)。T02 完成前不开始 T04。T08 可以和 T05 并行，但不能先于向量。

## 2026-12-11 进度

实施任务 T01–T09 已完成。验证里 V01、V02 已完成。V03、V04 和文末完成检查都未做。状态保持 implementing。

V01 同一份向量里通过的正例：`RSA_AES256GCM` 的 JSON 明文和空明文，`SM2_SM4GCM` 的 JSON 明文和空明文。请求密钥和响应密钥不同。两边都能独立解开请求和响应。

拒绝的反例：改路径、查询串、方法、时间戳、nonce、包裹结果、密文、状态码、`kid` 或轮换提示；`h1`、`Al`、`En`；错误的 CEK 长度；112 或 114 字节的 SM2 包裹；非规范 base64url；`alg=none`；非内置根；双签 payload 不一致；过期清单；错误世代。

## 完成检查

- [ ] A01–A11 有对应证据，实施和设计不一致的地方先改规格再改代码。
- [ ] 前端变更 `20261211-packages-transport-crypto-h2` 已验收，两端向量一致。
- [ ] current 的 `security/transport-crypto` 在验收后改写，不在实施中途改写。
- [ ] 本变更 README 写上完成日期、提交和与原设计的差异。
