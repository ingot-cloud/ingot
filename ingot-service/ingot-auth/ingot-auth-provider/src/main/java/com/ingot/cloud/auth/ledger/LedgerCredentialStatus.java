package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>凭据的待生效、消费和撤销状态。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerCredentialStatus {
    PENDING("PENDING"), ACTIVE("ACTIVE"), CONSUMED("CONSUMED"), REVOKED("REVOKED");
    /** JSON 与数据库的稳定字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, LedgerCredentialStatus> BY_VALUE = EnumUtils.index(values(), LedgerCredentialStatus::getValue);
    /** 拒绝未知状态，不能自动降级。 */
    @JsonCreator public static LedgerCredentialStatus getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
