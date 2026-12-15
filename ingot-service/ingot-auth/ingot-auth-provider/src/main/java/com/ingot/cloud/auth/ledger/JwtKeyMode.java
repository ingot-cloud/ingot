package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>由 Auth 的可信部署和签批配置决定的平台换钥方式。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum JwtKeyMode {
    DIRECT("DIRECT"), APPROVAL("APPROVAL"), READ_ONLY("READ_ONLY");

    /** 对外契约及加密工单使用的稳定取值。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, JwtKeyMode> BY_VALUE = EnumUtils.index(values(), JwtKeyMode::getValue);

    /** 拒绝未知的执行方式。 */
    @JsonCreator public static JwtKeyMode getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
