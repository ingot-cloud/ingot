# 隔离机上的请求关联

仅用于没有真实用户和外部入口的 P3 合成 DEV 实验。三个 JVM 需共享同一 Linux 单调时钟。使用独占的 MySQL 8.4 实验库和客户端预编译。这个 Java agent 会在命令前附加随机注释，改变构包和统计开销，不可用于准入测量。不得进入交付 JAR 或站点公共配置。

## 采集

1. 以 JDK 21 和 Byte Buddy 1.17.8 一起编译 ChainProbe.java 和 TransitProbe.java。代理清单设 Premain-Class 为 probe.ChainProbe，Class-Path 为 buddy.jar。只挂在业务 Gateway、Auth、IAM 三个 JVM，启动参数形如 `-javaagent:/diag/chain.jar=gateway`。另两项的角色为 auth、iam。日志文件均为容器内的 /tmp/chain.tsv，输出仅限私有目录。
2. 在回环站点的实验副本中，将下列前两行放在 http 内，后四行放在两个站点转发到业务 Gateway 的 location 内。保留原站点全部代理与安全头。该头只用于诊断，无权限含义，入口无条件覆盖客户端值。使用合成参数校验，不从前端接收可选追踪编号。

```nginx
log_format fc '$request_id $status $request_time $upstream_response_time';
map $uri $business_call { default 0; /api/iam/v1/tenant/members 1; /api/iam/v1/me/bootstrap 1; }

access_log /tmp/trace-edge.tsv fc if=$business_call;
proxy_set_header X-Fc-Lab-Seq $request_id;
proxy_hide_header X-Fc-Lab-Seq;
add_header X-Fc-Lab-Seq $request_id always;
```

3. 使用 direct_pilot.pilot 驱动隔离的固定引用组。只在诊断发压进程设置 FC3_CHAIN=1，启用 layout、progress、http、gates、iam_file 和 auth_file。采集前记录四个日志的字节偏移。Nginx 日志增量保存为 edge，三个 JVM 的增量按角色命名。每个诊断组单独建私有目录，收取 /out/chain-序号.ids。窗口数据保持原 JSONL。当前工具拒绝联动组，文件请求另由正式矩阵逐个核对。
4. 用管理员在独占实验库短时开启 events_statements_history_long 消费者，记录开关原值。实验使用 30,000 个事件槽位和 64 字节文本上限。每 5 秒及结束后取样，按线程号、事件号去重，同一对的前五列必须完全相同。按空格分隔前五列输出至 db，后两列只在内存中使用。采样间隔需短于历史表覆盖时间。连接在读取前消失、缺配或标记重复时整组归因失败。只允许下列固定格式的投影，不能导出 SQL 原文。

```sql
SELECT SUBSTRING_INDEX(SUBSTR(e.SQL_TEXT,6),' ',1), t.PROCESSLIST_ID,
       e.TIMER_WAIT DIV 1000, e.LOCK_TIME DIV 1000, e.ERRORS, e.THREAD_ID, e.EVENT_ID
FROM performance_schema.events_statements_history_long e
JOIN performance_schema.threads t ON e.THREAD_ID=t.THREAD_ID
WHERE REGEXP_LIKE(e.SQL_TEXT,'^/[*] fc[0-9a-f]{32}:(me|bo|bf|ac):[0-9]{1,4} [*]/','c')
```

5. 在仓库根执行 `python3 -B tools/file-center/direct_chain.py windows.jsonl archive.gz --private "$PRIVATE_DIR"`。交付前将入口随机数替换为连续别名，将数据库连接映射为独立小整数，每次请求以 Gateway 开始为相对时钟原点。程序复算完整记录并检查转换前后逐行一致。移除 --private 和目录参数即可从归档独立复算。
6. 无论采集是否成功，都要还原实验库消费者状态、入口配置和 JVM 启动参数。关闭并回收实验库及专有数据卷。删除私有目录。重新确认无代理、无实验响应头后才可开始独立测量。

## 可选的 Gateway 与 JVM 关联

在上述三个实验 JVM 额外设置 `-Dfc3.transit=true`，仅适用于具有 `/proc/thread-self/schedstat` 的 Linux 和 JDK 21。确认内核提供线程等待统计。先用短窗核对所有事件数，GET 和 POST 都必须出现。采集下列两个独立数据集，不能拼接、替换正式性能结果。

1. **带代理**　以相同窗口和同一份 archive.gz 为基础，等到三个 JVM 的 JFR 心跳覆盖最后一个响应，至少再等 4 秒收取异步数据。各容器内 /tmp/transit.tsv 分别保存为私有目录下的 gateway-time、iam-time、auth-time。保留从启动起的事件，工具按入口合成序号选择本组请求。运行 `python3 -B tools/file-center/direct_transit.py windows.jsonl archive.gz timeline.gz --private "$PRIVATE_DIR"`。去掉 --private 及目录即可复算。两个归档由摘要绑定。任何缺点、重复、跨进程单调时钟冲突或心跳中断均须排查。
2. **无代理对照**　移除代理和实验入口标记。在三个业务 JVM 上记录 `-Xlog:gc=info,safepoint=info,jit+compilation=debug:file=/tmp/vm.log:timemillis,uptimemillis,tags:filecount=0`。从启动记录到结束后，分别保存私有的 gateway.log、iam.log、auth.log。运行 `python3 -B tools/file-center/direct_vm.py windows.jsonl events.json.gz --private "$PRIVATE_DIR"`，去掉 --private 及目录复算。只导出相对毫秒、编译级别和暂停时间。窗口首尾与日志时钟须一致。日志只有毫秒精度，边界附近的重叠数是估计值。编译日志行数不等于编译耗时。

Gateway 的 ingress 为收到入站 HTTP 请求对象，Send 为尝试标记请求头发送，Headers 为客户端接收响应对象，reply 为服务端标记回复头。它们均早于相应的完整消息传输结束。bffOut 和 iamOut 从最后一条 SQL 返回起算，包含后续服务处理。outsideHeaders 还包括入口、客户端、传输与读完响应的时间。不得将这些区间直接解释为网络往返。

线程别名只在同一个 JVM 内有效。gatewaySameThread 仅统计两端线程相同的片段，按实际分母报告。服务线程的 Runnable 表示两次内核采样之间的累计可运行等待，Queue 是 Tomcat 提交到执行的时间。采样有开销，可能受调度记账粒度影响。JFR 通过墙钟与单调时钟的夹取估算同一请求内的事件重叠，编译只取至少 1 ms 的事件，按编译线程累计。安全点可以包含 GC，IAM 时间也包含 Auth 调用。重叠、调度等待和各阶段不相加，不从原 P95 扣除。
