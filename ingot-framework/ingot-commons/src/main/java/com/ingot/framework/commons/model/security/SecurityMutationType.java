package com.ingot.framework.commons.model.security;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>跨库账号安全变更类型。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter @RequiredArgsConstructor
public enum SecurityMutationType {
    PASSWORD_CHANGE("PASSWORD_CHANGE"), PASSWORD_RESET("PASSWORD_RESET"), PASSWORD_FORCE_CHANGE("PASSWORD_FORCE_CHANGE"), LOCK("LOCK"), UNLOCK("UNLOCK"), ENABLE("ENABLE"), DISABLE("DISABLE"), DELETE("DELETE");
    /** JSON与持久记录的稳定字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, SecurityMutationType> INDEX = EnumUtils.index(values(), SecurityMutationType::getValue);
    /** 拒绝未识别的协议值。 */
    @JsonCreator public static SecurityMutationType getEnum(String value) { return EnumUtils.require(INDEX, value); }
}
