package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;

/**
 * <p>BFF 密文业务版本与控制表版本独立。固定白名单，不序列化会话、请求或签发结果。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class LedgerBffPayloads {
    static final int VERSION = 2;
    private static final String COOKIE = "bff-cookie-v2:";
    private static final String RESULT = "bff-result-v2:";
    private static final LedgerBffCodec JSON = new LedgerBffCodec();

    private LedgerBffPayloads() { }

    /** sid、root、代次、原操作与截止只读经 AAD 认证的 token 索引。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Cookie(String appId, String domain, String clientId, String bindingDigest, long bindingEpoch,
                  String fingerprint, BffFingerprintMode mode, long createdAt, long recoveryExpiresAt) {
        Cookie {
            Objects.requireNonNull(appId);
            Objects.requireNonNull(domain);
            Objects.requireNonNull(clientId);
            Objects.requireNonNull(bindingDigest);
            if (bindingEpoch < 1 || createdAt < 1 || recoveryExpiresAt < createdAt || (fingerprint != null && mode == null))
                throw invalid();
        }

        BffSession view(LedgerEntry row, String raw) {
            var fields = row.fields();
            if (!LedgerTokenKind.BFF_COOKIE.getValue().equals(fields.get(LedgerField.TOKEN_TYPE))
                    || row.expiresAt() == null) throw invalid();
            var value = new BffSession();
            value.setAppId(appId);
            value.setDomain(domain);
            value.setClientId(clientId);
            value.setBindingEpoch(bindingEpoch);
            value.setFingerprint(fingerprint);
            value.setFingerprintMode(mode);
            value.setCreatedAt(createdAt);
            value.setRecoveryExpiresAt(recoveryExpiresAt);
            value.setSessionId(raw);
            value.setExpiresAt(row.expiresAt().getEpochSecond());
            value.setRootId(Objects.requireNonNull(fields.get(LedgerField.ROOT_ID)));
            value.setSid(Objects.requireNonNull(fields.get(LedgerField.SID)));
            value.setTransactionId(Objects.requireNonNull(fields.get(LedgerField.FAMILY_ID)));
            value.setGeneration(Long.parseLong(fields.get(LedgerField.GENERATION)));
            return value;
        }
        @Override public String toString() { return "Cookie[redacted]"; }
    }

    /** 固定结果归属。操作 ID、摘要、绑定、来源 root 与代次、结果 sid 和时间取 operation 索引。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Reference(BffTransactionKind kind, long version, String appId, AuthorizationDomain domain,
                     long sourceBindingEpoch, String sourceSid, String sourceContextVersion, Long sourceUserId,
                     String sourceFingerprint, BffFingerprintMode sourceFingerprintMode, String targetTenantId,
                     long authenticationExpiresAt, String rootId, long generation, String cookieDigest, String accessDigest) {
        Reference {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(appId);
            Objects.requireNonNull(domain);
            Objects.requireNonNull(rootId);
            Objects.requireNonNull(cookieDigest);
            Objects.requireNonNull(accessDigest);
            if (version < 1 || generation < 0 || sourceBindingEpoch < 0) throw invalid();
        }

        boolean ownsAccess(LedgerEntry token, String sid) {
            return accessDigest.equals(token.id())
                    && LedgerTokenKind.matchesAccess(token, sid, rootId, Long.toString(generation));
        }

        void verify(LedgerEntry row, BffSession result) {
            if (!row.id().equals(result.getTransactionId()) || !rootId.equals(result.getRootId())
                    || !appId.equals(result.getAppId()) || !domain.getValue().equals(result.getDomain())
                    || generation != result.getGeneration() || !result.getSid().equals(row.fields().get(LedgerField.RESULT_SID))
                    || !BffLoginStage.COMPLETED.getValue().equals(row.fields().get(LedgerField.STATUS))) throw invalid();
        }
        @Override public String toString() { return "Reference[redacted]"; }
    }

    /** 只有恢复期内存在一份可逆值。擦除后不再从其他对象回填。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Completion(Reference reference, String recoverableCookie, boolean erased) {
        Completion {
            if (reference == null || erased != (recoverableCookie == null)) throw invalid();
        }

        LoginTransaction transaction(LedgerEntry row, String rawBinding) {
            var fields = row.fields();
            if (!BffLoginStage.COMPLETED.getValue().equals(fields.get(LedgerField.STATUS))
                    || !fields.containsKey(LedgerField.BINDING_DIGEST) || !fields.containsKey(LedgerField.REQUEST_DIGEST)
                    || !fields.containsKey(LedgerField.RESULT_SID)) throw invalid();
            var value = new LoginTransaction();
            value.setAppId(reference.appId());
            value.setDomain(reference.domain());
            value.setTransactionId(row.id());
            value.setBindingId(rawBinding);
            value.setStage(BffLoginStage.COMPLETED);
            value.setKind(reference.kind());
            value.setVersion(reference.version());
            value.setSourceRootId(fields.get(LedgerField.ROOT_ID));
            value.setSourceGeneration(Long.parseLong(fields.get(LedgerField.GENERATION)));
            value.setSourceBindingEpoch(reference.sourceBindingEpoch());
            value.setSourceSid(reference.sourceSid());
            value.setSourceContextVersion(reference.sourceContextVersion());
            value.setSourceUserId(reference.sourceUserId());
            value.setSourceFingerprint(reference.sourceFingerprint());
            value.setSourceFingerprintMode(reference.sourceFingerprintMode());
            value.setTargetTenantId(reference.targetTenantId());
            value.setIssuedSid(fields.get(LedgerField.RESULT_SID));
            value.setResultSessionId(recoverableCookie);
            value.setAuthenticationExpiresAt(reference.authenticationExpiresAt());
            value.setExpiresAt(row.expiresAt().getEpochSecond());
            value.setRecoveryExpiresAt(Instant.parse(fields.get(LedgerField.RECOVERY_EXPIRES_AT)).getEpochSecond());
            return value;
        }
        @Override public String toString() { return "Completion[redacted]"; }
    }

    static String encodeCookie(BffSession value, String binding) {
        return COOKIE + JSON.encode(new Cookie(value.getAppId(), value.getDomain(), value.getClientId(), binding,
                value.getBindingEpoch(), value.getFingerprint(), value.getFingerprintMode(), value.getCreatedAt(),
                value.getRecoveryExpiresAt()));
    }

    static Cookie cookie(LedgerEntry row) {
        if (!row.payload().startsWith(COOKIE)) return null;
        var result = JSON.decode(row.payload().substring(COOKIE.length()), Cookie.class);
        if (result == null) throw invalid();
        return result;
    }

    static String encodeResult(LoginTransaction value, BffSession result, String cookieDigest, String accessDigest) {
        var ref = new Reference(value.getKind(), value.getVersion(), value.getAppId(), value.getDomain(),
                value.getSourceBindingEpoch(), value.getSourceSid(), value.getSourceContextVersion(), value.getSourceUserId(),
                value.getSourceFingerprint(), value.getSourceFingerprintMode(), value.getTargetTenantId(),
                value.getAuthenticationExpiresAt(), result.getRootId(), result.getGeneration(), cookieDigest, accessDigest);
        return RESULT + JSON.encode(new Completion(ref, result.getSessionId(), false));
    }

    static boolean compact(String payload) { return payload.startsWith(RESULT); }

    static Completion completion(String payload) {
        if (!compact(payload)) throw invalid();
        var result = JSON.decode(payload.substring(RESULT.length()), Completion.class);
        if (result == null) throw invalid();
        return result;
    }

    static void erase(JdbcSecurityLedger tx, LedgerEntry operation, Completion value) {
        if (value.erased()) return;
        String payload = RESULT + JSON.encode(new Completion(value.reference(), null, true));
        var next = new LedgerEntry(operation.id(), operation.version() + 1, operation.expiresAt(), payload, operation.fields());
        if (!tx.compareAndSet(LedgerTable.OPERATION, operation.version(), next)) throw invalid();
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid BFF recovery reference");
    }
}
