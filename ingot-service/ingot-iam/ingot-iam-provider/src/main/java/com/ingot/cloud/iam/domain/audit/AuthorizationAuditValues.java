package com.ingot.cloud.iam.domain.audit;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.framework.audit.AuditRecorder;
import com.ingot.framework.audit.InAudit;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;

/**
 * <p>统一审计白名单差异的字符串契约，兼容历史结构值，不把内部格式损坏归为请求错误。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@InAudit(source = "iam", fieldEnums = AuditField.class)
public final class AuthorizationAuditValues {
    /** 读写使用同一份字段声明。 */
    public static final AuditRecorder AUDIT = AuditRecorder.forType(AuthorizationAuditValues.class);
    /** 变更前审计列名，用于安全诊断。 */
    public static final String BEFORE_COLUMN = "safe_before";
    /** 变更后审计列名，用于安全诊断。 */
    public static final String AFTER_COLUMN = "safe_after";
    /** 版本关联列名，用于安全诊断。 */
    public static final String REVISIONS_COLUMN = "revisions";
    private static final String TRACE_ID = "traceId";
    private static final String READ_FAILURE = "暂时无法读取授权审计，请稍后重试";
    private static final String WRITE_FAILURE = "暂时无法保存授权审计，请稍后重试";
    private static final Set<AuditField> STRUCTURED = Set.of(AuditField.SCOPE, AuditField.FIELD_CAPABILITIES,
            AuditField.RECIPIENT_SELECTION, AuditField.DEPARTMENT_LEADERS);
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private AuthorizationAuditValues() {
    }

    /**
     * 保留原有值结构，供审计框架在序列化为字符串之前过滤嵌套字段。
     * @param auditId 审计 ID
     * @param column 安全列名
     * @param fields 安全差异，null 作为空对象
     * @return 结构化快照
     */
    public static ObjectNode snapshot(long auditId, String column, Map<AuditField, ?> fields) {
        try {
            var result = MAPPER.createObjectNode();
            if (fields != null) {
                for (var field : fields.entrySet()) {
                    if (field.getKey() == null) {
                        throw new IllegalArgumentException("审计字段必填");
                    }
                    result.set(field.getKey().getValue(), MAPPER.valueToTree(field.getValue()));
                }
            }
            return unpack(result);
        } catch (Exception exception) {
            throw failure(Long.toString(auditId), column, WRITE_FAILURE, exception);
        }
    }

    /** 将框架过滤后的结构值转为紧凑 JSON 字符串，保持既有列格式。 */
    public static String writeFields(String auditId, String column, ObjectNode fields) {
        try {
            Map<String, String> result = new LinkedHashMap<>();
            fields.properties().forEach(field -> result.put(field.getKey(), text(field.getValue())));
            return MAPPER.writeValueAsString(result);
        } catch (Exception exception) {
            throw failure(auditId, column, WRITE_FAILURE, exception);
        }
    }

    /**
     * 读取已有审计差异，仅披露白名单字段，数组和对象转换为 JSON 文本。
     * @param auditId 审计 ID
     * @param column 安全列名
     * @param json 数据库存储的审计对象
     * @return 安全差异；null 值保持 null
     */
    public static Map<AuditField, String> readFields(String auditId, String column, String json) {
        var root = AUDIT.project(unpack(object(auditId, column, json)));
        Map<AuditField, String> result = new LinkedHashMap<>();
        root.properties().forEach(field -> result.put(AuditField.getEnum(field.getKey()), text(field.getValue())));
        return result;
    }

    /**
     * 读取字符串版本关联，内部格式损坏返回服务端错误而非 InvalidArgument。
     * @param auditId 审计 ID
     * @param json 版本关联对象
     * @return 版本映射
     */
    public static Map<String, String> readRevisions(String auditId, String json) {
        JsonNode root = object(auditId, REVISIONS_COLUMN, json);
        Map<String, String> result = new LinkedHashMap<>();
        root.properties().forEach(field -> {
            if (field.getKey().isBlank() || !field.getValue().isTextual() || field.getValue().asText().isBlank()) {
                throw failure(auditId, REVISIONS_COLUMN, READ_FAILURE,
                        new IllegalArgumentException("版本关联格式不合法"));
            }
            result.put(field.getKey(), field.getValue().asText());
        });
        return result;
    }

    private static ObjectNode object(String auditId, String column, String json) {
        try {
            JsonNode value = json == null || json.isBlank() ? null : MAPPER.readTree(json);
            if (!(value instanceof ObjectNode node)) {
                throw new IllegalArgumentException("审计列必须为对象");
            }
            return node;
        } catch (Exception exception) {
            throw failure(auditId, column, READ_FAILURE, exception);
        }
    }

    // 历史列和部分调用方已把集合或对象编码为 JSON 文本，先还原结构再走相同的字段保护。
    private static ObjectNode unpack(ObjectNode fields) {
        for (AuditField field : STRUCTURED) {
            String key = field.getValue();
            String value = fields.path(key).textValue();
            if (value == null) continue;
            String trimmed = value.stripLeading();
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) continue;
            try {
                JsonNode parsed = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
                fields.set(key, parsed);
            } catch (JsonProcessingException ignored) {
                // 无法安全解析的结构化内容不对外披露，其他字段仍可读取。
                fields.remove(key);
            }
        }
        return fields;
    }

    private static String text(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isContainerNode() ? value.toString() : value.asText();
    }

    private static BizException failure(String auditId, String column, String message, Exception exception) {
        log.error("[AuthorizationAuditValues] auditId={} column={} traceId={} failure={}",
                auditId, column, MDC.get(TRACE_ID), exception.getClass().getSimpleName());
        return new BizException(BaseErrorCode.INTERNAL_SERVER_ERROR.getCode(), message);
    }
}
