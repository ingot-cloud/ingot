package com.ingot.framework.security.oauth2.server.authorization;

import java.time.Instant;
import lombok.Getter;
import lombok.Setter;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * <p>两个服务共享期限下限，所有短保留和新格式写入均需显式启用。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Getter
@Setter
@ConfigurationProperties("ingot.security.retention")
public class SecurityRetentionProperties implements InitializingBean {
    /** 仅影响回收，暂停不阻断原业务和回执。 */
    public enum Mode { LEGACY, OBSERVE, ENFORCE, PAUSED }
    /** 独立开关和低基数统计使用同一分类。 */
    public enum Kind { CHAIN, SECURITY, AUDIT, PROJECTION, MUTATION, SIGNING }

    /** 默认按原 30/365 天回收，所有模式均执行引用检查。 */
    private volatile Mode mode = Mode.LEGACY;
    /** 会话链的最短天数。 */
    private int chainDays = 7;
    /** 普通已完成任务最短天数。 */
    private int securityDoneDays = 7;
    /** 可靠接收的审计任务最短天数。 */
    private int auditDoneDays = 30;
    /** 已退出投影的任务最短天数。 */
    private int projectionDoneDays = 1;
    /** 双方终态保护下限。 */
    private int mutationDays = 90;
    /** 所有运行和回退节点能够读取新格式、旧清理器已退出后开启。 */
    private boolean proofWritesEnabled;
    /** IAM 接收和 Auth 发送独立分步打开。 */
    private boolean confirmationEnabled;
    /** IAM 侧必须与已登记的 Auth 账本实例一致。 */
    private String authIncarnation;
    /** 仅在已确认外部读者退出且停止写入后打开。 */
    private boolean projectionExited;
    /** 需要单独审批的短期限类别，默认空。 */
    private java.util.Set<Kind> enabled = java.util.Set.of();
    /** 一次性历史补确认，默认不扫描。 */
    private boolean backfillEnabled;
    /** 每批最多 100 行，超限的引用组保留。 */
    private int batchSize = 100;
    /** 仅 Auth Outbox 满页后可继续，其他表每轮仍为一批。 */
    private int outboxBatches = 1;
    /** 每表每轮的时间预算毫秒，最多 5 秒，多批共用。 */
    private int budgetMillis = 5000;
    /** 设置灰度切换的 UTC 分界，区分存量及新增。 */
    private Instant cutoverAt;
    /** 超过运行中数据库线程预算时暂停本轮。 */
    private int maxRunningThreads = 64;
    /** GR 成员队列积压上限。 */
    private int maxReplicationQueue = 100;
    /** JVM 内熔断，修复后需先预演再重启恢复。 */
    private final java.util.concurrent.atomic.AtomicBoolean halted = new java.util.concurrent.atomic.AtomicBoolean();

    /** 只暂停删除，不阻断投递和确认。 */
    public void halt() { halted.set(true); }

    /** 每批、每次物理删除前重新判断。 */
    public boolean paused() { return mode == Mode.PAUSED || halted.get(); }


    /** 无效期限和缺少兼容门禁的实删配置在启动时拒绝。 */
    @Override public void afterPropertiesSet() {
        if (mode == null || chainDays < 7 || securityDoneDays < 7 || auditDoneDays < 30
                || projectionDoneDays < 1 || mutationDays < 90 || batchSize < 1 || batchSize > 100
                || outboxBatches < 1 || outboxBatches > 10
                || budgetMillis < 1 || budgetMillis > 5000 || enabled == null || maxRunningThreads < 1 || maxReplicationQueue < 0
                || (backfillEnabled && (!confirmationEnabled || !proofWritesEnabled))
                || (mode == Mode.ENFORCE && !enabled.isEmpty() && (!proofWritesEnabled || cutoverAt == null))
                || (enabled.contains(Kind.PROJECTION) && !projectionExited)
                || (enabled.contains(Kind.MUTATION) && !confirmationEnabled)) {
            throw new IllegalArgumentException("Invalid retention bounds or rollout gates");
        }
    }

    /** 未单独核准的类别仍使用旧期限。 */
    public boolean enforce(Kind kind) {
        return mode == Mode.ENFORCE && proofWritesEnabled && enabled.contains(kind);
    }

    /** 执行期按类别独立核对最短保留期，签名密钥不允许缩短。 */
    public int days(Kind kind, boolean proposed) {
        int days = switch (kind) {
            case CHAIN -> chainDays;
            case SECURITY -> securityDoneDays;
            case AUDIT -> auditDoneDays;
            case PROJECTION -> projectionExited ? projectionDoneDays : Math.max(projectionDoneDays, 365);
            case MUTATION -> mutationDays;
            case SIGNING -> 30;
        };
        if (proposed || enforce(kind)) return days;
        return Math.max(days, kind == Kind.CHAIN || kind == Kind.SIGNING ? 30 : 365);
    }
}
