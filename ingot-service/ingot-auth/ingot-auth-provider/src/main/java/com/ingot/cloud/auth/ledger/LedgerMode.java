package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>账本部署的持久执行门禁，不提供 Redis 权威回退模式。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerMode {
    PREPARE("PREPARE"), REQUIRED("REQUIRED");
    /** 持久化执行模式。 */
    @JsonValue @EnumValue
    private final String value;
    private static final Map<String, LedgerMode> BY_VALUE = EnumUtils.index(values(), LedgerMode::getValue);
    /** 解析门禁，未知值不能降级放行。 */
    @JsonCreator
    public static LedgerMode getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
