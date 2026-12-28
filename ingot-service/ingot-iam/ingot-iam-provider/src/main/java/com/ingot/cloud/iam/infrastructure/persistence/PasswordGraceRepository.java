package com.ingot.cloud.iam.infrastructure.persistence;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import com.ingot.cloud.iam.domain.security.CredentialReservations;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAccountMapper;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.model.security.CredentialGrace.*;
import com.ingot.framework.commons.model.security.PasswordStorageMode;
import com.ingot.framework.security.credential.service.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>按全局账号串行化。只在锁外加载策略，行锁内重新读 UTC 时间和密码代次。</p>
 * @author jy
 * @since 1.0.0
 */
@Repository
public class PasswordGraceRepository implements PasswordAccountPort, CredentialReservations {
    private final IamAccountMapper accounts;
    private final CredentialPolicyLoader policies;
    private final TransactionTemplate transactions;
    private final PasswordStorageMode mode;

    public PasswordGraceRepository(IamAccountMapper accounts, CredentialPolicyLoader policies,
            PlatformTransactionManager manager, @Value(PasswordStorageMode.PROPERTY) String mode) {
        this.accounts = accounts;
        this.policies = policies;
        this.transactions = new TransactionTemplate(manager);
        this.mode = java.util.Objects.requireNonNull(PasswordStorageMode.getEnum(mode));
    }

    @Override public boolean legacyAdmission() { return mode.legacyAdmission(); }
    @Override public boolean mirrorLegacy() { return mode.mirrorLegacy(); }
    @Override public PasswordWindow window() { return policies.passwordWindow(); }
    @Override public int remaining(long id, Instant changedAt, int limit) {
        String raw = accounts.graceState(id, LocalDateTime.ofInstant(changedAt, ZoneOffset.UTC));
        if (raw == null) throw new DataAccessResourceFailureException("Password generation changed");
        return raw.isEmpty() ? limit : PasswordGraceState.parse(raw).remaining(limit);
    }

    @Override public int consumeLegacy(long id, Instant changedAt, int limit) {
        if (!legacyAdmission()) return -1;
        return transactions.execute(status -> {
            var account = accounts.lockPassword(id);
            if (account == null || !changedAt.equals(account.getPasswordChangedAt().toInstant(ZoneOffset.UTC))) return -1;
            var before = accounts.legacyRemaining(id);
            if (before == null || before <= 0) return 0;
            var state = PasswordGraceState.parse(account.getPasswordGraceState());
            if (accounts.consumeLegacy(id) != 1) throw new DataAccessResourceFailureException("Legacy grace changed");
            // 未回填的旧额度只能由有证据的离线对账折算，不从当前 G 倒推。
            if (before == state.remaining(limit) && state.uses().isEmpty() && limit <= 32) {
                accounts.saveGrace(id, new PasswordGraceState(1, state.priorUsed() + 1, state.uses()).encode());
            }
            return before - 1;
        });
    }
    @Override public void mirrorPassword(long id, int days, int warning, int remaining) {
        if (mirrorLegacy()) accounts.mirrorPassword(id, days, warning, remaining);
    }

    @Override public Reply reserve(Request request) { return apply(request, null); }
    @Override public Reply resolve(Resolution resolution) { return apply(resolution.request(), resolution.outcome()); }

    private Reply apply(Request request, String outcome) {
        var denied = new Reply(request.digest(), "DENIED");
        if (!request.matches() || (outcome == null && legacyAdmission())) return denied;
        PasswordWindow policy;
        try { policy = outcome == null || mirrorLegacy() ? window() : null; }
        catch (RuntimeException unavailable) { throw new DataAccessResourceFailureException("Password policy unavailable"); }
        return transactions.execute(status -> {
            var account = accounts.lockPassword(request.accountId());
            if (account == null || account.getPasswordChangedAt() == null) return denied;
            var changed = account.getPasswordChangedAt().toInstant(ZoneOffset.UTC);
            var original = Instant.parse(request.changedAt());
            if (!changed.equals(original))
                return outcome != null && changed.isAfter(original) ? new Reply(request.digest(), "SUPERSEDED") : denied;
            var state = PasswordGraceState.parse(account.getPasswordGraceState());
            var use = state.uses().stream().filter(item -> item.digest().equals(request.digest())).findFirst().orElse(null);
            if (use != null && "RESERVED".equals(use.state()) && (!request.operation().equals(use.operation())
                    || !request.deadline().equals(use.deadline()))) return denied;
            Instant deadline = Instant.parse(request.deadline());
            String result;
            if (outcome == null) {
                if (account.getDeletedAt() != null || !Boolean.TRUE.equals(account.getEnabled())
                        || accounts.blocked(request.accountId()) != 0 || !policy.version().equals(request.policy())) return denied;
                Instant now = Instant.now();
                var decision = policy.at(changed, Boolean.TRUE.equals(account.getMustChangePassword()), now);
                if (!deadline.isAfter(now) || deadline.isAfter(now.plusSeconds(60)) || decision.initialExpired()
                        || !decision.expired()) return denied;
                if (use != null) return new Reply(request.digest(), use.state());
                if (state.remaining(policy.limit()) == 0 || state.uses().stream()
                        .anyMatch(item -> request.operation().equals(item.operation()))) return denied;
                result = "RESERVED";
                state.uses().add(new PasswordGraceState.Use(request.digest(), result, request.operation(), request.deadline()));
            } else if ("ACTIVATED".equals(outcome)) {
                if (use == null) return denied;
                result = "USED";
                if (result.equals(use.state())) return new Reply(request.digest(), result);
                state.uses().set(state.uses().indexOf(use), new PasswordGraceState.Use(request.digest(), result, null, null));
            } else {
                if (!"ABORTED".equals(outcome) || !Instant.now().isAfter(deadline.plusSeconds(
                        SessionAuthorityConstants.SIGNATURE_WINDOW_SECONDS))) return denied;
                result = "RELEASED";
                if (use == null) return new Reply(request.digest(), result);
                if (!"RESERVED".equals(use.state())) return denied;
                state.uses().remove(use);
            }
            if (accounts.saveGrace(request.accountId(), state.encode()) != 1)
                throw new DataAccessResourceFailureException("Grace state lost");
            if (mirrorLegacy()) mirrorPassword(request.accountId(), policy.maxDays(), policy.warningDays(),
                    state.remaining(policy.limit()));
            return new Reply(request.digest(), result);
        });
    }
}
