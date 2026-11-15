package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>限定账本允许访问的物理表，禁止调用方提交 SQL 标识符。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerTable {
    CONTROL("auth_security_control"),
    BINDING("auth_security_binding"),
    CONTEXT("auth_security_context"),
    SESSION("auth_security_session"),
    TOKEN("auth_security_token"),
    OPERATION("auth_security_operation"),
    SCOPE("auth_security_scope"),
    OUTBOX("auth_security_outbox"),
    SIGNING_KEY("auth_security_signing_key");

    /** 数据库使用的稳定表名。 */
    @JsonValue
    @EnumValue
    private final String value;
    private static final Map<String, LedgerTable> BY_VALUE = EnumUtils.index(values(), LedgerTable::getValue);

    /** 解析稳定表名，拒绝未知值。 */
    @JsonCreator
    public static LedgerTable getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
