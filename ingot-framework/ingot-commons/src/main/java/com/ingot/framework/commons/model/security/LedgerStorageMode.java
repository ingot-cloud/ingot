package com.ingot.framework.commons.model.security;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>持久安全账本的实际数据库拓扑；三种运行环境均须显式选择，不按故障自动降级。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerStorageMode {
    STANDALONE(LedgerStorageMode.VALUE_STANDALONE),
    GROUP_REPLICATION(LedgerStorageMode.VALUE_GROUP_REPLICATION);

    /** YAML及离线维护环境中的单机字面量。 */
    public static final String VALUE_STANDALONE = "standalone";
    /** YAML及离线维护环境中的GR字面量。 */
    public static final String VALUE_GROUP_REPLICATION = "group-replication";

    /** JSON、数据库和部署配置使用的稳定字面量。 */
    @JsonValue
    @EnumValue
    private final String value;
    private static final Map<String, LedgerStorageMode> BY_VALUE = EnumUtils.index(values(), LedgerStorageMode::getValue);

    /** 解析精确部署字面量；未知非空值拒绝，必填性由消费入口检查。 */
    @JsonCreator
    public static LedgerStorageMode getEnum(String value) {
        return EnumUtils.require(BY_VALUE, value);
    }
}
