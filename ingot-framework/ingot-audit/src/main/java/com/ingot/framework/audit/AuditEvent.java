package com.ingot.framework.audit;

import java.time.Instant;
import java.util.Objects;

import lombok.Builder;

/**
 * <p>一次业务操作的安全摘要。标识统一为字符串，允许匿名取件和后台任务身份。</p>
 *
 * @param id 本地审计主键
 * @param source 来源模块，由记录器填充
 * @param actorId 可信操作者
 * @param tenantId 业务租户，可空
 * @param targetType 对象类型
 * @param targetId 对象标识
 * @param action 稳定操作编码
 * @param result 操作结果或任务阶段
 * @param traceId 关联操作号或链路标识，可空
 * @param reason 业务侧校验过的说明，可空
 * @param occurredAt 发生时间
 * @param changes 经来源字段策略裁剪的差异
 * @author jy
 * @since 1.0.0
 */
@Builder
public record AuditEvent(String id, String source, String actorId, String tenantId,
                         String targetType, String targetId, String action, String result,
                         String traceId, String reason, Instant occurredAt, AuditChanges changes) {
    /** 业务修改已提交的结果编码。 */
    public static final String COMMITTED = "COMMITTED";

    /**
     * <p>组装期间同样避免把原因、操作者或摘要写入诊断日志。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    public static class AuditEventBuilder {
        /** 仅展示事件主键。 */
        @Override
        public String toString() {
            return "AuditEventBuilder[id=" + id + "]";
        }
    }

    /** 拒绝缺少关键定位信息的事件，校验错误不回显业务值。 */
    public AuditEvent {
        if (blank(id) || blank(source) || blank(actorId) || blank(targetType) || blank(action) || blank(result)) {
            throw new IllegalArgumentException("审计事件缺少必要字段");
        }
        Objects.requireNonNull(occurredAt, "缺少审计发生时间");
        Objects.requireNonNull(changes, "缺少审计变更摘要");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** 日志诊断只打印事件定位信息。 */
    @Override
    public String toString() {
        return "AuditEvent[source=" + source + ", id=" + id + "]";
    }
}
