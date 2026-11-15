package com.ingot.framework.commons.model.bff;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>隔离密码登录与组织切换事务，禁止跨端点使用同一事务。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum BffTransactionKind {
    LOGIN("LOGIN"), ORGANIZATION_SWITCH("ORGANIZATION_SWITCH");
    /** JSON 与持久化的稳定类型。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, BffTransactionKind> INDEX = EnumUtils.index(values(), BffTransactionKind::getValue);
    /** 未知类型拒绝，旧事务缺省值由存储模型保持 LOGIN。 */
    @JsonCreator public static BffTransactionKind getEnum(String value) { return EnumUtils.require(INDEX, value); }
}
