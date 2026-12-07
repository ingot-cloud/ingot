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
    private final String retry;
    private final Store store;
    private final String env;

    Preparation(Store store, String env) {
        this.store = store;
        this.env = env;
        String task = "ingotSetup" + env.substring(0, 1).toUpperCase(Locale.ROOT) + env.substring(1);
        retry = "保存后运行 " + task + (store.dev ? "" : " \"-PingotEnvDir=" + store.base + "\"");
    }

    void configured(Path path, boolean checking, Map<String, String> options) throws Exception {
        String text;
        try {
            text = OS.read(path);
        } catch (Problem e) {
            throw new Problem(e.getMessage() + "。Unix 可对本人的普通配置文件执行 chmod 600 " + path);
        }
        if (text == null) {
            require(!checking, "缺少 " + path + "。" + retry);
            var manifest = store.inspect();
            require(!manifest.containsKey(STATE), "本机配置丢失，请恢复 " + path);
            String old = OS.read(store.path(INPUT));
            boolean existing = OS.read(store.path(MATERIAL)) != null;
            require(!existing || old != null, "已有材料，请恢复原 inputs.env");
            require(existing || manifest.isEmpty() && Files.notExists(store.base.resolve(PREVIOUS)),
                    "已有托管记录但缺少 secrets.json，请恢复成套备份");
            if (old == null) {
                text = file(store.root.resolve("services-env").resolve(TEMPLATE));
            } else {
                var values = Formats.parse(old, INPUT);
                values.keySet().removeIf(k -> k.startsWith("SETUP_"));
                text = migrate(values, existing ? Mode.EXISTING.name() : "");
            }
            OS.createConfig(path, text, store.base);
            if (!existing) throw new Problem("[待填写] 已创建 " + path + "。请选择 NEW 或 IMPORT 并填写接入信息，" + retry);
            System.out.println("已将已有环境接入信息迁入 " + path + "，继续复用原材料。");
        }
        System.out.println("本机配置 " + path);
        DevSettings settings;
        try {
            settings = DevSettings.parse(path, text, env);
            execute(checking ? CHECK : SETUP, options, settings);
        } catch (Problem e) {
            throw new Problem(e.getMessage() + "\n请核对 " + path + "。" + retry);
        }
        if (!checking) {
            require(text.equals(OS.read(path)), "准备期间配置已变化，请重新运行 Setup");
            execute(CHECK, options, settings);
            System.out.println("[已完成] " + env.toUpperCase(Locale.ROOT) + " 已通过本地检查，运行文件 " + store.base.resolve(RUNTIME));
            if (!store.dev) System.out.println("编排输入 " + store.base.resolve(ComposeInput.FILE));
            if (settings.idea() != Idea.DISABLED) {
                String group = settings.idea() == Idea.SPRING_BOOT ? "Spring Boot" : "Application";
                System.out.println("刷新 IDEA，选择 Ingot DEV 的六个独立运行项。Services 未显示时用 + → Run Configuration → " + group);
            }
            System.out.println("首次部署请核对数据库、账本和 13 个 Data ID " + store.base.resolve("nacos").resolve(group(env)));
        }
    }

    private void requireEmptyOutputs() {
        for (String owner : SERVICES)
            require(Files.notExists(store.base.resolve(owner + ".env")), "发现已有运行材料，请成套导入");
        for (String name : List.of(MATERIAL, MANIFEST, PREVIOUS, RUNTIME, "nacos", COMMON + ".env"))
            require(Files.notExists(store.base.resolve(name)), "已有环境请恢复或导入原材料");
    }

    void execute(String action, Map<String, String> options, DevSettings settings) throws Exception {
        boolean checking = CHECK.equals(action), configured = settings != null;
        var manifest = store.inspect();
        var previous = manifest.containsKey(STATE) ? strings(manifest.get(STATE)) : Map.<String, String>of();
        require(configured || previous.isEmpty(), "请从成套备份恢复 env.gradle，再运行 Setup");
        String original = OS.read(store.path(INPUT));
        String savedText = OS.read(store.path(MATERIAL));
        var saved = savedText == null ? new TreeMap<String, Object>() : json(savedText);
        boolean ready = savedText != null;
        require(ready || manifest.isEmpty() && Files.notExists(store.base.resolve(PREVIOUS)),
                "已有托管记录，缺少 secrets.json，请恢复成套备份");
        boolean importing = configured ? settings.mode() == Mode.IMPORT : IMPORT.equals(action);
        boolean fresh = configured && settings.mode() == Mode.NEW && !ready;
        Idea idea = configured ? settings.idea() : Idea.APPLICATION;
        require(configured || original != null, "请先 init 并填写 inputs.env");
        Map<String, String> inputs = configured ? settings.inputs() : Formats.parse(original, INPUT);
        Path folder = options.containsKey(FROM) ? absolute(options.get(FROM)) : null;
        String selected = options.getOrDefault(CONFIG, (String) saved.get(SOURCE));
        if (configured) {
            boolean provision = settings.mode() == Mode.NEW && settings.config() != null
                    && Boolean.TRUE.equals(saved.get("provision")) && manifest.isEmpty();
            checkOwnership(settings, previous, original, ready, checking, provision);
            if (importing) {
                folder = settings.runtime();
                selected = settings.config().toString();
            } else if (fresh) {
                require(settings.config() == null, "指定 configDir 预制时请成套提供 secrets.json");
                requireEmptyOutputs();
                selected = store.root.resolve("nacos").resolve(group(env)).toString();
            } else if (settings.config() != null) {
                require(settings.mode() == Mode.NEW && Boolean.TRUE.equals(saved.get("provision")), "初装快照需要完整的预制材料");
                selected = settings.config().toString();
            } else require(ready, "EXISTING 需要已有托管材料，请核对目录或恢复备份");
        }
        require(selected != null, "缺少来源，请先准备环境或恢复原材料");
        Path source = absolute(selected).toRealPath();
        require(!source.startsWith(store.base.resolve(RUNTIME)) && !source.startsWith(store.base.resolve("nacos")),
                "请使用独立基础快照");
        var c = new Contract(store.root, env, source);
        var environment = new Environment(c);
        if (!configured && ready && (!options.containsKey(CONFIG) || checking) && saved.containsKey(DIGEST))
            require(c.digest.equals(saved.get(DIGEST)) && source.toString().equals(saved.get(SOURCE)),
                    "基础快照变化，请显式 prepare --config-dir 核对");
        Environment.Imported imported = null;
        Map<String, Object> material;
        if (importing) {
            folder = folder.toRealPath();
            require(!folder.startsWith(store.base) && !store.base.startsWith(folder), "运行来源必须与托管目录隔离");
            imported = environment.merge(folder, inputs, configured);
            inputs = imported.inputs();
            material = imported.material();
            require(!ready || identity(saved).equals(identity(material)), "导入与已保存实例、版本或材料冲突");
        } else if (fresh) {
            environment.expand(inputs).forEach((s, row) -> environment.validate(s, row, true));
            material = generate(c);
        } else {
            require(ready, "缺 secrets.json，请恢复原材料");
            material = saved;
        }
        require(manifest.isEmpty() || identity(material).equals(manifest.get(IDENTITY)), "与已准备实例或材料冲突");
        var next = new TreeMap<String, Object>();
        String inputText = null;
        if (configured) {
            inputText = env(inputs);
            require(Formats.parse(inputText, INPUT).equals(inputs), "接入值不能无损生成 inputs.env");
            next.put(STATE, sourceState(settings, previous, saved, c, folder, imported, inputText));
        }
        material.put(SOURCE, source.toString());
        material.put(DIGEST, c.digest);
        var snapshot = render(c, material);
        var keys = strings(material.get(KEYS));
        var rows = environment.expand(inputs);
        rows.forEach((s, row) -> {
            keys.forEach((k, v) -> {
                if (c.allowed.get(s).contains(k)) row.put(k, v);
            });
            environment.validate(s, row, false);
        });
        var files = Outputs.build(c, snapshot, rows, idea);
        if (configured && !store.dev)
            files.put(ComposeInput.FILE, ComposeInput.render(store.root, settings.compose(), rows.get(IAM).get(DATABASE)));
        if (checking) {
            require(!manifest.isEmpty(), "尚未生成托管输出，请先运行 Setup");
            if (configured) require(inputText.equals(original) && next.get(STATE).equals(previous),
                    "env.gradle 与本机输出不一致，请重新运行 Setup");
            for (var e : files.entrySet())
                require(e.getValue().equals(OS.read(store.path(e.getKey()))), e.getKey() + " 缺失或已过期，请重新准备");
            if (options.containsKey(COMPOSE)) environment.compose(store.base, absolute(options.get(COMPOSE)), rows);
            System.out.println("[检查通过] 输入与实际文件一致。" + STATUS);
            return;
        }
        var updates = new TreeMap<String, String>();
        updates.put(MATERIAL, dump(material));
        if (configured) updates.put(INPUT, inputText);
        else if (imported != null) {
            System.out.println("已核对运行来源 " + folder + " 基础快照 " + source + " 目标 " + store.base + " " + c.group);
            if (options.containsKey(PREVIEW)) {
                System.out.println("只读预览，未写入。" + STATUS);
                return;
            }
            if (!Formats.parse(original, INPUT).equals(inputs)) updates.put(INPUT, env(inputs));
            store.save(updates);
            System.out.println("已保存接入和稳定材料，请继续 prepare。" + STATUS);
            return;
        }
        var hashes = new TreeMap<String, String>();
        files.forEach((k, v) -> hashes.put(k, hash(v)));
        updates.putAll(files);
        if (idea == Idea.DISABLED && manifest.containsKey(FILES))
            strings(manifest.get(FILES)).keySet().stream().filter(k -> k.startsWith(Outputs.IDEA))
                    .forEach(k -> updates.put(k, null));
        next.put(IDENTITY, identity(material));
        next.put(FILES, hashes);
        updates.put(MANIFEST, dump(next));
        store.save(updates);
        if (!configured) System.out.println("本地文件、变量和配对检查通过。运行文件 " + store.base.resolve(RUNTIME)
                + "。请核对 13 个 Data ID " + store.base.resolve("nacos").resolve(c.group) + "。" + STATUS);
    }

    private static void checkOwnership(DevSettings settings, Map<String, String> previous, String original,
                                       boolean ready, boolean checking, boolean provision) {
        require(!checking || !previous.isEmpty(), "本机配置尚未应用，请先运行 Setup");
        if (!previous.isEmpty()) {
            require(ready, "已托管环境缺少材料，请恢复备份");
            require(settings.mode().name().equals(previous.get(MODE_KEY)), "拒绝切换已托管模式，请恢复原模式或使用独立检出");
            require(original == null || hash(original).equals(previous.get(INPUT_HASH)),
                    "生成的 inputs.env 被手改。请将改动移至 env.gradle，备份并移走手改文件后重新运行 Setup");
        } else {
            if (ready && !provision) require(settings.mode() == Mode.EXISTING && original != null,
                    "已有材料请使用 EXISTING 复用并保留原输入，禁止切换来源");
            if (original != null) {
                var old = nonBlank(Formats.parse(original, INPUT));
                old.keySet().removeIf(k -> k.startsWith("SETUP_"));
                var incoming = nonBlank(settings.inputs());
                require(ready ? old.equals(incoming) : incoming.entrySet().containsAll(old.entrySet()),
                        "首次接管须保留已有 inputs.env 的非空值，请先迁移原值");
            }
        }
    }

    private Map<String, String> sourceState(DevSettings settings, Map<String, String> previous,
                                            Map<String, Object> saved, Contract c, Path folder,
                                            Environment.Imported imported, String inputText) {
        Path source = c.source;
        String origin = fingerprint(List.of(source.toString(), Objects.toString(folder, "")));
        String content = fingerprint(List.of(store.base.toString(), origin, c.digest,
                imported == null ? "" : imported.sourceDigest()));
        boolean hasRecordedSource = saved.containsKey(SOURCE) || saved.containsKey(DIGEST);
        boolean changed = previous.isEmpty()
                ? hasRecordedSource && (!c.digest.equals(saved.get(DIGEST)) || !source.toString().equals(saved.get(SOURCE)))
                : !content.equals(previous.get(CONTENT));
        if (changed && !content.equals(settings.confirmSource()))
            throw new Problem("[待确认] 来源内容变化，尚未更新。请核对 " + source
                    + (folder == null ? "" : " 和 " + folder)
                    + "，确认后在 ingotEnvironment 中填写 confirmSource = '" + content + "'。");
        return Map.of(MODE_KEY, settings.mode().name(), ORIGIN, origin, CONTENT, content,
                INPUT_HASH, hash(inputText), IDEA_TYPE, settings.idea().name());
    }

    private static Map<String, String> nonBlank(Map<String, String> values) {
        var result = new TreeMap<>(values);
        result.values().removeIf(String::isEmpty);
        return result;
    }
}
