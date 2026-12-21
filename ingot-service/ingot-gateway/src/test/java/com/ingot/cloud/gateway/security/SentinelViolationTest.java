package com.ingot.cloud.gateway.security;

import com.alibaba.csp.sentinel.slots.block.flow.FlowException;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowException;
import com.ingot.framework.commons.constants.RedisKeyConstants;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SentinelViolationTest {
    @Test void bothSentinelLimitTypesShareFileCounter() {
        assertEquals(RedisKeyConstants.Gateway.RATE_LIMIT, SentinelBlockHandler.violationCode(new FlowException("rule")));
        assertEquals(RedisKeyConstants.Gateway.RATE_LIMIT,
                SentinelBlockHandler.violationCode(new ParamFlowException("rule", "param")));
        assertEquals("IllegalStateException", SentinelBlockHandler.violationCode(new IllegalStateException()));
    }
}
