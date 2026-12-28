package com.ingot.cloud.auth.ledger;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.utils.CookieUtil;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.OAuth2PreAuthorizationCodeRequestAuthenticationToken;
import com.ingot.framework.security.oauth2.server.authorization.jackson2.RedisObjectMapper;
import jakarta.servlet.http.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.*;
import org.springframework.security.web.context.*;

/**
 * <p>预授权SecurityContext也使用持久账本，旧Redis/JSESSIONID副本不能恢复签发能力。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerPreAuthorizationSessions implements SecurityContextRepository, SecurityContextRevokeRepository {
    private static final long DEFAULT_SECONDS = 600;
    private static final int SCHEMA = 1;
    private final JdbcSecurityLedger ledger;
    private final LedgerBffCodec json = new LedgerBffCodec();
    private final ObjectMapper contexts = contextMapper();

    /** 延迟读取仍执行权威事务，未知或已消费Cookie只得到空上下文。 */
    @Override public DeferredSecurityContext loadDeferredContext(HttpServletRequest request) {
        return new DeferredSecurityContext() {
            private SecurityContext value;
            private boolean generated;
            @Override public SecurityContext get() {
                if (value == null) { value = load(request); generated = value == null; if (generated) value = SecurityContextHolder.createEmptyContext(); }
                return value;
            }
            @Override public boolean isGenerated() { get(); return generated; }
        };
    }
    /** 兼容框架旧端口，仍执行账本读取。 */
    @Override @Deprecated public SecurityContext loadContext(HttpRequestResponseHolder holder) { return loadDeferredContext(holder.getRequest()).get(); }
    /** 只有新鲜密码认证可创建；现有上下文只能保留原证明和截止。 */
    @Override public void saveContext(SecurityContext context, HttpServletRequest request, HttpServletResponse response) {
        Authentication authentication = context.getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) { revokeContext(request); return; }
        InUser user = user(authentication);
        if (user == null) return;
        String session = sessionId(request);
        if (session == null) throw denied();
        var proof = LedgerCredentialAdmission.currentProof();
        ledger.transaction(tx -> {
            String key = tx.digest(LedgerTokenKind.PREAUTH_SESSION.getValue(), session);
            var before = tx.read(LedgerTable.TOKEN, key, false).orElse(null);
            // 码已签发后saveContext不能把消费栅栏改回ACTIVE。
            if (before != null && !LedgerCredentialStatus.ACTIVE.getValue().equals(before.fields().get(LedgerField.STATUS))) return null;
            LedgerCredentialAdmission.validate(tx, user, proof);
            before = tx.read(LedgerTable.TOKEN, key, true).orElse(null);
            if (before != null && !LedgerCredentialStatus.ACTIVE.getValue().equals(before.fields().get(LedgerField.STATUS))) return null;
            if (before == null && !Boolean.TRUE.equals(LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.VERIFIED_ATTRIBUTE))) throw denied();
            Instant cutoff = authentication instanceof OAuth2PreAuthorizationCodeRequestAuthenticationToken pre
                    ? Instant.ofEpochSecond(pre.getAuthenticationExpiresAt()) : tx.now().plusSeconds(DEFAULT_SECONDS);
            if (before != null && before.expiresAt().isBefore(cutoff)) cutoff = before.expiresAt();
            if (!cutoff.isAfter(tx.now())) throw denied();
            String window = before == null ? (String) LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.WINDOW)
                    : json.decode(before.payload(), Document.class).window();
            String payload = json.encode(new Document(SCHEMA, encode(context), proof, window));
            var fields = Map.of(LedgerField.TOKEN_TYPE, LedgerTokenKind.PREAUTH_SESSION.getValue(), LedgerField.STATUS, LedgerCredentialStatus.ACTIVE.getValue());
            if (before == null) { if (!tx.insert(LedgerTable.TOKEN, new LedgerEntry(key, 0, cutoff, payload, fields))) throw denied(); }
            else if (!tx.compareAndSet(LedgerTable.TOKEN, before.version(), new LedgerEntry(key, before.version() + 1, cutoff, payload, fields))) throw denied();
            LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.GRANT_ATTRIBUTE, key); return null;
        });
    }
    /** 不以HttpSession存在判断身份。 */
    @Override public boolean containsContext(HttpServletRequest request) { return load(request) != null; }
    /** 持久撤销预授权证明，不依赖删除Redis缓存成功。 */
    @Override public void revokeContext(HttpServletRequest request) {
        String session = sessionId(request); if (session == null) return;
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.TOKEN, tx.digest(LedgerTokenKind.PREAUTH_SESSION.getValue(), session), true).orElse(null);
            if (row != null) {
                var fields = new java.util.EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(row.fields()); fields.put(LedgerField.STATUS, LedgerCredentialStatus.REVOKED.getValue());
                if (!tx.compareAndSet(LedgerTable.TOKEN, row.version(), new LedgerEntry(row.id(), row.version() + 1, row.expiresAt(), row.payload(), fields))) throw denied();
            }
            return null;
        });
    }
    /** 签发授权码时消费同一预授权会话，失败回滚整个授权事务。 */
    public static void consume(JdbcSecurityLedger tx, String grant, String sid) {
        var row = tx.read(LedgerTable.TOKEN, grant, true).orElseThrow(LedgerPreAuthorizationSessions::denied);
        if (!row.expiresAt().isAfter(tx.now()) || !LedgerTokenKind.PREAUTH_SESSION.getValue().equals(row.fields().get(LedgerField.TOKEN_TYPE))
                || !LedgerCredentialStatus.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))) throw denied();
        var fields = new java.util.EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(row.fields());
        fields.put(LedgerField.STATUS, LedgerCredentialStatus.CONSUMED.getValue()); fields.put(LedgerField.FAMILY_ID, sid);
        if (!tx.compareAndSet(LedgerTable.TOKEN, row.version(), new LedgerEntry(row.id(), row.version() + 1, row.expiresAt(), row.payload(), fields))) throw denied();
    }
    private SecurityContext load(HttpServletRequest request) {
        String session = sessionId(request); if (session == null) return null;
        return ledger.transaction(tx -> {
            String key = tx.digest(LedgerTokenKind.PREAUTH_SESSION.getValue(), session);
            var row = tx.read(LedgerTable.TOKEN, key, false).orElse(null);
            if (row == null || !row.expiresAt().isAfter(tx.now()) || !LedgerCredentialStatus.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))) return null;
            var doc = json.decode(row.payload(), Document.class); if (doc.schemaVersion() != SCHEMA) throw denied();
            SecurityContext context = decode(doc.context()); InUser user = user(context.getAuthentication());
            if (user == null) return null;
            try { LedgerCredentialAdmission.validate(tx, user, doc.proof()); }
            catch (BadCredentialsException invalid) { return null; }
            LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE, doc.proof());
            LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.WINDOW, doc.window());
            LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.GRANT_ATTRIBUTE, key);
            return context;
        });
    }
    private static InUser user(Authentication authentication) {
        Object value = authentication;
        while (value instanceof Authentication nested) value = nested.getPrincipal();
        return value instanceof InUser user ? user : null;
    }
    private String sessionId(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) return session.getId();
        if (request.getCookies() != null) for (Cookie cookie : request.getCookies()) if (CookieUtil.SESSION_ID_NAME.equals(cookie.getName())) {
            String value = cookie.getValue();
            try { String decoded = new String(java.util.Base64.getDecoder().decode(value), java.nio.charset.StandardCharsets.US_ASCII); if (decoded.matches("[A-Za-z0-9_-]{16,128}")) return decoded; }
            catch (IllegalArgumentException ignored) { /* 普通Servlet容器使用原始Cookie。 */ }
            return value.matches("[A-Za-z0-9_-]{16,128}") ? value : null;
        }
        return null;
    }
    private String encode(SecurityContext context) { try { return contexts.writeValueAsString(context); } catch (IOException error) { throw unavailable(); } }
    private SecurityContext decode(String context) { try { return contexts.readValue(context, SecurityContext.class); } catch (IOException error) { throw unavailable(); } }
    private static ObjectMapper contextMapper() { var mapper = new ObjectMapper(); RedisObjectMapper.config(mapper); return mapper; }
    private static BadCredentialsException denied() { return new BadCredentialsException("Preauthorization session is unavailable"); }
    private IllegalStateException unavailable() { return new IllegalStateException("Preauthorization serialization unavailable"); }
    /**
     * <p>已知类型的加密上下文外壳。</p>
     * @param schemaVersion 存储版本
     * @param context 安全白名单上下文JSON
     * @param proof 原始凭据代次
     * @author jy
     * @since 1.0.0
     */
    private record Document(int schemaVersion, String context, Map<String, Long> proof, String window) {
        @Override public String toString() { return "PreauthorizationDocument[redacted]"; }
    }
}
