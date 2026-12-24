package com.ingot.framework.audit;

import java.util.List;

/**
 * <p>仅供来源服务在身份校验后构造的中心查询，时间为 UTC 微秒，窗口左闭右开。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public record AuditSearch(String domain, String tenant, String actor, String targetType, String targetId,
                          String action, String trace, Long from, Long until, Long cursorTime, String cursorId,
                          int limit, FileRange fileRange) {
    /**
     * <p>文件来源先按可读组织缩小候选集。当前对象权限仍由 File 根据目录复核。</p>
     * @author jy
     * @since 1.0.0
     */
    public record FileRange(boolean platform, List<String> tenants) {
        /** 固定单次查询的授权范围。 */
        public FileRange {
            tenants = List.copyOf(tenants);
        }
    }

    /** 游标必须成对出现，多取一条用于判断后续页。 */
    public AuditSearch {
        if (limit < 1 || limit > AuditQuery.MAX_LIMIT + 1 || (cursorTime == null) != (cursorId == null)
                || !("PLATFORM".equals(domain) && tenant == null
                || "TENANT".equals(domain) && tenant != null && !tenant.isBlank())) {
            throw new IllegalArgumentException("审计查询范围无效");
        }
    }
}
