package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicLong;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.crypto.InCryptoProperties;
import com.ingot.framework.security.crypto.web.HybridPublicKeyController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

class H2KeySetRegistryTest {

    @Test
    void keepsPreviousSnapshotWhenRefreshIsExpiredOrRollsBack() {
        long now = 1_700_000_000L;
        H2TestMaterial material = H2TestMaterial.sm2(now);
        material.sign(2, now - 60, now - 60, now + 3600);
        H2KeySetRegistry registry = new H2KeySetRegistry(material.properties, () -> now);
        assertEquals(2, registry.current().generation());

        material.sign(1, now - 60, now - 60, now + 3600);
        registry.refresh();
        assertEquals(2, registry.current().generation());

        material.properties.getHybrid().setKeySet("not-a-jws");
        registry.refresh();
        assertEquals(2, registry.current().generation());

        material.sign(2, now - 60, now - 30, now + 3600);
        registry.refresh();
        assertEquals(2, registry.current().generation());
        assertEquals("k-test", registry.current().activeKid());
    }

    @Test
    void refusesFirstLoadAndIgnoresExtraLocalPrivateKey() {
        InCryptoProperties properties = new InCryptoProperties();
        assertThrows(IllegalStateException.class, () -> new H2KeySetRegistry(properties, () -> 1_700_000_000L));

        long now = 1_700_000_000L;
        H2TestMaterial material = H2TestMaterial.sm2(now);
        InCryptoProperties.KeyPair extra = new InCryptoProperties.KeyPair();
        extra.setSuite(SuiteId.SM2_SM4GCM.wireName());
        extra.setPublicKey(Base64.getEncoder().encodeToString(material.sm2Public));
        extra.setPrivateKey(Base64.getEncoder().encodeToString(material.sm2Scalar));
        material.properties.getHybrid().getKeyPairs().put("k-extra", extra);
        H2KeySnapshot snapshot = H2KeySnapshot.load(material.properties,
                H2KeySnapshot.roots(material.properties.getHybrid().getTrustedRoots()), now);
        assertFalse(snapshot.contains("k-extra"));
        assertEquals(SuiteId.SM2_SM4GCM, snapshot.suiteOf("k-test"));
    }

    @Test
    void rejectsPrivateKeyThatDoesNotMatchManifest() {
        long now = 1_700_000_000L;
        H2TestMaterial material = H2TestMaterial.sm2(now);
        byte[] other = material.sm2Scalar.clone();
        other[31] = 0x03;
        material.properties.getHybrid().getKeyPairs().get("k-test")
                .setPrivateKey(Base64.getEncoder().encodeToString(other));
        assertThrows(H2Exception.class, () -> H2KeySnapshot.load(material.properties,
                H2KeySnapshot.roots(material.properties.getHybrid().getTrustedRoots()), now));
    }

    @Test
    void expiryBlocksKeyUseAndPublicationUntilValidRenewal() {
        AtomicLong clock = new AtomicLong(1_700_000_000L);
        long now = clock.get();
        H2TestMaterial material = H2TestMaterial.sm2(now);
        var registry = new H2KeySetRegistry(material.properties, clock::get);
        var keys = new H2KeyMaterial(registry);
        var controller = new HybridPublicKeyController(registry);
        clock.set(now + 3599);
        assertEquals(SuiteId.SM2_SM4GCM, keys.suiteOf("k-test"));
        clock.incrementAndGet();
        assertThrows(BizException.class, () -> keys.suiteOf("k-test"));
        assertThrows(BizException.class, () -> keys.unwrap("k-test", new byte[113]));
        assertEquals(503, controller.publicKeys().getStatusCode().value());
        material.sign(1, now, now, now + 7200);
        registry.refresh();
        assertThrows(BizException.class, () -> keys.suiteOf("k-test"));
        material.sign(2, now, now, now + 7200);
        registry.refresh();
        assertEquals(SuiteId.SM2_SM4GCM, keys.suiteOf("k-test"));
        assertEquals(200, controller.publicKeys().getStatusCode().value());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void warnsOnceWhenCrossingEachExpiryThreshold(CapturedOutput output) {
        long now = 1_700_000_000L;
        long end = now + Duration.ofDays(10).toSeconds();
        var clock = new AtomicLong(now);
        var material = H2TestMaterial.sm2(now);
        material.sign(1, now, now, end);
        var registry = new H2KeySetRegistry(material.properties, clock::get);
        for (long days : new long[]{7, 1, 0}) {
            long threshold = Duration.ofDays(days).toSeconds();
            clock.set(end - threshold);
            registry.checkExpiry();
            registry.checkExpiry();
            String marker = "阈值秒数=" + threshold + "，";
            assertEquals(1L, output.getAll().lines().filter(line -> line.contains(marker)).count());
        }
    }
}
