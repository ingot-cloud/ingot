package com.ingot.framework.commons.model.bff;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>组织切换公开阶段，与密码登录的选择组织阶段分离。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum BffSwitchStage {
    PREPARED("PREPARED"), ISSUING("ISSUING"), COMMITTING("COMMITTING"), COMPLETED("COMPLETED"),
    FAILED("FAILED"), EXPIRED("EXPIRED"), UNKNOWN("UNKNOWN");
    /** JSON 与持久化的稳定阶段。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, BffSwitchStage> INDEX = EnumUtils.index(values(), BffSwitchStage::getValue);
    /** 解析稳定阶段，未知非空值拒绝。 */
    @JsonCreator public static BffSwitchStage getEnum(String value) { return EnumUtils.require(INDEX, value); }
}
