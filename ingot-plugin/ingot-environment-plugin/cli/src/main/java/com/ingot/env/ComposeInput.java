package com.ingot.env;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;

/**
 * <p>从仓库资源规格、当前 IAM 库和显式编排覆盖生成可交付的非秘密输入。</p>
 * @author jy
 * @since 1.0.0
 */
final class ComposeInput {
    static final String FILE = "compose.env";
    private static final String PROFILE = "resourceProfile", PORT = "GATEWAY_PORT";
    private static final String CPU_RESERVATION = "_CPU_RESERVATION";
    private static final String MEMORY_RESERVATION = "_MEMORY_RESERVATION";
    private static final String POSITIVE = "(?:[1-9][0-9]{0,8}(?:[.][0-9]{1,6})?|0[.](?=[0-9]*[1-9])[0-9]{1,6})";
    private static final Set<String> PROFILES = Set.of("4c8g", "8c16g", "16c32g");

    static String render(Path root, Map<String, String> settings, String database) throws IOException {
        String profile = settings.getOrDefault(PROFILE, "4c8g");
        require(PROFILES.contains(profile), "compose.resourceProfile 须为 " + PROFILES);
        var template = parse(file(root.resolve("deploy/services/env-templates/env." + profile + ".template")), profile);
        var allowed = new TreeSet<>(Set.of(PORT));
        for (String service : ALL_SERVICES) {
            String prefix = service.toUpperCase(Locale.ROOT);
            for (String field : List.of("_CPUS", "_MEMORY", "_REPLICAS"))
                if (!AUDIT.equals(service) || settings.containsKey(prefix + field)) allowed.add(prefix + field);
            // 缺省时沿用 Swarm 编排的预留，不为其他规格补写开发模板值。
            for (String suffix : List.of(CPU_RESERVATION, MEMORY_RESERVATION)) {
                String key = prefix + suffix;
                if (template.containsKey(key) || settings.containsKey(key)) allowed.add(key);
            }
        }
        require(settings.keySet().stream().allMatch(k -> PROFILE.equals(k) || FieldKeyRings.HOST_DIR.equals(k) || allowed.contains(k)),
                "compose 仅支持 resourceProfile、网关端口、字段密钥目录及各服务资源参数");
        var output = new TreeMap<String, String>();
        for (String key : allowed) {
            String value = settings.getOrDefault(key, template.get(key));
            boolean valid;
            if (key.equals(PORT)) valid = value != null && value.matches("[1-9][0-9]{0,4}") && Integer.parseInt(value) <= 65535;
            else if (key.endsWith("_CPUS") || key.endsWith(CPU_RESERVATION))
                valid = value != null && value.matches(POSITIVE);
            else if (key.endsWith("_MEMORY") || key.endsWith(MEMORY_RESERVATION))
                valid = value != null && value.matches(POSITIVE + "(?i:[bkmg])");
            else valid = value != null && value.matches("[1-9][0-9]{0,8}");
            require(valid, "请核对 compose." + key);
            output.put(key, value);
        }
        String directory = settings.getOrDefault(FieldKeyRings.HOST_DIR, FieldKeyRings.DEFAULT_DIR);
        require(directory.matches("(/[A-Za-z0-9_.-]+)+")
                        && Collections.disjoint(Arrays.asList(directory.split("/")), Set.of(".", "..")),
                "compose.INGOT_FIELD_KEY_DIR 须为目标节点的规范绝对目录");
        output.put(FieldKeyRings.HOST_DIR, directory);
        output.put(DATABASE, database);
        return env(output);
    }
}
