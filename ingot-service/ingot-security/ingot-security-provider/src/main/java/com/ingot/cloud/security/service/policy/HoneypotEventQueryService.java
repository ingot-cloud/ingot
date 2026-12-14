package com.ingot.cloud.security.service.policy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.ingot.cloud.security.api.model.enums.SecurityEventType;
import com.ingot.cloud.security.api.support.HoneypotEventFields;
import com.ingot.framework.security.recording.model.CursorPageRequest;
import com.ingot.framework.security.recording.model.SecurityEventQuery;
import com.ingot.framework.security.recording.model.SecurityEventRecord;
import com.ingot.framework.security.recording.spi.SecurityEventQueryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>限定事件来源、分类和接收窗口，平台只读取经过投影的蜜罐命中。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class HoneypotEventQueryService {
    private static final Duration WINDOW = Duration.ofHours(24);
    private final SecurityEventQueryRepository repository;

    /** 固定接收时间窗口和事件条件，按接收时间与物理主键倒序翻页。 */
    public Page query(CursorPageRequest cursor) {
        var type = SecurityEventType.HONEYPOT_HIT;
        Instant now = Instant.now();
        var query = new SecurityEventQuery(now.minus(WINDOW), now, type.getCode(), type.getCategory().getCode(),
                null, null, HoneypotEventFields.SOURCE_MODULE, null);
        var page = repository.query(query, cursor);
        return new Page(page.items().stream().map(HoneypotEventQueryService::project).toList(), page.hasMore(),
                page.hasMore() ? page.nextCursorReceivedAt() : null,
                page.hasMore() ? page.nextCursorId().toString() : null);
    }

    private static Hit project(SecurityEventRecord record) {
        Object method = record.getExtension() == null ? null : record.getExtension().get(HoneypotEventFields.METHOD);
        return new Hit(record.getEventId(), record.getOccurredAt(), record.getReceivedAt(),
                HoneypotEventFields.appId(record.getAppId()), HoneypotEventFields.ip(record.getClientIp()),
                HoneypotEventFields.allowsMethod(method) ? (String) method : null,
                HoneypotEventFields.allowsPath(record.getRequestUri()) ? record.getRequestUri() : null);
    }

    /**
     * <p>命中列表，不透传原始事件或任意扩展。</p>
     *
     * @author jy
     * @since 1.0.0
     * @param items 当前页
     * @param hasMore 是否存在下一页
     * @param nextCursorReceivedAt 末行接收时间，最后一页为空
     * @param nextCursorId 末行物理 ID 字符串，最后一页为空
     */
    public record Page(List<Hit> items, boolean hasMore, Instant nextCursorReceivedAt, String nextCursorId) {
    }

    /**
     * <p>蜜罐审计字段，地址或展示值无效时为空。</p>
     *
     * @author jy
     * @since 1.0.0
     * @param eventId 事件标识
     * @param occurredAt 发生时间
     * @param receivedAt 中心接收时间
     * @param appId 网关入口
     * @param clientIp 经校验的来源地址
     * @param method 匹配的 HTTP 方法
     * @param path 不含查询的诱饵路径
     */
    public record Hit(String eventId, Instant occurredAt, Instant receivedAt, String appId,
                      String clientIp, String method, String path) {
    }
}
