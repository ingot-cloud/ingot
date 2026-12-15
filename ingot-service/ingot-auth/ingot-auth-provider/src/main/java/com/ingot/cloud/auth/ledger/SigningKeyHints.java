package com.ingot.cloud.auth.ledger;

import java.util.concurrent.TimeUnit;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.ingot.framework.eventbus.EventType;
import com.ingot.framework.eventbus.InvalidationBus;
import com.ingot.framework.eventbus.InvalidationEvent;
import com.ingot.framework.eventbus.Subscription;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>仅记住本实例最近的签名行主键，绝不以缓存判断签发资格。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
public final class SigningKeyHints implements AutoCloseable {
    private final Cache<String, String> cache = Caffeine.newBuilder().maximumSize(1)
            .expireAfterWrite(5, TimeUnit.MINUTES).build();
    private final String instance;
    private final InvalidationBus bus;
    private final Subscription subscription;

    /** 每个账本独立创建，单机不订阅。 */
    public SigningKeyHints(String instance, InvalidationBus bus) {
        this.instance = instance;
        this.bus = bus;
        this.subscription = subscribe();
    }

    private Subscription subscribe() {
        if (bus == null) return null;
        try {
            return bus.subscribe(Changed.class, event -> {
                if (instance.equals(event.getInstance())) cache.invalidate(instance);
            });
        } catch (RuntimeException failure) {
            log.warn("JWT 提示订阅失败，继续使用本地提示及账本核验");
            return null;
        }
    }

    String get() { return cache.getIfPresent(instance); }
    void remember(String kid) { cache.put(instance, kid); }

    void changed() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                cache.invalidate(instance);
                if (bus == null) return;
                try {
                    var event = new Changed();
                    event.setInstance(instance);
                    bus.publish(event);
                } catch (RuntimeException failure) {
                    log.warn("JWT 签名提示广播失败，保留数据库核验");
                }
            }
        });
    }

    /** 停止当前实例的订阅。 */
    @Override public void close() {
        if (subscription != null) subscription.close();
    }

    /** 消息只使本地提示失效，不允许通过消息指定密钥。 */
    @EventType("auth.jwk.invalidate")
    @Getter @Setter
    public static final class Changed extends InvalidationEvent {
        private String instance;
    }
}
