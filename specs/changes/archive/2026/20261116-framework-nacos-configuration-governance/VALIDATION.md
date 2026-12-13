# 验证与实施记录

> 本文保留初版环境和验证结论。后续已支持显式单机或 GR，单机 DEV 无需安装 GR。当前结果见[拓扑验证](./STORAGE-MODE-VALIDATION.md)、[统一入口验证](./SERVICE-ENV-VALIDATION.md)和[人工验收清单](./MANUAL-ACCEPTANCE.md)。

## 2026-11-16 环境及绑定基线（T01/T02）

- 已先记录 approved，再进入 implementing；未提交。原始仓库配置摘要与 imports 见 BASELINE.json。
- 本机 Nacos 3.1.1（127.0.0.1:8848）v3 健康接口正常，使用既有配置接入账号登录成功。namespace ingot/DEV_GROUP 除 13 个当前 Data ID 外还有旧 in-service-pms.yml；本任务不删除该额外历史条目。Auth 配置仍是账本升级前版本，尚未发布新配置。
- application-dev.yml 默认账号可连接本机 MySQL 8.0.44；只读检查确认复制成员为空、Auth auth_security_* 表和 IAM iam_security_mutation 表均不存在；旧本机数据库不能直接启动当前强账本 Auth。未执行 DDL/初始化或任何业务写入。完整真实登录验收暂缺已初始化、符合门禁的 GR 账本与匹配秘密。
- 所有现有 boot jar 中有 httpclient5 通用库，但没有 feign-hc5 适配器；默认 Feign 传输仍为 JDK。保留此传输，不因清理启用 OkHttp/HC5。
- MyBatis-Plus starter 是实际配置入口；原 mybatis.configuration 没有对应 starter。字节码核对实际默认：cacheEnabled=true、executor=SIMPLE，Plus 设置 mapUnderscoreToCamelCase=true；保留现有有效默认，不搬迁未生效的 REUSE/延迟加载/30s 超时。
- Spring Boot 元数据无 spring.web.forwarding / spring.webflux.forwarding，自有代码无对应绑定；保留 server.forward-headers-strategy。
- Auth 当前仅以 LedgerSigningKeys 消费 keyLifetime/keyGracePeriod；maxActiveKeys/cacheRefreshInterval 属于未装配的旧 Redis JWK 实现，本次移除运行配置而保留共享框架历史能力。
- CredentialCacheProperties 的 TEST/PROD 缺省值与 DEV 显式值一致，可在三组明确同份配置。Mapper 路径保留 DEV 已有三种匹配模式，验证实际打包资源。
- Alibaba 有旧 feign.sentinel.enabled，自有更高优先级 builder 使用 spring.cloud.openfeign.sentinel.enabled。移除旧 enabled 以防关闭自有 builder 时被另一实现补装；用真实条件装配测试双向开关。
- 静态应用调用没有传统 AES/AES_GCM 注解；保留框架算法支持，仅将秘密设为条件引用。Security 无 Crypto 运行依赖，IAM/Member 实际使用 MinIO。

## 后续结果

实施与自动化、真实 Nacos 加载/启动结果逐项补充。静态或模拟测试不等同真实登录，尚未执行的验证不标为通过。

## 本地环境文件保留（T09）

六个已跟踪实际环境文件仅从 Git 索引退出；磁盘文件均存在，操作前后 SHA-256 一致，未改动或复制秘密。common 和六服务的 .env.example 已建立，实际 *.env 加入忽略规则。新增 security.env 由部署者按示例创建，本轮未生成真实秘密。未提交。

## 已完成实施（T03–T10）

- 三组各13份配置、18个profile导入已按地图整理；公共连接/日志/Swagger/Recording归位，五服务身份与Auth登记对应。Crypto私钥、OSS和连接秘密外置，无默认可用秘密；Security不再空导入Crypto，MinIO provider保持。
- OpenFeign有效前缀/5s-10s/默认NONE、敏感消费者固定NONE、Sentinel开关及Crypto条件已修复；保留JDK transport和不重放语义。删除旧token路由、Jasypt、RustFS、无消费MyBatis/Redis-JWK项；公开协议与密码/会话规则未调整。
- 日志滚动大小改为读取实际配置的max-file-size。六服务部署/端口/探针/环境示例补齐，BFF/Security默认堆与1g容器不再直接冲突；启动包装脚本统一委托Compose并保留旧制品。资源值不作为性能验收结论。
- 新增nacos/README.md为完整入口，补齐功能/消费矩阵、三环境步骤、完整变量目录及只读preflight。旧部署说明改为链接总入口；模块Crypto/Recording示例同步正确前缀/归属，current保留待验收后更新。

## 自动化与构建

- Java 49项，Python环境预检5项，共54项通过，零失败/零跳过；逐套件及六制品SHA-256见 [VERIFICATION.json](./VERIFICATION.json)。
- Java覆盖真实Feign代理的Options/日志、Sentinel双向开关、Crypto端点条件/加密回归、H2内存数据源的真实MyBatis-Plus工厂、Auth签名校验，以及实际本地HTTP的成功/401/403/503与单次调用无自动重试。
- Python覆盖全六服务示例的完整必填图/公私钥/两端秘密、Gateway无DB/Crypto依赖、无效秘密仅输出名字、HMAC两端不一致和重复YAML拒绝。测试密钥仅为临时夹具，不是用户实际秘密。
- 六个服务最终bootJar构建通过。两套Compose使用无秘密示例解析为六服务；Shell包装/部署脚本语法通过；未执行docker stack deploy或生产镜像部署。
- 39 YAML无重复键、每组13集合、18导入、服务ID/秘密引用、敏感context静态检查通过。对照Git原版，BFF注册、网关安全地板、密码/replay/account.signal规则一致；只移除未消费FIXED默认秘密。
- 初次Sentinel测试夹具缺少FeignClientFactory，补齐测试上下文后已重跑通过；没有因此改动生产Sentinel实现。

## 真实本机Nacos与JVM冒烟

- 在namespace=ingot的两个自有临时Group发布13份配置并逐份读回MD5核对；现有DEV_GROUP未覆盖（也未删除旧PMS条目）。临时组只改隔离目录、不可用Auth目标、诊断级别及临时公钥等夹具参数。
- 最终组运行BFF(15400/16400)、Gateway(17980/18798)，两真实JVM均启动并从Nacos加载common及service源，health=UP。
- BFF /crypto/public-keys=200，Gateway路由到BFF同接口=200，均返回2个公开kid。
- 经Gateway访问同源 /bff/auth/me，无身份返回401；直接BFF请求观察到403拒绝。该直接请求不是完整登录验收，也不据此修改现有Origin/内部访问策略。
- IAM未启动时，Gateway的IAM路由返回503，仅归类为后端不可用，不把它当作权威Auth已验证。权威HTTP自身的401/403/503区别由本地HTTP契约测试单独覆盖。
- 两轮进程均已停止，四个验证端口释放；两临时Group活动配置数量均复核为0。没有修改用户业务数据库、已有DEV配置或实际秘密。

## 未完成验证与退出条件

- V04部分通过：真实Nacos加载、两服务启动/路由/健康/匿名拒绝通过；六服务完整启动、真实平台/租户登录/注销、上传/下载和完整事件链未验证。
- 本机MySQL8.0.44无GR成员，Auth的auth_security_*与IAM的iam_security_mutation表均不存在。需要先按独立数据库部署/初始化范围准备符合门禁的GR和账本，并提供匹配的实际服务/账本秘密。用户当前说明的默认数据库账号已验证可连接，缺项不是Nacos地址。
- V05的TEST/PROD模板核对通过，实际目标部署、TLS/CA、资源/容量、真实秘密与运行验证未执行。V06自动化回归部分已通过，成套运行回退/最终验收仍待这些前置条件。
- 不以ledger-isolated-test/JWT-only/Redis回退绕过；不自动DDL/initialize/promote。状态保持validating，current/归档和其他发布门禁未改变，未提交。

最终审查：新增/变更行与本地链接、39 YAML重复键、私钥字面量、原实际.env字节、current未变和Git HEAD未变检查通过；原文件既有空白/Markdown硬换行保留，未进行无关全文件格式重写。git diff --check（含索引）通过。
