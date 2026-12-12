package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Base64;

import com.ingot.framework.security.crypto.InCryptoProperties;
import org.junit.jupiter.api.Test;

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
}
