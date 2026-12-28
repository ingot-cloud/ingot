# h2 传输加密与防重放

## 接口范围

MVC 控制器或方法用 `@InCryptoHybridContext` 标记。请求及响应整体认证加密，控制器仍读写原业务对象。未标记接口收到加密协议头时拒绝执行业务。启动检查拒绝标记上传、下载、multipart 和流式接口。

以下路径均为网关入口路径。浏览器同源代理的 `/api` 前缀不参与认证。

| 服务 | 方法 | 路径 |
|---|---|---|
| BFF | POST | `/bff/auth/platform/login`、`/bff/auth/tenant/login` |
| IAM | PUT | `/iam/v1/me/password` |
| IAM | POST | `/iam/v1/platform/accounts`、`/iam/v1/platform/accounts/{id}/reset-password` |
| IAM | POST | `/iam/v1/platform/applications/{id}/purge` |
| IAM | POST | `/iam/v1/tenant/members`、`/iam/v1/tenant/settings/owner-transfer` |
| Member | GET | `/member/v1/app/user` |

Member 的 App 会员登录只绑定明确选择且已加入的租户，未指定时不填默认租户。会员权限与同号 IAM 管理账号的授权快照隔离。加密不替代业务鉴权、租户校验或 HTTPS。

## 请求与响应

1. 调用方从验签后的清单选择唯一活动 `kid`，为本次请求生成随机 CEK、16 字节 nonce 和毫秒时间戳。`In-Crypto-Md` 固定为 `h2`，`Kv`、`Sk`、`No`、`Ts` 分别携带 kid、包裹后的 CEK、nonce 和时间戳，均使用 `In-Crypto-` 前缀。二进制头使用规范、无填充 Base64url。
2. 请求认证数据绑定版本、套件、kid、包裹结果、nonce、时间、方法、网关入口路径、原始查询串、固定媒体类型和 `In-Bff-Context-Version`。查询串可见，不能重排、重新编码或用于传递秘密。
3. 标记 GET 认证空明文且没有正文。唯一的 `In-Crypto-Tag` 携带 12 字节 IV 和 16 字节认证标签，编码后为 38 个字符。可省略 Content-Type。其他方法禁止此头，正文为 `IV || 密文 || 标签`，使用 `application/vnd.ingot.crypto`。明文为空或单个 UTF-8 JSON 值，密文上限为 1 MiB，配置只能调低。
4. 请求与响应从同一 CEK 分方向派生不同密钥。认证成功后的业务结果、错误和异常均用请求时的密钥加密。响应回带 `In-Crypto-Md` 和请求的 `In-Crypto-Kv`，活动密钥已变时通过 `In-Crypto-Nh` 提示。响应认证数据绑定请求上下文摘要、HTTP 状态码、请求 kid 和轮换提示。
5. 调用方先认证再读取业务结果和轮换提示。无可认证响应时结果未知，写请求不得自动重发。仅 GET 遇到 `crypto_kid_unknown` 可刷新清单并重新封装一次。网关 412 挑战通过后按新请求封装。

`h1`、`In-Crypto-Al`、`In-Crypto-En`、固定传输密钥、URL 参数加密、字段级加密和只加密 data 的旧模式已移除。精确字段顺序及长度见 [h2 线协议](../../../changes/archive/2026/20261211-security-transport-crypto-h2/PROTOCOL.md)。

## 服务端校验顺序

`H2TransportFilter` 先检查格式、大小与时间窗，再按 kid 解包 CEK、验证标签及明文格式，最后通过 `ReplayGuard` 占用 nonce。认证失败不消耗 nonce。重放或存储不可用均在执行业务前拒绝。nonce 保留时间为允许时钟偏差的两倍，业务 `@Idempotent` 的时限独立。

认证前及 nonce 占用失败返回不带 `In-Crypto-Md` 的明文错误。已认证请求在密钥轮换或清单到期后仍能用原请求密钥完成响应。

## 密钥与清单

| 套件 | 密钥包裹与公钥 | 密钥派生与内容加密 |
|---|---|---|
| `RSA_AES256GCM` | RSA 2048、OAEP SHA-256、MGF1 SHA-256，SPKI DER | 32 字节 CEK，HKDF-SHA256，AES-256-GCM |
| `SM2_SM4GCM` | SM2，65 字节未压缩点，113 字节 C1C3C2 | 16 字节 CEK，HKDF-SM3，SM4-GCM |

匿名 `GET /crypto/public-keys` 返回 `application/jose` 原文，`Cache-Control: no-store`。正常使用一条 ES256 紧凑 JWS。换根期用一个换行分隔两条，payload 必须逐字节相同。服务端、预检和双根客户端要求两个不同可信根分别验签。过渡单根客户端只信任已内置的根，拒绝同根重复签名。

`shared` 清单有效期最长 30 天。低世代、同世代不同内容、错误受众、过期或签名无效的清单均拒绝。换算法或换材料必须使用新 kid。旧密钥在 `accept` 窗口供在途请求使用，回退也要签发更高世代。已作废的 `k-2026-07` 和 `k-2026-08` 不得恢复。

### 重放记录与容量

h2 的重放键一次占用，重复请求不刷新期限。通用时间戳防重放覆盖最后一个仍可接受的毫秒，实际窗口取配置窗口和 `timestamp + clockSkew - now + 1 ms` 的较大值。不能确认首次占用时拒绝请求。重启、淘汰或故障切换丢失记录后，未经证实覆盖全部窗口不能恢复相关入口。逻辑库不隔离同一 Redis 进程的内存。

## 配置与运行

- BFF、IAM、Member 共用 `in-security-crypto.yml` 的 `ingot.security.crypto.hybrid`，配置 `active-kid`、`trusted-roots`、`key-set`、`key-pairs`、`replay-namespace` 和 `max-body-bytes`。三个服务的 `gateway-prefix` 分别为空、`/iam`、`/member`。
- `gateway-prefix` 分别写在对应的服务文件。Auth、Gateway、Security 不导入该清单，也不接收对应私钥。匿名清单端点随 Crypto 自动配置提供，无 `public-key-endpoint-enabled` 开关。见[配置归属](../config-governance/SPEC.md)。
- 按 kid 独立注入对应私钥。RSA 私钥为 PKCS8 DER，SM2 私钥为 32 字节标量，均使用标准 Base64。根私钥只留在签发端，不写入服务或 Nacos。
- 初次加载核对清单和密钥配对，失败时拒绝启动。配置刷新后原子替换完整快照，失败时保留上一份有效快照。剩余 7 天、1 天和到期时告警。过期后拒绝新的标记请求，清单端点返回不可缓存的 503。恢复需发布有效的更高世代清单。

本机 DEV 首次 Setup、换实例或轮换根及最低世代后，先运行 `ingotCheckDev`，再执行 `python3 -B services-env/dev_file.py trust`。两站重启后加载本机快照导出的公开根和清单世代。浏览器不从待验证的清单响应获取信任根。该导出与 HTTPS 站点证书及交付构建的信任材料分开。

## 受管站点的密钥策略

[密钥生命周期](../secrets-lifecycle/SPEC.md)管理 h2 活动 kid、最低世代及紧急拒绝。三服务预装后切换，14 天续签，最长 30 天，原活动清单过期后再保留 300 秒。正常换根双签至少 30 天。泄露处置立即更换根与传输版本并提高客户端最低世代。

### 示例与站点信任

三组首次安装样例各有独立的签发根，前端公开示例按第 2 代作为最低世代。样例只用于仓库联测。站点初始化会生成独立材料和自己的世代，交付构建须从可信渠道指定目标站点的根与最低世代。不能从待验证的清单端点导入信任。模板续签、备份和实际站点轮换见[密钥生命周期](../secrets-lifecycle/SPEC.md)。
