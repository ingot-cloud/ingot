package com.ingot.bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>核对四库初装投影没有带上导出里的测试账号和旧客户端。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class InstallScriptsTest {
    @Test
    void projectsFormalSeedsWithoutTenantOrLegacyClients() throws Exception {
        Path repo = Path.of("").toAbsolutePath();
        while (repo != null && Files.notExists(repo.resolve("databases/iam/manifest.json"))) repo = repo.getParent();
        assertNotNull(repo, "未找到仓库根目录");
        Map<String, String> files = InstallScripts.load(repo);
        String member = files.get("databases/init/member.sql");
        assertTrue(member.contains("role_member_user"));
        assertFalse(member.contains("18612341234"));
        String auth = files.get("databases/init/auth.sql");
        assertTrue(auth.contains("oauth2_registered_client"));
        assertFalse(auth.contains("in1088094"));
        assertTrue(auth.contains("@ingot_platform_client"));
        assertTrue(auth.contains("@ingot_tenant_redirect"));
        assertFalse(auth.contains("USE ingot_auth"));
        String account = files.get("databases/init/iam.sql");
        assertTrue(account.contains("@ingot_platform_hash"));
        assertFalse(account.contains("{bcrypt}"));
        assertFalse(account.contains("DROP DATABASE"));
        var sequence = new ObjectMapper().readTree(files.get("databases/init/sequence.json"));
        assertEquals("databases/init/iam.sql", sequence.get("databases").get("iam").get(0).asText());
        assertEquals("databases/init/auth.sql", sequence.get("databases").get("auth").get(0).asText());
        assertEquals(SchemaGate.SKIP, SchemaGate.decide(true, Map.of("iam_account", "a"), Map.of("iam_account", "a")));
        assertEquals(SchemaGate.INITIALIZE, SchemaGate.decide(false, Map.of(), Map.of("iam_account", "a")));
        assertEquals(SchemaGate.REJECT, SchemaGate.decide(true, Map.of("iam_account", "a", "extra", "b"), Map.of("iam_account", "a")));
        assertTrue(SchemaGate.historyOnly(java.util.Set.of(SchemaGate.HISTORY)));
    }
}
