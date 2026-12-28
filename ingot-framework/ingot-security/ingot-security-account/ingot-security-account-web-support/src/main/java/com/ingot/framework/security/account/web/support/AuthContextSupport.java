package com.ingot.framework.security.account.web.support;

import com.ingot.framework.commons.model.security.CredentialGrace;
import com.ingot.framework.security.credential.service.PasswordAccountPort;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.dao.DataAccessResourceFailureException;

import com.ingot.framework.commons.model.security.CredentialExpirationReason;
import com.ingot.framework.commons.model.security.UserDetailsResponse;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.domain.model.LockState;
import com.ingot.framework.security.account.domain.model.LockoutPolicy;
import com.ingot.framework.security.account.domain.port.outbound.LockStatePort;
import com.ingot.framework.security.account.domain.port.outbound.UserAccountPort;
import com.ingot.framework.security.account.domain.service.AccountLockoutPolicyLoader;
import com.ingot.framework.security.core.userdetails.InUserMetaKeys;
import com.ingot.framework.security.credential.model.CredentialErrorCode;
import com.ingot.framework.security.credential.model.CredentialScene;
import com.ingot.framework.security.credential.model.PasswordCheckResult;
import com.ingot.framework.security.credential.model.request.CredentialValidateRequest;
import com.ingot.framework.security.credential.service.CredentialSecurityService;
import com.ingot.framework.security.credential.service.InitialPasswordService;
import lombok.RequiredArgsConstructor;

/**
 * <p>填充 IAM / Member 登录认证状态、过期提示原因与锁定上下文。</p>
 * <p>
 * 仅在用户名/密码登录场景（{@code /inner/user/details}）调用一次，负责把账号的
 * “硬过期决策 + 软上下文 meta” 同步到 {@link UserDetailsResponse}，供 Auth 侧的
 * {@code InUserDetailsChecker} / {@code DefaultUserCredentialChecker} 做精细化决策。
 * </p>
 *
 * <h3>填充语义</h3>
 * <ol>
 *   <li><b>硬决策</b>（阻断登录）：密码硬过期时将 {@code credentialsNonExpired=false}，
 *       Auth 侧会直接抛出 {@code CredentialsExpiredException}</li>
 *   <li><b>软上下文</b>（辅助决策）：通过 {@code meta} 传递锁定时间、失败计数、阈值等，
 *       Auth 侧据此生成友好提示。key 定义见 {@link InUserMetaKeys}</li>
 * </ol>
 *
 * <h3>可选依赖（按需降级）</h3>
 * <ul>
 *   <li>IAM 强制依赖在启动时验证，必需状态读取失败中止认证。</li>
 *   <li>{@code credentialSecurityService} 为 {@code null} 或业务侧未启用密码策略时：跳过硬过期判定</li>
 *   <li>{@code lockStatePort} 为 {@code null}、{@code lockoutPolicyLoader} 未启用锁定策略时：跳过 meta 填充</li>
 * </ul>
 * <p>这使得 Member 等 baseline 场景（不启用密码过期/自动锁定策略）可以不注入上述依赖，
 * 调用方仍可安全使用本工具，不会导致启动失败或空指针。</p>
 *
 * <h3>使用示例</h3>
 * <pre>{@code
 * // IAM / Member IdentityResolver 登录场景
 * UserDetailsResponse response = identityMap(user);
 * authContextSupport.fill(response, userId, userType);
 * return response;
 * }</pre>
 *
 * @author jymot
 * @since 2026-02-14
 */
@RequiredArgsConstructor
public class AuthContextSupport {

    private final CredentialSecurityService credentialSecurityService;
    private final LockStatePort lockStatePort;
    private final AccountLockoutPolicyLoader lockoutPolicyLoader;
    private final InitialPasswordService initialPasswordService;
    private final UserAccountPort userAccountPort;
    @lombok.Setter
    private PasswordAccountPort accountState;

    /**
     * 填充认证上下文到 {@link UserDetailsResponse}
     * <p>宽限期 / 即将过期属于用户感知提示，不走此方法，应由登录后的用户信息接口单独返回。</p>
     *
     * @param result   待填充的响应对象，为 {@code null} 时直接返回
     * @param userId   用户 ID
     * @param userType 用户类型
     */
    public void fill(UserDetailsResponse result, Long userId, UserTypeEnum userType) {
        if (result == null) {
            return;
        }

        try {
            fillVerified(result, userId, userType);
        } catch (RuntimeException failure) {
            if (userType == UserTypeEnum.ADMIN) {
                throw new DataAccessResourceFailureException("Account security facts unavailable", failure);
            }
            throw failure;
        }
    }

    private void fillVerified(UserDetailsResponse result, Long userId, UserTypeEnum userType) {
        if (userType == UserTypeEnum.ADMIN && (credentialSecurityService == null || lockStatePort == null
                || lockoutPolicyLoader == null || initialPasswordService == null || userAccountPort == null)) {
            throw new DataAccessResourceFailureException("Missing IAM security port");
        }
        Map<String, Object> meta = new HashMap<>();
        if (result.getMeta() != null) {
            meta.putAll(result.getMeta());
        }
        meta.remove(CredentialGrace.META);
        CredentialExpirationReason expirationReason = null;

        // 1. 硬过期判定：仅在账号可登录（已启用且未锁定）且注入了凭证服务时执行
        if (credentialSecurityService != null
                && Boolean.TRUE.equals(result.getEnabled())
                && !Boolean.TRUE.equals(result.getLocked())) {
            var account = userAccountPort == null ? null : userAccountPort.findById(userId, userType).orElse(null);
            if (account == null && userType == UserTypeEnum.ADMIN) {
                throw new DataAccessResourceFailureException("Missing account");
            }
            if (accountState != null && userType == UserTypeEnum.ADMIN && !accountState.legacyAdmission()) {
                var changed = account.getPasswordChangedAt().toInstant(java.time.ZoneOffset.UTC);
                var window = accountState.window();
                var decision = window.at(changed, Boolean.TRUE.equals(account.getMustChangePwd()), java.time.Instant.now());
                if (decision.initialExpired()) {
                    expirationReason = CredentialExpirationReason.INITIAL_PASSWORD_EXPIRED;
                } else if (decision.expired() && accountState.remaining(userId, changed, window.limit()) <= 0) {
                    expirationReason = CredentialExpirationReason.PASSWORD_EXPIRED;
                }
                if (expirationReason != null) result.setCredentialsNonExpired(false);
                else meta.put(CredentialGrace.META, (decision.expired() ? "reserve" : "current") + "|"
                        + changed + "|" + window.version() + "|" + (decision.cutoff() == null ? "-" : decision.cutoff()));
            } else {
                PasswordCheckResult checkResult = credentialSecurityService.validate(
                        CredentialValidateRequest.builder().scene(CredentialScene.LOGIN)
                                .userId(userId).userType(userType)
                                .passwordChangedAt(account == null ? null : account.getPasswordChangedAt())
                                .manualProcessError(true).build());
                if (!checkResult.isPassed()) {
                    result.setCredentialsNonExpired(false);
                    expirationReason = checkResult.getFailureCode() == CredentialErrorCode.EXPIRED
                            ? CredentialExpirationReason.PASSWORD_EXPIRED : CredentialExpirationReason.UNKNOWN;
                }
                if (initialPasswordService != null && account != null && Boolean.TRUE.equals(account.getMustChangePwd())
                        && initialPasswordService.isExpired(account.getPasswordChangedAt())) {
                    result.setCredentialsNonExpired(false);
                    expirationReason = CredentialExpirationReason.INITIAL_PASSWORD_EXPIRED;
                }
            }
        }

        // 2. 合并锁定上下文和本次过期原因，保留已有的其他 meta。
        meta.putAll(buildMeta(userId, userType, result));
        if (Boolean.FALSE.equals(result.getCredentialsNonExpired())) {
            if (expirationReason != null) {
                meta.put(InUserMetaKeys.CREDENTIAL_EXPIRATION_REASON, expirationReason.getValue());
            } else {
                meta.putIfAbsent(InUserMetaKeys.CREDENTIAL_EXPIRATION_REASON,
                        CredentialExpirationReason.UNKNOWN.getValue());
            }
        } else {
            meta.remove(InUserMetaKeys.CREDENTIAL_EXPIRATION_REASON);
        }
        if (!meta.isEmpty() || result.getMeta() != null) {
            result.setMeta(meta);
        }
    }

    private Map<String, Object> buildMeta(Long userId, UserTypeEnum userType, UserDetailsResponse result) {
        Map<String, Object> meta = new HashMap<>(4);

        LockoutPolicy policy = lockoutPolicyLoader != null
                ? lockoutPolicyLoader.getLockoutPolicy(userType) : null;
        if (policy != null && policy.enabled()) {
            meta.put(InUserMetaKeys.MAX_FAILED_ATTEMPTS, policy.maxAttempts());
            meta.put(InUserMetaKeys.HINT_AFTER_ATTEMPTS, policy.hintAfterAttempts());
        }

        if (lockStatePort == null) {
            return meta;
        }

        Optional<LockState> lockStateOpt = lockStatePort.findByUser(userId, userType);
        if (lockStateOpt.isPresent()) {
            LockState lockState = lockStateOpt.get();
            if (lockState.requireSettled()) result.setLocked(true);
            // 锁定状态下若为临时锁定，传递到期时间（ISO-8601 字符串，避免 Jackson 序列化差异）
            if (Boolean.TRUE.equals(result.getLocked()) && lockState.getLockedUntil() != null) {
                meta.put(InUserMetaKeys.LOCKED_UNTIL, lockState.getLockedUntil().toString());
            }
            // 未锁定时传递当前失败次数，供 DefaultUserCredentialChecker 做分级提示
            if (!Boolean.TRUE.equals(result.getLocked())
                    && lockState.getFailedLoginCount() != null) {
                meta.put(InUserMetaKeys.FAILED_LOGIN_COUNT, lockState.getFailedLoginCount());
            }
        }
        return meta;
    }
}
