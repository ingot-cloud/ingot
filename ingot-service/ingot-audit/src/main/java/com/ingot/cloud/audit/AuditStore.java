package com.ingot.cloud.audit;

import java.util.List;

import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditSearch;
import com.ingot.framework.audit.AuditSource;

/**
 * <p>中心存储边界。替代实现需保持来源隔离、幂等、稳定分页和两阶段保留。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public interface AuditStore {
    /** 整批持久化后才应答，重复投递不得产生第二条事件。 */
    void append(AuditSource source, List<AuditDocument> documents);

    /** 仅查询当前来源和授权域的在线记录。 */
    List<AuditDocument> search(AuditSource source, AuditSearch query);

    /** 处理一类事件的在线及归档期限，0 表示当前阶段永久保留。 */
    void maintain(AuditSource source, String category, int onlineDays, int archiveDays, long now);
}
