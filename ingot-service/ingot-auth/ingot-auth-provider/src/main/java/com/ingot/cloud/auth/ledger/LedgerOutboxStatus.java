package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>账本收敛任务状态，与会话生命周期分开。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter @RequiredArgsConstructor
public enum LedgerOutboxStatus {
    PENDING("PENDING"), RUNNING("RUNNING"), DONE("DONE");
    /** 持久任务状态。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, LedgerOutboxStatus> INDEX = EnumUtils.index(values(), LedgerOutboxStatus::getValue);
    /** 未知状态拒绝执行。 */
    @JsonCreator public static LedgerOutboxStatus getEnum(String value) { return EnumUtils.require(INDEX, value); }
}
