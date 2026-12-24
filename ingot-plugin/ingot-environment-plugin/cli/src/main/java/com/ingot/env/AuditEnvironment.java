package com.ingot.env;

import com.ingot.declarations.Workspace;

import java.net.URI;
import java.security.SecureRandom;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;

/**
 * <p>审计模式只在公共配置中选择。私密材料跟随原实例备份，按来源分发。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class AuditEnvironment {
    static final String MODE = Workspace.AUDIT_MODE, DATABASE = "AUDIT_DATABASE";
    static final String USER = "AUDIT_DATABASE_USER", PASSWORD = "AUDIT_DATABASE_PASSWORD";
    static final String IAM_KEY = "AUDIT_IAM_KEY", FILE_KEY = "AUDIT_FILE_KEY";
    static final Set<String> CREDENTIALS = Set.of(USER, PASSWORD, IAM_KEY, FILE_KEY);
    private static final SecureRandom RANDOM = new SecureRandom();

    private AuditEnvironment() {
    }

    static String mode(Map<String, Object> common, Map<String, String> inputs) {
        require(Workspace.AUDIT_MODE_REFERENCE.equals(at(common, "ingot.audit.mode")),
                "in-common.yml 请保留 " + Workspace.AUDIT_MODE_REFERENCE + "，在 env.gradle 中设置 AUDIT_MODE");
        return inputs.getOrDefault(MODE, Workspace.DEFAULT_AUDIT_MODE);
    }

    static List<String> services(String mode) {
        try {
            return Workspace.services(mode);
        } catch (IllegalArgumentException ex) {
            throw new Problem(ex.getMessage());
        }
    }

    static Set<String> credentials(String service) {
        return switch (service) {
            case AUDIT -> CREDENTIALS;
            case IAM -> Set.of(IAM_KEY);
            case "file" -> Set.of(FILE_KEY);
            default -> Set.of();
        };
    }

    private static String random() {
        byte[] bytes = new byte[36];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 首次准备可接管既有完整凭据。后续切换模式不隐式轮换。 */
    static void prepare(Contract c, Map<String, String> inputs, Map<String, Object> material, boolean generate) {
        require(inputs.keySet().stream().noneMatch(k -> k.contains("__AUDIT_")), "审计参数必须统一配置");
        if (!c.services.contains(AUDIT)) {
            require(Collections.disjoint(inputs.keySet(), CREDENTIALS), "非集中模式不接受审计凭据");
            return;
        }
        var saved = strings(material.getOrDefault(AUDIT, Map.of()));
        var values = new TreeMap<>(saved);
        for (String key : CREDENTIALS) {
            String value = inputs.remove(key);
            if (value == null) continue;
            require(!value.isBlank() && value.equals(values.getOrDefault(key, value)), key + " 与实例材料冲突");
            values.put(key, value);
        }
        if (saved.isEmpty() && generate) {
            if (!values.containsKey(IAM_KEY) && !values.containsKey(FILE_KEY)) {
                values.put(IAM_KEY, random());
                values.put(FILE_KEY, random());
            }
            if (!values.containsKey(USER) && !values.containsKey(PASSWORD)) {
                values.put(USER, "ingot_audit_" + HexFormat.of().toHexDigits(RANDOM.nextLong()));
                values.put(PASSWORD, random());
                material.put("managedAuditUser", true);
            }
        }
        require(values.keySet().equals(CREDENTIALS), "集中审计需要成套来源密钥和独立数据库账号，请先 Setup");
        validate(AUDIT, values);
        material.put(AUDIT, values);
    }

    static void validate(String service, Map<String, String> row) {
        for (String key : List.of(IAM_KEY, FILE_KEY)) {
            if (row.containsKey(key))
                require(row.get(key).matches("[!-~]{32,}"), key + " 至少需要 32 位可见字符");
        }
        if (AUDIT.equals(service)) {
            require(!row.get(IAM_KEY).equals(row.get(FILE_KEY)), "IAM 与 File 的审计密钥不能相同");
            require(row.getOrDefault(DATABASE, "ingot_audit").matches("[A-Za-z0-9_-]{1,64}"), "审计库名无效");
        }
        if (row.containsKey("AUDIT_ENDPOINT")) {
            URI uri;
            try {
                uri = URI.create(row.get("AUDIT_ENDPOINT"));
            } catch (IllegalArgumentException invalid) {
                throw new Problem("审计中心地址无效");
            }
            require(uri.getHost() != null && Set.of("http", "https").contains(uri.getScheme())
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null, "审计中心地址无效");
        }
    }
}
