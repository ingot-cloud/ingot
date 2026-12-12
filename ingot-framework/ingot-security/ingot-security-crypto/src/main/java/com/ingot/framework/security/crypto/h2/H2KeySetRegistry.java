package com.ingot.framework.security.crypto.h2;

import java.security.PublicKey;
import java.util.Arrays;
import java.util.List;

import cn.hutool.core.util.StrUtil;
import com.alibaba.cloud.nacos.refresh.NacosConfigRefreshEvent;
import com.ingot.framework.commons.constants.NacosConstants;
import com.ingot.framework.security.crypto.InCryptoProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationListener;

/**
 * 持有当前可用的密钥快照。刷新失败时保留上一份，首次加载失败则拒绝启动。
 */
@Slf4j
public class H2KeySetRegistry implements ApplicationListener<NacosConfigRefreshEvent> {

    private final InCryptoProperties properties;
    private final java.util.function.LongSupplier nowSeconds;
    private volatile H2KeySnapshot snapshot;

    public H2KeySetRegistry(InCryptoProperties properties) {
        this(properties, () -> System.currentTimeMillis() / 1000L);
    }

    public H2KeySetRegistry(InCryptoProperties properties, java.util.function.LongSupplier nowSeconds) {
        this.properties = properties;
        this.nowSeconds = nowSeconds;
        this.snapshot = loadOrRefuse();
    }

    public H2KeySnapshot current() {
        return snapshot;
    }

    public void refresh() {
        H2KeySnapshot previous = this.snapshot;
        try {
            this.snapshot = replace(previous, load());
            log.info("h2 密钥快照已替换，generation={}，activeKid={}", snapshot.generation(), snapshot.activeKid());
        } catch (RuntimeException ex) {
            if (previous == null) {
                throw new IllegalStateException("h2 传输密钥清单首次加载失败，服务拒绝启动", ex);
            }
            this.snapshot = previous;
            log.warn("h2 密钥快照刷新失败，继续使用 generation={}", previous.generation());
        }
    }

    @Override
    public void onApplicationEvent(NacosConfigRefreshEvent event) {
        if (!StrUtil.equals(event.getDataId(), NacosConstants.IN_SECURITY_CRYPTO)) {
            return;
        }
        refresh();
    }

    private H2KeySnapshot loadOrRefuse() {
        try {
            return load();
        } catch (RuntimeException ex) {
            throw new IllegalStateException("h2 传输密钥清单首次加载失败，服务拒绝启动", ex);
        }
    }

    private H2KeySnapshot load() {
        List<PublicKey> roots = H2KeySnapshot.roots(properties.getHybrid().getTrustedRoots());
        return H2KeySnapshot.load(properties, roots, nowSeconds.getAsLong());
    }

    private static H2KeySnapshot replace(H2KeySnapshot previous, H2KeySnapshot next) {
        if (previous == null) {
            return next;
        }
        if (next.generation() < previous.generation()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单世代回退");
        }
        if (next.generation() == previous.generation() && !Arrays.equals(next.payload(), previous.payload())) {
            throw new H2Exception(H2Exception.Kind.INTEGRITY, "相同世代的清单内容不一致");
        }
        return next;
    }
}
