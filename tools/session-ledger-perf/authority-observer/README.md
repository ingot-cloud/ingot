# 会话账本 JFR 观察器

本工具在隔离压测进程中采集 P02 的调用方耗时和 HTTP 到达量。B 的权威调用观察点覆盖 Gateway、资源服务和 BFF。Gateway 从实际订阅开始计时，资源服务与 BFF 在同步适配器结束时记录。返回、空结果、异常和取消均纳入耗时样本。

## 构建与接入

使用 JDK 21 和仓库 Gradle 缓存中的 Byte Buddy 1.17.8。构建目录应是新目录。包内的 Agent JAR、Byte Buddy JAR 和 `authority.jfc` 相邻放置，并登记各自摘要。

```sh
bash tools/session-ledger-perf/authority-observer/build.sh "$BYTE_BUDDY_JAR" "$OBSERVER_DIR"
```

对候选的各调用方分别追加 JVM 参数。服务别名取 `gateway`、`bff`、`auth`、`iam`、`member` 或 `security`，录制目标是本轮的可写私有目录。

```text
-javaagent:/perf/authority-observer.jar=gateway
-XX:StartFlightRecording=name=ledger-perf,settings=/perf/authority.jfc,filename=/perf-out/gateway.jfr,dumponexit=true
```

隔离环境若用容器，将观察器目录只读挂载，并保留现有 JVM 参数。每个调用方使用不同录制文件。先做低流量预检，对照启动记录中的插桩类和预期的实际调用。核对调用方、压测端和采集端时钟。具备 `jcmd` 时可用同一进程用户转储指定录制，或在该次测试正常停机时取回完整录制。

## 导出已测档位

从 [压测报告](../README.md#证据核对)读取测量档起点 `startsAtMs` 和时长 `windowSeconds`。导出区间是起点毫秒（含）至结束毫秒（不含）。保留每个服务在该区间的一个完整录制。汇总输入重复录制文件会被拒绝。

```sh
java -cp "$OBSERVER_DIR/authority-observer.jar" com.ingot.perf.ExportAuthority \
  access "$FROM_MS" "$UNTIL_MS" "$GATEWAY_JFR" "$IAM_JFR" > "$AUTHORITY_JSON"
java -cp "$OBSERVER_DIR/authority-observer.jar" com.ingot.perf.ExportAuthority \
  bff "$FROM_MS" "$UNTIL_MS" "$GATEWAY_JFR" "$BFF_JFR" > "$BFF_TIMINGS_JSON"
```

第一条命令的数组填写到目标侧证据的 `authority` 字段。实际执行时加入其他参与认证的资源调用方的录制。第二条命令用于 BFF 命令耗时证据。验收前检查预期调用方和测试时间窗口都有观测，并保留原始录制、导出命令和哈希。

## 逐秒入口到达量

两版 Gateway 启动参数使用 `-javaagent:/perf/authority-observer.jar=gateway+arrivals`，Auth 使用 `auth+arrivals`。会话权威调用与到达量可以使用同一服务的 `authority.jfc` 录制。探针在 Gateway WebFlux 适配器和 Auth Tomcat 引擎接住 HTTP 请求时写入事件，随后应用拒绝或客户端超时的请求仍按原到达秒计数。事件仅含固定类别和 JFR 时间。

- 平台和租户 HTTPS 代理在转发 `/api/` 的位置覆盖 `X-Ingot-Perf-Arrival: gateway`。在同一转发块保留现有主机、协议和前缀映射。静态资源和健康检查无需标记。
- 给压测机配置专用 RT HTTPS 入口，限制为压测机的 `POST /oauth2/token`，转发时覆盖 `X-Ingot-Perf-Arrival: refresh`。发压脚本的 `origins.auth` 指向该入口，其表单使用 `grant_type=refresh_token`。BFF 等常规 Auth 路径继续直接接入，保持无标记。该标记只用于测量，Auth 探针同时校验方法和端点，读取范围到分类标记为止。
- 预检时对照两个 Gateway 代理、专用 RT 入口和非计量路由的请求，核对预计秒桶。启用录制后预留至少两个心跳周期再开始测量，测量窗口结束并收到覆盖窗末的心跳后再转储或停机。

```sh
java -cp "$OBSERVER_DIR/authority-observer.jar" com.ingot.perf.ExportArrivals \
  "$FROM_MS" "$WINDOW_SECONDS" "$GATEWAY_JFR" "$AUTH_JFR" > "$ARRIVALS_JSON"
```

将数组填入目标侧观察文件的 `arrivals`。A/B 共有操作阶梯按 P02 无 RT 时，最后一个参数可以填 `--no-refresh`。导出验证两端的录制覆盖、心跳间隔和数据丢失，要求使用测量档的原始起点与完整秒数。保留录制、代理配置摘要和导出结果。

## 本机探针验证

验证程序以指定 B Boot JAR 的 Spring Boot 加载器启动调用类，通过临时回环 HTTP 夹具验证启用与未启用观察器的调用行为。它核对成功、拒绝、超时、取消、未订阅和重复订阅的实际事件，以及 BFF 与 AT 分流。

```sh
python3 -B tools/session-ledger-perf/authority-observer/verify.py \
  "$OBSERVER_DIR" "$GATEWAY_BOOT_JAR" "$IAM_BOOT_JAR" "$BFF_BOOT_JAR" "$OBSERVER_EVIDENCE_DIR"
python3 -B tools/session-ledger-perf/authority-observer/verify-arrivals.py \
  "$OBSERVER_DIR" "$GATEWAY_BOOT_JAR" "$AUTH_BOOT_JAR" "$ARRIVAL_EVIDENCE_DIR"
```

到达量验证可对 A、B 分别执行，覆盖正常响应、拒绝、超时、未标记请求、不同方法与路径，以及录制覆盖不足或复用同一文件的拒绝。目标环境的性能验收使用该环境的实际 Gateway、资源服务、Auth 和客户端档位证据。
