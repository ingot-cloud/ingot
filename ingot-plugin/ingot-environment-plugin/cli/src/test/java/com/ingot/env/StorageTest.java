package com.ingot.env;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>使用合成文件验证本地权限、并发互斥、事务恢复和误删后的重建边界。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class StorageTest {
    @TempDir
    Path temp;

    private Store fixture() throws Exception {
        Path root = temp.toRealPath();
        Path group = Files.createDirectories(root.resolve("nacos/DEV_GROUP"));
        for (int i = 0; i < 13; i++) Files.writeString(group.resolve(i + ".yml"), "");
        var store = new Store(root, root.resolve("私有 目录"), "dev");
        try (var ignored = store.session(false)) {
            OS.atomic(store.path("inputs.env"), "X=old", false);
        }
        return store;
    }

    @Test
    void singleWriterAcrossThreads() throws Exception {
        var store = fixture();
        try (var ignored = store.session(false); var executor = Executors.newSingleThreadExecutor()) {
            var failure = executor.submit(() -> {
                try (var second = store.session(true)) {
                    return false;
                } catch (Problem ex) {
                    return ex.getMessage().contains("进行中");
                }
            });
            assertTrue(failure.get(10, TimeUnit.SECONDS));
        }
        try (var ignored = store.session(true)) {
            assertNotNull(OS.read(store.path("inputs.env")));
        }
    }

    private Path interrupt(Store store) throws Exception {
        String id = UUID.randomUUID().toString();
        var next = Map.of("before", "X=old", "after", "X=中文");
        var second = new TreeMap<String, Object>();
        second.put("before", null);
        second.put("after", "Y=ok");
        var changes = Map.of("inputs.env", next, "runtime/common.env", second);
        OS.atomic(store.base.resolve(".pending.json"), dump(Map.of("format", "ingot-java-1",
                "transaction", id, "changes", changes)), false);
        Path stage = store.base.resolve(".ingot-" + id + "-inputs.env");
        OS.create(stage, false);
        Files.write(stage, Arrays.copyOf("X=中文".getBytes(StandardCharsets.UTF_8), 3));
        return stage;
    }

    @Test
    void interruptedMultibyteWriteResumesOnlyOnMutation() throws Exception {
        var store = fixture();
        Path stage = interrupt(store);
        assertThrows(Problem.class, () -> store.session(true));
        assertTrue(Files.exists(stage));
        try (var ignored = store.session(false)) {
            assertEquals("X=中文", OS.read(store.path("inputs.env")));
            assertEquals("Y=ok", OS.read(store.path("runtime/common.env")));
            assertFalse(Files.exists(stage));
            assertFalse(Files.exists(store.base.resolve(".pending.json")));
            assertEquals("X=old", json(OS.read(store.base.resolve(".previous.json"))).get("inputs.env"));
        }
    }

    @Test
    void editedAfterInterruptionIsPreserved() throws Exception {
        var store = fixture();
        interrupt(store);
        Files.writeString(store.path("inputs.env"), "user edit");
        assertThrows(Problem.class, () -> store.session(false));
        assertEquals("user edit", OS.read(store.path("inputs.env")));
        assertTrue(Files.exists(store.base.resolve(".pending.json")));
    }

    @Test
    void hardLinkAndExclusiveOverwriteRejected() throws Exception {
        var store = fixture();
        Path input = store.path("inputs.env");
        assertThrows(Exception.class, () -> OS.atomic(input, "changed", false));
        Files.createLink(store.base.resolve("alias"), input);
        assertThrows(Problem.class, () -> OS.read(input));
        assertEquals("X=old", Files.readString(input));
    }

    @Test
    void commentsUnicodeAndCrlfSurviveScalarEdit() {
        String raw = "# 中文😀\r\nkey: old # keep\r\nother: unchanged\r\n";
        assertEquals(raw.replace("old", "\"new\""), replace(raw, Map.of(List.of("key"), "new")));
        assertThrows(Problem.class, () -> yaml("key: 1\nkey: 2", "test"));
        assertThrows(Problem.class, () -> json("{\"a\":1,\"a\":2}"));
    }

    @Test
    void deletedDevDirectoryReplacesOnlyMarkedIdeaFiles() throws Exception {
        var store = fixture();
        try (var ignored = store.session(false)) {
            OS.atomic(store.path("idea/Ingot_DEV_auth.xml"), "<component/>\n", true);
        }
        assertTrue(assertThrows(Problem.class, () -> store.inspect()).getMessage().contains("拒绝覆盖非托管文件"));
        try (var ignored = store.session(false)) {
            OS.atomic(store.path("idea/Ingot_DEV_auth.xml"),
                    "<component>" + Outputs.MANAGED_MARK + "</component>\n", true);
        }
        assertDoesNotThrow(() -> store.inspect());
        assertTrue(store.abandonedIdeaFiles());
        try (var ignored = store.session(false)) {
            OS.atomic(store.path("secrets.json"), "{}\n", true);
        }
        assertTrue(assertThrows(Problem.class, () -> store.inspect()).getMessage().contains("拒绝覆盖非托管文件"));
    }

    @Test
    void literalValuesRoundTrip() {
        var values = Map.of("NAME", "中 文 & <xml> # $value ! % \\ 'ok'");
        assertEquals(values, parse("\uFEFF" + env(values).replace("\n", "\r\n"), "test"));
        assertThrows(Problem.class, () -> env(Map.of("NAME", "trailing\\")));
        assertThrows(Problem.class, () -> parse("A=1\r\nA=2", "test"));
    }
}
