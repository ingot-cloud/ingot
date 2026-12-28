package com.ingot.framework.security.account.domain.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import cn.hutool.core.util.StrUtil;
import com.ingot.cloud.security.api.model.enums.SecurityEventType;
import com.ingot.framework.security.account.domain.ConfirmPasswordFailedException;
import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;
import com.ingot.framework.security.account.domain.model.UserAccount;
import com.ingot.framework.security.account.domain.model.enums.EventSource;
import com.ingot.framework.security.account.domain.port.inbound.ConfirmPasswordUseCase;
import com.ingot.framework.security.account.domain.port.outbound.UserAccountPort;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 确认当前账号口令，失败计入登录失败锁定，成功只清失败计数。
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class ConfirmPasswordUseCaseService implements ConfirmPasswordUseCase {
    static final String STEP_UP_FAILURE = "step-up";

    private final UserAccountPort userAccountPort;
    private final AccountFailureService failures;
    private final PasswordEncoder passwordEncoder;

    @Override
    public void confirm(ConfirmPasswordCommand command) {
        if (command.getUserId() == null || command.getUserType() == null || StrUtil.isBlank(command.getPassword())) {
            throw new ConfirmPasswordFailedException();
        }
        UserAccount account = userAccountPort.findById(command.getUserId(), command.getUserType())
                .orElseThrow(ConfirmPasswordFailedException::new);
        if (!passwordEncoder.matches(command.getPassword(), account.getPassword())) {
            publishFailure(account);
            throw new ConfirmPasswordFailedException();
        }
        failures.reset(command.getUserId(), command.getUserType());
    }

    private void publishFailure(UserAccount account) {
        failures.record(AccountSecurityEvent.builder()
                .userId(account.getId())
                .userType(account.getUserType())
                .eventType(SecurityEventType.LOGIN_FAILURE)
                .result(false)
                .reasonDetail(STEP_UP_FAILURE)
                .source(EventSource.IAM)
                .createdAt(LocalDateTime.now(ZoneOffset.UTC))
                .build());
    }
}
