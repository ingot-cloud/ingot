package com.ingot.framework.audit;

import java.util.Locale;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * <p>按白名单提取 JSON 摘要，保留原生值和显式清空。返回副本以隔离调用方修改。</p>
 *
 * @param before 变更前的安全字段
 * @param after 变更后的安全字段
 * @author jy
 * @since 1.0.0
 */
public record AuditChanges(ObjectNode before, ObjectNode after) {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    /** 无字段差异的操作，例如读取文件。 */
    public static final AuditChanges EMPTY = new AuditChanges(JSON.objectNode(), JSON.objectNode());

    private static final Set<String> SENSITIVE = Set.of("password", "passwd", "pwd", "secret", "token",
            "credential", "authorization", "cookie", "privatekey", "apikey", "accesskey", "previewid",
            "verificationcode", "captcha", "signature", "sessionid", "idcard", "phone", "mobile", "email");

    /** 复制输入，避免记录完成后原对象变动。 */
    public AuditChanges {
        before = before.deepCopy();
        after = after.deepCopy();
    }

    /** 读取变更前字段副本。 */
    @Override
    public ObjectNode before() {
        return before.deepCopy();
    }

    /** 读取变更后字段副本。 */
    @Override
    public ObjectNode after() {
        return after.deepCopy();
    }

    /** 避免在异常诊断中展开审计值。 */
    @Override
    public String toString() {
        return "AuditChanges[before=" + before.size() + ", after=" + after.size() + "]";
    }

    AuditChanges filtered(Set<String> fields) {
        if (before.isEmpty() && after.isEmpty()) return EMPTY;
        return new AuditChanges(project(fields, before), project(fields, after));
    }

    static AuditChanges diff(Set<String> fields, ObjectNode oldState, ObjectNode newState) {
        ObjectNode before = project(fields, oldState);
        ObjectNode after = project(fields, newState);
        for (String key : fields) {
            if (before.path(key).equals(after.path(key)) || (!before.hasNonNull(key) && !after.hasNonNull(key))) {
                before.remove(key);
                after.remove(key);
            } else {
                if (!before.has(key)) before.putNull(key);
                if (!after.has(key)) after.putNull(key);
            }
        }
        return new AuditChanges(before, after);
    }

    static ObjectNode project(Set<String> fields, ObjectNode input) {
        var result = JSON.objectNode();
        if (input == null) return result;
        input.properties().forEach(entry -> {
            String name = entry.getKey();
            if (fields.contains(name) && !sensitive(name)) {
                result.set(name, sanitize(entry.getValue()));
            }
        });
        return result;
    }

    private static JsonNode sanitize(JsonNode node) {
        if (node.isObject()) {
            var result = JSON.objectNode();
            node.properties().forEach(entry -> {
                if (!sensitive(entry.getKey())) result.set(entry.getKey(), sanitize(entry.getValue()));
            });
            return result;
        }
        if (node.isArray()) {
            var result = JSON.arrayNode();
            node.forEach(item -> result.add(sanitize(item)));
            return result;
        }
        if (node.isPojo() || node.isBinary()) throw new IllegalArgumentException("审计摘要仅允许 JSON 值");
        return node;
    }

    private static boolean sensitive(String field) {
        String key = field.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace(".", "");
        return SENSITIVE.stream().anyMatch(key::contains);
    }
}
