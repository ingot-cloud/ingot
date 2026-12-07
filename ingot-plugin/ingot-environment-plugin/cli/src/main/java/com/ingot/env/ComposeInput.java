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
    private static final String POSITIVE = "(?:[1-9][0-9]{0,8}(?:[.][0-9]{1,6})?|0[.](?=[0-9]*[1-9])[0-9]{1,6})";
    private static final Set<String> PROFILES = Set.of("4c8g", "8c16g", "16c32g");

    static String render(Path root, Map<String, String> settings, String database) throws IOException {
        String profile = settings.getOrDefault(PROFILE, "4c8g");
        require(PROFILES.contains(profile), "compose.resourceProfile 须为 " + PROFILES);
        var template = parse(file(root.resolve("deploy/services/env-templates/env." + profile + ".template")), profile);
        var allowed = new TreeSet<>(Set.of(PORT));
        for (String service : SERVICES)
            for (String field : List.of("CPUS", "MEMORY", "REPLICAS"))
                allowed.add(service.toUpperCase(Locale.ROOT) + "_" + field);
        require(settings.keySet().stream().allMatch(k -> PROFILE.equals(k) || allowed.contains(k)),
                "compose 仅支持 resourceProfile、网关端口及各服务资源参数");
        var output = new TreeMap<String, String>();
        for (String key : allowed) {
            String value = settings.getOrDefault(key, template.get(key));
            boolean valid;
            if (key.equals(PORT)) valid = value != null && value.matches("[1-9][0-9]{0,4}") && Integer.parseInt(value) <= 65535;
            else if (key.endsWith("_CPUS")) valid = value != null && value.matches(POSITIVE);
            else if (key.endsWith("_MEMORY")) valid = value != null && value.matches(POSITIVE + "(?i:[bkmg])");
            else valid = value != null && value.matches("[1-9][0-9]{0,8}");
            require(valid, "请核对 compose." + key);
            output.put(key, value);
        }
        output.put(DATABASE, database);
        return env(output);
    }
}
