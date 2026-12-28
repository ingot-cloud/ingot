package com.ingot.framework.security.account.domain.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;
import com.ingot.framework.security.account.domain.port.inbound.RecordLoginUseCase;
import com.ingot.framework.security.account.domain.port.outbound.SecurityEventPort;
import com.ingot.framework.security.account.domain.port.outbound.UserAccountPort;
import com.ingot.framework.security.credential.service.CredentialSecurityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 记录登录用例实现
 *
 * @author jymot
 * @since 2026-02-13
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecordLoginUseCaseService implements RecordLoginUseCase {

    private final UserAccountPort userAccountPort;
    private final AccountFailureService failures;
    private final SecurityEventPort securityEventPort;
    private final CredentialSecurityService credentialSecurityService;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void recordSuccess(LoginCommand command) {
        log.info("记录用户 {} 登录成功", command.getUserId());

        var grace = credentialSecurityService.prepareGraceLogin();

        // 1. 更新最后登录时间和IP
        userAccountPort.updateLastLogin(
                command.getUserId(),
                command.getUserType(),
                LocalDateTime.now(ZoneOffset.UTC),
                command.getClientIp()
        );

        // 2. 重置失败计数
        failures.reset(command.getUserId(), command.getUserType());

        // 仅兼容旧存储。IAM 切读后返回空操作，宽限由 Auth 激活事务确认。
        grace.consume(command.getUserId(), () -> userAccountPort.findById(command.getUserId(), command.getUserType())
                        .map(account -> account.getPasswordChangedAt()).orElse(null));
        AccountSecurityEvent event = AccountSecurityEvent.loginSuccess(
                command.getUserId(),
                command.getUserType(),
                command.getUsername(),
                command.getClientIp(),
                command.getUserAgent(),
                command.getTenantId()
        );
        securityEventPort.publishEvent(event);
    }

    @Override
    public void recordFailure(LoginCommand command) {
        AccountSecurityEvent event = AccountSecurityEvent.loginFailure(command.getUserId(), command.getUserType(),
                command.getUsername(), command.getClientIp(), command.getFailureReason());
        event.setTenantId(command.getTenantId());
        failures.record(event);
    }
}
