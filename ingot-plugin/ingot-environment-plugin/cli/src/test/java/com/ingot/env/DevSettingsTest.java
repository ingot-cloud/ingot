package com.ingot.env;

import com.ingot.bootstrap.InstallScripts;
import com.ingot.declarations.Workspace;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证环境配置的声明语法、路径、模式及诊断边界。</p>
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
    void auditModeIsSharedWithDelivery() throws Exception {
        var file = root.resolve(Workspace.FILE);
        Map<String, Object> common = Map.of("ingot", Map.of("audit", Map.of("mode", Workspace.AUDIT_MODE_REFERENCE)));
        for (String mode : List.of("", "LOCAL", "OFF", "CENTRAL")) {
            String body = "mode = 'NEW'\n" + (mode.isEmpty() ? "" : "overrides { AUDIT_MODE = '" + mode + "' }");
            Files.writeString(file, "ingotEnvironment { " + body + " }");
            String actual = AuditEnvironment.mode(common, read(body).inputs());
            assertEquals(mode.isEmpty() ? "LOCAL" : mode, actual);
            assertEquals(actual, Workspace.release("dev", file).getOrDefault("auditMode", Workspace.DEFAULT_AUDIT_MODE));
            assertEquals(mode.equals("CENTRAL"), Workspace.services(actual).contains(Workspace.AUDIT));
        }
        for (String override : List.of("AUDIT_MODE = 'UNKNOWN'", "FILE__AUDIT_MODE = 'OFF'", "INGOT_AUDIT_MODE = 'OFF'")) {
            String body = "mode = 'NEW'\n overrides { " + override + " }";
            Files.writeString(file, "ingotEnvironment { " + body + " }");
            assertThrows(Formats.Problem.class, () -> read(body));
            assertThrows(IllegalArgumentException.class, () -> Workspace.release("dev", file));
        }
        assertThrows(Formats.Problem.class, () -> AuditEnvironment.mode(
                Map.of("ingot", Map.of("audit", Map.of("mode", "CENTRAL"))), Map.of("AUDIT_MODE", "CENTRAL")));
        Files.writeString(file, "ingotEnvironment { mode = 'IMPORT' }");
        assertThrows(IllegalArgumentException.class, () -> Workspace.release("dev", file));
        Files.writeString(Files.createDirectories(root.resolve("dev/runtime")).resolve("common.env"), "AUDIT_MODE=CENTRAL\n");
        assertEquals("CENTRAL", Workspace.release("dev", file).get("auditMode"));
    }

    @Test
    void databaseSelectionFollowsTheCommonMode() {
        var base = InstallScripts.DATABASES.stream().filter(s -> !s.equals("audit")).toList();
        var audit = List.of("audit");
        assertEquals(InstallScripts.DATABASES, TargetInit.databaseModules(base, "CENTRAL"));
        assertEquals(audit, TargetInit.databaseModules(audit, "CENTRAL"));
        assertEquals(List.of("iam"), TargetInit.databaseModules(List.of("iam"), "CENTRAL"));
        for (String mode : List.of("OFF", "LOCAL")) {
            assertEquals(base, TargetInit.databaseModules(base, mode));
            assertThrows(Formats.Problem.class, () -> TargetInit.databaseModules(audit, mode));
        }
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
    void literalValuesAndOverridesReachInputs() {
        var settings = read("mode = 'NEW'\nmysql { password = '中 文 $x & # \\'quoted\\' \\\\ path'; iamDatabase = 'custom_iam'; "
                + "authDatabase = 'custom_auth' }\noverrides { IAM__SERVER_PORT = 5210 }");
        assertEquals(Map.of("MYSQL_PASSWORD", "中 文 $x & # 'quoted' \\ path", "IAM__SERVER_PORT", "5210",
                "IAM_DATABASE", "custom_iam", "AUTH__MYSQL_DATABASE", "custom_auth"), settings.inputs());
        assertEquals(DevSettings.Mode.NEW, settings.mode());
    }

    @Test
    void onlyNewAndImportAreAccepted() {
        for (String mode : new String[]{"", "mode = ''", "mode = 'EXISTING'", "mode = 'new'"}) {
            var error = assertThrows(Formats.Problem.class, () -> read(mode));
            assertTrue(error.getMessage().contains("NEW") && error.getMessage().contains("IMPORT"));
        }
    }

    @Test
    void rejectsUnknownDuplicateAndDynamicSettingsWithoutEchoingValues() {
        for (String field : new String[]{
                "mode = 'IMPORT'", "idea { configurationType = 'other' }",
                "mysql { user = 'test' }", "mysql { port = 1 }; overrides { MYSQL_PORT = 2 }",
                "mysql { authDatabase = 'test' }; overrides { AUTH__MYSQL_DATABASE = 'test' }",
                "mysql { password = \"private-value-$x\" }", "mysql { password = 'private-value' + 'x' }",
                "println 'private-value'", "mysql { password = 'private-value }",
                "initialize { other = true }"}) {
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

    @Test
    void initializeSelectsDatabasesWithoutApplying() {
        var settings = read("mode = 'NEW'\ninitialize { databases = ['iam', 'auth']; nacos = true; apply = false }");
        assertEquals(List.of("iam", "auth"), settings.initialize().databases());
        assertTrue(settings.initialize().nacos());
        assertFalse(settings.initialize().ledger());
        assertFalse(settings.initialize().apply());
        assertTrue(settings.initialize().present());
        assertTrue(settings.initialize().selected());
    }

    @Test
    void releaseGroupIsValidatedButKeptOutOfRuntimeInputs() {
        String body = "mode = 'NEW'\nmysql { port = 3306 }\n";
        String release = "release { platform = 'linux/arm64'; platforms { gateway = 'linux/amd64' }; registry = 'r.example.com' }";
        assertEquals(read(body).inputs(), read(body + release).inputs());
        var test = DevSettings.parse(root.resolve(DevSettings.FILE), "ingotEnvironment {\n" + body
                + "release { delivery { services = []; middleware = ['mysql']; customer = 'a' } }\n}", "test");
        assertEquals(Map.of("MYSQL_PORT", "3306"), test.inputs());
        var declared = com.ingot.declarations.Workspace.release("test", com.ingot.declarations.LiteralDeclarations.read(
                DevSettings.FILE, "ingotEnvironment { release { delivery { services = []; middleware = ['mysql'] } } }",
                com.ingot.declarations.LiteralDeclarations.environmentGroups()));
        assertEquals(List.of(), declared.get("delivery.services"));
        assertEquals(List.of("mysql"), declared.get("delivery.middleware"));
        for (String field : new String[]{
                "release { delivery { customer = 'a' } }", "release { platform = 'windows/amd64' }",
                "release { platforms { typo = 'linux/amd64' } }", "release { other = 1 }",
                "release { basePackage = 'a.tar.gz' }", "release { registry = ['a'] }"})
            assertThrows(Formats.Problem.class, () -> read(body + field));
        assertThrows(Formats.Problem.class, () -> DevSettings.parse(root.resolve(DevSettings.FILE),
                "ingotEnvironment {\n" + body + "release { delivery { other = 1 } }\n}", "test"));
    }

    @Test
    void installAndLedgerFollowTheSelectedService() {
        var service = Map.of("MYSQL_HOST", "db-member", "MYSQL_PORT", "3336", "MYSQL_SSL", "true");
        String url = TargetInit.jdbcUrl(service, "", true);
        assertTrue(url.startsWith("jdbc:mysql://db-member:3336/?allowMultiQueries=true&"));
        assertTrue(url.endsWith("useSSL=true"));
        assertTrue(TargetInit.jdbcUrl(service, "custom_auth", false).startsWith("jdbc:mysql://db-member:3336/custom_auth?characterEncoding"));
        assertTrue(TargetInit.jdbcUrl(Map.of(), "", false).startsWith("jdbc:mysql://mysql-db:3306/"));
        assertThrows(Formats.Problem.class, () -> TargetInit.jdbcUrl(Map.of("MYSQL_SSL", "unknown"), "", true));
    }

    @Test
    void shapeIgnoresAutoIncrementValue() {
        String ddl = "CREATE TABLE t (\n  id bigint\n) ENGINE=InnoDB AUTO_INCREMENT=12 DEFAULT CHARSET=utf8mb4";
        assertEquals(DatabaseInstaller.shape(ddl), DatabaseInstaller.shape(ddl.replace("AUTO_INCREMENT=12 ", "AUTO_INCREMENT=99 ")));
        assertNotEquals(DatabaseInstaller.shape(ddl), DatabaseInstaller.shape(ddl.replace("bigint", "int")));
    }
}
