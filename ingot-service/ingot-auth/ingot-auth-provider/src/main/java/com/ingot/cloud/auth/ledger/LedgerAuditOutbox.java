package com.ingot.cloud.auth.ledger;

import java.util.*;
import java.util.function.Consumer;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ingot.cloud.security.api.model.enums.SecurityEventType;
import com.ingot.framework.commons.model.bff.LoginTransaction;
import com.ingot.framework.commons.model.security.SessionRevokeReason;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.recording.model.*;

/**
 * <p>审计事实与安全提交同事务，投递重试使用固定eventId；载荷加密保留，不包含凭据和sid。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerAuditOutbox {
    /** 已知审计任务类型，不能按类名反序列化任意对象。 */
    public static final String TASK_PREFIX = "audit:";
    private static final String SUCCESS = "SUCCESS";
    private static final String SOURCE_MODULE = "in-service-auth";
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final Consumer<SecurityEventRecord> delivery;
    /** 接收端未确定接纳时必须抛错，任务保持可重试。 */
    public LedgerAuditOutbox(Consumer<SecurityEventRecord> delivery) { this.delivery = delivery; }
    /** 同一事务关闭活跃会话时保留最小审计快照，审计不以旧Redis身份补全。 */
    public static void revoked(JdbcSecurityLedger tx, OnlineToken online, SessionRevokeReason reason, Long actor) {
        if (online == null) return;
        var type = reason == SessionRevokeReason.USER_LOGOUT ? SecurityEventType.LOGOUT
                : reason == SessionRevokeReason.CONCURRENT_KICKOUT ? SecurityEventType.SESSION_CONCURRENT_KICKOUT : SecurityEventType.SESSION_REVOKED;
        enqueue(tx, base(tx, type).tenantId(online.getTenantId()).userId(online.getUserId()).userType(online.getUserType())
                .account(online.getPrincipalName()).clientId(online.getClientId()).clientIp(online.getIpAddress()).userAgent(online.getUserAgent())
                .operatorId(actor).reasonCode(reason.getValue()).build());
    }
    /** 成功切换只由Auth原子提交登记一次，BFF丢响应或重复恢复不会重记密码登录。 */
    public static void switched(JdbcSecurityLedger tx, LoginTransaction operation, String sourceTenantId) {
        enqueue(tx, base(tx, SecurityEventType.TENANT_ORGANIZATION_SWITCH).tenantId(Long.valueOf(operation.getTargetTenantId()))
                .userId(operation.getSourceUserId()).appId(operation.getAppId()).extension(Map.of(
                        "sourceTenantId", sourceTenantId, "targetTenantId", operation.getTargetTenantId(), "transactionId", operation.getTransactionId())).build());
    }
    /** 同一固定审计事实可以重复投递，消费者按eventId幂等。 */
    public void deliver(String payload) { delivery.accept(decode(payload)); }
    /** 仅测试及内部投递读取版本固定结构，绝不用于公开响应。 */
    public static SecurityEventRecord decode(String payload) {
        if (!payload.startsWith(TASK_PREFIX)) throw new IllegalStateException("Invalid ledger audit task");
        try { return MAPPER.readValue(payload.substring(TASK_PREFIX.length()), SecurityEventRecord.class); }
        catch (java.io.IOException failure) { throw new IllegalStateException("Invalid ledger audit task schema"); }
    }
    private static SecurityEventRecord.SecurityEventRecordBuilder base(JdbcSecurityLedger tx, SecurityEventType type) {
        return SecurityEventRecord.builder().eventId(UUID.randomUUID().toString().replace("-", "")).eventType(type.getCode())
                .eventCategory(type.getCategory().getCode()).priority(RecordPriority.DURABLE).occurredAt(tx.now()).result(SUCCESS)
                .sourceModule(SOURCE_MODULE).source(com.ingot.framework.security.account.domain.model.enums.EventSource.AUTH.getValue());
    }
    private static void enqueue(JdbcSecurityLedger tx, SecurityEventRecord record) {
        try {
            var entry = new LedgerEntry(record.getEventId(), 0, null, TASK_PREFIX + MAPPER.writeValueAsString(record), Map.of(
                    LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(), LedgerField.ATTEMPTS, "0", LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString()));
            if (!tx.insert(LedgerTable.OUTBOX, entry)) throw new IllegalStateException("Audit insertion conflict");
        } catch (java.io.IOException failure) { throw new IllegalStateException("Invalid ledger audit event"); }
    }
}
