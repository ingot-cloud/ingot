---
name: layered-cache
description: Wire a new or existing cache onto this repository's unified layered cache framework (ingot-framework/ingot-cache) with L1 Caffeine, L2 Redis, optional fallback for eligible snapshots, cross-node invalidation, and versioned derived caches. Use when adding caching to a policy/config/dictionary style read path, when reviewing TTL, authorization exclusions or fallback safety, or when migrating a hand-rolled cache to the framework. Do not use for Spring `@Cacheable` service-layer CRUD caching.
---

# Layered Cache

## When To Use

Use this skill for **read-mostly reference data pulled from a remote source**: security policies, credential rules, rate-limit snapshots, dictionaries, tenant configuration. These share one shape — expensive to fetch, rarely changed, catastrophic to lose during an outage.

Do **not** use it for entity CRUD caching keyed by id. That is served by `InRedisCacheManager` and Spring's `@Cacheable`, which has no degradation story and needs none.

## Workflow

1. Read the [layered cache specification](../../../specs/current/framework/layered-cache/SPEC.md). For authorization, also check [domain-specific rules](../in-iam/references/authorization.md). Tenant decisions bypass cross-request caches. Never enable LKG or a floor for authorization.
2. Add `implementation project(ingot.framework_cache)` to the consuming module's `build.gradle`. Keep `spring-boot-starter-data-redis` and `spring-boot-actuator-autoconfigure` as `compileOnly` if the module does not already require them.
3. Implement `CacheValueLoader<K, V>` over the real data source (Feign or DB).
4. Map the module's existing configuration properties into a `LayeredCacheSettings`. Do **not** invent a new property prefix for an existing module.
5. Assemble with `LayeredCacheBuilder` in the module's `@AutoConfiguration`.
6. Register an evictor with a `LayeredCacheCoordinator` so cross-node invalidation reaches this cache.
7. If the value is compiled into non-serializable objects, add a `VersionedDerivedCache` on top.
8. Write tests covering the invariants listed below.

## Assembly

[LayeredCacheBuilder](../../../ingot-framework/ingot-cache/src/main/java/com/ingot/framework/cache/config/LayeredCacheBuilder.java) wraps the chain from the outside in as `refresh notification → L1 → L2 → Resilient → loader`. Optional layers may be absent. Notifications belong outside L1 so listeners can read the newly populated cache. Only attach a publisher to a single shared snapshot.

### Single shared snapshot

Use distinct L2 and LKG keys. Map settings before calling `resilientSingleKey` so the store receives the configured LKG TTL. See [gateway policy snapshot](../../../ingot-framework/ingot-gateway-rule-client/src/main/java/com/ingot/framework/gateway/rule/client/config/GatewayRuleClientAutoConfiguration.java).

```java
LayeredCacheBuilder.<String, SecurityPolicySnapshotVO>named(CACHE_NAME)
        .loader(loader)
        .settings(settings)
        .emptyValue(SecurityPolicySnapshotVO::new)
        .sourceHolder(sourceHolder)
        .resilientSingleKey(redisTemplate, objectMapper, SNAPSHOT_TYPE,
                properties.getLkgRedisKey(), floorSupplier)
        .l2SingleKey(redisTemplate, objectMapper, SNAPSHOT_TYPE, cacheProps.getL2RedisKey())
        .refreshPublisher(refreshPublisher)
        .registry(registryProvider.getIfAvailable())
        .build();
```

### Multi-key dictionary

Preserve every query dimension. The [dictionary consumer](../../../ingot-framework/ingot-dict-client/src/main/java/com/ingot/framework/dict/client/config/DictClientAutoConfiguration.java) has no LKG, floor or refresh publisher. Never share a fixed LKG key across different queries.

```java
LayeredCacheBuilder.<DictCacheKey, List<DictItem>>named(CACHE_NAME)
        .loader(key -> delegate.items(key.code(), key.toQuery()))
        .settings(settings)
        .cacheable(v -> v != null && !v.isEmpty())
        .emptyValue(List::of)
        .l2(redisTemplate, objectMapper, ITEM_LIST_TYPE,
                key -> key.redisKey(prefix), DictCacheKey.redisAllPattern(prefix))
        .registry(registryProvider.getIfAvailable())
        .build();
```

Choose the L2 key helper by cardinality: `l2SingleKey` for one aggregate snapshot (evictAll issues a plain DEL), `l2MultiKey` for per-entity keys (evictAll issues a prefix SCAN). When a business identifier (for example dict code) must invalidate many query variants, call `cache.evictMatching(predicate, redisScanPattern)` rather than `evict(singleKey)`.

When exposing `CacheSourceHolder`, register a **named** bean per consumer and pass the same instance to the builder. A type-level `@ConditionalOnMissingBean(CacheSourceHolder.class)` will steal another module's holder in the same process (Auth hosts credential and LoginFailure together).

## Invariants

These are load-bearing. Violating any one reintroduces a bug the framework exists to prevent.

- **Resilient sits innermost, below L1/L2.** Degraded values then expire with the hot cache and the chain retries the remote automatically. Putting it outermost makes degraded values permanent until an invalidation arrives.
- **LKG is not a cache.** It lives in its own Redis key, has no TTL by default, and is never touched by `evict` or `evictAll`. It is written only on remote success.
- **Never cache empty.** Pass a `cacheable` predicate that rejects empty collections. Reading a stale empty value must delete the key and fall through, or a momentary gap gets frozen in for a full TTL.
- **Distinguish "remote is down" from "remote says there is nothing".** Only throw `RemoteUnavailableException` for genuine unavailability. Check the source contract. A legitimate empty result refreshes an enabled LKG without degradation. Some policy sources explicitly classify an empty snapshot as unavailable.
- **Floor is fail-closed.** With the remote down, no LKG, and floor disabled, the chain throws rather than returning empty. A floor supplier must never return null or empty — supply a minimum baseline instead.
- **The publisher evicts itself.** `InvalidationBus` filters out the origin's own events, so whoever broadcasts must clear its local cache first.
- **L1 TTL is required.** Redis Pub/Sub has no persistence and no redelivery; a node that misses one message would otherwise stay stale forever.

## Derived Caches

When the cached value gets compiled into objects that cannot be serialized — `Pattern`, `PathPattern`, prebuilt indexes — that product stays process-local and cannot go into L2. Put a `VersionedDerivedCache` above the shared cache:

```java
VersionedDerivedCache<SnapshotVO, CompiledIndex> derived = new VersionedDerivedCache<>(
        vo -> new SnapshotVersion(sourceHolder.current(), vo.getVersion()),
        vo -> CompiledIndex.compile(vo));

CompiledIndex index = derived.get(sharedCache.get(KEY));
```

The invalidation key must be the `(source, version)` pair, never the version number alone. Floor snapshots carry version 0, remote versions come from the database, and degrade/recover cycles produce version rollbacks and collisions. Comparing only the number silently skips recompilation on `remote(v0) → floor(v0) → remote(v0)`.

## Components Without A Read Path

A cache whose data is consumed by a runtime that holds its own copy — Sentinel's `GatewayRuleManager` is the example — gets no benefit from TTL, because nothing reads the cache to trigger a refresh. Subscribe to `CacheRefreshPublisher` and compare versions in the callback. If the shared cache is used by other domains, their request traffic refreshes it and the callback fires for free; a scheduled refresh is only needed when that component is the sole consumer.

## Test Checklist

- For a shared snapshot, a refresh listener reading the cache again must not load twice. Verify isolation between keys for multi-key caches.
- Decorator matrix: every on/off combination of L1, L2, and Resilient still yields a working chain.
- Empty values are not written to L1 or L2, and stale empty values are deleted on read.
- A legitimate empty remote response refreshes LKG and does not increment degradation counters.
- `evictAll` clears L1 and L2 but leaves LKG readable for the next degradation.
- Floor disabled plus no LKG throws instead of returning empty.
- Derived cache recompiles on version rollback and on same-version-different-source.
- Multi-key `evictAll` clears only its own prefix.
- Multi-key `evictMatching` clears only the intended subset (L1 predicate + L2 SCAN pattern).
- A null `StringRedisTemplate` degrades L2 and LKG to no-ops without throwing.
