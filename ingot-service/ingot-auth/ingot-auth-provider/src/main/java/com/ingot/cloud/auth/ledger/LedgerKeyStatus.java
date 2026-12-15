package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>持久签名密钥的签名与历史验签职责。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerKeyStatus {
    PREPARED("PREPARED"), SIGNING("SIGNING"), VERIFY("VERIFY"), RETIRED("RETIRED"), REVOKED("REVOKED");
    /** JSON 和数据库稳定状态。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, LedgerKeyStatus> BY_VALUE = EnumUtils.index(values(), LedgerKeyStatus::getValue);
    /** 拒绝未定义的密钥状态。 */
    @JsonCreator public static LedgerKeyStatus getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
