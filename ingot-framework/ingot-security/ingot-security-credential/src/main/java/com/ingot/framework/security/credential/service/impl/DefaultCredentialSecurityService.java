package com.ingot.framework.security.credential.service.impl;

import com.ingot.framework.security.credential.service.PasswordAccountPort;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.credential.model.CredentialScene;
import com.ingot.framework.security.credential.policy.PasswordPolicy;
import com.ingot.framework.security.credential.model.PasswordCheckResult;
import com.ingot.framework.security.credential.model.PolicyCheckContext;
import com.ingot.framework.security.credential.model.domain.PasswordExpiration;
import com.ingot.framework.security.credential.model.request.CredentialValidateRequest;
import com.ingot.framework.security.credential.policy.PasswordExpirationPolicy;
import com.ingot.framework.security.credential.policy.PasswordHistoryPolicy;
import com.ingot.framework.security.credential.service.CredentialPolicyLoader;
import com.ingot.framework.security.credential.service.CredentialSecurityService;
import com.ingot.framework.security.credential.service.PasswordExpirationService;
import com.ingot.framework.security.credential.service.PasswordHistoryService;
import com.ingot.framework.security.credential.validator.PasswordValidator;
import lombok.RequiredArgsConstructor;

/**
 * 凭证安全服务默认实现
 * <p>提供本地校验能力，自动查询历史密码和过期信息</p>
 *
 * @author jymot
 * @since 2026-01-24
 */
@RequiredArgsConstructor
public class DefaultCredentialSecurityService implements CredentialSecurityService {
    private final PasswordValidator passwordValidator;
    private final PasswordHistoryService passwordHistoryService;
    private final PasswordExpirationService passwordExpirationService;
    private final CredentialPolicyLoader credentialPolicyLoader;
    @lombok.Setter
    private PasswordAccountPort accountState;

    private record Policies(List<PasswordPolicy> all, int historySize, PasswordExpirationPolicy expiration) {}

    private Policies policies() {
        var all = List.copyOf(credentialPolicyLoader.loadPolicies());
        int size = 0;
        PasswordExpirationPolicy expiration = null;
        for (var policy : all) {
            if (policy instanceof PasswordHistoryPolicy history && history.isEnabled()) {
                size = history.getCheckCount();
                if (size < 1) throw new IllegalStateException("Invalid password history size");
            }
            if (policy instanceof PasswordExpirationPolicy expiry && expiry.isEnabled()) {
                if (expiry.getMaxDays() <= 0) continue;
                expiration = expiry;
            }
        }
        return new Policies(all, size, expiration);
    }

    @Override
    public PasswordCheckResult validate(CredentialValidateRequest request) {
        var snapshot = policies();
        var result = validate(request, snapshot, null);
        // 兼容只提供原文的旧调用方。账号用例统一走 preparePassword，复用账号实际编码。
        if (result.isPassed() && request.getUserId() != null && request.isAutoProcessUpdatePasswordLogic()) {
            if (snapshot.historySize() > 0) {
                passwordHistoryService.saveHistory(request.getUserId(), request.getPassword(), snapshot.historySize());
            }
            updateExpiration(request.getUserId(), snapshot.expiration(), false);
        }
        if (!request.isManualProcessError()) result.ifErrorThrow();
        return result;
    }

    private PasswordCheckResult validate(CredentialValidateRequest request, Policies snapshot, String previous) {
        var id = request.getUserId();
        var scene = request.getScene();
        var context = PolicyCheckContext.builder().scene(scene).password(request.getPassword())
                .username(request.getUsername()).phone(request.getPhone()).email(request.getEmail())
                .userType(request.getUserType()).userId(id);
        if (id != null && snapshot.historySize() > 0
                && (scene == CredentialScene.CHANGE_PASSWORD || scene == CredentialScene.RESET_PASSWORD)) {
            var hashes = new ArrayList<String>();
            // 调用方已直接校验当前账号哈希。它占用一个名额，不能重复比较。
            int remaining = snapshot.historySize() - (previous == null ? 0 : 1);
            if (remaining > 0) {
                for (var row : passwordHistoryService.getRecentHistory(id, snapshot.historySize())) {
                    if (!row.getPasswordHash().equals(previous)) hashes.add(row.getPasswordHash());
                    if (hashes.size() == remaining) break;
                }
            }
            context.oldPasswordHashes(hashes);
        }
        if (scene == CredentialScene.LOGIN && id != null && snapshot.expiration() != null
                && snapshot.expiration().getMaxDays() > 0) {
            if (accountState != null && !accountState.legacyAdmission()) {
                var time = request.getPasswordChangedAt();
                if (time == null) throw new IllegalStateException("Missing password change time");
                var expiry = snapshot.expiration();
                int remaining = expiry.expiredAt(time, LocalDateTime.now(ZoneOffset.UTC))
                        ? accountState.remaining(id, time.toInstant(ZoneOffset.UTC), expiry.getGraceLoginCount()) : 0;
                return passwordValidator.validate(context.lastPasswordChangedAt(time)
                        .graceLoginRemaining(remaining).build(), snapshot.all());
            }
            PasswordExpiration state = passwordExpirationService.getByUserId(id);
            var changedAt = changedAt(request.getPasswordChangedAt(), state);
            if (changedAt == null && request.getUserType() == UserTypeEnum.ADMIN) {
                throw new IllegalStateException("Missing account password change time");
            }
            context.lastPasswordChangedAt(changedAt)
                    .graceLoginRemaining(state == null ? 0 : state.getGraceLoginRemaining());
        }
        return passwordValidator.validate(context.build(), snapshot.all());
    }

    @Override
    public PasswordUpdate preparePassword(CredentialValidateRequest request, String previousEncoded) {
        var snapshot = policies();
        validate(request, snapshot, previousEncoded).ifErrorThrow();
        return (id, encoded, forceChange) -> {
            if (snapshot.historySize() > 0) {
                passwordHistoryService.saveEncodedHistory(id, encoded, previousEncoded, snapshot.historySize());
            }
            updateExpiration(id, snapshot.expiration(), forceChange);
        };
    }

    @Override
    public void savePasswordHistory(Long userId, String password) {
        int size = policies().historySize();
        if (size > 0) passwordHistoryService.saveHistory(userId, password, size);
    }

    @Override
    public void updatePasswordExpiration(Long userId) {
        updateExpiration(userId, policies().expiration(), false);
    }

    private void updateExpiration(Long id, PasswordExpirationPolicy expiry, boolean forceChange) {
        if (accountState != null) {
            if (accountState.mirrorLegacy()) accountState.mirrorPassword(id,
                    expiry == null ? 0 : expiry.getMaxDays(), expiry == null ? 0 : expiry.getWarningDaysBefore(),
                    expiry == null ? 0 : expiry.getGraceLoginCount());
            return;
        }
        if (expiry == null) return;
        passwordExpirationService.updateLastChanged(id, expiry.getMaxDays(), expiry.getGraceLoginCount(),
                expiry.getWarningDaysBefore());
        if (forceChange) markForceChange(id, true);
    }

    @Override
    public void markForceChange(Long userId, boolean forceChange) {
        if (accountState != null && !accountState.mirrorLegacy()) return;
        passwordExpirationService.updateForceChange(userId, forceChange);
    }

    private static LocalDateTime changedAt(LocalDateTime accountTime, PasswordExpiration state) {
        return accountTime != null || state == null ? accountTime : state.getLastChangedAt();
    }

    @Override
    public GraceLogin prepareGraceLogin() {
        if (accountState != null && !accountState.legacyAdmission()) return (id, changed) -> -1;
        var expiry = policies().expiration();
        return (userId, accountTime) -> {
            if (expiry == null || expiry.getMaxDays() == 0) return -1;
            var state = passwordExpirationService.getByUserId(userId);
            var changedAt = changedAt(accountTime.get(), state);
            if (state == null || !expiry.expiredAt(changedAt, LocalDateTime.now(ZoneOffset.UTC))) {
                return -1;
            }
            if (accountState != null) return accountState.consumeLegacy(userId, changedAt.toInstant(ZoneOffset.UTC),
                    expiry.getGraceLoginCount());
            return passwordExpirationService.decrementGraceLogin(userId);
        };
    }
}
