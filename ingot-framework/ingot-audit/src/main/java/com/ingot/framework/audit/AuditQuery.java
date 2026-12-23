package com.ingot.framework.audit;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * <p>服务按授权条件查询审计记录。按发生时间和主键降序读取，游标编码由各服务保持兼容。</p>
 *
 * @param <T> 服务本地行类型
 * @author jy
 * @since 1.0.0
 */
@FunctionalInterface
public interface AuditQuery<T> {
    /** 默认每页条数。 */
    int DEFAULT_LIMIT = 20;
    /** 单页允许的最大返回条数。 */
    int MAX_LIMIT = 100;

    /** 在存储层应用已授权的范围、过滤器、游标和上限。 */
    List<T> fetch(int limit);

    /** 多取一条判断后续页。探测行不进入结果、游标及明细补全流程。 */
    default Page<T> page(int limit, Function<T, String> cursor) {
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("审计分页大小无效");
        List<T> rows = fetch(limit + 1);
        boolean more = rows.size() > limit;
        List<T> items = List.copyOf(more ? rows.subList(0, limit) : rows);
        return new Page<>(items, more ? Objects.requireNonNull(cursor.apply(items.getLast()), "缺少下一页游标") : null);
    }

    /**
     * <p>已截取的在线记录和下一页游标。最后一页游标为空。</p>
     *
     * @param items 已裁剪的当前页记录
     * @param nextCursor 下一页游标，末页为空
     * @author jy
     * @since 1.0.0
     */
    record Page<T>(List<T> items, String nextCursor) {
        /** 是否还有后续页。 */
        public boolean hasMore() {
            return nextCursor != null;
        }
    }
}
