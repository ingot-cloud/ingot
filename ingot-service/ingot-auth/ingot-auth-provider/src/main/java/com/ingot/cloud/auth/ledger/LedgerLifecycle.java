package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>会话与登录上下文的持久生命周期。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerLifecycle {
    PENDING("PENDING"), ACTIVE("ACTIVE"), RETIRED("RETIRED"), REVOKED("REVOKED"), EXPIRED("EXPIRED");
    /** JSON 与数据库的稳定字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, LedgerLifecycle> BY_VALUE = EnumUtils.index(values(), LedgerLifecycle::getValue);
    /** 拒绝未知状态，不能自动降级。 */
    @JsonCreator public static LedgerLifecycle getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
