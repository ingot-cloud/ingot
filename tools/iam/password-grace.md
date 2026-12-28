# IAM 密码状态扩展、切换与回退

本手册适用于 P2。工具只处理本地文件并生成待复核 SQL。数据库连接由受控执行器提供。快照中有内部账号 ID 和操作摘要，放在受限目录，按迁移工单清理。不要导出口令、哈希、SID、Cookie 或令牌。

## 1. 确认部署范围

- 新装库使用 [IAM 初装源](../../databases/iam/manifest.json)，初始账号在写入时固定 UTC 改密时刻。默认 `TARGET`，不得加载旧过期表。独立旧消费者可额外加载 [兼容 DDL](../../ingot-framework/ingot-security/ingot-security-credential-data/src/main/resources/sql/ingot-security-credential-data/legacy-expiration.sql)。
- 存量先核对 [045](../../databases/iam/migrations/README.md) 基线、备份和恢复点。冻结策略、登记在用的初始有效小时数、普通有效天数、提醒天数、原额度与对应版本。停用自动回退至旧包。先在指定 IAM 库单独执行 [046](../../databases/iam/migrations/046_account_grace.sql)，核对历史列容量 300、账号新增可空 JSON 列。增量可重跑。运行账号不执行 DDL。
- 通过 `python3 tools/iam/password_grace.py packages --jars "$AUTH_JAR" "$IAM_JAR"` 离线检查部署和回退的 Spring Boot 可执行包。此检查识别处理器和保留保护，包来源、签名、指纹、在用镜像和离线作业须单独核验。Auth 旧消费者可能把新任务当成会话 ID，必须全部退出才能启用新任务。
- 两端使用同一 `ingot.security.password-storage`。三组 Nacos 模板默认 `TARGET`，**存量首次部署务必显式设置 INGOT_PASSWORD_STORAGE=SHADOW**。先部署 IAM 接收端，再部署 Auth，按实例重启生效。核对单独的双向 mutation-peer 密钥，Auth 身份为 `auth-mutation`，对外网关禁止开放 inner 路径。执行交付预检并核对所有节点的生效值。

| 模式 | 登录依据和扣减 | 口令更新 |
|---|---|---|
| SHADOW | 原准入和登录成功回调。旧计数为源，能确认基线时同事务同步账号。在线未能确认的存量靠离线证据对账 | 账号和旧行同事务更新 |
| MIRROR | 账号为源，Auth 预占与确认。旧行镜像已用和未决，原回调只记登录与失败清零 | 清空账号宽限状态并镜像旧行 |
| TARGET | 只使用账号，关闭普通期限时无宽限查询与 RPC | 只写账号与启用的密码历史 |

## 2. 小批对账

先运行 `python3 tools/iam/password_grace.py orphans` 输出的只读查询。孤儿计数须核实并处理。再按主键从 0 开始，每页默认 100 行，最多 500 行。以下示例用固定 UTC 评估时刻和合成参数，按工单替换。查询输出使用 MySQL 的 batch、raw、skip-column-names，每行一个 JSON 对象。

```bash
umask 077
python3 tools/iam/password_grace.py scan --after 0 --size 100 > scan.sql
```

将扫描结果保存为 page.jsonl。独立核实口令变更记录和历史策略后建立 proof.json。示例第一行证明该版本的旧时刻对应当前口令且原额度为 3，第二行证明无旧记录且从未启用。证据需由审核者确认，不能仅复制快照中的时刻。

```json
{
  "101": {"version": 8, "sameChange": "2026-11-16T00:00:00", "limit": 3},
  "102": {"version": 6, "neverEnabled": true}
}
```

```bash
python3 tools/iam/password_grace.py backfill --policy 72 90 7 3 --at 2026-12-25T00:00:00 --evidence proof.json < page.jsonl > batch.sql
```

- 无证据、时间跨秒、强改标志冲突、剩余额度越界、未知格式或未决操作会隔离并返回非零，整批不出写入 SQL。先核实或通过原重置入口修复。禁止使用当前时间补旧时刻。两侧可证同秒保留账号微秒，仅有旧值且可证才补全。
- 执行复核后的 batch.sql。每条写入检查账号版本、改密时刻、标志、原 JSON、旧时间与旧剩余次数。`applied=0` 须重读，不能把跳过当成功。冲突、锁超时或断线时回滚并从上一已完成游标重读。每页复扫后再用同一参数执行 compare。确认无未解释差异后记录 last_id，作为下页 after。空页结束后，在排空窗口内再做全量复核。
- compare 汇总初始过期、普通过期、拒绝数和可登录平台管理员候选。初始和普通截止以两边各自的有效改密事实以及同一冻结策略计算，提醒不用于放行。原额度与现额度不同单列 policy_change，历史从未开启单列 newly_enabled。先按原策略核对，再按拟变更策略重算影响。对每个账号域汇总，按实际角色、锁状态和受限入口复验管理员登录及重置能力。统计不能替代真实登录。

```bash
python3 tools/iam/password_grace.py compare --policy 72 90 7 3 --at 2026-12-25T00:00:00 --evidence proof.json < page.jsonl
python3 tools/iam/password_grace.py compare --policy 72 30 7 3 --at 2026-12-25T00:00:00 --evidence proof.json < page.jsonl
```

## 3. 切读和观察

暂停新密码登录，排空预授权、LOGIN 候选、旧成功回调和旧工作者。两端一致切至 MIRROR，先确认接收端再恢复流量。关闭普通过期时核对零额外宽限 RPC，启用时确认两个并发登录只能使用最后一次。Auth 的 SECURITY 通道先登记 v1 任务，预占截止最长 30 秒，受候选和初始密码截止约束。正式激活同事务写 ACTIVATED。超时由 Auth 在账本行锁内先写 ABORTED，过原截止和 30 秒签名窗口再释放。任务失败按原摘要重试，不重新签发，不根据 IAM 单方超时退还。

以下查询仅在 Auth 主库检查任务积压。长期未结需核对原节点、时钟、权限、服务签名、策略版本和账本可用性。禁止直接修改操作、会话或清空账号 JSON。

```sql
SELECT status, COUNT(*) AS tasks, MIN(available_at) AS oldest
FROM auth_security_outbox
WHERE id LIKE 'grace:%' AND status <> 'DONE'
GROUP BY status;
```

连续观察至少 7 天且覆盖一次策略变化，核对旧读归零、兼容镜像、未决任务和管理员可用性。回退演练通过后，另一次受控窗口切至 TARGET 停旧写。独立后续版本才可考虑移除旧表与索引。IAM 软删保留密码历史和锁状态，授权最终销户时按全局账号清理历史及对应域锁状态，禁止级联删除未决变更、撤销代次与审计。

## 4. 回退

切读前保留扩展并使用 SHADOW。切读后先暂停新宽限登录和账号变更，排空任务并验证无 RESERVED。若旧表已移除，先在隔离环境恢复兼容结构。逐页重新扫描，按**当前**生效策略生成镜像。禁止在 SHADOW 旧表仍为源时反向覆盖。

```bash
python3 tools/iam/password_grace.py rebuild --policy 72 30 7 3 --at 2026-12-25T00:00:00 < page.jsonl > rebuild.sql
```

执行后复扫，检查每条镜像的时间、标志和剩余次数，并复验管理员。重建保留账号及所有已用摘要。旧模型无法表示的策略缩容、未决状态或任何未解释差异均应停在兼容版本，不能恢复宽限流量或改写已用数。不得回缩历史列、恢复旧口令、删除迁移记录或用旧备份覆盖在线身份。
