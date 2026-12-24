package com.ingot.framework.audit;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * <p>中心事件快照。业务服务只提交授权审计所需的安全字段，保留原事件 ID 和 UTC 微秒排序。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public record AuditDocument(String id, String domain, String tenant, String actor, String targetType,
                            String targetId, String action, String result, String trace, long micros,
                            Map<String, String> detail) {
    /** 来源内的扩展字段必须为已经过筛选的值。 */
    public AuditDocument {
        detail = Map.copyOf(detail);
        if (id == null || id.isBlank() || actor == null || actor.isBlank() || action == null || action.isBlank()
                || targetType == null || result == null || micros < 0) {
            throw new IllegalArgumentException("审计事件不完整");
        }
    }

    /** 将来源的事件和已裁剪的扩展列装入待投递快照。 */
    public static AuditDocument of(AuditEvent event, String domain, Map<String, String> detail) {
        return new AuditDocument(event.id(), domain, event.tenantId(), event.actorId(), event.targetType(),
                event.targetId(), event.action(), event.result(), event.traceId(), timestamp(event.occurredAt()), detail);
    }

    /** 统一转换 UTC 发生时间，保留 IAM 游标精度。 */
    public static long timestamp(Instant instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, instant);
    }

    /** 还原来源事件时间。 */
    public Instant occurredAt() {
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS);
    }

    /** 日志仅包含主键。 */
    @Override
    public String toString() {
        return "AuditDocument[id=" + id + "]";
    }
}
