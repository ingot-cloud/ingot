package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>既有账号租户客户端作用域的安全门禁。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerScopeStatus {
    ACTIVE("ACTIVE"), BLOCKED("BLOCKED");
    /** JSON 与数据库的稳定字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, LedgerScopeStatus> BY_VALUE = EnumUtils.index(values(), LedgerScopeStatus::getValue);
    /** 拒绝未知状态，不能自动降级。 */
    @JsonCreator public static LedgerScopeStatus getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
