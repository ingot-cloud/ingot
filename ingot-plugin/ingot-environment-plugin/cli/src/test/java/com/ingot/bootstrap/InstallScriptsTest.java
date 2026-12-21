package com.ingot.bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>核对五库初装投影没有带上导出里的测试账号和旧客户端。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class InstallScriptsTest {
    private static Path repository() {
        Path repo = Path.of("").toAbsolutePath();
        while (repo != null && Files.notExists(repo.resolve("databases/iam/manifest.json"))) repo = repo.getParent();
        assertNotNull(repo, "未找到仓库根目录");
        return repo;
    }

    @Test
    void initialDatabasesHaveContractsAndFileIncludesEveryTable() throws Exception {
        Path repo = repository();
        ObjectMapper json = new ObjectMapper();
        var sequence = json.readTree(InstallScripts.load(repo).get("databases/init/sequence.json"));
        Path contracts = repo.resolve("deploy/release/database");
        sequence.get("databases").fieldNames().forEachRemaining(database ->
                assertTrue(Files.isRegularFile(contracts.resolve(database + ".json")), database));
        String source = "databases/init/file.sql";
        var contract = json.readTree(Files.readString(contracts.resolve("file.json")));
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(repo.resolve(source)));
        assertEquals(HexFormat.of().formatHex(digest), contract.path("sources").path(source).asText());
        var tables = Pattern.compile("(?im)^CREATE TABLE (?:IF NOT EXISTS )?`?(\\w+)")
                .matcher(Files.readString(repo.resolve(source))).results().map(m -> m.group(1)).toList();
        assertFalse(tables.isEmpty());
        assertEquals(tables.size(), contract.path("base").size());
        for (String table : tables)
            assertTrue(contract.path("base").path(table).asText().matches("[a-f0-9]{64}"), table);
    }

    @Test
    void projectsFormalSeedsWithoutTenantOrLegacyClients() throws Exception {
        Path repo = repository();
        Map<String, String> files = InstallScripts.load(repo);
        String fc1 = files.get("databases/init/file.sql");
        assertTrue(fc1.contains("file_artifact"));
        assertTrue(fc1.contains("file_reference"));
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
        assertEquals("databases/init/file.sql", sequence.get("databases").get("file").get(0).asText());
        assertEquals("databases/init/iam.sql", sequence.get("databases").get("iam").get(0).asText());
        assertEquals("databases/init/auth.sql", sequence.get("databases").get("auth").get(0).asText());
        assertEquals(SchemaGate.SKIP, SchemaGate.decide(true, Map.of("iam_account", "a"), Map.of("iam_account", "a")));
        assertEquals(SchemaGate.INITIALIZE, SchemaGate.decide(false, Map.of(), Map.of("iam_account", "a")));
        assertEquals(SchemaGate.REJECT, SchemaGate.decide(true, Map.of("iam_account", "a", "extra", "b"), Map.of("iam_account", "a")));
        assertTrue(SchemaGate.historyOnly(java.util.Set.of(SchemaGate.HISTORY)));
    }
}
