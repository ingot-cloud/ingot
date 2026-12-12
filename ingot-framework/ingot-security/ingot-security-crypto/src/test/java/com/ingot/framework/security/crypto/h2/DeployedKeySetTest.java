package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.ingot.framework.security.crypto.InCryptoProperties;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 仓库里三份环境配置必须是已签名、且互不相同的 h2 清单。私钥文件只在本机存在时才做配对。
 */
class DeployedKeySetTest {

    @Test
    void threeEnvironmentsCarryDistinctSignedManifests() throws Exception {
        Path nacos = nacosRoot();
        String previous = "";
        for (String group : List.of("DEV_GROUP", "TEST_GROUP", "PROD_GROUP")) {
            String text = Files.readString(nacos.resolve(group).resolve("in-security-crypto.yml"));
            assertFalse(text.contains("k-2026-"));
            assertFalse(text.contains("secretKeys"));
            assertFalse(text.contains("response-wrap"));
            assertFalse(text.contains("public-key-endpoint-enabled"));
            String kid = load(nacos, group);
            assertNotEquals(previous, kid);
            previous = kid;
            assertGatewayPrefix(nacos.resolve(group));
        }
    }

    private static String load(Path nacos, String group) throws Exception {
        Path file = nacos.resolve(group).resolve("in-security-crypto.yml");
        Map<String, Object> hybrid = hybrid(new Yaml().load(Files.readString(file)));
        String active = String.valueOf(hybrid.get("active-kid"));
        String keySet = String.valueOf(hybrid.get("key-set"));
        @SuppressWarnings("unchecked")
        List<String> roots = (List<String>) hybrid.get("trusted-roots");
        @SuppressWarnings("unchecked")
        Map<String, Object> pair = (Map<String, Object>) ((Map<String, Object>) hybrid.get("key-pairs")).get(active);
        long now = Instant.now().getEpochSecond();
        KeySetManifest manifest = KeySetManifest.verify(keySet, H2KeySnapshot.roots(roots), now);
        assertEquals(active, manifest.activeKid());
        assertEquals(1, manifest.generation());
        var properties = new InCryptoProperties();
        properties.getHybrid().setActiveKid(active);
        properties.getHybrid().setKeySet(keySet);
        properties.getHybrid().setTrustedRoots(roots);
        var key = new InCryptoProperties.KeyPair();
        key.setSuite(String.valueOf(pair.get("suite")));
        key.setPublicKey(String.valueOf(pair.get("public-key")));
        String secret = localPrivateKey(nacos, group);
        if (secret != null) {
            key.setPrivateKey(secret);
            properties.getHybrid().setKeyPairs(Map.of(active, key));
            H2KeySnapshot snapshot = H2KeySnapshot.load(properties, H2KeySnapshot.roots(roots), now);
            assertEquals(active, snapshot.activeKid());
            assertEquals(keySet, snapshot.wire());
        }
        return key.getPublicKey();
    }

    private static void assertGatewayPrefix(Path group) throws Exception {
        assertTrue(Files.readString(group.resolve("in-service-iam.yml")).contains("gateway-prefix: \"/iam\""));
        assertTrue(Files.readString(group.resolve("in-service-member.yml")).contains("gateway-prefix: \"/member\""));
        assertTrue(Files.readString(group.resolve("in-service-bff.yml")).contains("gateway-prefix: \"\""));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> hybrid(Map<String, Object> root) {
        Map<String, Object> security = (Map<String, Object>) ((Map<String, Object>) root.get("ingot")).get("security");
        return (Map<String, Object>) ((Map<String, Object>) security.get("crypto")).get("hybrid");
    }

    private static String localPrivateKey(Path nacos, String group) throws Exception {
        String suffix = group.substring(0, group.indexOf('_')).toLowerCase();
        Path file = nacos.resolve("local-h2-secrets").resolve(suffix + ".env");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        String line = Files.readAllLines(file).get(0);
        int split = line.indexOf('=');
        return split < 0 ? null : line.substring(split + 1);
    }

    private static Path nacosRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("nacos/DEV_GROUP/in-security-crypto.yml"))) {
                return dir.resolve("nacos");
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 nacos 配置目录");
    }
}
