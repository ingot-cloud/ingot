package com.ingot.env;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证开发配置的声明语法、路径、迁移及诊断边界。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class DevSettingsTest {
    @TempDir
    Path root;

    private DevSettings read(String body) {
        return DevSettings.parse(root.resolve(DevSettings.FILE), "ingotEnvironment {\n" + body + "\n}", Contract.DEV);
    }

    @Test
    void defaultsAndRelativeTeamDirectory() {
        var settings = read("mode = 'IMPORT'\nimportDir = '团队 DEV'\nmysql { port = 3306 }\nredis { password = 'a$b' }");
        assertEquals(DevSettings.Idea.SPRING_BOOT, settings.idea());
        assertEquals(root.resolve("团队 DEV/runtime"), settings.runtime());
        assertEquals(root.resolve("团队 DEV/nacos/DEV_GROUP"), settings.config());
        assertEquals(Map.of("MYSQL_PORT", "3306", "REDIS_PASSWORD", "a$b"), settings.inputs());
    }

    @Test
    void migrationPreservesLiteralValuesAndOverrides() {
        var values = Map.of("MYSQL_PASSWORD", "中 文 $x & # 'quoted' \\ path", "IAM__SERVER_PORT", "5210",
                "IAM_DATABASE", "legacy_iam", "AUTH__MYSQL_DATABASE", "legacy_auth");
        var declaration = DevSettings.migrate(values, "EXISTING");
        assertTrue(declaration.contains("authDatabase = 'legacy_auth'"));
        var migrated = DevSettings.parse(root.resolve(DevSettings.FILE), declaration, Contract.DEV);
        assertEquals(values, migrated.inputs());
        assertEquals(DevSettings.Mode.EXISTING, migrated.mode());
    }

    @Test
    void rejectsUnknownDuplicateAndDynamicSettingsWithoutEchoingValues() {
        for (String field : new String[]{
                "mode = 'IMPORT'", "idea { configurationType = 'other' }",
                "mysql { user = 'test' }", "mysql { port = 1 }; overrides { MYSQL_PORT = 2 }",
                "mysql { authDatabase = 'test' }; overrides { AUTH__MYSQL_DATABASE = 'test' }",
                "mysql { password = \"private-value-$x\" }", "mysql { password = 'private-value' + 'x' }",
                "println 'private-value'", "mysql { password = 'private-value }"}) {
            var error = assertThrows(Formats.Problem.class, () -> read("mode = 'NEW'\n" + field));
            assertFalse(error.getMessage().contains("private-value"));
        }
    }

    @Test
    void importRequiresOneCompleteSource() {
        for (String field : new String[]{"", "configDir = 'c'", "importDir = 't'; runtimeDir = 'r'"})
            assertThrows(Formats.Problem.class, () -> read("mode = 'IMPORT'\n" + field));
        assertThrows(Formats.Problem.class, () -> read("mode = 'NEW'; importDir = 'team'"));
    }
}
