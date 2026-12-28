package com.ingot.cloud.auth.client;

import java.util.LinkedHashSet;
import java.util.Set;

import com.ingot.framework.commons.constants.CacheConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

/**
 * <p>认证直接读取注册库，写入提交后清理列表和旧版本可能留下的详情别名。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ClientCacheInvalidator {
    private final CacheManager caches;

    /** 事务回滚保留缓存。无事务的写操作在返回成功后立即清理。 */
    public void evictAfterCommit(String... aliases) {
        Set<String> keys = new LinkedHashSet<>();
        keys.add("list");
        for (String alias : aliases) {
            if (StringUtils.hasText(alias)) {
                keys.add(alias);
            }
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(keys);
                }
            });
        } else {
            evict(keys);
        }
    }

    private void evict(Set<String> keys) {
        for (String key : keys) {
            try {
                caches.getCache(CacheConstants.CLIENT_DETAILS).evict(key);
            } catch (RuntimeException unavailable) {
                log.warn("客户端缓存失效失败，认证仍从注册库读取");
            }
        }
    }
}
