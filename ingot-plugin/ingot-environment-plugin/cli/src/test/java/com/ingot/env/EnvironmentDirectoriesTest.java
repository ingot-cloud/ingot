package com.ingot.env;

import java.nio.file.*;
import java.util.Map;

import com.ingot.declarations.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证环境根目录的缺省值、指定优先级、路径隔离和旧写法提示。</p>
 * @author jy
 * @since 1.0.0
 */
class EnvironmentDirectoriesTest {
    @TempDir Path temp;

    @Test
    void defaultsToSiblingRootWithFixedEnvironmentFolders() throws Exception {
        Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
        Path sibling = root.resolveSibling("ingot-env");
        assertEquals(sibling.resolve("test"), EnvironmentDirectories.resolve(root, "test", null, Map.of()));
        assertEquals(sibling.resolve("prod"), EnvironmentDirectories.resolve(root, "prod", null, Map.of()));
        assertEquals(root.resolve("services-env/dev"), EnvironmentDirectories.resolve(root, "dev", null, Map.of()));
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "dev", "../other", Map.of()));
        assertFalse(Files.exists(sibling));
    }

    @Test
    void prioritizesOptionThenVariableThenLocalFile() throws Exception {
        Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
        Files.writeString(root.resolve("local.gradle"), "ingotLocal { environmentRoot = '../常用 环境' }");
        Map<String, String> vars = Map.of(Workspace.VARIABLE, "../variable");
        assertEquals(root.resolveSibling("常用 环境").resolve("test"), EnvironmentDirectories.resolve(root, "test", null, Map.of()));
        assertEquals(root.resolveSibling("variable").resolve("prod"), EnvironmentDirectories.resolve(root, "prod", null, vars));
        assertEquals(root.resolveSibling("single").resolve("test"), EnvironmentDirectories.resolve(root, "test", "../single", vars));
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", "", vars));
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", null, Map.of(Workspace.VARIABLE, "")));
        assertFalse(Files.exists(root.resolveSibling("single")));
    }

    @Test
    void refusesLinkedEnvironmentRoot() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"));
        Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
        Path target = Files.createDirectory(root.resolveSibling("real"));
        Path link = Files.createSymbolicLink(root.resolveSibling("alias"), target);
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "prod", link.toString(), Map.of()));
    }

    @Test
    void rejectsOverlapsNonLiteralPathsAndRetiredSettings() throws Exception {
        Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
        Files.writeString(root.resolve("local.gradle"), "ingotLocal { releaseOutput = '../publish' }");
        for (String path : new String[]{"../publish", "../publish/nested", "..", "services-env", "."})
            assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", path, Map.of()));
        Files.writeString(root.resolve("local.gradle"), "ingotLocal { environmentRoot = readDir() }");
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", null, Map.of()));
        Files.writeString(root.resolve("local.gradle"), "ingotLocal { unknown = 'x' }");
        assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", null, Map.of()));
        Files.writeString(root.resolve("local.gradle"), "ingotRelease { environments { test { directory = '../old' } } }");
        var retired = assertThrows(Formats.Problem.class, () -> EnvironmentDirectories.resolve(root, "test", null, Map.of()));
        assertTrue(retired.getMessage().contains("ingotLocal.environmentRoot"));
        Files.delete(root.resolve("local.gradle"));
        var variable = assertThrows(Formats.Problem.class,
                () -> EnvironmentDirectories.resolve(root, "test", null, Map.of("INGOT_TEST_ENV_DIR", "../old")));
        assertTrue(variable.getMessage().contains(Workspace.VARIABLE));
    }
}
