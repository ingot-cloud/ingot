package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>允许被事务适配器绑定的账本索引字段，值必须同时绑定到密文 AAD。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerField {
    APP_ID("app_id"), CLIENT_ID("client_id"), DOMAIN("domain"), SUBJECT_ID("subject_id"),
    TENANT_ID("tenant_id"), ROOT_ID("root_id"), BINDING_DIGEST("binding_digest"),
    CURRENT_CONTEXT("current_context"), CURRENT_SID("current_sid"), STATUS("status"),
    GENERATION("generation"), SLOT_EPOCH("slot_epoch"), CREDENTIAL_VERSION("credential_version"),
    SCOPE_EPOCH("scope_epoch"), TOKEN_TYPE("token_type"), SID("sid"), FAMILY_ID("family_id"),
    OPERATION_ID("operation_id"), REQUEST_DIGEST("request_digest"), RESULT_SID("result_sid"),
    LEASE_FENCE("lease_fence"), ATTEMPTS("attempts"), SCHEMA_VERSION("schema_version"), MODE("mode"),
    ABSOLUTE_EXPIRES_AT("absolute_expires_at"), LEASE_UNTIL("lease_until"),
    RECOVERY_EXPIRES_AT("recovery_expires_at"), DELIVERED_AT("delivered_at"),
    AVAILABLE_AT("available_at"), RETIRE_AFTER("retire_after");

    /** SQL 列名，只能由本枚举提供。 */
    @JsonValue @EnumValue
    private final String value;
    private static final Map<String, LedgerField> BY_VALUE = EnumUtils.index(values(), LedgerField::getValue);
    /** 解析列名，拒绝 SQL 标识符注入。 */
    @JsonCreator
    public static LedgerField getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }

    /** 字段是否按 UTC Instant 绑定。 */
    public boolean isInstant() {
        return switch (this) {
            case ABSOLUTE_EXPIRES_AT, LEASE_UNTIL, RECOVERY_EXPIRES_AT, DELIVERED_AT, AVAILABLE_AT, RETIRE_AFTER -> true;
            default -> false;
        };
    }

    /** 字段是否按整数版本绑定。 */
    public boolean isNumber() {
        return switch (this) {
            case GENERATION, SLOT_EPOCH, CREDENTIAL_VERSION, SCOPE_EPOCH, LEASE_FENCE, ATTEMPTS, SCHEMA_VERSION -> true;
            default -> false;
        };
    }
}
