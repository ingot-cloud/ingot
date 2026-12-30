package com.ingot.env;

import com.ingot.declarations.Workspace;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;

/**
 * <p>合并普通接入值和服务覆盖，检查实际消费条件与部署插值。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class Environment {
    private static final String DEFAULT_IAM_DATABASE = "ingot_iam";
    static final String COMMON = "common", INPUT = "inputs.env", RUNTIME = "runtime";
    private static final String DRUID = "DRUID_STAT_VIEW_ENABLED", DIRECTORY = "INGOT_SERVICE_ENV_DIR";
    private static final Pattern JVM = Pattern.compile("-D([\\w.-]+)=([^\\s]+)");
    private static final String PASSWORD_STORAGE = "INGOT_PASSWORD_STORAGE";
    private final Contract c;

    Environment(Contract contract) {
        c = contract;
    }

    static String scopedInput(String service, String variable) {
        return service.toUpperCase(Locale.ROOT) + "__" + variable;
    }

    Map<String, String> databaseInputs(Map<String, String> requested, String previous, boolean newInstance) {
        var inputs = new TreeMap<>(requested);
        var old = previous == null ? Map.<String, String>of() : parse(previous, INPUT);
        if (old.containsKey(AuditEnvironment.DATABASE))
            inputs.putIfAbsent(AuditEnvironment.DATABASE, old.get(AuditEnvironment.DATABASE));
        for (String service : List.of(AUTH, IAM, MEMBER, SECURITY_SERVICE, "file")) {
            boolean iam = IAM.equals(service);
            String key = iam ? DATABASE : MYSQL_DATABASE;
            String scoped = scopedInput(service, key);
            if (!c.allowed.get(service).contains(key) || inputs.containsKey(scoped)
                    || !inputs.getOrDefault(key, "").isEmpty()) continue;
            String previousValue = old.getOrDefault(scoped, old.getOrDefault(key, ""));
            if (!previousValue.isEmpty()) {
                inputs.put(iam && !old.containsKey(scoped) ? key : scoped, previousValue);
            } else if (iam && newInstance) {
                inputs.put(DATABASE, DEFAULT_IAM_DATABASE);
            }
        }
        return inputs;
    }

    Map<String, Map<String, String>> assign(Map<String, String> inputs) {
        var rows = new TreeMap<String, Map<String, String>>();
        c.services.forEach(s -> rows.put(s, new TreeMap<>()));
        for (boolean scoped : List.of(false, true))
            for (var entry : inputs.entrySet()) {
                String key = entry.getKey(), value = entry.getValue();
                int cut = key.lastIndexOf("__");
                if ((cut >= 0) != scoped) continue;
                String name = scoped ? key.substring(cut + 2) : key;
                // 暂停集中模式时保留可选地址和库名，不把它们写进业务进程。
                if (!scoped && !c.services.contains(AUDIT)
                        && Set.of(AuditEnvironment.DATABASE, "AUDIT_BIND").contains(name)) continue;
                var targets = c.services.stream().filter(s -> c.allowed.get(s).contains(name)
                        && (!scoped || key.substring(0, cut).equals(s.toUpperCase(Locale.ROOT)))).toList();
                require(!targets.isEmpty() && !c.keys.contains(name) && !(scoped && Set.of(GROUP, NAMESPACE).contains(name)),
                        INPUT + " " + key + " 未登记或不允许覆盖");
                require(!PLACEHOLDER.matcher(value).find() && (!scoped || !value.isEmpty()), key + " 请填写或删除占位");
                if (!value.isEmpty()) targets.forEach(s -> rows.get(s).put(name, value));
            }
        return rows;
    }

    private Map<String, Boolean> conditions(String s, Map<String, String> row) {
        String enabled = c.effective(s, "spring.datasource.druid.stat-view-servlet.enabled", "false");
        if (enabled.matches("(?i)[$][{]DRUID_STAT_VIEW_ENABLED:(true|false)[}]"))
            enabled = row.getOrDefault(DRUID, enabled.substring(enabled.indexOf(':') + 1, enabled.length() - 1));
        else require(!row.containsKey(DRUID), DRUID + " 未被实际开关引用");
        require(enabled.matches("(?i)true|false"), DRUID + " 只能为 true 或 false");
        boolean druid = Boolean.parseBoolean(enabled);
        String policy = c.effective(s, "ingot.security.credential.policy.initialPassword.generation", "RANDOM");
        require(policy.matches("(?i)RANDOM|FIXED"), "请核对 initialPassword.generation");
        return Map.of("DRUID_USERNAME", druid, "DRUID_PASSWORD", druid, "INITIAL_PASSWORD_FIXED_VALUE", "FIXED".equalsIgnoreCase(policy));
    }

    Map<String, Map<String, String>> expand(Map<String, String> inputs) {
        var rows = assign(inputs);
        rows.forEach((s, row) -> {
            conditions(s, row).forEach((k, active) -> {
                if (!active) row.remove(k);
            });
            if (!Workspace.DEFAULT_AUDIT_MODE.equals(c.auditMode)) row.put(AuditEnvironment.MODE, c.auditMode);
            if (!DEV.equals(c.env) && c.services.contains(AUDIT)) {
                row.putIfAbsent("AUDIT_ENDPOINT", "http://ingot-audit:5600");
                if (AUDIT.equals(s)) row.putIfAbsent("MYSQL_HOST", "mysql-db");
            }
            row.putIfAbsent(GROUP, c.group);
            row.putIfAbsent(NAMESPACE, "ingot");
            if (DEV.equals(c.env)) row.putIfAbsent(ADDRESS, "localhost:8848,localhost:18848,localhost:28848");
        });
        return rows;
    }

    private void passwordStorage(String service, Map<String, String> row) {
        String configured = c.effective(service, "ingot.security.password-storage", "");
        boolean variable = "${INGOT_PASSWORD_STORAGE:TARGET}".equals(configured);
        require(variable || !row.containsKey(PASSWORD_STORAGE), service + " password-storage 未引用环境变量");
        String mode = variable ? row.getOrDefault(PASSWORD_STORAGE, "TARGET") : configured;
        require("TARGET".equals(mode), service + " password-storage 仅支持 TARGET");
    }

    private int groupLimit(Map<String, String> row, String kind, String fallback) {
        String name = "group-" + kind + "-concurrency";
        String key = "INGOT_IAM_" + name.toUpperCase(Locale.ROOT).replace('-', '_');
        String value = c.effective(IAM, "ingot.iam." + name, fallback);
        if (("${" + key + ":" + fallback + "}").equals(value)) value = row.getOrDefault(key, fallback);
        else require(!row.containsKey(key), name + " 未引用环境变量");
        require(value.matches("[1-9]|1[0-2]"), name + " 必须为 1 到 12 的整数");
        return Integer.parseInt(value);
    }

    void validate(String s, Map<String, String> row, boolean beforeGeneration) {
        if (AUTH.equals(s) || IAM.equals(s)) passwordStorage(s, row);
        if (AUTH.equals(s)) {
            String key = "INGOT_LEDGER_PROJECTION_WRITES_ENABLED";
            String writes = c.effective(AUTH, LEDGER + ".projection-writes-enabled", "false");
            if ("${INGOT_LEDGER_PROJECTION_WRITES_ENABLED:false}".equals(writes))
                writes = row.getOrDefault(key, "false");
            else require(!row.containsKey(key), "projection-writes-enabled 未引用环境变量");
            require("false".equalsIgnoreCase(writes), "projection-writes-enabled 仅支持 false");
        }
        if (IAM.equals(s)) require(groupLimit(row, "search", "6") <= groupLimit(row, "filter", "12"),
                "group-search-concurrency 不能超过 group-filter-concurrency");
        var names = new TreeSet<>(c.required.get(s));
        names.addAll(List.of(ADDRESS, "NACOS_USERNAME", "NACOS_PASSWORD"));
        conditions(s, row).forEach((k, on) -> {
            if (on) names.add(k);
        });
        if (beforeGeneration) {
            names.removeAll(c.keys);
            names.removeAll(AuditEnvironment.CREDENTIALS);
        }
        var missing = names.stream().filter(n -> row.getOrDefault(n, "").isBlank()
                || PLACEHOLDER.matcher(row.get(n)).find()).toList();
        require(missing.isEmpty(), s + " 请补齐 " + missing);
        if (!beforeGeneration && c.services.contains(AUDIT)) AuditEnvironment.validate(s, row);
        require(c.group.equals(row.getOrDefault(GROUP, c.group)), s + " NACOS_GROUP 冲突");
        require(c.env.equals(row.getOrDefault("SPRING_PROFILES_ACTIVE", c.env)), s + " profile 冲突");
        require(row.getOrDefault("SPRING_APPLICATION_JSON", "").isEmpty(), s + " 请移除额外 Spring JSON 覆盖");
        for (String option : List.of("JAVA_OPTS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")) {
            var matcher = JVM.matcher(row.getOrDefault(option, ""));
            while (matcher.find()) {
                String prop = matcher.group(1);
                require("spring.profiles.active".equals(prop) ? c.env.equals(matcher.group(2))
                        : !(prop.startsWith("spring.") || prop.startsWith("ingot.")), s + " " + option + " 配置覆盖冲突");
            }
        }
        if (IAM.equals(s)) require(row.getOrDefault(DATABASE, "").matches("[A-Za-z0-9_-]+"), "请核实 IAM_DATABASE");
        if (Set.of(AUTH, IAM).contains(s)) {
            String mode = row.getOrDefault(MODE, c.effective(s, LEDGER + ".storage-mode", ""));
            require(Set.of("standalone", "group-replication").contains(mode), "请核对 storage-mode");
        }
    }

    void process(String s, Map<String, String> row) throws IOException {
        FieldKeyRings.process(c, s, row);
        var allowed = c.allowed.get(s);
        require(allowed != null, "当前模式没有启用此服务");
        var expected = new TreeSet<>(c.keys);
        expected.retainAll(allowed);
        var all = new HashSet<String>();
        c.allowed.values().forEach(all::addAll);
        for (String name : row.keySet()) {
            if (AuditEnvironment.CREDENTIALS.contains(name) || c.keys.contains(name)
                    || all.contains(name) && name.matches(".*(PASSWORD|SECRET|ACCESS_KEY|FC1_[A-Z_]+_KEY).*")
                    || name.matches("(SPRING_CLOUD_NACOS_|SPRING_DATASOURCE_|SPRING_CONFIG_|INGOT_AUDIT_|INGOT_SECURITY_).*"))
                require(allowed.contains(name), s + " 进程含越权变量或直接覆盖 " + name);
        }
        validate(s, row, false);
        if (AUTH.equals(s)) Materials.checkId((String) c.ledger.get(INCARNATION));
        if (IAM.equals(s) || AUTH.equals(s)) {
            Materials.checkRetentionBinding(c, String.valueOf(c.ledger.get(INCARNATION)), false);
        }
        Materials.checkProcessPairs(c, row, expected);
    }

    /**
     * <p>已核对的接入文件、稳定材料和绑定来源内容的确认摘要。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    record Imported(Map<String, String> inputs, Map<String, Object> material, String sourceDigest) {
    }

    Imported merge(Path folder, Map<String, String> inputs, boolean quiet, String scope) throws IOException {
        var filled = new TreeMap<>(inputs);
        filled.values().removeIf(v -> v.isEmpty() || PLACEHOLDER.matcher(v).find());
        var rows = assign(filled);
        var keys = new TreeMap<String, String>();
        var files = new TreeMap<String, String>();
        var origins = new ArrayList<>(c.services);
        origins.addFirst(COMMON);
        for (String origin : origins) {
            Path path = folder.resolve(origin + ".env");
            require(Files.exists(path), "成套 IMPORT 缺少 " + path.getFileName());
            String raw = file(path);
            files.put(origin, hash(raw));
            var values = parse(raw, path.getFileName().toString());
            if (!COMMON.equals(origin)) {
                var expected = new TreeSet<>(c.keys);
                expected.retainAll(c.allowed.get(origin));
                if (c.services.contains(AUDIT)) expected.addAll(AuditEnvironment.credentials(origin));
                expected.removeIf(k -> !values.getOrDefault(k, "").isBlank() && !PLACEHOLDER.matcher(values.get(k)).find());
                require(expected.isEmpty(), path.getFileName() + " 缺少配套材料 " + expected);
            }
            if (!quiet) System.out.println(path.getFileName() + " " + values.keySet());
            for (var entry : values.entrySet()) {
                String name = entry.getKey(), value = entry.getValue();
                // 来源机器的绝对路径不属于接入参数，本机按服务重建。
                if (FieldKeyRings.DOMAINS.contains(origin)) {
                    if (FieldKeyRings.variable(origin).equals(name)) continue;
                    if (FieldKeyRings.SCOPE.equals(name)) {
                        require(value.equals(scope), "导入运行文件与字段密钥作用域不一致，请核对 fieldCrypto.scope");
                        continue;
                    }
                }
                var targets = c.services.stream().filter(s -> c.allowed.get(s).contains(name)
                        && (COMMON.equals(origin) || origin.equals(s))).toList();
                require(!targets.isEmpty(), origin + ".env " + name + " 未登记或超出服务范围");
                if (value.isEmpty() || PLACEHOLDER.matcher(value).find()) continue;
                require(!COMMON.equals(origin) || !AuditEnvironment.CREDENTIALS.contains(name), "审计凭据请按服务提供");
                if (c.keys.contains(name)) {
                    require(!COMMON.equals(origin), name + " 请按服务提供");
                    put(keys, name, value);
                } else targets.forEach(s -> put(rows.get(s), name, value));
            }
        }
        var merged = new TreeMap<String, String>();
        var names = new TreeSet<String>();
        rows.values().forEach(row -> names.addAll(row.keySet()));
        for (String name : names) {
            var owners = c.services.stream().filter(s -> c.allowed.get(s).contains(name)).toList();
            var values = owners.stream().map(s -> rows.get(s).get(name)).distinct().toList();
            if (values.size() == 1) merged.put(name, values.getFirst());
            else for (String s : owners)
                if (rows.get(s).containsKey(name))
                    merged.put(scopedInput(s, name), rows.get(s).get(name));
        }
        var material = Materials.of(c, (String) c.ledger.get(INCARNATION), keys);
        AuditEnvironment.prepare(c, merged, material, false);
        return new Imported(merged, material, fingerprint(files));
    }

    private static void put(Map<String, String> row, String name, String value) {
        String previous = row.putIfAbsent(name, value);
        require(previous == null || previous.equals(value), name + " 来源或配对冲突");
    }

    void compose(Path base, Path compose, Map<String, Map<String, String>> rows) throws IOException {
        var values = parse(file(compose), ".env");
        for (String name : List.of(DIRECTORY, DATABASE, FieldKeyRings.HOST_DIR)) {
            String fromShell = System.getenv(name);
            if (fromShell != null) {
                require(values.getOrDefault(name, "").isEmpty() || fromShell.equals(values.get(name)),
                        name + " 在 Shell 与编排文件中冲突");
                values.put(name, fromShell);
            }
        }
        Path selected = Path.of(values.getOrDefault(DIRECTORY, compose.getParent().resolve("services-env").toString()));
        require(selected.isAbsolute() && selected.toRealPath().equals(base.resolve(RUNTIME).toRealPath()), DIRECTORY + " 与运行目录冲突");
        require(rows.get(IAM).get(DATABASE).equals(values.get(DATABASE)), DATABASE + " 与编排冲突");
        String hostDir = values.getOrDefault(FieldKeyRings.HOST_DIR, FieldKeyRings.DEFAULT_DIR);
        String prepared = DEV.equals(c.env) ? FieldKeyRings.DEFAULT_DIR
                : parse(file(base.resolve(ComposeInput.FILE)), ComposeInput.FILE).get(FieldKeyRings.HOST_DIR);
        require(hostDir.equals(prepared), "INGOT_FIELD_KEY_DIR 与准备的目标挂载目录冲突");
        for (String name : List.of("docker-compose.yml", "docker-compose.standalone.yml")) {
            String text = file(c.root.resolve("deploy/services").resolve(name));
            for (String key : refs(text, REQUIRED))
                require(!System.getenv().getOrDefault(key, values.getOrDefault(key, "")).isBlank(), name + " 缺少 " + key);
            var services = map(yaml(text, name).get("services"));
            for (String s : SERVICES) {
                var service = map(services.get("ingot-" + s));
                var entries = (List<?>) service.get("environment");
                boolean holder = FieldKeyRings.DOMAINS.contains(s);
                String mount = "${INGOT_FIELD_KEY_DIR:-" + FieldKeyRings.DEFAULT_DIR + "}/" + s + ".json:"
                        + FieldKeyRings.MOUNT + ":ro";
                var mounts = service.get("volumes") instanceof List<?> volumes ? volumes : List.of();
                var fieldMounts = mounts.stream().map(Object::toString)
                        .filter(v -> v.contains(FieldKeyRings.HOST_DIR) || v.contains(FieldKeyRings.MOUNT)).toList();
                var references = entries.stream().map(Object::toString)
                        .filter(v -> v.startsWith("INGOT_IAM_FIELD_KEYS=") || v.startsWith("INGOT_MEMBER_FIELD_KEYS=")).toList();
                require(fieldMounts.equals(holder ? List.of(mount) : List.of())
                                && references.equals(holder ? List.of(FieldKeyRings.variable(s) + "=" + FieldKeyRings.MOUNT) : List.of()),
                        s + " 请核对字段密钥只读挂载");
                for (Object entry : entries) {
                    String[] pair = entry.toString().split("=", 2);
                    if (DEV.equals(c.env) && FieldKeyRings.variable(s).equals(pair[0])) continue;
                    if (!DATABASE.equals(pair[0]) && rows.get(s).containsKey(pair[0]))
                        require(pair.length == 2 && pair[1].equals(rows.get(s).get(pair[0])), s + " 编排覆盖冲突 " + pair[0]);
                }
            }
        }
        for (String s : SERVICES) {
            String docker = file(c.root.resolve(module(s)).resolve("src/main/docker").resolve(c.env).resolve("Dockerfile"));
            var profiles = Pattern.compile("-Dspring[.]profiles[.]active=([\\w-]+)").matcher(docker)
                    .results().map(m -> m.group(1)).toList();
            require(profiles.equals(List.of(c.env)), s + " 镜像 profile 冲突");
        }
        System.out.println("已核对运行目录、IAM 插值、仓库镜像 profile 和编排覆盖。");
    }
}
