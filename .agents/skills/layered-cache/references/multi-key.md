# 多键缓存与子集失效

- 普通业务键可用 `l2MultiKey`。复合查询参考[字典装配](../../../../ingot-framework/ingot-dict-client/src/main/java/com/ingot/framework/dict/client/config/DictClientAutoConfiguration.java)，通过 `.l2(...)` 指定 Redis 键映射和全量扫描模式。字典不启用 LKG、地板或刷新发布器。
- [DictCacheKey](../../../../ingot-framework/ingot-dict-client/src/main/java/com/ingot/framework/dict/client/internal/DictCacheKey.java) 保留 code、作用域、租户、应用与是否包含禁用项。L1、L2 与回源参数必须表达相同的查询语义。
- 单键 `evict` 只覆盖一个查询。按业务标识清理所有变体时，参考 [LayeredDictService](../../../../ingot-framework/ingot-dict-client/src/main/java/com/ingot/framework/dict/client/internal/LayeredDictService.java) 使用 `evictMatching(predicate, redisScanPattern)`，让 L1 谓词和 L2 SCAN 命中相同子集。业务标识变化时核对新旧键的失效范围。

在[字典客户端测试](../../../../ingot-framework/ingot-dict-client/src/test/java/com/ingot/framework/dict/client/internal/LayeredDictServiceTest.java)等消费侧验证同码不同条件互相隔离，按码清理不影响其他码，`evictAll` 只清自身前缀。
