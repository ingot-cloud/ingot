package com.ingot.cloud.auth.ledger;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ingot.framework.commons.model.security.*;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * <p>IAM业务写入前持久阻断；只根据同一IAM操作的已认证终态解除，未知结果无限保持阻断。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerMutationFences {
    /** 持久outbox任务的受控类型前缀。 */
    public static final String TASK_PREFIX = "mutation:";
    static final String OP_PURPOSE = "ledger-iam-mutation";
    private static final String OWNER = "mutationOwner";
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final JdbcSecurityLedger ledger;
    private final SecurityRetentionProperties retention;
    private final LedgerAuthorizations authorizations;
    private final Function<SecurityMutationRequest, SecurityMutationResult> results;
    /** 结果解析器只能连接IAM已认证的只读端口，测试可注入持久结果fixture。 */
    public LedgerMutationFences(JdbcSecurityLedger ledger, LedgerAuthorizations authorizations,
            Function<SecurityMutationRequest, SecurityMutationResult> results) {
        this(ledger, authorizations, results, new SecurityRetentionProperties());
    }

    /** 兼容阶段只写旧操作格式，确认链路就绪后才写固定证明。 */
    public LedgerMutationFences(JdbcSecurityLedger ledger, LedgerAuthorizations authorizations,
            Function<SecurityMutationRequest, SecurityMutationResult> results, SecurityRetentionProperties retention) {
        this.retention = retention;
        this.ledger = ledger; this.authorizations = authorizations; this.results = results;
    }
    /** 幂等建立凭据阻断、正式范围撤销、操作和可靠恢复任务；不执行任何跨库RPC。 */
    public void block(SecurityMutationRequest request) {
        ledger.transaction(tx -> {
            String id = tx.digest(OP_PURPOSE, request.id());
            var observed = tx.read(LedgerTable.OPERATION, id, false).orElse(null);
            if (observed != null) { requireSame(observed, request); return null; }
            if (!request.deadline().isAfter(tx.now())) throw conflict();
            var scopes = scopeKeys(tx, request);
            for (String key : scopes) {
                var row = tx.read(LedgerTable.SCOPE, key, true).orElse(null);
                if (row != null && LedgerScopeStatus.BLOCKED.getValue().equals(row.fields().get(LedgerField.STATUS))) throw conflict();
                scope(tx, row, key, request.accountId(), true, request.id());
            }
            // 凭据锁先于正式会话范围锁；嵌套账本事务复用同一数据库事务。
            authorizations.revokeUser(request.tenantId(), null, request.accountId(), switch (request.type()) {
                case PASSWORD_CHANGE, PASSWORD_RESET, PASSWORD_FORCE_CHANGE -> SessionRevokeReason.PASSWORD_CHANGED;
                case LOCK -> SessionRevokeReason.ACCOUNT_LOCKED;
                case DISABLE, DELETE -> SessionRevokeReason.ACCOUNT_DISABLED;
                default -> SessionRevokeReason.ADMIN_REVOKE;
            }, null);
            var operation = new LedgerEntry(id, 0, null, encode(request), Map.of(
                    LedgerField.REQUEST_DIGEST, request.requestDigest(), LedgerField.STATUS, SecurityMutationStatus.PREPARED.getValue()));
            if (!tx.insert(LedgerTable.OPERATION, operation)) throw conflict();
            var task = new LedgerEntry(tx.digest("ledger-mutation-task", request.id()), 0, null, TASK_PREFIX + encode(request), Map.of(
                    LedgerField.OPERATION_ID, id, LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(),
                    LedgerField.ATTEMPTS, "0", LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString()));
            if (!tx.insert(LedgerTable.OUTBOX, task)) throw conflict();
            return null;
        });
    }
    /** 在行锁之外读取IAM；只有终态、摘要、账号和执行元数据全部相同才可推进代次。 */
    public boolean reconcile(String payload) {
        var result = fetch(payload);
        if (!result.terminal()) return false;
        return ledger.transaction(tx -> {
            converge(tx, result);
            return true;
        });
    }

    SecurityMutationResult fetch(String payload) {
        if (!payload.startsWith(TASK_PREFIX)) throw conflict();
        SecurityMutationRequest request = decode(payload.substring(TASK_PREFIX.length()));
        SecurityMutationResult result = results.apply(request);
        if (result == null || !request.equals(result.request()) || result.fence() < 1) throw conflict();
        return result;
    }

    private LedgerEntry converge(JdbcSecurityLedger tx, SecurityMutationResult result) {
        var request = result.request();
        String id = tx.digest(OP_PURPOSE, request.id());
        var observed = tx.read(LedgerTable.OPERATION, id, false).orElseThrow(LedgerMutationFences::conflict);
        requireSame(observed, request);
        if (!SecurityMutationStatus.PREPARED.getValue().equals(observed.fields().get(LedgerField.STATUS))) {
            if (!result.status().getValue().equals(observed.fields().get(LedgerField.STATUS))) throw conflict();
            return observed;
        }
        for (String key : scopeKeys(tx, request)) {
            var scope = tx.read(LedgerTable.SCOPE, key, true).orElseThrow(LedgerMutationFences::conflict);
            if (!LedgerScopeStatus.BLOCKED.getValue().equals(scope.fields().get(LedgerField.STATUS))
                    || !owner(scope.payload()).equals(request.id())) throw conflict();
            scope(tx, scope, key, request.accountId(), false, request.id());
        }
        var operation = tx.read(LedgerTable.OPERATION, id, true).orElseThrow(LedgerMutationFences::conflict);
        requireSame(operation, request);
        if (observed.version() != operation.version()) throw conflict();
        var fields = new EnumMap<>(operation.fields());
        fields.put(LedgerField.STATUS, result.status().getValue());
        var terminal = new LedgerEntry(id, operation.version() + 1, null, operation.payload(), fields);
        if (!tx.compareAndSet(LedgerTable.OPERATION, operation.version(), terminal)) throw conflict();
        return terminal;
    }

    /** 原任务已在本事务写 DONE。核对任务归属后原子收敛，外呼在事务前完成。 */
    void completed(JdbcSecurityLedger tx, LedgerEntry task, SecurityMutationResult result, Instant doneAt) {
        if (!result.terminal() || !owned(tx, task, result.request())) throw conflict();
        LedgerEntry terminal = converge(tx, result);
        if (retention.isProofWritesEnabled()) ready(tx, terminal, result, doneAt);
    }

    void ready(JdbcSecurityLedger tx, LedgerEntry row, SecurityMutationResult result, Instant completed) {
        var request = result.request();
        var locked = tx.read(LedgerTable.OPERATION, row.id(), true).orElseThrow(LedgerMutationFences::conflict);
        requireSame(locked, request);
        if (!result.terminal() || row.version() != locked.version() || row.expiresAt() != null
                || LedgerMutationProof.present(row) || !result.status().getValue().equals(locked.fields().get(LedgerField.STATUS))
                || !row.id().equals(tx.digest(OP_PURPOSE, request.id()))) throw conflict();
        completedTask(tx, row.id(), request);
        var proof = new SecurityMutationConfirmation(request, result.fence(), result.status(), tx.incarnation(),
                completed, retention.getMutationDays());
        var fields = new EnumMap<>(locked.fields());
        fields.put(LedgerField.LEASE_UNTIL, completed.toString());
        LedgerMutationProof.save(tx, locked, fields, new LedgerMutationProof(proof, null));
    }

    static LedgerEntry completedTask(JdbcSecurityLedger tx, String operationId, SecurityMutationRequest request) {
        var tasks = tx.find(LedgerTable.OUTBOX, Map.of(LedgerField.OPERATION_ID, operationId), 2, true);
        if (tasks.size() != 1 || !owned(tx, tasks.getFirst(), request)) throw conflict();
        for (String key : scopeKeys(tx, request)) {
            var scope = tx.read(LedgerTable.SCOPE, key, true).orElseThrow(LedgerMutationFences::conflict);
            var status = LedgerScopeStatus.getEnum(scope.fields().get(LedgerField.STATUS));
            if (!request.accountId().toString().equals(scope.fields().get(LedgerField.SUBJECT_ID))
                    || (status != LedgerScopeStatus.ACTIVE && status != LedgerScopeStatus.BLOCKED)
                    || (status == LedgerScopeStatus.BLOCKED && owner(scope.payload()).equals(request.id()))) throw conflict();
        }
        return tasks.getFirst();
    }

    static boolean owned(JdbcSecurityLedger tx, LedgerEntry task, SecurityMutationRequest request) {
        return task.id().equals(tx.digest("ledger-mutation-task", request.id()))
                && tx.digest(OP_PURPOSE, request.id()).equals(task.fields().get(LedgerField.OPERATION_ID))
                && LedgerOutboxStatus.DONE.getValue().equals(task.fields().get(LedgerField.STATUS))
                && !task.fields().containsKey(LedgerField.LEASE_UNTIL)
                && Long.parseLong(task.fields().getOrDefault(LedgerField.ATTEMPTS, "0")) > 0
                && Long.parseLong(task.fields().getOrDefault(LedgerField.LEASE_FENCE, "0")) > 0
                && task.payload().startsWith(TASK_PREFIX) && request.equals(decode(task.payload().substring(TASK_PREFIX.length())));
    }

    private static List<String> scopeKeys(JdbcSecurityLedger tx, SecurityMutationRequest request) {
        return Arrays.stream(UserTypeEnum.values()).map(type -> tx.digest(LedgerCredentialAdmission.PURPOSE,
                type.getValue() + ":" + request.accountId())).sorted().toList();
    }
    private void scope(JdbcSecurityLedger tx, LedgerEntry row, String key, Long account, boolean blocked, String owner) {
        var fields = new EnumMap<LedgerField, String>(LedgerField.class);
        if (row != null) fields.putAll(row.fields());
        fields.put(LedgerField.SUBJECT_ID, account.toString());
        fields.put(LedgerField.STATUS, (blocked ? LedgerScopeStatus.BLOCKED : LedgerScopeStatus.ACTIVE).getValue());
        fields.put(LedgerField.SCOPE_EPOCH, Long.toString(row == null ? 1 : Math.addExact(Long.parseLong(row.fields().get(LedgerField.SCOPE_EPOCH)), 1)));
        var next = new LedgerEntry(key, row == null ? 0 : row.version() + 1, null, encode(Map.of(OWNER, owner)), fields);
        if (row == null ? !tx.insert(LedgerTable.SCOPE, next) : !tx.compareAndSet(LedgerTable.SCOPE, row.version(), next)) throw conflict();
    }
    private void requireSame(LedgerEntry row, SecurityMutationRequest request) {
        var saved = LedgerMutationProof.present(row) ? LedgerMutationProof.read(row).confirmation().request() : decode(row.payload());
        if (!request.equals(saved) || !request.requestDigest().equals(row.fields().get(LedgerField.REQUEST_DIGEST)))
            throw conflict();
    }
    private static String owner(String payload) {
        try { return MAPPER.readTree(payload).path(OWNER).asText(); }
        catch (java.io.IOException failure) { throw conflict(); }
    }
    private String encode(Object value) {
        try { return MAPPER.writeValueAsString(value); }
        catch (java.io.IOException failure) { throw conflict(); }
    }
    private static SecurityMutationRequest decode(String payload) {
        try { return MAPPER.readValue(payload, SecurityMutationRequest.class); }
        catch (java.io.IOException failure) { throw conflict(); }
    }
    private static DataAccessResourceFailureException conflict() { return new DataAccessResourceFailureException("Security mutation state is unavailable"); }
}
