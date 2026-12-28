package com.ingot.framework.security.account.domain.service;

import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;
import com.ingot.framework.security.account.domain.port.inbound.DeleteAccountUseCase;
import com.ingot.framework.security.account.domain.port.outbound.LockStatePort;
import com.ingot.framework.security.account.domain.port.outbound.SecurityEventPort;
import com.ingot.framework.security.account.domain.port.outbound.UserAccountPort;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.credential.service.PasswordExpirationService;
import com.ingot.framework.security.credential.service.PasswordHistoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>删除账号用例实现</p>
 *
 * <p>由账号归属服务决定是否保留恢复所需的安全记录，软删成功后发布删除事件。</p>
 * <p>安全事件写入 canonical {@code fw_security_event}，属于审计轨迹，删除账号时默认不清理历史行；
 * 如有合规需要可在业务侧覆盖 {@link SecurityEventPort#deleteByUser}（清理目标应为 {@code fw_security_event}）。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeleteAccountUseCaseService implements DeleteAccountUseCase {

    private final UserAccountPort userAccountPort;
    private final LockStatePort lockStatePort;
    private final SecurityEventPort securityEventPort;
    private final PasswordHistoryService passwordHistoryService;
    private final PasswordExpirationService passwordExpirationService;

    @Override
    @Transactional
    public void deleteAccount(DeleteAccountCommand command) {
        Long userId = command.getUserId();
        var userType = command.getUserType();

        // 1. 验证账号存在
        userAccountPort.findById(userId, userType)
                .orElseThrow(() -> new BizException("account.not.found", "账号不存在"));

        log.info("[DeleteAccount] 开始删除账号 userId={} userType={} operator={}",
                userId, userType, command.getOperatorId());

        // IAM 软删保留恢复边界，其他既有消费者仍按原顺序清理。
        if (!userAccountPort.retainSecurityOnDelete()) {
            passwordHistoryService.deleteByUserId(userId);
            passwordExpirationService.deleteByUserId(userId);
            lockStatePort.deleteByUser(userId, userType);
        }
        userAccountPort.delete(userId, userType);

        // 发布删除事件（审计用途，不影响主流程，经 recording 写入 fw_security_event）
        securityEventPort.publishEvent(
                AccountSecurityEvent.accountDeleted(
                        userId, userType,
                        command.getSource(),
                        command.getOperatorId(),
                        command.getOperatorName()));

        log.info("[DeleteAccount] 账号删除完成 userId={} userType={}", userId, userType);
    }
}
