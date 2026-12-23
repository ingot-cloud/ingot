package com.ingot.framework.audit;

/**
 * <p>服务本地的同步存储适配器。主记录和扩展信息参加调用方的业务事务。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@FunctionalInterface
public interface AuditSink {
    /** 返回主记录写入行数，扩展写入失败必须抛出异常。 */
    int append(AuditEvent event);
}
