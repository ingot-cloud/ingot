package com.ingot.env;

import com.ingot.declarations.Workspace;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.ingot.env.Formats.*;

/**
 * <p>根据实际 Spring 导入和仓库模板限定每个服务可接收的变量。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class Contract {
    static final String DEV = "dev", AUTH = "auth", IAM = "iam", BFF = "bff", MEMBER = "member", GATEWAY = "gateway";
    static final String SECURITY_SERVICE = "security";
    static final String AUTH_FILE = "in-service-auth.yml", IAM_FILE = "in-service-iam.yml", CRYPTO_FILE = "in-security-crypto.yml";
    static final String RETENTION = "ingot.security.retention", AUTH_INCARNATION = "auth-incarnation";
    static final String SECURITY = "ingot.security", LEDGER = SECURITY + ".ledger", HYBRID = SECURITY + ".crypto.hybrid";
    static final String MODE = "INGOT_SECURITY_LEDGER_STORAGE_MODE", DATABASE = "IAM_DATABASE";
    static final String MYSQL_DATABASE = "MYSQL_DATABASE";
    static final String GROUP = "NACOS_GROUP", NAMESPACE = "NACOS_NAMESPACE", ADDRESS = "NACOS_SERVER_ADDR";
    static final String CURRENT_KEY = "current-key-id";
    static final String INDEX = "AUTH_LEDGER_INDEX_KEY", ENCRYPTION = "AUTH_LEDGER_ENCRYPTION_KEY_";
    static final String PRIVATE = "CRYPTO_HYBRID_PRIVATE_KEY_", PAIRS = "key-pairs", RING = "encryption-keys";
    static final String ACTIVE_KID = "active-kid", TRUSTED_ROOTS = "trusted-roots", KEY_SET = "key-set";
    static final String SUITE = "suite", PRIVATE_KEY = "private-key";
    static final String PUBLIC_KEY = "public-key", INCARNATION = "incarnation";
    static final List<String> SERVICES = Workspace.BASE_SERVICES;
    static final String AUDIT = Workspace.AUDIT;
    // SERVICES 同时定义 Auth 的调用方。独立审计只使用按来源分配的凭据。
    static final List<String> ALL_SERVICES = Workspace.SERVICES;
    final List<String> services;
    final String auditMode;
    static final Set<String> ENVS = Set.of(DEV, "test", "prod");
    static final Pattern REQUIRED = Pattern.compile("[$][{]([A-Z][A-Z0-9_]*)[}]");
    static final Pattern REFERENCE = Pattern.compile("[$][{]([A-Z][A-Z0-9_]*)(?=[:}])");
    private static final Pattern PROTECTED = Pattern.compile("PASSWORD|SECRET|ACCESS_KEY|FC1_[A-Z_]+_KEY|HMAC_KEY|CRYPTO_AES|IAM_DATABASE");
    final Path root, source;
    final String env, group, digest;
    final Map<String, String> text = new TreeMap<>(), ring = new TreeMap<>(), pairs = new TreeMap<>();
    final Map<String, Map<String, Object>> docs = new HashMap<>();
    final Map<String, List<String>> imports = new HashMap<>();
    final Map<String, Set<String>> allowed = new HashMap<>(), required = new HashMap<>();
    final Map<String, Object> ledger, hybrid;
    final Map<String, TransportSuite> suites = new TreeMap<>();
    final Set<String> keys = new TreeSet<>();

    static String group(String env) {
        return env.toUpperCase(Locale.ROOT) + "_GROUP";
    }

    static String caller(String s) {
        return s.toUpperCase(Locale.ROOT) + "_AUTHORITY_HMAC_KEY";
    }

    static String mutation(String s) {
        return s.toUpperCase(Locale.ROOT) + "_MUTATION_HMAC_KEY";
    }

    static String ref(String name) {
        return "$" + "{" + name + "}";
    }

    static String module(String s) {
        return "ingot-service/ingot-" + s + (Set.of(BFF, GATEWAY, AUDIT).contains(s) ? "" : "/ingot-" + s + "-provider");
    }

    static List<String> names(Path root, String group) throws IOException {
        try (var files = Files.list(root.resolve("nacos").resolve(group))) {
            var names = files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".yml")).sorted().toList();
            require(names.size() == 14, "仓库模板必须有 14 个 Data ID");
            return names;
        }
    }

    Contract(Path root, String env, Path source) throws IOException {
        this(root, env, source, Map.of());
    }

    Contract(Path root, String env, Path source, Map<String, String> inputs) throws IOException {
        this.root = root;
        this.env = env;
        this.source = source;
        group = group(env);
        for (String e : ENVS) require(!source.endsWith(group(e)) || env.equals(e), "快照 Group 与 --env 不符");
        var known = new HashMap<String, Set<String>>();
        for (String n : names(root, group)) {
            String raw = file(source.resolve(n));
            text.put(n, raw);
            var template = yaml(file(root.resolve("nacos").resolve(group).resolve(n)), n);
            docs.put(n, yaml(raw, n));
            fields(template, docs.get(n), n);
            known.put(n, refs(template, REFERENCE));
        }
        digest = fingerprint(text);
        ledger = map(at(docs.get(AUTH_FILE), LEDGER));
        hybrid = map(at(docs.get(CRYPTO_FILE), HYBRID));
        map(ledger.get(RING)).forEach((k, v) -> ring.put(k, variable(v, ENCRYPTION)));
        map(hybrid.get(PAIRS)).forEach((kid, value) -> {
            var pair = map(value);
            require(kid.matches("[A-Za-z0-9._-]{1,64}") && !Set.of("k-2026-07", "k-2026-08").contains(kid),
                    "请核对传输密钥 kid");
            pairs.put(kid, variable(pair.get(PRIVATE_KEY), PRIVATE));
            suites.put(kid, TransportSuite.parse(pair.get(SUITE)));
        });
        require(ring.containsKey(ledger.get(CURRENT_KEY)) && pairs.containsKey(hybrid.get(ACTIVE_KID)),
                "请核对 current-key-id、active-kid 和历史版本");
        require(ref(INDEX).equals(ledger.get("index-key")), "请核对账本索引引用");
        keys.addAll(List.of(INDEX, mutation(AUTH), mutation(IAM)));
        for (String s : SERVICES) if (!AUTH.equals(s)) keys.add(caller(s));
        for (var versions : List.of(ring, pairs))
            for (String name : versions.values())
                require(keys.add(name), "不同版本须独立引用");
        auditMode = AuditEnvironment.mode(docs.get("in-common.yml"), inputs);
        services = AuditEnvironment.services(auditMode);
        for (String s : services) profile(s, known);
        roles();
    }

    private static String variable(Object v, String prefix) {
        var m = REQUIRED.matcher(String.valueOf(v));
        require(m.matches() && m.group(1).startsWith(prefix), "请核对 " + prefix + " 引用");
        return m.group(1);
    }

    static Set<String> refs(Object obj, Pattern pattern) {
        var names = new TreeSet<String>();
        pattern.matcher(String.valueOf(obj)).results().forEach(m -> names.add(m.group(1)));
        return names;
    }

    private static void fields(Object expected, Object actual, String path) {
        if (expected instanceof String s && refs(s, REFERENCE).stream().anyMatch(n -> PROTECTED.matcher(n).find())) {
            require(s.equals(actual) || s.contains(ref(DATABASE)) && String.valueOf(actual).contains(ref(DATABASE)),
                    path + " 请保留环境引用");
        }
        if (expected instanceof Map<?, ?> && !path.endsWith("." + PAIRS) && !path.endsWith("." + RING)) {
            var value = map(actual);
            map(expected).forEach((k, v) -> {
                require(value.containsKey(k), path + "." + k + " 缺失，请对照模板合并");
                fields(v, value.get(k), path + "." + k);
            });
        }
    }

    private static List<String> expectedImports(String s) {
        var names = switch (s) {
            case AUDIT -> List.of("common");
            case "file" -> List.of("common", "bff-apps", "security-gateway", "database", "security-policy", "service-file");
            case AUTH -> List.of("common", "bff-apps", "database", "service-auth", "security-messages");
            case BFF -> List.of("common", "bff-apps", "security-crypto", "security-policy", "service-bff");
            case GATEWAY -> List.of("common", "bff-apps", "security-gateway", "service-gateway");
            case IAM, MEMBER -> List.of("common", "database", "security-crypto", "security-policy", "service-" + s);
            default -> List.of("common", "database", "security-policy", "service-" + s);
        };
        return names.stream().map(n -> "in-" + n + ".yml").toList();
    }

    private void profile(String s, Map<String, Set<String>> known) throws IOException {
        Path res = root.resolve(module(s)).resolve("src/main/resources");
        var app = yaml(file(res.resolve("application.yml")), s);
        var profile = yaml(file(res.resolve("application-" + env + ".yml")), s);
        String name = String.valueOf(at(app, "spring.application.name"));
        var list = ((List<?>) at(profile, "spring.config.import")).stream().map(Object::toString)
                .map(x -> x.split("nacos:", 2)[1].replace(ref("spring.application.name"), name)).toList();
        require(list.equals(expectedImports(s)), s + " 导入顺序变化，请核对预检");
        imports.put(s, list);
        for (String channel : List.of("config", "discovery")) {
            var nc = map(at(profile, "spring.cloud.nacos." + channel));
            require(ref(GROUP + ":" + group).equals(nc.get("group")) && ref(NAMESPACE + ":ingot").equals(nc.get("namespace")),
                    s + " 配置与发现入口不一致");
        }
        var input = new ArrayList<Object>(List.of(app, profile));
        var registered = refs(input, REFERENCE);
        for (String n : list) {
            registered.addAll(known.get(n));
            input.add(docs.get(n));
        }
        registered.addAll(keys);
        var names = refs(input, REFERENCE);
        require(registered.containsAll(names), s + " 快照含未登记变量");
        require(Collections.disjoint(names, Set.of(AuditEnvironment.IAM_KEY, AuditEnvironment.FILE_KEY)),
                "审计来源密钥不可通过公共配置分发");
        if (services.contains(AUDIT)) names.addAll(AuditEnvironment.credentials(s));
        var expected = new HashSet<String>();
        if (AUDIT.equals(s)) {
            require(Collections.disjoint(keys, names), "审计服务不接收业务身份材料");
        } else if (AUTH.equals(s)) {
            expected.addAll(keys);
            expected.removeAll(pairs.values());
        } else expected.add(caller(s));
        if (IAM.equals(s)) expected.addAll(List.of(mutation(AUTH), mutation(IAM)));
        if (Set.of(IAM, MEMBER, BFF).contains(s)) expected.addAll(pairs.values());
        var actual = new HashSet<>(names);
        actual.retainAll(keys);
        require(actual.equals(expected), s + " 材料引用与职责不符");
        if (Set.of(AUTH, IAM).contains(s)) names.add(MODE);
        allowed.put(s, names);
        required.put(s, refs(input, REQUIRED));
        if (services.contains(AUDIT)) required.get(s).addAll(AuditEnvironment.credentials(s));
        if (AUDIT.equals(s)) return;
        var security = security(s);
        if (!AUTH.equals(s))
            require(Set.of("storage-mode").containsAll(map(security.getOrDefault("ledger", Map.of())).keySet()),
                    s + " 额外账本覆盖");
        Object hybrid = at(security, "crypto.hybrid");
        if (Set.of(IAM, MEMBER, BFF).contains(s)) {
            var prefix = map(hybrid);
            require(prefix.keySet().equals(Set.of("gateway-prefix")), s + " 服务文件只允许覆盖 gateway-prefix");
            String gatewayPrefix = IAM.equals(s) ? "/iam" : MEMBER.equals(s) ? "/member" : "";
            require(gatewayPrefix.equals(prefix.get("gateway-prefix")), s + " gateway-prefix 与网关入口不符");
        } else {
            require(hybrid == null, s + " 请勿覆盖 HYBRID");
        }
    }

    private Map<String, Object> security(String s) {
        return map(at(docs.get("in-service-" + s + ".yml"), SECURITY));
    }

    private void roles() {
        var callers = map(at(security(AUTH), "session-authority.callers"));
        var others = new HashSet<>(SERVICES);
        others.remove(AUTH);
        // FILE_ENTRY 只存在于文件通道。普通 File 仍须独立通过 RESOURCE 身份校验。
        var expected = new HashSet<>(others);
        expected.add("file-entry");
        String entry = "${FILE_ENTRY_AUTHORITY_HMAC_KEY:}";
        require(callers.keySet().equals(expected)
                && "FILE_ENTRY".equals(at(callers.get("file-entry"), "role"))
                && entry.equals(at(callers.get("file-entry"), "secret"))
                && entry.equals(at(docs.get("in-service-file.yml"), "ingot.file-channel.entry-secret")),
                "请核对 Auth callers 和 File 入口身份");
        for (String s : others) {
            var client = map(security(s).get("session-authority"));
            String role = Set.of(BFF, GATEWAY).contains(s) ? s.toUpperCase(Locale.ROOT) : "RESOURCE";
            require(s.equals(client.get("client-id")) && role.equals(at(callers.get(s), "role"))
                            && ref(caller(s)).equals(client.get("client-secret")) && ref(caller(s)).equals(at(callers.get(s), "secret")),
                    s + " 身份、角色或引用与 Auth 不匹配");
        }
        Map.of(AUTH, IAM, IAM, AUTH).forEach((s, peer) -> {
            var client = map(security(s).get("mutation-peer"));
            String id = s + "-mutation";
            require(id.equals(client.get("client-id")) && ref(mutation(s)).equals(client.get("client-secret"))
                    && ref(mutation(s)).equals(at(security(peer), "mutation-peer.callers." + id)), s + " mutation-peer 不匹配");
        });
    }

    String effective(String s, String path, String fallback) {
        for (String n : imports.get(s)) {
            Object value = at(docs.get(n), path);
            if (value != null) fallback = value.toString();
        }
        return fallback;
    }
}
