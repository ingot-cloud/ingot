package com.ingot.framework.security.crypto.h2;

import java.util.Set;

import com.ingot.framework.security.crypto.model.CryptoErrorCode;
import com.ingot.framework.security.crypto.utils.CryptoUtils;

/**
 * 从当前已验签的快照按 kid 解包 CEK。已作废的 kid 不加载。
 */
public final class H2KeyMaterial implements H2RequestAuthenticator.CekSource {

    static final Set<String> RETIRED_KIDS = Set.of("k-2026-07", "k-2026-08");

    private final H2KeySetRegistry registry;

    public H2KeyMaterial(H2KeySetRegistry registry) {
        this.registry = registry;
    }

    @Override
    public SuiteId suiteOf(String kid) {
        try {
            return registry.current().suiteOf(requireUsable(kid));
        } catch (H2Exception ex) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_KID_UNKNOWN);
            return null;
        }
    }

    @Override
    public byte[] unwrap(String kid, byte[] wrappedKey) {
        try {
            return registry.current().unwrap(requireUsable(kid), wrappedKey);
        } catch (H2Exception ex) {
            CryptoUtils.throwError(ex.kind() == H2Exception.Kind.UNWRAP
                    ? CryptoErrorCode.CRYPTO_KEY_UNWRAP_ERROR
                    : CryptoErrorCode.CRYPTO_KID_UNKNOWN);
            return null;
        }
    }

    /** 仅用于响应轮换提示，过期后不提示下一把密钥。 */
    public String activeKid() {
        return registry.available().map(H2KeySnapshot::activeKid).orElse(null);
    }

    private static String requireUsable(String kid) {
        if (RETIRED_KIDS.contains(kid)) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_KID_UNKNOWN);
        }
        return kid;
    }
}
