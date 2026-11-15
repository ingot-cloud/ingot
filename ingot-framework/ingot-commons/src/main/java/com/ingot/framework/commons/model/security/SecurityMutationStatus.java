package com.ingot.framework.commons.model.security;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>IAM本地业务事务结果。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter @RequiredArgsConstructor
public enum SecurityMutationStatus {
    PREPARED("PREPARED"), APPLYING("APPLYING"), COMMITTED("COMMITTED"), ROLLED_BACK("ROLLED_BACK");
    /** JSON与持久记录的稳定字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, SecurityMutationStatus> INDEX = EnumUtils.index(values(), SecurityMutationStatus::getValue);
    /** 拒绝未识别的协议值。 */
    @JsonCreator public static SecurityMutationStatus getEnum(String value) { return EnumUtils.require(INDEX, value); }
}
