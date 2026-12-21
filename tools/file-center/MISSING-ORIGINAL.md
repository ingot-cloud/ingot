# 未决原件的单笔离线处置

[工具](./resolve_missing_original.py)仅处理写入者已失联、上传已取消或过期、原件永久缺失的历史记录。本轮仅在本机隔离环境验证。禁止作为定时任务、线上接口、批量解锁或按超时自动释放。

## 先判断是否需要处置

- 新上传在发起原件 PUT 前检查原桶。File 运行身份需要对原桶执行 HeadBucket 的权限。缺桶或检查异常返回 503，未创建 `file_put`。由同一身份查单，取消或正常过期即可回收，客户端不要自动重发。
- PUT 已领取后断连、缺失或摘要不符，在线核对继续保护预留。若完整原件迟到，按长度和 SHA-256 核对，无需离线解锁。原件不匹配、存在历史版本、删除标记、未完成分片或写入结果仍无法确定时停止处置。
- 先封闭全部入口，排空请求、重试、队列和后台任务，停掉所有可能执行写入的进程并防止重启。确认当前 File 主库、原始存储实例、区域、原桶和版本策略与该上传一致。保留可恢复的数据库快照。由存储方确认没有在途、延迟或可再次到达的写入，并将停写和核验证据记录在受控工单。整个复核和提交期间保持隔离。**单次查不到对象、流量为零、租约到期或工具返回摘要，都无法独立证明写入已排空。**

## 在维护环境逐单复核

使用独立 Python 环境和受控凭据。本轮使用 Python 3.14、PyMySQL 1.2.4、boto3 1.45.5。依赖只属于维护端。按实际生效的 File 配置显式提供环境变量，禁止把口令、会话、对象键或工单正文写入命令、仓库或报告。

| 变量 | 要求 |
| --- | --- |
| `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USERNAME`、`MYSQL_PASSWORD` | 本次停写的 File 主库。非本机连接还需 `MYSQL_SSL_CA` 并校验证书和主机名。核验需要查询权限，提交还需要删除 file_put、更新 file_object 和 file_catalog、插入 file_audit 的权限。 |
| `MINIO_URL`、`FC1_REGION`、`FC1_BUCKET`、`MINIO_ACCESS_KEY`、`MINIO_SECRET_KEY` | 绑定原始私有桶。非本机必须使用 HTTPS。只需核验桶、列举分片及版本和读取原件的权限。禁止改指备用空桶或新建同名桶来取得缺失结果。 |

先以只读方式检查一张单。下列命令从后端仓库根目录执行，变量由当班人员从已核对的工单和本次只读结果取得。

```sh
python3 -B tools/file-center/resolve_missing_original.py --upload-id "$UPLOAD_ID"
```

对照输出的上传号、文件号、终态和工单。快照摘要绑定主库实例、库名、端点、区域、桶、写入代次、检查进度及目录版本。只有在前置事实均有证据时，才使用本窗口的摘要逐单提交。两个确认参数由操作者对外部事实负责，工具无法代替存储方证明普通 PUT 已全部排空。

```sh
python3 -B tools/file-center/resolve_missing_original.py --upload-id "$UPLOAD_ID" \
  --apply --expected "$EXPECTED" --operator "$OPERATOR_ID" --evidence "$EVIDENCE_ID" \
  --drained --no-inflight
```

工具复查桶、分片、版本和原件。只接受原路径明确返回 404 且错误码为 `NoSuchKey`。有活动传输、未决操作、未应用或冲突的引用事件、目标文件的历史绑定、派生任务、清理记录或代次变化时拒绝。加锁复查后同一事务移除对应的 `file_put`，将对象从 STAGED 转为 ORPHAN，更新孤立时间和目录版本，写入 `RESOLVE_MISSING_ORIGINAL` 审计。不改变上传终态，不删除物理对象，不绕过后续保留期和清理审核。

## 提交后

用返回的 requestId 核对唯一 COMMITTED 审计、原单终态、空预留与 ORPHAN 状态，再恢复准入。遇到连接中断或提交结果不明时维持停写，按文件号和工单核实主库及审计，禁止直接重试。审计失败整笔回滚。发现错误目标或异常迟到原件时停止恢复，保全原件和证据，从维护前备份核对处理，不得手工拼回预留。

## 隔离测试

`python3 -B tools/file-center/test_resolve_missing_original.py -v` 默认运行参数测试。启用真实集成组时设置 `FC1_GOVERNANCE_MYSQL` 为本机临时 MySQL 端口、`FC1_TEST_PASSWORD` 为其测试口令、`FC1_TEST_MINIO` 为本机临时测试 MinIO 的 HTTP 地址。使用与 FileGovernanceTest 相同的专用测试身份。每例新建随机库和桶，结束后删除自己的夹具。
