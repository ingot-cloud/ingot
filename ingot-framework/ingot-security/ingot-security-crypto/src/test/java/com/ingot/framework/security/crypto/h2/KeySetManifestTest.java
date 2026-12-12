package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.List;

import org.junit.jupiter.api.Test;

class KeySetManifestTest {

    @Test
    void rejectsExpiredManifestUnpinnedRootNoneAndMismatchedDualSign() throws Exception {
        long now = 1_700_000_000L;
        H2TestMaterial material = H2TestMaterial.sm2(now);
        KeySetManifest manifest = KeySetManifest.verify(material.properties.getHybrid().getKeySet(),
                List.of(material.root.getPublic()), now);
        assertEquals(1, manifest.generation());
        assertEquals("k-test", manifest.activeKid());

        material.sign(1, now - 60, now - 120, now);
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(material.properties.getHybrid().getKeySet(),
                List.of(material.root.getPublic()), now));

        KeyPair other = ecKeys();
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(material.properties.getHybrid().getKeySet(),
                List.of(other.getPublic()), now - 30));

        String payload = H2TestMaterial.payload("k-test", SuiteId.SM2_SM4GCM, Base64Url.encode(material.sm2Public),
                "active", 1, now - 60, now - 60, now + 3600);
        String none = Base64Url.encode("{\"alg\":\"none\",\"typ\":\"ingot-keyset\"}".getBytes(StandardCharsets.UTF_8))
                + "." + Base64Url.encode(payload.getBytes(StandardCharsets.UTF_8))
                + "." + Base64Url.encode(new byte[64]);
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(none, List.of(material.root.getPublic()), now));

        String otherPayload = H2TestMaterial.payload("k-test", SuiteId.SM2_SM4GCM, Base64Url.encode(material.sm2Public),
                "active", 2, now - 60, now - 60, now + 3600);
        String dual = CompactJws.sign(material.root.getPrivate(), payload.getBytes(StandardCharsets.UTF_8))
                + "\n" + CompactJws.sign(other.getPrivate(), otherPayload.getBytes(StandardCharsets.UTF_8));
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(dual, List.of(material.root.getPublic(), other.getPublic()), now));

        String matched = CompactJws.sign(material.root.getPrivate(), payload.getBytes(StandardCharsets.UTF_8))
                + "\n" + CompactJws.sign(other.getPrivate(), payload.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, KeySetManifest.verify(matched, List.of(material.root.getPublic(), other.getPublic()), now).generation());

        String repeated = matched.split("\n")[0] + "\n" + CompactJws.sign(material.root.getPrivate(),
                payload.getBytes(StandardCharsets.UTF_8));
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(repeated,
                List.of(material.root.getPublic(), other.getPublic()), now));
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(matched, List.of(material.root.getPublic()), now));

        String tooLong = H2TestMaterial.payload("k-test", SuiteId.SM2_SM4GCM, Base64Url.encode(material.sm2Public),
                "active", 1, now, now, now + KeySetManifest.MAX_LIFETIME_SECONDS + 1);
        String signed = CompactJws.sign(material.root.getPrivate(), tooLong.getBytes(StandardCharsets.UTF_8));
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(signed, List.of(material.root.getPublic()), now));
    }

    @Test
    void rejectsGenerationZero() {
        long now = 1_700_000_000L;
        H2TestMaterial material = H2TestMaterial.sm2(now);
        material.sign(0, now - 60, now - 60, now + 3600);
        assertThrows(H2Exception.class, () -> KeySetManifest.verify(material.properties.getHybrid().getKeySet(),
                List.of(material.root.getPublic()), now));
    }

    private static KeyPair ecKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }
}
