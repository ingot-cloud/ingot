package com.ingot.env;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;

/**
 * <p>在准备事务中按服务管理业务字段密钥。原始材料只写私有文件，清单和盘点只取必要元数据。</p>
 * @author jy
 * @since 1.0.0
 */
final class FieldKeyRings {
    static final String DIRECTORY = "field-keys", BINDING = "fieldBinding", REPORT = "fieldCrypto";
    static final String MOUNT = "/run/ingot/field-keys.json", HOST_DIR = "INGOT_FIELD_KEY_DIR";
    static final String SCOPE = "INGOT_FIELD_SCOPE";
    static final String DEFAULT_DIR = "/etc/ingot/field-keys";
    static final List<String> DOMAINS = List.of(IAM, MEMBER);
    private static final String ACTIVE = "active", KEYS = "keys", INDEX_ID = "indexId", INDEX_KEY = "indexKey";
    private static final String DEFAULT_SUITE = "SM4GCM", INVALID = "字段密钥格式、归属、版本或材料不匹配";
    private static final Map<String, Integer> LENGTH = Map.of(DEFAULT_SUITE, 16, "AES256GCM", 32);
    private static final int MAX_BYTES = 65536;
    private static final SecureRandom RANDOM = new SecureRandom();

    private FieldKeyRings() {}

    static String fileName(String domain) {
        return DIRECTORY + "/" + domain + ".json";
    }

    static String variable(String domain) {
        return "INGOT_" + domain.toUpperCase(Locale.ROOT) + "_FIELD_KEYS";
    }

    private static String random(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static Map<String, String> createKey(String suite) {
        require(LENGTH.containsKey(suite), "fieldCrypto.suite 只支持 SM4GCM 或 AES256GCM");
        return Map.of(SUITE, suite, "key", random(LENGTH.get(suite)));
    }

    private static String identifier(Object value) {
        require(value instanceof String id && id.matches("[A-Za-z0-9_-]{1,64}"), INVALID);
        return (String) value;
    }

    private static void unique(Object value, int size, Set<String> used) {
        require(value instanceof String, INVALID);
        try {
            byte[] decoded = Base64.getDecoder().decode((String) value);
            require(decoded.length == size && Base64.getEncoder().encodeToString(decoded).equals(value)
                    && used.add((String) value), INVALID);
        } catch (IllegalArgumentException e) {
            throw new Problem(INVALID);
        }
    }

    private static String scope(String env, String instance, DevSettings.FieldKeys settings) {
        String scope = Objects.requireNonNullElse(settings.scope(), env + ":" + instance);
        require(ENVS.contains(env) && scope.matches(env + ":[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}"), "请核对 fieldCrypto.scope 与环境实例");
        return scope;
    }

    private static Map<String, Object> parseRing(String raw, String domain, String scope, Set<String> used) {
        require(raw != null && raw.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES, "字段密钥缺失或过大，请恢复原材料");
        var ring = json(raw);
        require(ring.keySet().equals(Set.of("scope", "domain", ACTIVE, KEYS, INDEX_ID, INDEX_KEY))
                && domain.equals(ring.get("domain")) && scope.equals(ring.get("scope")), INVALID);
        identifier(ring.get(INDEX_ID));
        unique(ring.get(INDEX_KEY), 32, used);
        var keys = map(ring.get(KEYS));
        require(keys.size() <= 128 && keys.containsKey(identifier(ring.get(ACTIVE))), INVALID);
        keys.forEach((version, value) -> {
            identifier(version);
            var entry = strings(value);
            require(entry.keySet().equals(Set.of(SUITE, "key")) && LENGTH.containsKey(entry.get(SUITE)), INVALID);
            unique(entry.get("key"), LENGTH.get(entry.get(SUITE)), used);
        });
        return ring;
    }

    private static String read(Path dir, String domain) throws IOException {
        OS.safe(dir);
        require(Files.isDirectory(dir), "缺少完整字段密钥，请恢复 field-keys 或指定 fieldCrypto.sourceDir");
        OS.verify(dir);
        return readFile(dir.resolve(domain + ".json"));
    }

    private static String readFile(Path file) throws IOException {
        OS.safe(file);
        require(Files.isRegularFile(file) && Files.size(file) <= MAX_BYTES,
                "缺少完整字段密钥，请恢复 field-keys 或指定 fieldCrypto.sourceDir");
        return OS.read(file);
    }

    static void process(Contract contract, String service, Map<String, String> row) throws IOException {
        for (String domain : DOMAINS)
            require(domain.equals(service) || !row.containsKey(variable(domain)), "进程含其他服务的字段密钥路径");
        if (!DOMAINS.contains(service)) return;
        String scope = row.getOrDefault(SCOPE, contract.env + ":" + contract.ledger.get(INCARNATION));
        require(scope.matches(contract.env + ":[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}")
                && scope.equals(row.getOrDefault("INGOT_TRUST_SCOPE", scope)), INVALID);
        String location = row.get(variable(service));
        require(location != null && Path.of(location).isAbsolute(), "请提供本服务字段密钥的绝对路径");
        parseRing(readFile(Path.of(location)), service, scope, new HashSet<>());
    }

    private static String update(String raw, Map<String, Object> ring, DevSettings.FieldKeys settings,
                                 boolean prepare) {
        var keys = map(ring.get(KEYS));
        String stage = settings.stage(), active = settings.active();
        boolean changed = false;
        if (active != null && !identifier(active).equals(ring.get(ACTIVE))) {
            require(!SecretsConsole.managed(), "受管站点请通过签名策略切换字段密钥版本");
            require(prepare && keys.containsKey(active), "须先预装字段密钥并核验双读，再切换 activeVersion");
            ring.put(ACTIVE, active);
            changed = true;
        }
        if (stage != null && !keys.containsKey(identifier(stage))) {
            require(prepare && settings.suite() != null && !changed, "预装新版本请单独指定 stageVersion 和 suite 运行 Setup");
            keys.put(stage, createKey(settings.suite()));
            ring.put(KEYS, keys);
            changed = true;
        }
        if (settings.suite() != null) {
            Object target = stage == null ? ring.get(ACTIVE) : stage;
            require(settings.suite().equals(map(keys.get(target)).get(SUITE)),
                    "字段密钥套件不符，禁止原地换钥。请核对 suite 或使用新 stageVersion");
        }
        return changed ? dump(ring) : raw;
    }

    /** 同时核对历史版本和索引，避免 IMPORT 更新或接管把旧数据变成不可读。 */
    private static void preserve(Map<String, Object> old, Map<String, Object> next) {
        require(old.get(INDEX_ID).equals(next.get(INDEX_ID)) && old.get(INDEX_KEY).equals(next.get(INDEX_KEY))
                        && map(next.get(KEYS)).entrySet().containsAll(map(old.get(KEYS)).entrySet()),
                "字段索引或历史密钥发生变化，禁止替换或丢弃");
    }

    static Map<String, String> prepare(Store store, DevSettings settings, Map<String, Object> material,
                                       Map<String, Object> manifest, boolean prepare) throws IOException {
        var config = settings.fieldCrypto();
        String scope = scope((String) material.get("env"), (String) material.get(INCARNATION), config);
        require(scope.equals(System.getenv().getOrDefault("INGOT_TRUST_SCOPE", scope)),
                "字段密钥作用域与 INGOT_TRUST_SCOPE 不一致");
        boolean enrolled = manifest.containsKey(BINDING);
        boolean importing = settings.mode() == DevSettings.Mode.IMPORT;
        Path source = config.source();
        if (source == null && importing) source = settings.runtime().resolveSibling(DIRECTORY);
        if (source != null) require(!source.startsWith(store.base), "字段密钥来源必须与托管目录隔离");
        boolean generate = manifest.isEmpty() && !importing && source == null;
        require(enrolled || prepare && (generate || source != null),
                "现有环境未托管字段密钥，请通过 fieldCrypto.sourceDir 接管原文件，禁止自动补造");
        require(enrolled || config.stage() == null && config.active() == null, "请先完成字段密钥的首次准备");
        var files = new TreeMap<String, String>();
        for (String domain : DOMAINS) {
            String name = fileName(domain);
            String saved = enrolled ? read(store.base.resolve(DIRECTORY), domain) : null;
            String raw = saved;
            if (generate) {
                String suite = Objects.requireNonNullElse(config.suite(), DEFAULT_SUITE);
                raw = dump(Map.of("domain", domain, "scope", scope, ACTIVE, "d1", INDEX_ID, "i1",
                        INDEX_KEY, random(32), KEYS, Map.of("d1", createKey(suite))));
            } else if (source != null) {
                raw = read(source, domain);
            }
            var ring = parseRing(raw, domain, scope, new HashSet<>());
            if (enrolled && !raw.equals(saved)) {
                require(importing && prepare, "字段密钥来源与托管文件不一致，请核对原材料");
                preserve(parseRing(saved, domain, scope, new HashSet<>()), ring);
            }
            files.put(name, update(raw, ring, config, prepare));
        }
        return files;
    }

    /** 返回可公开盘点的用途和版本。恢复时也逐项核验，禁止输出密钥或材料摘要。 */
    static Map<String, Object> inspect(Map<String, String> files, Map<String, Object> material,
                                       DevSettings.FieldKeys settings) {
        String scope = scope((String) material.get("env"), (String) material.get(INCARNATION), settings);
        var used = new HashSet<>(strings(material.get(Materials.KEYS)).values());
        var result = new TreeMap<String, Object>();
        for (String domain : DOMAINS) {
            var ring = parseRing(files.get(fileName(domain)), domain, scope, used);
            var versions = new TreeMap<String, String>();
            map(ring.get(KEYS)).forEach((id, key) -> versions.put(id, strings(key).get(SUITE)));
            result.put(domain, Map.of("scope", scope, ACTIVE, ring.get(ACTIVE), "versions", versions,
                    INDEX_ID, ring.get(INDEX_ID), "indexSuite", "HMAC-SHA256"));
        }
        return result;
    }

    static String binding(Map<String, String> files, Map<String, Object> material) {
        var ids = new ArrayList<>(List.of(material.get(INCARNATION)));
        for (String domain : DOMAINS) {
            var ring = json(files.get(fileName(domain)));
            ids.add(List.of(domain, ring.get("scope"), ring.get(INDEX_ID), ring.get(INDEX_KEY)));
        }
        return fingerprint(ids);
    }
}
