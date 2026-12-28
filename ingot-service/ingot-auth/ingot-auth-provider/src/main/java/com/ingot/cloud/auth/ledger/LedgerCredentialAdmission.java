package com.ingot.cloud.auth.ledger;

import com.ingot.framework.commons.model.security.CredentialGrace;
import com.ingot.framework.commons.model.security.PasswordStorageMode;
import java.util.Map;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.CredentialAdmission;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * <p>凭据代次与正式会话的租户撤销范围分开，证明只来自当前验证过的服务端请求。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerCredentialAdmission implements CredentialAdmission {
    /** 仅服务端授权快照中的凭据代次。 */
    public static final String PROOF_ATTRIBUTE = "ingot.ledger.credentialProof";
    /** 当前请求使用的持久预授权会话主键，不从客户端参数接收。 */
    public static final String GRANT_ATTRIBUTE = "ingot.ledger.preauthGrant";
    /** 仅新鲜凭据验证可创建预授权会话；恢复读取不能创建新会话。 */
    public static final String VERIFIED_ATTRIBUTE = "ingot.ledger.freshCredentialVerified";
    /** 凭据范围与正式在线范围不能共用。 */
    public static final String PURPOSE = "ledger-credential-admission";
    static final String WINDOW = "ingot.ledger.passwordWindow";
    private final JdbcSecurityLedger ledger;
    @lombok.NonNull private final PasswordStorageMode storageMode;

    LedgerCredentialAdmission(JdbcSecurityLedger ledger) {
        this(ledger, PasswordStorageMode.TARGET);
    }

    @Override public void verifiedPassword(InUser user, Map<String, Long> proof) {
        if (!com.ingot.framework.commons.model.security.UserTypeEnum.ADMIN.getValue().equals(user.getUserType())) {
            verified(user, proof);
            return;
        }
        var window = user.getMetaValue(CredentialGrace.META, String.class);
        if (storageMode.legacyAdmission() != (window == null)) throw denied();
        if (window != null) LedgerPasswordGrace.cutoff(window);
        verified(user, proof);
        requestAttribute(WINDOW, window);
    }

    /** 创建或读取独立凭据代次，必须先于重新读取权威密码。 */
    @Override public Map<String, Long> capture(InUser user) {
        return ledger.transaction(tx -> {
            String key = key(tx, user);
            var row = tx.read(LedgerTable.SCOPE, key, true).orElse(null);
            if (row == null) {
                var initial = new LedgerEntry(key, 0, null, "{}", Map.of(LedgerField.SUBJECT_ID, user.getId().toString(),
                        LedgerField.SCOPE_EPOCH, "0", LedgerField.STATUS, LedgerScopeStatus.ACTIVE.getValue()));
                if (!tx.insert(LedgerTable.SCOPE, initial)) throw denied();
                row = initial;
            }
            if (!LedgerScopeStatus.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))) throw denied();
            return Map.of(key, Long.valueOf(row.fields().get(LedgerField.SCOPE_EPOCH)));
        });
    }
    /** 新鲜密码验证之后再次核对，证明随请求进入预授权存储或正式签发。 */
    @Override public void verified(InUser user, Map<String, Long> proof) {
        ledger.transaction(tx -> { validate(tx, user, proof); return null; });
        requestAttribute(WINDOW, null);
        requestAttribute(PROOF_ATTRIBUTE, proof);
        requestAttribute(VERIFIED_ATTRIBUTE, Boolean.TRUE);
    }
    /** 在同一签发事务中核对账号、阻断状态和预期代次。 */
    public static void validate(JdbcSecurityLedger tx, InUser user, Map<String, Long> proof) {
        if (user == null || user.getId() == null || user.getUserType() == null
                || proof == null || proof.size() != 1 || !proof.containsKey(key(tx, user))) throw denied();
        var row = tx.read(LedgerTable.SCOPE, key(tx, user), true).orElseThrow(LedgerCredentialAdmission::denied);
        if (!LedgerScopeStatus.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))
                || !Long.toString(proof.get(row.id())).equals(row.fields().get(LedgerField.SCOPE_EPOCH))) throw denied();
    }
    /** 凭据变更持久栅栏；账号业务写入之前先阻断，完成后必须以新代次解除。 */
    public void fence(Long accountId, String userType, boolean blocked) {
        ledger.transaction(tx -> { advance(tx, accountId, userType, blocked); return null; });
    }

    /** 账号域撤销必须同时使已打开、尚未换码的旧密码证明失效，不改变其他租户正式会话范围。 */
    public static void invalidateCredentials(JdbcSecurityLedger tx, Long accountId) {
        var types = java.util.Arrays.stream(com.ingot.framework.commons.model.security.UserTypeEnum.values())
                .sorted(java.util.Comparator.comparing(type -> tx.digest(PURPOSE, type.getValue() + ":" + accountId))).toList();
        for (var type : types) advance(tx, accountId, type.getValue(), null);
    }

    private static void advance(JdbcSecurityLedger tx, Long accountId, String userType, Boolean blocked) {
            String key = tx.digest(PURPOSE, userType + ":" + accountId);
            var row = tx.read(LedgerTable.SCOPE, key, true).orElse(null);
            var fields = new java.util.EnumMap<LedgerField, String>(LedgerField.class);
            if (row != null) fields.putAll(row.fields());
            fields.put(LedgerField.SUBJECT_ID, accountId.toString());
            // 普通撤销只能使证明失效，不能解除另一持久变更操作持有的阻断。
            if (blocked != null || row == null) fields.put(LedgerField.STATUS, (Boolean.TRUE.equals(blocked) ? LedgerScopeStatus.BLOCKED : LedgerScopeStatus.ACTIVE).getValue());
            fields.put(LedgerField.SCOPE_EPOCH, Long.toString(row == null ? 1 : Math.addExact(Long.parseLong(row.fields().get(LedgerField.SCOPE_EPOCH)), 1)));
            if (row == null) { if (!tx.insert(LedgerTable.SCOPE, new LedgerEntry(key, 0, null, "{}", fields))) throw denied(); }
            else if (!tx.compareAndSet(LedgerTable.SCOPE, row.version(), new LedgerEntry(key, row.version() + 1, null, row.payload(), fields))) throw denied();
    }
    /** 读取本请求的已验证证明，外部HTTP头同名值没有作用。 */
    @SuppressWarnings("unchecked") public static Map<String, Long> currentProof() { return (Map<String, Long>) requestAttribute(PROOF_ATTRIBUTE); }
    /** 读取服务端请求属性。 */
    public static Object requestAttribute(String name) {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes context ? context.getRequest().getAttribute(name) : null;
    }
    /** 写入服务端请求属性，不写浏览器或共享Redis。 */
    public static void requestAttribute(String name, Object value) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes context) context.getRequest().setAttribute(name, value);
    }
    private static String key(JdbcSecurityLedger tx, InUser user) { return tx.digest(PURPOSE, user.getUserType() + ":" + user.getId()); }
    private static BadCredentialsException denied() { return new BadCredentialsException("Credential authorization changed"); }
}
