package com.ingot.env;

import java.nio.file.*;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证三种入口共用的目录优先级、路径隔离及声明语法。</p>
 * @author jy
 * @since 1.0.0
 */
class EnvironmentDirectoriesTest {
    @TempDir Path temp;

    @Test
    void prioritizesExplicitSelectionAndLeavesOtherEnvironmentOptional() throws Exception {
        Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
        Files.writeString(root.resolve("local.gradle"), """
                ingotRelease {
                    environments { test { directory = '../常用 TEST'; delivery { middleware = ['mysql', 'redis'] } } }
                }
                """);
        Map<String, String> vars = Map.of("INGOT_TEST_ENV_DIR", "../variable");
        assertEquals(root.resolveSibling("常用 TEST"), EnvironmentDirectories.resolve(root, "test", null, Map.of()));
        assertEquals(root.resolveSibling("variable"), EnvironmentDirectories.resolve(root, "test", null, vars));
        assertEquals(root.resolveSibling("single"), EnvironmentDirectories.resolve(root, "test", "../single", vars));
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", "", vars));
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", null, Map.of("INGOT_TEST_ENV_DIR", "")));
        assertFalse(Files.exists(root.resolveSibling("single")));
    }

    @Test
    void refusesLinkedEnvironmentDirectory() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"));
        Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
        Path link = Files.createSymbolicLink(root.resolveSibling("alias"), root);
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "prod", link.toString(), Map.of()));
    }

    @Test
    void rejectsOverlappingDirectoriesAndNonLiteralPaths() throws Exception {
        Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
        Files.writeString(root.resolve("local.gradle"), """
                ingotRelease {
                    environments { prod { directory = '../prod' } }
                    output { directory = '../publish' }
                }
                """);
        for (String path : new String[]{"../prod/customer", "../publish", "../publish/nested", "..", "services-env"})
            assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", path, Map.of()));
        Files.writeString(root.resolve("local.gradle"), "ingotRelease { environments { test { directory = readDir() } } }");
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", null, Map.of()));
        assertEquals(root.resolve("services-env/dev"), EnvironmentDirectories.resolve(root, "dev", null, Map.of()));
    }
}
