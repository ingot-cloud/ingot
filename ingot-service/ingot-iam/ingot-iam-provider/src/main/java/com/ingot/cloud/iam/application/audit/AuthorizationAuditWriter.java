package com.ingot.cloud.iam.application.audit;

import com.ingot.cloud.iam.domain.audit.AuthorizationAuditValues;
import com.ingot.cloud.iam.domain.shared.IamIds;
import com.ingot.cloud.iam.infrastructure.serialization.IamJsonCodec;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAuthorizationAuditEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAuthorizationAuditMapper;
import com.ingot.cloud.iam.domain.audit.AuditChangeType;
import com.ingot.cloud.iam.domain.audit.AuditField;
import com.ingot.framework.audit.AuditChanges;
import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.AuditRecorder;
import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditEvent;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * <p>与业务写操作同事务保存脱敏审计事实，不记录凭证或联系方式原值。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AuthorizationAuditWriter {
    // 创建写入器时解析白名单和 JSON 模块，避免首次业务事务持锁时才初始化。
    private static final AuditRecorder AUDIT = AuthorizationAuditValues.AUDIT;
    private static final String ASSIGNMENT = "assignment";
    private static final String TRACE_ID = "traceId";
    private static final int TRACE_LIMIT = 128;
    private final IamAuthorizationAuditMapper mapper;
    private final AuditClient client;

    /** 沿用本地存储适配器。 */
    public AuthorizationAuditWriter(IamAuthorizationAuditMapper mapper) {
        this(mapper, AuditClient.local());
    }

    /**
     * 写入一条审计。调用方必须已处于业务事务中。
     *
     * @param actor 可信当前身份
     * @param auditId 服务器发号
     * @param targetType 资源编码
     * @param targetId 目标 ID
     * @param changeType 变更类型
     * @param before 变更前安全差异
     * @param after 变更后安全差异
     * @param revisions 相关版本
     */
    public void write(AuthorizationContext actor, long auditId, String targetType, String targetId,
                      AuditChangeType changeType, Map<AuditField, ?> before, Map<AuditField, ?> after,
                      Map<String, String> revisions) {
        write(actor, auditId, targetType, targetId, changeType, before, after, revisions, null, null);
    }

    /**
     * 写入带委派或授权关联的审计，并从当前链路读取追踪标识。
     *
     * @param actor 可信当前身份
     * @param auditId 服务器发号
     * @param targetType 资源编码
     * @param targetId 目标 ID
     * @param changeType 变更类型
     * @param before 变更前安全差异
     * @param after 变更后安全差异
     * @param revisions 相关版本
     * @param delegationId 来源委派 ID，可空
     * @param assignmentId 相关分配 ID，可空
     */
    public void write(AuthorizationContext actor, long auditId, String targetType, String targetId,
                      AuditChangeType changeType, Map<AuditField, ?> before, Map<AuditField, ?> after,
                      Map<String, String> revisions, String delegationId, String assignmentId) {
        // 分配来源决定自授权判断，任何审计模式下都属于业务事务。
        if (actor.domain() == AuthorizationDomain.PLATFORM && ASSIGNMENT.equals(targetType)) {
            BigInteger member = new BigInteger(actor.memberId());
            mapper.recordAssignmentOrigin(BigInteger.valueOf(IamIds.require(targetId)), member,
                    changeType == AuditChangeType.CREATE ? member : null);
        }
        if (client.mode() == AuditMode.OFF) return;
        var changes = new AuditChanges(
                AuthorizationAuditValues.snapshot(auditId, AuthorizationAuditValues.BEFORE_COLUMN, before),
                AuthorizationAuditValues.snapshot(auditId, AuthorizationAuditValues.AFTER_COLUMN, after));
        var event = AuditEvent.builder().id(Long.toString(auditId)).actorId(actor.memberId()).tenantId(actor.tenantId())
                .targetType(targetType).targetId(targetId).action(changeType.getValue()).result(AuditEvent.COMMITTED)
                .traceId(currentTraceId()).occurredAt(Instant.now());
        AUDIT.record(event, changes,
                entry -> append(entry, actor, revisions, delegationId, assignmentId));
    }

    private int append(AuditEvent event, AuthorizationContext actor, Map<String, String> revisions,
                       String delegationId, String assignmentId) {
        var row = new IamAuthorizationAuditEntity();
        row.setId(new BigInteger(event.id()));
        row.setEventId(UUID.randomUUID().toString());
        row.setActorAccountId(new BigInteger(actor.accountId()));
        row.setActorMemberId(new BigInteger(event.actorId()));
        row.setDomain(actor.domain());
        row.setTenantId(event.tenantId() == null ? null : new BigInteger(event.tenantId()));
        row.setTargetType(event.targetType());
        row.setTargetId(event.targetId());
        row.setChangeType(AuditChangeType.getEnum(event.action()));
        row.setSafeBefore(AuthorizationAuditValues.writeFields(event.id(),
                AuthorizationAuditValues.BEFORE_COLUMN, event.changes().before()));
        row.setSafeAfter(AuthorizationAuditValues.writeFields(event.id(),
                AuthorizationAuditValues.AFTER_COLUMN, event.changes().after()));
        row.setRevisions(IamJsonCodec.object(revisions == null ? Map.of() : revisions));
        row.setDelegationId(optionalId(delegationId));
        row.setAssignmentId(optionalId(assignmentId));
        row.setTraceId(event.traceId());
        row.setOccurredAt(LocalDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
        if (client.mode() == AuditMode.LOCAL) return mapper.insert(row);
        var detail = new java.util.LinkedHashMap<String, String>();
        detail.put("account", row.getActorAccountId().toString());
        detail.put("before", row.getSafeBefore());
        detail.put("after", row.getSafeAfter());
        detail.put("revisions", row.getRevisions());
        if (row.getAssignmentId() != null) detail.put("assignment", row.getAssignmentId().toString());
        if (row.getDelegationId() != null) detail.put("delegation", row.getDelegationId().toString());
        return client.enqueue(AuditDocument.of(event, actor.domain().name(), detail));
    }

    private static BigInteger optionalId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return BigInteger.valueOf(IamIds.require(value));
    }

    private static String currentTraceId() {
        String trace = MDC.get(TRACE_ID);
        if (trace == null || trace.isBlank()) {
            return null;
        }
        return trace.length() <= TRACE_LIMIT ? trace : trace.substring(0, TRACE_LIMIT);
    }
}
