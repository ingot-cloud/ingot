package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import com.ingot.framework.authorization.SdkAuthorizationException;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.utils.SecretPolicy;
import com.ingot.framework.commons.utils.SecretPolicy.JwtApproval;
import com.ingot.framework.security.core.InSecurityProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import static com.ingot.cloud.auth.ledger.JwtKeyJournal.*;

/**
 * <p>平台密钥变更。普通站点确认后执行，受管站点登记独立签批工单。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class JwtKeyOperations {
    // 工单按统一窗口排序和保留，只有待签批申请会在截止时转为 EXPIRED。
    private static final Duration WINDOW = Duration.ofDays(1);
    private final JdbcSecurityLedger ledger;
    private final LedgerSigningKeys keys;
    private final LedgerProperties properties;
    private final InSecurityProperties security;

    private JwtKeyMode mode() {
        if (SecretPolicy.managed()) return JwtKeyMode.APPROVAL;
        return security.getJwk().isRequireApproval() ? JwtKeyMode.READ_ONLY : JwtKeyMode.DIRECT;
    }

    /** 平台可提交的两个动作。 */
    public static final String ROTATE = "rotate", REVOKE = "revoke";
    /** 模式和原状态仅用于核对页面确认的意图，不接受客户端指定实际执行方式或新密钥。 */
    public record Command(String requestId, String kid, String reason, String confirmation,
                          String mode, String expectedStatus) {
        @Override public String toString() { return "JwtKeyCommand[redacted]"; }
    }
    /** 仅可展示的密钥元数据。 */
    public record KeyInfo(String kid, String status, Instant expiresAt, Instant retireAfter) {}
    /** 业务库执行状态，不能代替站点回执。 */
    public record Operation(String requestId, String action, String kid, String targetKid, String status,
                            Instant requestedAt, Instant expiresAt, JwtKeyMode mode) {
        /** 旧工单均由签发端核准，缺少字段不能解释为直接执行。 */
        public Operation {
            if (mode == null) mode = JwtKeyMode.APPROVAL;
        }
    }
    /** 当前可见的密钥及最近工单。 */
    public record Inventory(boolean managed, JwtKeyMode mode, List<KeyInfo> keys, List<Operation> operations) {}
    /** 不向平台返回账本载荷、策略、身份或工单原因。 */
    public Inventory inventory() {
        return ledger.transaction(tx -> {
            Instant now = tx.now();
            var records = new java.util.ArrayList<KeyInfo>();
            for (var row : tx.signingInventory()) {
                String retire = row.fields().get(LedgerField.RETIRE_AFTER);
                String status = SecretPolicy.allows(SecretPolicy.JWT, row.id())
                        ? row.fields().get(LedgerField.STATUS) : LedgerKeyStatus.REVOKED.getValue();
                records.add(new KeyInfo(row.id(), status, row.expiresAt(), retire == null ? null : Instant.parse(retire)));
            }
            return new Inventory(SecretPolicy.managed(), mode(), records, tx.recentKeyOperations(binding(tx)).stream()
                    .map(row -> view(audit(row).operation(), now)).toList());
        });
    }

    /** 查原工单，超时客户端不能重新发起换钥。 */
    public Operation lookup(String requestId) {
        validateId(requestId);
        return ledger.transaction(tx -> view(audit(tx.read(LedgerTable.OPERATION, PREFIX + requestId, false)
                .orElseThrow(() -> error(IamReasonCode.OBJECT_NOT_FOUND))).operation(), tx.now()));
    }

    /** 相同操作者和原始意图返回已有工单，不重置期限或生成新目标。 */
    public Operation submit(String action, Command command, AuthorizationContext actor, String address) {
        JwtKeyMode mode = mode();
        if (mode == JwtKeyMode.READ_ONLY) throw error(IamReasonCode.ACTION_DENIED);
        if (command == null) throw error(IamReasonCode.INVALID_ARGUMENT);
        // 旧客户端只认识签批。任何缺失、过期或伪造的直接执行意图都不能触发换钥。
        String expectedMode = command.mode() == null ? JwtKeyMode.APPROVAL.getValue() : command.mode();
        if (!mode.getValue().equals(expectedMode)) throw error(IamReasonCode.REVISION_CONFLICT);
        if (mode == JwtKeyMode.APPROVAL) SecretPolicy.jwtApprovals(properties.getIncarnation());
        validateId(command.requestId());
        String reason = command.reason() == null ? "" : command.reason().strip();
        if (reason.isBlank() || reason.length() > 200 || reason.chars().anyMatch(Character::isISOControl)
                || command.kid() == null || !command.kid().matches("[A-Za-z0-9._-]{1,128}")
                || !confirmed(action, command, mode))
            throw error(IamReasonCode.INVALID_ARGUMENT);
        Operation result = ledger.transaction(tx -> {
            String id = PREFIX + command.requestId();
            tx.read(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID, true).orElseThrow();
            if (mode != mode()) throw error(IamReasonCode.REVISION_CONFLICT);
            var existing = tx.read(LedgerTable.OPERATION, id, false);
            Instant now = tx.now();
            if (existing.isPresent()) {
                var record = audit(existing.get());
                var op = record.operation();
                if (op.mode() != mode || (command.expectedStatus() != null && !command.expectedStatus().equals(
                        record.wasSigning() ? LedgerKeyStatus.SIGNING.getValue() : LedgerKeyStatus.VERIFY.getValue()))
                        || !record.account().equals(actor.accountId()) || !record.member().equals(actor.memberId())
                        || !record.reason().equals(reason) || !op.action().equals(action) || !op.kid().equals(command.kid()))
                    throw error(IamReasonCode.REVISION_CONFLICT);
                return view(op, now);
            }
            var key = tx.read(LedgerTable.SIGNING_KEY, command.kid(), true)
                    .orElseThrow(() -> error(IamReasonCode.REVISION_CONFLICT));
            String status = key.fields().get(LedgerField.STATUS);
            boolean signing = LedgerKeyStatus.SIGNING.getValue().equals(status);
            if (signing != keys.isActive(tx, key.id())
                    || (command.expectedStatus() != null && !command.expectedStatus().equals(status))
                    || !SecretPolicy.allows(SecretPolicy.JWT, key.id()) || (!signing &&
                    !(REVOKE.equals(action) && LedgerKeyStatus.VERIFY.getValue().equals(status))))
                throw error(IamReasonCode.REVISION_CONFLICT);
            String target = ROTATE.equals(action) ? keys.plannedTarget(tx) : null;
            String state = PENDING;
            if (mode == JwtKeyMode.DIRECT) {
                // 共用同一账本事务，任何审计写入失败都会回滚相应的密钥状态变更。
                if (ROTATE.equals(action)) {
                    keys.rotate(key.id(), target);
                } else {
                    keys.revoke(key.id());
                }
                state = signing && REVOKE.equals(action) ? REPLACING : APPLIED;
            }
            var op = new Operation(command.requestId(), action, key.id(), target, state, now, now.plus(WINDOW), mode);
            var audit = new Audit(actor.accountId(), actor.memberId(), address, reason, signing, op,
                    APPLIED.equals(state) ? tx.now() : null);
            if (!JwtKeyJournal.insert(tx, audit)) throw error(IamReasonCode.REVISION_CONFLICT);
            return op;
        });
        if (!REPLACING.equals(result.status())) return result;
        // 独立事务补钥。即便生成失败，也不能恢复已提交的旧钥或重放吊销。
        try {
            keys.ensureReplacement();
            return lookup(result.requestId());
        } catch (DataAccessException | IllegalStateException failure) {
            log.warn("JWT 已吊销，补钥结果待核对，操作号={}", result.requestId());
            return result;
        }
    }

    private boolean confirmed(String action, Command command, JwtKeyMode mode) {
        if (mode == JwtKeyMode.DIRECT && command.expectedStatus() == null) return false;
        if (REVOKE.equals(action)) return "确认吊销".equals(command.confirmation());
        return ROTATE.equals(action) && (mode == JwtKeyMode.APPROVAL || "确认轮换".equals(command.confirmation()));
    }

    /** 低频准备下一把密钥。生成故障不影响仍有效的活动版本。 */
    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M", scheduler = LedgerRetention.SCHEDULER)
    public void prepare() {
        try { keys.prepare(); }
        catch (RuntimeException failure) { log.warn("JWT 备用密钥准备失败，请核对账本及策略"); }
    }

    /** 签名授权来自本地已验证的策略。没有授权时不访问数据库。 */
    @Scheduled(fixedDelayString = "PT5S", scheduler = LedgerRetention.SCHEDULER)
    public void reconcile() {
        for (var approval : SecretPolicy.jwtApprovals(properties.getIncarnation())) {
            try { apply(approval); }
            catch (RuntimeException failure) { log.warn("JWT 工单待核对，操作号={}", approval.requestId()); }
        }
    }

    private void apply(JwtApproval approval) {
        String id = PREFIX + approval.requestId();
        var pending = ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, id, false)
                .map(JwtKeyJournal::audit).filter(a -> a.operation().mode() == JwtKeyMode.APPROVAL
                        && PENDING.equals(view(a.operation(), tx.now()).status())).orElse(null));
        if (pending == null) return;
        var op = pending.operation();
        if (!op.kid().equals(approval.kid()) || !op.action().equals(approval.action())
                || !Objects.equals(op.targetKid(), approval.targetKid())
                || !SecretPolicy.jwtApprovals(properties.getIncarnation()).contains(approval)) return;
        String target = op.targetKid();
        String status = APPLIED;
        if (ROTATE.equals(op.action())) {
            if (!keys.matchesSourceOrTarget(op.kid(), target)) status = "CONFLICT";
            else keys.rotate(op.kid(), target);
        } else {
            keys.revoke(op.kid());
            if (pending.wasSigning()) target = keys.ensureReplacement();
        }
        Operation result = change(op, status, target);
        ledger.transaction(tx -> {
            var entry = tx.read(LedgerTable.OPERATION, id, true).orElseThrow();
            if (entry.version() == 0) JwtKeyJournal.finish(tx, entry, pending, result);
            return null;
        });
    }

    private Operation view(Operation op, Instant now) {
        return PENDING.equals(op.status()) && !now.isBefore(op.expiresAt()) ? change(op, "EXPIRED", op.targetKid()) : op;
    }

    private void validateId(String value) {
        try {
            if (value != null && UUID.fromString(value).toString().equals(value)) return;
        } catch (IllegalArgumentException ignored) { /* 统一为参数错误 */ }
        throw error(IamReasonCode.INVALID_ARGUMENT);
    }

    private SdkAuthorizationException error(IamReasonCode code) {
        return new SdkAuthorizationException(code);
    }
}
