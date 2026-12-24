package com.ingot.env;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.DevSettings.*;
import static com.ingot.env.Environment.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.Main.*;
import static com.ingot.env.Materials.*;
import static com.ingot.env.PrivateFiles.OS;
import static com.ingot.env.Store.*;

/**
 * <p>在目录锁内核对来源和已有清单。输入、材料、运行文件和清单通过同一事务更新。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class Preparation {
    private static final String IDENTITY = "identity", FILES = "files", ORIGIN = "origin", CONTENT = "content";
    private static final String INPUT_HASH = "inputHash", MODE_KEY = "mode", IDEA_TYPE = "idea";
    /**
     * <p>区分本地写入、一致性检查和检查后的脱敏输出。只有准备与显式续签可以保存文件。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    private enum Operation { PREPARE, CHECK, INVENTORY, RENEW }

    private boolean renewed;
    private final String retry;
    private final Store store;
    private final String env;

    Preparation(Store store, String env) {
        this.store = store;
        this.env = env;
        String task = "ingotSetup" + env.substring(0, 1).toUpperCase(Locale.ROOT) + env.substring(1);
        retry = "保存后运行 " + task + (store.dev ? "" : " \"-PingotEnvRoot=" + store.base.getParent() + "\"");
    }

    DevSettings configured(Path path, boolean checking, Map<String, String> options) throws Exception {
        String text;
        try {
            text = OS.read(path);
        } catch (Problem e) {
            throw new Problem(e.getMessage() + "。Unix 可对本人的普通配置文件执行 chmod 600 " + path);
        }
        if (text == null) {
            require(!checking, "缺少 " + path + "。" + retry);
            require(store.inspect().isEmpty() && OS.read(store.path(MATERIAL)) == null
                    && Files.notExists(store.base.resolve(PREVIOUS)), "已有环境材料但本机配置丢失，请从成套备份恢复 " + path);
            OS.createConfig(path, file(store.root.resolve("services-env").resolve(TEMPLATE)), store.base);
            throw new Problem("[待填写] 已创建 " + path + "。请选择 NEW 或 IMPORT 并填写接入信息，" + retry);
        }
        System.out.println("本机配置 " + path);
        DevSettings settings;
        try {
            settings = DevSettings.parse(path, text, env);
            execute(checking ? Operation.CHECK : Operation.PREPARE, options, settings);
        } catch (Problem e) {
            throw new Problem(e.getMessage() + "\n请核对 " + path + "。" + retry);
        }
        if (!checking) {
            require(text.equals(OS.read(path)), "准备期间配置已变化，请重新运行 Setup");
            execute(Operation.CHECK, options, settings);
            System.out.println("[已完成] " + env.toUpperCase(Locale.ROOT) + " 已通过本地检查，运行文件 " + store.base.resolve(RUNTIME));
            if (!store.dev) System.out.println("编排输入 " + store.base.resolve(ComposeInput.FILE));
            if (settings.idea() != Idea.DISABLED) {
                String group = settings.idea() == Idea.SPRING_BOOT ? "Spring Boot" : "Application";
                System.out.println("刷新 IDEA，选择 Ingot DEV 的对应运行项。Services 未显示时用 + → Run Configuration → " + group);
            }
            System.out.println("首次部署请核对数据库、账本和 14 个 Data ID " + store.base.resolve("nacos").resolve(group(env)));
        }
        return settings;
    }

    private void requireEmptyOutputs() {
        for (String owner : ALL_SERVICES)
            require(Files.notExists(store.base.resolve(owner + ".env")), "发现已有运行材料，请成套导入");
        for (String name : List.of(MATERIAL, MANIFEST, PREVIOUS, RUNTIME, "nacos", FieldKeyRings.DIRECTORY, COMMON + ".env"))
            require(Files.notExists(store.base.resolve(name)), "已有环境请恢复或导入原材料");
    }

    boolean renewed() {
        return renewed;
    }

    /** 显式续签不触发初始化、远端发布或环境切换。 */
    void renew(Path path) throws Exception {
        var settings = DevSettings.parse(path, OS.read(path), env);
        execute(Operation.RENEW, Map.of(), settings);
        execute(Operation.INVENTORY, Map.of(), settings);
    }

    String inventory(Path path) throws Exception {
        String text = OS.read(path);
        require(text != null, "缺少环境配置");
        return execute(Operation.INVENTORY, Map.of(), DevSettings.parse(path, text, env));
    }

    private String execute(Operation action, Map<String, String> options, DevSettings settings) throws Exception {
        boolean inventory = action == Operation.INVENTORY;
        boolean checking = action == Operation.CHECK || inventory;
        boolean manual = action == Operation.RENEW;
        var manifest = store.inspect();
        require(manifest.isEmpty() || manifest.containsKey(STATE), "托管清单缺少配置记录，请从成套备份恢复");
        var previous = manifest.isEmpty() ? Map.<String, String>of() : strings(manifest.get(STATE));
        String savedText = OS.read(store.path(MATERIAL));
        var saved = savedText == null ? new TreeMap<String, Object>() : json(savedText);
        boolean ready = savedText != null;
        require(ready || manifest.isEmpty() && Files.notExists(store.base.resolve(PREVIOUS)),
                "已有托管记录，缺少 secrets.json，请恢复成套备份");
        // 没有托管清单时，目录里残留的 inputs.env 不作为输入来源，本次直接重写。
        String original = previous.isEmpty() ? null : OS.read(store.path(INPUT));
        boolean importing = settings.mode() == Mode.IMPORT;
        boolean fresh = settings.mode() == Mode.NEW && !ready;
        boolean provision = settings.mode() == Mode.NEW && settings.config() != null
                && Boolean.TRUE.equals(saved.get("provision")) && manifest.isEmpty();
        if (manual) require(ready && !previous.isEmpty() && SecretsConsole.personal(store, settings),
                "只能为本人独立准备的非受管 DEV 续签");
        checkOwnership(settings, previous, original, ready, checking, provision);
        Map<String, String> inputs = settings.inputs();
        Path folder = null;
        String selected = options.getOrDefault(CONFIG, (String) saved.get(SOURCE));
        if (importing) {
            folder = settings.runtime();
            selected = settings.config().toString();
        } else if (fresh) {
            require(settings.config() == null, "指定 configDir 预制时请成套提供 secrets.json");
            requireEmptyOutputs();
            if (!checking && store.abandonedIdeaFiles())
                System.out.println("dev 目录中已没有托管清单和 secrets.json。将生成新的实例密钥，并覆盖仍带托管标记的 IDEA 运行项。原运行项中的旧密钥不会保留。");
            selected = store.root.resolve("nacos").resolve(group(env)).toString();
        } else if (settings.config() != null) {
            require(Boolean.TRUE.equals(saved.get("provision")), "初装快照需要完整的预制材料");
            selected = settings.config().toString();
        }
        require(selected != null, "缺少来源，请先准备环境或恢复原材料");
        Path source = absolute(selected).toRealPath();
        require(!source.startsWith(store.base.resolve(RUNTIME)) && !source.startsWith(store.base.resolve("nacos")),
                "请使用独立基础快照");
        inputs = new TreeMap<>(inputs);
        if (importing) {
            var common = parse(file(folder.resolve(COMMON + ".env")), COMMON);
            if (common.containsKey(AuditEnvironment.MODE))
                inputs.putIfAbsent(AuditEnvironment.MODE, common.get(AuditEnvironment.MODE));
        }
        var c = new Contract(store.root, env, source, inputs);
        var environment = new Environment(c);
        Environment.Imported imported = null;
        if (importing) {
            folder = folder.toRealPath();
            require(!folder.startsWith(store.base) && !store.base.startsWith(folder), "运行来源必须与托管目录隔离");
            String scope = Objects.requireNonNullElse(settings.fieldCrypto().scope(), env + ":" + c.ledger.get(INCARNATION));
            imported = environment.merge(folder, inputs, inventory, scope);
            inputs = imported.inputs();
        }
        inputs = environment.databaseInputs(inputs, original, settings.mode() == Mode.NEW && previous.isEmpty());
        Map<String, Object> material;
        if (imported != null) {
            material = imported.material();
            require(!ready || identity(saved).equals(identity(material)), "导入与已保存实例、版本或材料冲突");
        } else if (fresh) {
            environment.expand(inputs).forEach((s, row) -> environment.validate(s, row, true));
            material = generate(c);
        } else material = saved;
        require(manifest.isEmpty() || identity(material).equals(manifest.get(IDENTITY)), "与已准备实例或材料冲突");
        if (store.dev && !manifest.isEmpty() && !strings(manifest.get(FILES)).containsKey(Outputs.runtimePath("file"))) {
            require(action == Operation.PREPARE && settings.mode() == Mode.NEW && Boolean.TRUE.equals(material.get("generated")),
                    "六服务 DEV 请先备份并通过 Setup 增补 File，导入实例须提供配套材料");
            var keys = new TreeMap<>(strings(material.get(KEYS)));
            var expected = new TreeSet<>(c.keys);
            expected.remove(caller("file"));
            require(keys.keySet().equals(expected), "六服务 DEV 材料与旧清单不符");
            byte[] secret = new byte[32];
            new java.security.SecureRandom().nextBytes(secret);
            keys.put(caller("file"), Base64.getEncoder().encodeToString(secret));
            material.put(KEYS, keys);
        }
        AuditEnvironment.prepare(c, inputs, material, !checking && !importing);
        var next = new TreeMap<String, Object>();
        String inputText = env(inputs);
        require(Formats.parse(inputText, INPUT).equals(inputs), "接入值不能无损生成 inputs.env");
        var fields = FieldKeyRings.prepare(store, settings, material, manifest, action == Operation.PREPARE);
        var fieldReport = FieldKeyRings.inspect(fields, material, settings.fieldCrypto());
        String binding = FieldKeyRings.binding(fields, material);
        require(binding.equals(manifest.getOrDefault(FieldKeyRings.BINDING, binding)), "字段密钥绑定与实例不符");
        next.put(FieldKeyRings.BINDING, binding);
        String importedDigest = imported == null ? "" : fingerprint(List.of(imported.sourceDigest(), fields));
        next.put(STATE, sourceState(settings, previous, c, folder, importedDigest, inputText));
        material.put(SOURCE, source.toString());
        material.put(DIGEST, c.digest);
        if (!checking && ready && !previous.isEmpty() && SecretsConsole.personal(store, settings)
                && (manual || SecretsConsole.autoRenew(store, material))) {
            if (manual) require(inputText.equals(original) && next.get(STATE).equals(previous),
                    "本机配置或来源已变化，请先核对 Setup");
            renewed = Materials.renew(c, material, OS.read(store.path(Outputs.SNAPSHOT + c.group + "/" + CRYPTO_FILE)), manual);
        }
        var snapshot = render(c, material);
        var keys = strings(material.get(KEYS));
        var rows = environment.expand(inputs);
        if (c.services.contains(AUDIT)) {
            var credentials = strings(material.get(AUDIT));
            rows.forEach((s, row) -> AuditEnvironment.credentials(s).forEach(k -> row.put(k, credentials.get(k))));
        }
        rows.forEach((s, row) -> {
            keys.forEach((k, v) -> {
                if (c.allowed.get(s).contains(k)) row.put(k, v);
            });
            environment.validate(s, row, false);
        });
        for (String domain : FieldKeyRings.DOMAINS) {
            String location = store.dev ? store.path(FieldKeyRings.fileName(domain)).toString() : FieldKeyRings.MOUNT;
            rows.get(domain).put(FieldKeyRings.variable(domain), location);
            rows.get(domain).put(FieldKeyRings.SCOPE, (String) map(fieldReport.get(domain)).get("scope"));
        }
        var files = Outputs.build(c, snapshot, rows, settings.idea());
        files.putAll(fields);
        if (!store.dev)
            files.put(ComposeInput.FILE, ComposeInput.render(store.root, settings.compose(), rows.get(IAM).get(DATABASE)));
        if (checking) {
            require(inputText.equals(original) && next.get(STATE).equals(previous),
                    "env.gradle 与本机输出不一致，请重新运行 Setup");
            for (var e : files.entrySet())
                require(e.getValue().equals(OS.read(store.path(e.getKey()))), e.getKey() + " 缺失或已过期，请重新准备");
            if (options.containsKey(COMPOSE)) environment.compose(store.base, absolute(options.get(COMPOSE)), rows);
            if (inventory) return SecretInventory.report(c, snapshot, material, rows, settings, fieldReport);
            System.out.println("[检查通过] 输入与实际文件一致。" + STATUS);
            return "";
        }
        if (renewed) SecretInventory.report(c, snapshot, material, rows, settings, fieldReport);
        var updates = new TreeMap<String, String>();
        updates.put(MATERIAL, dump(material));
        updates.put(INPUT, inputText);
        var hashes = new TreeMap<String, String>();
        files.forEach((k, v) -> hashes.put(k, hash(v)));
        updates.putAll(files);
        if (manifest.containsKey(FILES))
            strings(manifest.get(FILES)).keySet().stream().filter(k -> !files.containsKey(k)
                            && (k.startsWith(Outputs.IDEA) || k.equals(Outputs.runtimePath(AUDIT))))
                    .forEach(k -> updates.put(k, null));
        next.put(IDENTITY, identity(material));
        next.put(FILES, hashes);
        updates.put(MANIFEST, dump(next));
        store.save(updates);
        return "";
    }

    private static void checkOwnership(DevSettings settings, Map<String, String> previous, String original,
                                       boolean ready, boolean checking, boolean provision) {
        require(!checking || !previous.isEmpty(), "本机配置尚未应用，请先运行 Setup");
        if (previous.isEmpty()) {
            // 只有带 provision 标记的预制材料可以先于清单存在。其余情况说明清单已丢失，不在其上另起一套。
            require(!ready || provision, "已有 secrets.json 但没有托管清单，请从成套备份恢复");
            return;
        }
        require(settings.mode().name().equals(previous.get(MODE_KEY)), "拒绝切换已托管模式，请恢复原模式或使用独立检出");
        require(original == null || hash(original).equals(previous.get(INPUT_HASH)),
                "生成的 inputs.env 被手改。请将改动移至 env.gradle，备份并移走手改文件后重新运行 Setup");
    }

    private Map<String, String> sourceState(DevSettings settings, Map<String, String> previous, Contract c, Path folder,
                                            String importedDigest, String inputText) {
        Path source = c.source;
        String origin = fingerprint(List.of(source.toString(), Objects.toString(folder, "")));
        String content = fingerprint(List.of(store.base.toString(), origin, c.digest, importedDigest));
        boolean changed = !previous.isEmpty() && !content.equals(previous.get(CONTENT));
        if (changed && !content.equals(settings.confirmSource()))
            throw new Problem("[待确认] 来源内容变化，尚未更新。请核对 " + source
                    + (folder == null ? "" : " 和 " + folder)
                    + "，确认后在 ingotEnvironment 中填写 confirmSource = '" + content + "'。");
        return Map.of(MODE_KEY, settings.mode().name(), ORIGIN, origin, CONTENT, content,
                INPUT_HASH, hash(inputText), IDEA_TYPE, settings.idea().name());
    }
}
