package com.ingot.framework.security.account.domain.port.outbound;

import java.util.function.BooleanSupplier;
import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;

/**
 * 失败计数必须与本地锁定或可恢复的锁定意图同事务提交。
 * @author jy
 * @since 1.0.0
 */
@FunctionalInterface
public interface AccountFailureTransactions {
    /** count 返回本轮是否越阈，localLock 只适用于无需跨库阻断的账号域。 */
    void record(AccountSecurityEvent event, BooleanSupplier count, Runnable localLock);
}
