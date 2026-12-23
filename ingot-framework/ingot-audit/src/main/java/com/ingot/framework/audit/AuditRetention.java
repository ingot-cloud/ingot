package com.ingot.framework.audit;

/**
 * <p>业务服务独立绑定保留策略。在线期按事件发生时间计算，归档期按实际归档时间计算。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public interface AuditRetention {
    /** 总开关关闭时暂停两阶段任务。 */
    boolean enabled();

    /** 归档保留天数，0 表示永久保留。 */
    int archiveDays();

    /** 至少有一类在线日志设置了非零保留期。 */
    boolean hasOnlineExpiry();

    /** 在配置绑定时校验，拒绝可能导致提前清理的负数。 */
    static void validate(int... days) {
        for (int value : days) {
            if (value < 0) throw new IllegalArgumentException("审计保留天数不能为负数");
        }
    }
}
