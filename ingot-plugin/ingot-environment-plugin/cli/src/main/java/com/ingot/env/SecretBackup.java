package com.ingot.env;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;
import static com.ingot.env.Store.*;

/**
 * <p>只处理已通过盘点的准备材料。明文只经过内存和 age 管道，恢复不触碰原环境。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class SecretBackup {
    static final String DIRECTORY = "directory", RECIPIENT = "recipient", PIN = "recipientDigest";
    static final String STAMP = ".secrets-backup.json";
    private static final String HEADER = "age-encryption.org/v1\n";
    private static final String ARCHIVE = "archive", DIGEST = "sha256";
    private static final String CREATED = "created", SOURCE = "source", FILES = "files";
    private static final String AGE_MODE = "PUBLIC_KEY", AGE_TOOL = "INGOT_AGE_TOOL", AGE = "ingot-age";
    private static final int MAX_BYTES = 64 * 1024 * 1024, TIMEOUT_SECONDS = 90;
    private final Store store;
    private final String env;

    SecretBackup(Store store, String env) {
        this.store = store;
        this.env = env;
    }

    private Path external(Path path) throws IOException {
        path = path.toAbsolutePath().normalize();
        OS.safe(path);
        require(!path.startsWith(store.root) && !path.startsWith(store.base), "请选择仓库和环境目录以外的路径");
        return path;
    }

    private static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static byte[] read(Path path) throws IOException {
        OS.safe(path);
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && OS.links(path) == 1
                && Files.size(path) <= MAX_BYTES, "备份或收件人文件不可用");
        return Files.readAllBytes(path);
    }

    String recipientPin(Path recipient) throws IOException {
        String value = new String(read(external(recipient)), StandardCharsets.US_ASCII).strip();
        require(value.matches("age1[a-z0-9]{58}"), "请提供单个 age X25519 收件人公钥");
        return hash(value);
    }

    void configure(Map<String, Object> settings, Path directory, Path recipient, String pin) throws IOException {
        Path folder = external(directory);
        Path key = external(recipient);
        require(!key.startsWith(folder), "收件人和备份目录应分开保管");
        require(pin.equals(recipientPin(key)), "收件人已变化，请重新核对");
        OS.directory(folder);
        OS.verify(folder);
        settings.put(DIRECTORY, folder.toString());
        settings.put(RECIPIENT, key.toString());
        settings.put(PIN, pin);
    }

    private Set<String> expected() throws IOException {
        var names = new TreeSet<>(List.of(DevSettings.FILE, MATERIAL, MANIFEST, Environment.INPUT,
                Outputs.runtimePath(Environment.COMMON)));
        SERVICES.forEach(service -> names.add(Outputs.runtimePath(service)));
        FieldKeyRings.DOMAINS.forEach(domain -> names.add(FieldKeyRings.fileName(domain)));
        for (String file : names(store.root, group(env))) names.add(Outputs.SNAPSHOT + group(env) + "/" + file);
        if (!store.dev) names.add(ComposeInput.FILE);
        return names;
    }

    private void validate(Map<String, String> files, boolean restoring) throws IOException {
        require(files.containsKey(MANIFEST) && files.containsKey(MATERIAL), "缺少备份清单或环境材料");
        var material = json(files.get(MATERIAL));
        var manifest = json(files.get(MANIFEST));
        var names = expected();
        if (map(manifest.get(FILES)).containsKey(Outputs.runtimePath(AUDIT))) names.add(Outputs.runtimePath(AUDIT));
        if (restoring && !manifest.containsKey(FieldKeyRings.BINDING)) {
            for (String domain : FieldKeyRings.DOMAINS) {
                String name = FieldKeyRings.fileName(domain);
                require(!map(manifest.get(FILES)).containsKey(name), "备份缺少字段密钥绑定");
                names.remove(name);
            }
        }
        require(names.equals(files.keySet()), "备份文件集合与当前版本不符");
        if (manifest.containsKey(FieldKeyRings.BINDING)) {
            var settings = DevSettings.parse(store.base.resolve(DevSettings.FILE), files.get(DevSettings.FILE), env);
            FieldKeyRings.inspect(files, material, settings.fieldCrypto());
            require(FieldKeyRings.binding(files, material).equals(manifest.get(FieldKeyRings.BINDING)),
                    "备份字段密钥与实例不符");
        }
        require(env.equals(material.get("env")) && Materials.identity(material).equals(manifest.get("identity")),
                "备份环境或实例不匹配");
        var hashes = strings(manifest.get(FILES));
        for (String name : files.keySet()) {
            if (!Set.of(DevSettings.FILE, MATERIAL, MANIFEST, Environment.INPUT).contains(name))
                require(hash(files.get(name)).equals(hashes.get(name)), "备份与托管清单不匹配");
        }
        require(hash(files.get(Environment.INPUT)).equals(map(manifest.get(DevSettings.STATE)).get("inputHash")),
                "备份的输入记录不匹配");
    }

    private Map<String, String> files(Path config) throws IOException {
        var result = new TreeMap<String, String>();
        var names = expected();
        if (map(store.inspect().get(FILES)).containsKey(Outputs.runtimePath(AUDIT))) names.add(Outputs.runtimePath(AUDIT));
        for (String name : names) {
            String value = OS.read(name.equals(DevSettings.FILE) ? config : store.path(name));
            require(value != null, "准备材料有缺失");
            result.put(name, value);
        }
        validate(result, false);
        return result;
    }

    private static byte[] tar(Map<String, String> files) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new TarArchiveOutputStream(buffer)) {
            for (var item : files.entrySet()) {
                byte[] data = item.getValue().getBytes(StandardCharsets.UTF_8);
                var entry = new TarArchiveEntry(item.getKey());
                entry.setSize(data.length);
                entry.setMode(0600);
                out.putArchiveEntry(entry);
                out.write(data);
                out.closeArchiveEntry();
            }
        }
        return buffer.toByteArray();
    }

    private Map<String, String> unpack(byte[] data) throws IOException {
        var result = new TreeMap<String, String>();
        var allowed = expected();
        allowed.add(Outputs.runtimePath(AUDIT));
        try (var in = new TarArchiveInputStream(new ByteArrayInputStream(data))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                String name = entry.getName();
                require(allowed.remove(name) && entry.isFile() && !entry.isSymbolicLink() && !entry.isLink()
                        && !entry.isSparse() && entry.getSize() >= 0 && entry.getSize() <= MAX_BYTES,
                        "备份包含未知路径、重复项或链接");
                result.put(name, new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        validate(result, true);
        return result;
    }

    private static byte[] age(String recipientPin, Path credential, byte[] source) throws Exception {
        require(source.length <= MAX_BYTES, "备份超出容量限制");
        boolean encrypt = recipientPin != null;
        var process = new ProcessBuilder(System.getenv().getOrDefault(AGE_TOOL, AGE),
                encrypt ? "encrypt" : "decrypt", AGE_MODE, credential.toString()).start();
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var output = executor.submit(() -> {
                try (var input = process.getInputStream()) {
                    return input.readNBytes(MAX_BYTES + 1);
                }
            });
            var writer = executor.submit(() -> {
                try (var stream = process.getOutputStream()) {
                    // 由实际打开公钥的进程回传指纹，校验通过前不发送任何明文。
                    if (encrypt) require(("READY " + recipientPin).equals(process.errorReader().readLine()),
                            "加密工具未确认指定的收件人");
                    stream.write(source);
                }
                return true;
            });
            try {
                require(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0,
                        "age 处理失败，请核对收件人、身份或密文");
                writer.get();
                byte[] result = output.get();
                require(result.length > 0 && result.length <= MAX_BYTES, "age 输出不完整或过大");
                if (encrypt) require(new String(result, 0, Math.min(HEADER.length(), result.length), StandardCharsets.US_ASCII)
                        .equals(HEADER), "加密工具未返回 age 密文");
                return result;
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }

    private Map<String, Object> receipt() throws IOException {
        String raw = OS.read(store.base.resolve(STAMP));
        return raw == null ? Map.of() : json(raw);
    }

    String latest(Path config, Map<String, Object> settings) throws Exception {
        var record = receipt();
        if (record.isEmpty()) return "尚未备份";
        var archive = external(Path.of((String) record.get(ARCHIVE)));
        if (Files.notExists(archive) || !sha(read(archive)).equals(record.get(DIGEST)))
            return "上次密文缺失或损坏，请重新备份";
        String date = Instant.parse((String) record.get(CREATED)).toString();
        if (!settings.containsKey(PIN) || !fingerprint(List.of(files(config), settings.get(PIN))).equals(record.get(SOURCE)))
            return date + "（当前材料或备份设置已变化，请重新备份）";
        return date + "（当前材料与密文摘要已核对，恢复另验）";
    }

    void save(Path config, Map<String, Object> settings, boolean auto) throws Exception {
        require(settings.containsKey(RECIPIENT), "请先通过自动化设置指定独立的备份目录和 age 公钥");
        var directory = external(Path.of((String) settings.get(DIRECTORY)));
        var recipient = external(Path.of((String) settings.get(RECIPIENT)));
        OS.verify(directory);
        var pin = settings.get(PIN);
        require(recipientPin(recipient).equals(pin),
                "备份收件人变化，请重新核对并配置");
        var data = files(config);
        String source = fingerprint(List.of(data, pin));
        var old = receipt();
        if (auto && source.equals(old.get(SOURCE))) {
            var path = external(Path.of((String) old.get(ARCHIVE)));
            if (directory.equals(path.getParent()) && Files.exists(path) && sha(read(path)).equals(old.get(DIGEST))) return;
        }
        byte[] encrypted = age((String) pin, recipient, tar(data));
        require(data.equals(files(config)), "备份期间来源发生变化，请重新盘点");
        String digest = sha(encrypted);
        var target = directory.resolve(env + "-" + UUID.randomUUID() + ".tar.age");
        var stage = directory.resolve(".pending-" + UUID.randomUUID());
        OS.create(stage, false);
        try {
            Files.write(stage, encrypted, StandardOpenOption.WRITE, StandardOpenOption.SYNC, LinkOption.NOFOLLOW_LINKS);
            OS.install(stage, target, false);
            OS.sync(directory);
        } finally {
            Files.deleteIfExists(stage);
        }
        OS.atomic(store.base.resolve(STAMP), dump(Map.of(ARCHIVE, target.toString(), DIGEST, digest,
                CREATED, Instant.now().toString(), SOURCE, source)), true);
        System.out.println("[已加密] " + target.getFileName() + "  SHA-256 " + digest + "。请独立登记并复验恢复。");
    }

    void restore(Path archive, String expectedDigest, Path identity, Path destination) throws Exception {
        var target = external(destination);
        require(Files.notExists(target, LinkOption.NOFOLLOW_LINKS), "恢复目录必须是新路径");
        byte[] data = read(external(archive));
        require(sha(data).equalsIgnoreCase(expectedDigest), "密文与独立登记的摘要不符");
        var key = external(identity);
        OS.verify(key);
        require(Files.isRegularFile(key) && OS.links(key) == 1, "恢复身份必须是独立私有文件");
        var files = unpack(age(null, key, data));
        Path stage = target.resolveSibling(".restore-" + UUID.randomUUID());
        OS.create(stage, true);
        try {
            for (var file : files.entrySet()) OS.atomic(stage.resolve(file.getKey()), file.getValue(), false);
            Files.move(stage, target);
        } finally {
            if (Files.exists(stage)) {
                try (var paths = Files.walk(stage)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                }
            }
        }
        if (!files.containsKey(FieldKeyRings.fileName(IAM)))
            System.out.println("[旧版备份] 不含字段密钥，请另行恢复原密钥环，禁止直接启动服务。");
        System.out.println("[已隔离还原] 已核对环境和托管材料。原目录、数据库、Nacos 和策略检查点均未更改。");
    }
}
