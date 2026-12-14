# 单键快照与派生缓存

## 共享快照

对照[网关策略装配](../../../../ingot-framework/ingot-gateway-rule-client/src/main/java/com/ingot/framework/gateway/rule/client/config/GatewayRuleClientAutoConfiguration.java)。从外到内为刷新通知 → L1 → L2 → Resilient → Loader，缺省的层跳过。降级值也受热缓存 TTL 限制，过期后重试远端。

- `l2SingleKey` 存一个聚合值，`evictAll` 直接删除该键。只有业务允许降级时才接入最近成功快照（LKG）或本地地板。先 `.settings(settings)` 再 `.resilientSingleKey(...)`，创建存储时就要取 LKG TTL。
- LKG 使用独立 Redis 键，默认无 TTL。仅远端成功时写入，`evict`、`evictMatching`、`evictAll` 均保留它。暴露 `CacheSourceHolder` 时每个消费者注册具名 Bean 并把同一实例传给 Builder，按类型判断缺失会让同进程的消费者共用错误的来源。
- 按源端契约区分合法空与不可用。合法空更新已启用的 LKG，不增加降级计数。只有不可用才抛 `RemoteUnavailableException`，包括契约明确判为不可用的空快照。无 LKG 且地板关闭时抛异常，地板开启时须返回非空最小基线。

验证远端成功、合法空、失效后仍能读 LKG、无兜底时失败，以及恢复后重新回源。

## 编译产物与刷新

- `Pattern`、`PathPattern`、索引等仅留本机。[远端规则](../../../../ingot-framework/ingot-gateway-rule-client/src/main/java/com/ingot/framework/gateway/rule/client/ratelimit/internal/RemoteRateLimitRuleService.java)用 `VersionedDerivedCache`，以 `SnapshotVersion(source, version)` 判断变化。验证版本回退以及 remote(v0) → floor(v0) → remote(v0) 均重编译。失效后立即重读的路径同时清共享层和派生层。
- 仅单键共享快照可挂 `CacheRefreshPublisher`。通知在 L1 回填后触发，验证监听器回读不会重复加载。共享层命中与失效见[网关快照测试](../../../../ingot-framework/ingot-gateway-rule-client/src/test/java/com/ingot/framework/gateway/rule/client/config/SharedSnapshotCacheTest.java)。
- [Sentinel](../../../../ingot-service/ingot-gateway/src/main/java/com/ingot/cloud/gateway/security/SentinelGatewayConfiguration.java) 等运行时自持副本，请求不读缓存，单靠 TTL 无法刷新。订阅回调并比较版本。已有其他域流量刷新共享快照时复用该通知，缺少读流量才考虑定时刷新。
