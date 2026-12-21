package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>内部账本调用者的最小能力范围，不代表用户身份。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum AuthorityServiceRole {
    BFF("BFF"), GATEWAY("GATEWAY"), RESOURCE("RESOURCE"), FILE_ENTRY("FILE_ENTRY");
    /** 服务能力字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, AuthorityServiceRole> INDEX = EnumUtils.index(values(), AuthorityServiceRole::getValue);
    /** 未知能力必须拒绝。 */
    @JsonCreator public static AuthorityServiceRole getEnum(String value) { return EnumUtils.require(INDEX, value); }
}
