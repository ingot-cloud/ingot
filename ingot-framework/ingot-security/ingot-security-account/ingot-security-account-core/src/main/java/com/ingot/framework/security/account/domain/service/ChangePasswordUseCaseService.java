package com.ingot.framework.security.account.domain.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.credential.model.CredentialErrorCode;

import cn.hutool.core.util.StrUtil;
import com.ingot.cloud.security.api.model.enums.SecurityEventType;
import com.ingot.framework.commons.model.security.SessionRevokeReason;
import com.ingot.framework.commons.utils.AssertionUtil;
import com.ingot.framework.security.account.domain.config.AccountMessageSource;
import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;
import com.ingot.framework.security.account.domain.model.UserAccount;
import com.ingot.framework.security.account.domain.port.inbound.ChangePasswordUseCase;
import com.ingot.framework.security.account.domain.port.outbound.SecurityEventPort;
import com.ingot.framework.security.account.domain.port.outbound.SessionRevocationPort;
import com.ingot.framework.security.account.domain.port.outbound.UserAccountPort;
import com.ingot.framework.security.account.domain.port.outbound.UserCredentialPort;
import com.ingot.framework.security.account.domain.support.AfterCommitActions;
import com.ingot.framework.security.credential.model.CredentialScene;
import com.ingot.framework.security.credential.model.request.CredentialValidateRequest;
import com.ingot.framework.security.credential.service.CredentialSecurityService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.support.MessageSourceAccessor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import com.ingot.framework.security.account.domain.port.outbound.AccountMutationPort;
import com.ingot.framework.commons.model.security.SecurityMutationType;

/**
 * 修改密码用例实现
 *
 * @author jymot
 * @since 2026-02-13
 */
@Service
@RequiredArgsConstructor
public class ChangePasswordUseCaseService implements ChangePasswordUseCase {

    private final AccountMutationPort mutations;
    private final UserAccountPort userAccountPort;
    private final UserCredentialPort userCredentialPort;
    private final SecurityEventPort securityEventPort;
    private final SessionRevocationPort sessionRevocationPort;
    private final CredentialSecurityService credentialSecurityService;
    private final PasswordEncoder passwordEncoder;

    private final MessageSourceAccessor message = AccountMessageSource.getAccessor();

    @Override
    public void changePassword(ChangePasswordCommand command) {
        var account = account(command.getUserId(), command.getUserType());
        AssertionUtil.checkArgument(StrUtil.equals(command.getNewPassword(), command.getConfirmPassword()),
                getMessage("Password.TwoNewPwdNotMatch"));
        AssertionUtil.checkArgument(passwordEncoder.matches(command.getOldPassword(), account.getPassword()),
                getMessage("Password.Incorrect"));
        prepare(account, command.getUserType(), command.getNewPassword(), SecurityMutationType.PASSWORD_CHANGE,
                command.getUserId(), () -> AccountSecurityEvent.passwordChanged(command.getUserId(), command.getUserType())).run();
    }

    @Override
    public void resetPassword(ResetPasswordCommand command) {
        prepareResetPassword(command).run();
    }

    @Override
    public Runnable prepareResetPassword(ResetPasswordCommand command) {
        var account = account(command.getUserId(), command.getUserType());
        return prepare(account, command.getUserType(), command.getNewPassword(), SecurityMutationType.PASSWORD_RESET,
                command.getOperatorId(), () -> AccountSecurityEvent.builder()
                        .userId(command.getUserId()).userType(command.getUserType())
                        .eventType(SecurityEventType.PASSWORD_RESET).result(true).source(command.getSource())
                        .operatorId(command.getOperatorId()).operatorName(command.getOperatorName())
                        .createdAt(LocalDateTime.now(ZoneOffset.UTC)).build());
    }

    @Override
    public void forceChangePassword(ForceChangePasswordCommand command) {
        var account = account(command.getUserId(), command.getUserType());
        prepare(account, command.getUserType(), command.getNewPassword(), SecurityMutationType.PASSWORD_FORCE_CHANGE,
                command.getUserId(), () -> AccountSecurityEvent.builder()
                        .userId(command.getUserId()).userType(command.getUserType())
                        .eventType(SecurityEventType.FORCE_CHANGE_PASSWORD).result(true).source(command.getSource())
                        .createdAt(LocalDateTime.now(ZoneOffset.UTC)).build()).run();
    }

    private UserAccount account(Long id, UserTypeEnum type) {
        return userAccountPort.findById(id, type)
                .orElseThrow(() -> new IllegalArgumentException(getMessage("Password.UserNonExist")));
    }

    private Runnable prepare(UserAccount account, UserTypeEnum type, String candidate, SecurityMutationType mutation,
                             Long actor, Supplier<AccountSecurityEvent> event) {
        boolean reset = mutation == SecurityMutationType.PASSWORD_RESET;
        Long id = account.getId();
        Long expected = account.getVersion();
        if (passwordEncoder.matches(candidate, account.getPassword())) {
            throw new BizException(CredentialErrorCode.HISTORY_REUSE);
        }
        var update = credentialSecurityService.preparePassword(CredentialValidateRequest.builder()
                .scene(reset ? CredentialScene.RESET_PASSWORD : CredentialScene.CHANGE_PASSWORD)
                .userId(id).username(account.getUsername()).password(candidate).userType(type).build(),
                account.getPassword());
        String encoded = passwordEncoder.encode(candidate);
        return () -> mutations.execute(id, type, mutation, () -> {
            // 只能写回校验原证明和历史时的账号版本；并发改变后需重新验证。
            boolean updated = userCredentialPort.updatePassword(id, type, encoded,
                    LocalDateTime.now(ZoneOffset.UTC), expected, reset);
            AssertionUtil.checkArgument(updated, getMessage("Password.UpdateFailed"));
            update.persist(id, encoded, reset);
            securityEventPort.publishEvent(event.get());
            revokeSessionsAfterCommit(id, actor);
            return null;
        });
    }

    /**
     * 提交后撤销该用户全部会话；事务未提交就下线会造成「会话已断而密码未变」的错觉。
     */
    private void revokeSessionsAfterCommit(Long userId, Long actorId) {
        AfterCommitActions.run(() -> sessionRevocationPort.revokeUserSessions(
                userId, SessionRevokeReason.PASSWORD_CHANGED, actorId));
    }

    private String getMessage(String code) {
        return message.getMessage(code);
    }
}
