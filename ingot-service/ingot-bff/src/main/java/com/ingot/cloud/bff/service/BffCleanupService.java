package com.ingot.cloud.bff.service;

import com.ingot.framework.commons.model.bff.BffSession;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>仅请求Auth条件回收未采用候选；持久任务、租约及重试全部由Auth账本负责。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class BffCleanupService {
    private final LoginTransactionService store;
    /** 已提交结果受操作状态保护，不能因丢失回包被直接按sid撤销。 */
    public void revokeUncommitted(BffSession session) { store.enqueueRevoke(session); }
}
