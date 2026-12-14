---
name: layered-cache
description: 接入或审查 Ingot 远端参考数据的分层缓存、失效与降级，含授权缓存边界。实体 CRUD 的 @Cacheable 除外。
---

# 分层缓存

先按[当前契约](../../../specs/current/framework/layered-cache/SPEC.md)判断读路径能否跨请求复用。策略、配置、字典等读多写少的远端参考数据统一用 [LayeredCacheBuilder](../../../ingot-framework/ingot-cache/src/main/java/com/ingot/framework/cache/config/LayeredCacheBuilder.java)，禁止自建分层链。实体 CRUD 沿用 `InRedisCacheManager`。

| 数据或操作 | 适用规则 |
| --- | --- |
| 授权决策与快照 | 先查 [IAM 授权执行](../in-iam/references/authorization.md)。租户含预览均按请求求值，平台实际写入直接重验。授权禁用 Resilient、LKG 和地板，故障不放行。 |
| 单一共享快照、来源切换、编译产物、刷新回调 | [单键快照与派生缓存](references/snapshot.md) |
| 按业务键或多个查询维度分存、按子集失效 | [多键缓存](references/multi-key.md)，不同查询不得共享固定 LKG 键或单快照通知。 |

## 接入与验证

- 消费模块依赖 `ingot.framework_cache`，通常用 `implementation`。Redis 和 Actuator 在框架中为 `compileOnly`，按需由运行模块提供。用 `CacheValueLoader` 包装真实来源，在自动配置中把现有属性映射为 `LayeredCacheSettings`，沿用配置前缀。
- 启用 L1 必须设置 TTL，防止漏收广播后一直读旧值。集合通过 `.cacheable(v -> v != null && !v.isEmpty())` 排除空值，L1/L2 读到历史空值要删除并回源。
- 写方先清本地再广播，`InvalidationBus` 会过滤自身事件。读方通过 `LayeredCacheCoordinator` 按域注册失效处理。
- 接入时验证各层开关组合、空值穿透、跨节点失效及对应场景的用例。缺少 `StringRedisTemplate` 时 L2 和 LKG 应跳过。框架测试用 `./gradlew :ingot-framework:ingot-cache:test`，另验实际消费者。
