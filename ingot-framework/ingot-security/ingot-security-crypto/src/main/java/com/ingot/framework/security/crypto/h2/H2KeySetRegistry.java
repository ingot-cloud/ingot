package com.ingot.framework.security.crypto.h2;

import com.ingot.framework.commons.utils.SecretPolicy;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.crypto.InCryptoProperties;
import com.ingot.framework.security.crypto.model.CryptoErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 持有当前可用的密钥快照。刷新失败时保留上一份，首次加载失败则拒绝启动。
 */
@Slf4j
public class H2KeySetRegistry implements ApplicationListener<EnvironmentChangeEvent> {

    private static final long WEEK = Duration.ofDays(7).toSeconds();
    private static final long DAY = Duration.ofDays(1).toSeconds();
    private long lastWarning = Long.MAX_VALUE;
    private final Supplier<InCryptoProperties> source;
    private final LongSupplier nowSeconds;
    private volatile H2KeySnapshot snapshot;

    /** 每次从已更新的环境绑定新对象，避免依赖其他监听器的重绑定顺序。 */
    public static H2KeySetRegistry fromEnvironment(Environment environment) {
        return new H2KeySetRegistry(() -> Binder.get(environment)
                .bind(InCryptoProperties.PREFIX, InCryptoProperties.class).get(), () -> Instant.now().getEpochSecond());
    }

    /** 使用显式配置和系统时间初始化，首份清单无效时拒绝启动。 */
    public H2KeySetRegistry(InCryptoProperties properties) {
        this(properties, () -> Instant.now().getEpochSecond());
    }

    /** 用调用方提供的秒级时钟校验清单。 */
    public H2KeySetRegistry(InCryptoProperties properties, LongSupplier nowSeconds) {
        this(() -> properties, nowSeconds);
    }

    private H2KeySetRegistry(Supplier<InCryptoProperties> source, LongSupplier nowSeconds) {
        this.source = source;
        this.nowSeconds = nowSeconds;
        this.snapshot = loadOrRefuse();
        checkExpiry();
    }

    /** 获取仍在有效期内的快照，过期时在占用 nonce 前拒绝请求。 */
    public H2KeySnapshot current() {
        return available().orElseThrow(() -> new BizException(CryptoErrorCode.CRYPTO_UNAVAILABLE));
    }

    /** 过期后不再下发清单或轮换提示，已认证的响应仍由原请求密钥加密。 */
    public Optional<H2KeySnapshot> available() {
        H2KeySnapshot value = snapshot;
        return nowSeconds.getAsLong() < value.expiresAt() && SecretPolicy.manifest(value.activeKid(), value.generation())
                ? Optional.of(value) : Optional.empty();
    }

    /** 每代清单进入七天、一天和已过期区间时分别告警一次，停用判断独立于调度。 */
    @Scheduled(fixedDelayString = "PT1H")
    synchronized void checkExpiry() {
        long remaining = snapshot.expiresAt() - nowSeconds.getAsLong();
        long threshold = remaining <= 0 ? 0 : remaining <= DAY ? DAY : remaining <= WEEK ? WEEK : Long.MAX_VALUE;
        if (threshold < lastWarning) {
            lastWarning = threshold;
            log.warn("h2 清单到期预警 generation={}，阈值秒数={}，到期时间={}",
                    snapshot.generation(), threshold, Instant.ofEpochSecond(snapshot.expiresAt()));
        }
    }

    /** 串行替换快照，校验失败保留原快照。 */
    public synchronized void refresh() {
        H2KeySnapshot previous = this.snapshot;
        try {
            this.snapshot = replace(previous, load());
            if (previous.generation() != snapshot.generation()) {
                lastWarning = Long.MAX_VALUE;
            }
            checkExpiry();
            log.info("h2 密钥快照已替换，generation={}，activeKid={}", snapshot.generation(), snapshot.activeKid());
        } catch (RuntimeException ex) {
            log.warn("h2 密钥快照刷新失败，继续使用 generation={}", previous.generation());
        }
    }

    /** Nacos 原始通知早于环境更新，只在新的加密配置可读后刷新。 */
    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        if (event.getKeys().stream().anyMatch(key -> key.startsWith(InCryptoProperties.Hybrid.PREFIX + "."))) {
            refresh();
        }
    }

    private H2KeySnapshot loadOrRefuse() {
        try {
            return load();
        } catch (RuntimeException ex) {
            throw new IllegalStateException("h2 传输密钥清单首次加载失败，服务拒绝启动", ex);
        }
    }

    private H2KeySnapshot load() {
        InCryptoProperties properties = source.get();
        List<PublicKey> roots = H2KeySnapshot.roots(properties.getHybrid().getTrustedRoots());
        return H2KeySnapshot.load(properties, roots, nowSeconds.getAsLong());
    }

    private static H2KeySnapshot replace(H2KeySnapshot previous, H2KeySnapshot next) {
        if (next.generation() < previous.generation()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单世代回退");
        }
        if (next.generation() == previous.generation() && !Arrays.equals(next.payload(), previous.payload())) {
            throw new H2Exception(H2Exception.Kind.INTEGRITY, "相同世代的清单内容不一致");
        }
        return next;
    }
}
