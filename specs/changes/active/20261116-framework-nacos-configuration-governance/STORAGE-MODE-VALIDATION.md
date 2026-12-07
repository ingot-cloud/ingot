# 显式单机/GR接线验证

日期：2026-11-16。用户授权实施Nacos与模式接线并验证；禁止数据库迁移/初始化、表结构与归档回收，不提交。本记录追加到原验证之后，不回写 [原证据](./VALIDATION.md)。机器可读结果见 [STORAGE-MODE-VERIFICATION.json](./STORAGE-MODE-VERIFICATION.json)。

## 实施结果

- 新增共享LedgerStorageMode枚举，JSON/数据库/YAML字面量一致；Auth/IAM显式导入必填存储配置。配置工厂先校验原始有效值，避免Spring Binder在严格转换失败后回退到宽松枚举别名。
- 主要键 `ingot.security.ledger.storage-mode` 位于三组现有in-database.yml。DEV显式standalone，TEST/PROD显式group-replication；三种profile均允许两种值。服务文件可为不同数据源作字段覆盖，普通应用没有新增必填模式环境变量。
- Auth/IAM守卫按模式执行检查。单机保留落盘、可写目标、UTC/时钟、既有账本事务/控制/实例/密钥；GR额外保留主角色、一致性屏障和退出策略。缺模式/未知值拒绝，GR不自动降级；普通装配不隐式initialize/promote。
- CLI在连接/维护动作前校验必填LEDGER_STORAGE_MODE并使用同一枚举。只测试模式解析，未运行任何CLI维护命令。
- Nacos总入口、Auth维护、部署环境说明及只读预检均更新；保留13个Data ID，没有新增模式配置文件或修改业务策略/保留常量。

## 已通过的最终验证

| 层次 | 结果 | 证据边界 |
|---|---|---|
| 枚举/属性/守卫/装配/CLI | 59项Java，0失败/错误/跳过 | 覆盖JSON/MyBatis、三profile×两模式、非法/空/缺失值、实际工厂传递模式、普通装配不初始化、落盘/时钟/GR故障拒绝 |
| 真实单机MySQL | 2项Java，0失败/错误/跳过 | MySQL8.0.44，Auth与IAM守卫单机通过，显式GR拒绝非GR实例；仅SELECT与会话设置，无账本业务事务 |
| 真实Nacos ConfigData | 6项Java，0失败/错误/跳过 | 本机Nacos3.1.1、namespace=ingot；各profile两模式的独立临时配置均实际加载并绑定。探针只有共享配置，无DataSource/JdbcSecurityLedger Bean |
| 环境预检 | 8项Python，0失败/跳过 | 三组模式、服务及直接环境覆盖、非法值拒绝、原六服务秘密/配对/重复键校验；只读，不证明真实环境秘密已齐备 |
| 制品 | 六服务bootJar通过 | Auth/IAM/BFF/Gateway/Member/Security跨模块编译打包；不等于六服务真实启动或就绪 |
| 静态 | 39 YAML无重复键、每组同13个ID、Auth/IAM模式可解析 | 三组database原有字段字节不变，仅追加模式段；SQL与current未变 |

最终用例合计67项Java+8项Python，75项通过；补充重跑枚举/CLI未重复累加。各suite及制品SHA256见JSON。Gradle日志及原JUnit报告保存在 `/private/tmp/ingot-storage-mode-verification/`，不包含秘密输入。

测试中发现并修复了宽松枚举别名回退。只读MySQL首轮使用容器root环境值时宿主JDBC认证被拒，改用既有application-dev默认连接凭据后通过；Nacos探针首轮独立日志配置错误，修正测试配置后六组合通过。失败轮次未计作通过，临时attempt日志保留；各轮均无DDL/初始化。

## 清理与边界

- 六个唯一CODEX_STORAGE_*临时组各发布一份in-database.yml，写后MD5读回一致；测试结束全部删除，逐组确认零活动配置。原DEV/TEST/PROD三个Group的配置列表/摘要未变，日志未包含Nacos密码。
- MySQL验证前后Auth/IAM表元数据SHA256相同，见JSON；仅执行守卫的SELECT与会话设置，没有建库/建表、迁移、initialize/promote、业务写入或密钥轮换。
- 已有集成测试夹具只同步构造参数类型，未运行会CREATE/DROP/初始化账本的测试。当前测试选择器排除这些夹具，不能把它们计为通过。
- 未发布现有真实Nacos Group，未修改/初始化控制记录，未变更表结构、30/365天、清理批次或实现归档回收。HEAD/暂存区保持本轮开始前状态，不创建commit。

## 未执行及后续条件

- V04：完整六服务启动、readiness与真实登录/注销需要已迁移、已初始化且密钥/实例匹配的账本；本轮按用户要求不准备这些数据库状态，保持未完成。
- V05：TEST/PROD配置/制品与profile兼容已有证据，真实目标环境、TLS/CA和完整业务仍未验收。
- V07：全profile矩阵、实际Nacos、真实单机和非GR拒绝通过；没有可用于本轮验证的已初始化真实GR账本，不运行新的GR建组/数据库夹具。GR正向及切主/分区未重验，保持部分完成，不以模拟或历史GR证据代替。
- V06/C01/C02继续待相应完整验证及用户验收，不更新current或归档；L01–L04由用户后续新对话另行评审，不阻塞已完成的配置与模式接线。

## 最终文档与变更范围检查

本轮45个文件变化，212个相对链接/围栏/尾部空白及git diff --check通过；T11/T12完成，V04–V07与L01–L04按证据保留未完成。对照本轮开始前指纹，SQL、current、保留实现、HEAD与暂存区均未改变。
