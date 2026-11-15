package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>持久任务的独立消费通道，审计故障不能阻塞身份结果确认和清理。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter @RequiredArgsConstructor
public enum LedgerOutboxQueue {
    ALL("ALL"), SECURITY("SECURITY"), AUDIT("AUDIT"), PROJECTION("PROJECTION");
    /** 稳定通道字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, LedgerOutboxQueue> INDEX = EnumUtils.index(values(), LedgerOutboxQueue::getValue);
    /** 拒绝未知通道。 */
    @JsonCreator public static LedgerOutboxQueue getEnum(String value) { return EnumUtils.require(INDEX, value); }
}
