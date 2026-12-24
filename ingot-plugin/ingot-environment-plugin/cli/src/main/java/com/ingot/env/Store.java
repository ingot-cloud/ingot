package com.ingot.env;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Environment.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.Outputs.*;
import static com.ingot.env.PrivateFiles.OS;

/**
 * <p>限定托管文件范围，通过私有日志恢复被中断的多文件写入。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class Store {
    static final String MATERIAL = "secrets.json", MANIFEST = ".manifest.json", PREVIOUS = ".previous.json";
    private static final String PENDING = ".pending.json", FORMAT = "ingot-java-1";
    final Path root, base, idea;
    final boolean dev;
    private final Set<String> generated = new TreeSet<>(), allowed = new TreeSet<>();

    Store(Path root, Path base, String env) throws IOException {
        this.root = root;
        this.base = base;
        idea = root.resolve(".idea/runConfigurations");
        dev = DEV.equals(env);
        generated.add(runtimePath(COMMON));
        for (String s : ALL_SERVICES) {
            generated.add(runtimePath(s));
            if (dev) generated.add(ideaPath(s));
        }
        String group = group(env);
        for (String n : names(root, group)) generated.add(SNAPSHOT + group + "/" + n);
        FieldKeyRings.DOMAINS.forEach(s -> generated.add(FieldKeyRings.fileName(s)));
        allowed.addAll(generated);
        allowed.addAll(Set.of(INPUT, MATERIAL, MANIFEST));
        if (!dev) allowed.add(ComposeInput.FILE);
    }

    Path path(String key) {
        require(allowed.contains(key), "清单含未知路径，请核对备份");
        return key.startsWith(IDEA) ? idea.resolve(key.substring(IDEA.length())) : base.resolve(key);
    }

    private void ignored() throws IOException, InterruptedException {
        if (Files.notExists(root.resolve(".git"))) return;
        var names = new TreeSet<String>();
        var paths = new ArrayList<>(List.of(base.resolve(PENDING), base.resolve(PREVIOUS),
                base.resolve(SecretsConsole.SETTINGS), base.resolve(SecretBackup.STAMP)));
        if (dev) paths.add(root.resolve("services-env").resolve(DevSettings.FILE));
        allowed.forEach(k -> paths.add(path(k)));
        for (Path p : paths) if (p.startsWith(root)) names.add(root.relativize(p).toString().replace('\\', '/'));
        if (names.isEmpty()) return;
        var git = new ProcessBuilder("git", "check-ignore", "-z", "--stdin").directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var input = git.getOutputStream()) {
            input.write((String.join("\0", names) + "\0").getBytes(StandardCharsets.UTF_8));
        }
        var result = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        require(git.waitFor() == 0 && new TreeSet<>(Arrays.asList(result.split("\0"))).equals(names),
                "托管文件必须全部被 Git 忽略且未被跟踪，请检查 .gitignore");
    }

    /**
     * 在锁内完成恢复和业务操作。检查与预览均不写入。
     */
    Closeable session(boolean readonly) throws IOException, InterruptedException {
        OS.safe(base);
        if (!readonly) OS.directory(base);
        require(Files.isDirectory(base), "请先运行 Setup 并核对 " + base);
        OS.verify(base);
        ignored();
        Closeable local = OS.lock(base, readonly);
        try {
            Closeable shared = dev ? OS.lock(root, readonly) : () -> {
            };
            try {
                String pending = OS.read(base.resolve(PENDING));
                if (pending != null) {
                    var journal = json(pending);
                    require(FORMAT.equals(journal.get("format")), "未完成写入记录的格式无法识别，请从成套备份恢复 " + base);
                    require(!readonly, "上次写入中断，请重新运行准备恢复");
                    finish(journal);
                    System.out.println("已恢复上次中断的写入。");
                }
                return () -> {
                    try {
                        shared.close();
                    } finally {
                        local.close();
                    }
                };
            } catch (IOException | RuntimeException e) {
                shared.close();
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            local.close();
            throw e;
        }
    }

    Map<String, Object> inspect() throws IOException {
        String raw = OS.read(path(MANIFEST));
        var manifest = raw == null ? Map.<String, Object>of() : json(raw);
        var previous = raw == null ? Map.<String, String>of() : strings(manifest.get("files"));
        var expected = new TreeSet<>(generated);
        if (!previous.containsKey(runtimePath(AUDIT))) expected.removeAll(Set.of(runtimePath(AUDIT), ideaPath(AUDIT)));
        if (manifest.containsKey(DevSettings.STATE)
                && DevSettings.Idea.DISABLED.name().equals(map(manifest.get(DevSettings.STATE)).get("idea")))
            expected.removeIf(k -> k.startsWith(IDEA));
        if (!dev) expected.add(ComposeInput.FILE);
        // 老清单只能通过显式接管升级。新清单缺文件不得当成旧版本重建。
        if (!manifest.containsKey(FieldKeyRings.BINDING))
            FieldKeyRings.DOMAINS.forEach(s -> expected.remove(FieldKeyRings.fileName(s)));
        // 仅接受完整的六服务 DEV 清单。缺少单个输出或出现未托管的新文件仍拒绝覆盖。
        if (dev && raw != null && !previous.containsKey(runtimePath("file"))
                && manifest.containsKey(FieldKeyRings.BINDING)) {
            expected.removeAll(Set.of(runtimePath("file"), ideaPath("file"), SNAPSHOT + "DEV_GROUP/in-service-file.yml"));
        }
        require(raw == null || previous.keySet().equals(expected), "托管清单不完整，请恢复备份");
        for (String folder : List.of(RUNTIME, "nacos", FieldKeyRings.DIRECTORY)) {
            Path dir = base.resolve(folder);
            OS.safe(dir);
            if (Files.notExists(dir)) continue;
            try (var walk = Files.walk(dir)) {
                var iterator = walk.iterator();
                while (iterator.hasNext()) {
                    Path p = iterator.next();
                    OS.safe(p);
                    OS.verify(p);
                    require(Files.isDirectory(p) || generated.contains(base.relativize(p).toString().replace('\\', '/')),
                            "输出目录有未知文件 " + p);
                }
            }
        }
        if (dev) {
            OS.safe(idea);
            if (Files.exists(idea)) OS.verify(idea);
            checkIdea(root, idea);
        }
        var inspected = new TreeSet<>(generated);
        if (!dev) inspected.add(ComposeInput.FILE);
        for (String key : inspected) {
            Path path = path(key);
            String old = OS.read(path);
            if (old == null) {
                require(!previous.containsKey(key) || !key.startsWith(FieldKeyRings.DIRECTORY + "/"),
                        "托管字段密钥缺失，请恢复成套备份");
                continue;
            }
            if (!previous.containsKey(key)) {
                require(abandonedIdea(key, old), "拒绝覆盖非托管文件 " + path);
                continue;
            }
            require(hash(old).equals(previous.get(key)), "发现手改 " + path + "，请另存或恢复上次输出");
        }
        return manifest;
    }

    /** dev 目录里的清单和密钥都已不在时，只认仍带托管标记的运行项，便于重新生成。 */
    private boolean abandonedIdea(String key, String text) {
        return key.startsWith(IDEA) && text.contains(MANAGED_MARK) && ledgerGone();
    }

    boolean abandonedIdeaFiles() throws IOException {
        if (!ledgerGone()) return false;
        for (String key : generated) {
            if (!key.startsWith(IDEA)) continue;
            String text = OS.read(path(key));
            if (text != null && text.contains(MANAGED_MARK)) return true;
        }
        return false;
    }

    private boolean ledgerGone() {
        return Files.notExists(base.resolve(MATERIAL)) && Files.notExists(base.resolve(MANIFEST))
                && Files.notExists(base.resolve(PREVIOUS)) && Files.notExists(base.resolve(PENDING));
    }

    private static boolean removable(String key) {
        return key.startsWith(IDEA) || key.equals(runtimePath(AUDIT));
    }

    void save(Map<String, String> files) throws IOException {
        var changes = new TreeMap<String, Object>();
        for (var entry : files.entrySet()) {
            Path path = path(entry.getKey());
            String old = OS.read(path);
            if (Files.exists(path.getParent())) OS.verify(path.getParent());
            if (Objects.equals(entry.getValue(), old)) continue;
            if (entry.getValue() == null) require(removable(entry.getKey()), "仅允许移除已托管运行项");
            var change = new TreeMap<String, Object>();
            change.put("before", old);
            change.put("after", entry.getValue());
            changes.put(entry.getKey(), change);
        }
        if (changes.isEmpty()) return;
        Map<String, Object> journal = Map.of("format", FORMAT, "transaction", UUID.randomUUID().toString(), "changes", changes);
        // 持有目录锁，日志使用单次重命名，避免创建硬链接后中断导致日志无法读取。
        require(Files.notExists(base.resolve(PENDING)), "请先恢复未完成的写入");
        OS.atomic(base.resolve(PENDING), dump(journal), true);
        finish(journal);
    }

    private static int priority(String key) {
        return switch (key) {
            case MATERIAL -> -2;
            case INPUT -> -1;
            case MANIFEST -> 1;
            default -> 0;
        };
    }

    private void finish(Map<String, Object> journal) throws IOException {
        String id = UUID.fromString((String) journal.get("transaction")).toString();
        var changes = map(journal.get("changes"));
        var before = new TreeMap<String, Object>();
        var stages = new HashMap<String, Path>();
        var order = changes.keySet().stream().sorted(Comparator.comparingInt(Store::priority)).toList();
        for (String key : order) {
            var change = map(changes.get(key));
            Path path = path(key), stage = path.resolveSibling(".ingot-" + id + "-" + path.getFileName());
            String next = (String) change.get("after");
            if (next != null) OS.recover(path, stage, next);
            else require(change.containsKey("after") && removable(key) && change.get("before") instanceof String,
                    "无效的运行项移除记录");
            String current = OS.read(path);
            if (next == null && current != null) {
                var tracked = strings(json(OS.read(this.path(MANIFEST))).get("files"));
                require(hash(current).equals(tracked.get(key)), "拒绝移除未托管或手改的运行项 " + path);
            }
            require(Objects.equals(current, change.get("before")) || Objects.equals(next, current), "中断后文件被修改，请核对 " + path);
            before.put(key, change.get("before"));
            stages.put(key, stage);
        }
        OS.atomic(base.resolve(PREVIOUS), dump(before), true);
        for (String key : order) {
            Path path = path(key);
            String next = (String) map(changes.get(key)).get("after");
            String current = OS.read(path);
            if (!Objects.equals(next, current)) {
                require(Objects.equals(current, before.get(key)), "文件已修改，请核对 " + path);
                if (next == null) {
                    Files.delete(path);
                    OS.sync(path.getParent());
                } else OS.write(path, next, current != null, stages.get(key));
            }
            require(Objects.equals(next, OS.read(path)), "写入未完成，请核对 " + path);
        }
        Files.delete(base.resolve(PENDING));
        OS.sync(base);
    }
}
