package com.ingot.framework.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * <p>声明本地审计来源和变更摘要的字段白名单。由审计记录器读取，未声明字段默认不采集。</p>
 *
 * @author jy
 * @since 1.0.0
 * @see AuditRecorder
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface InAudit {
    /** 稳定的业务来源，独立于运行实例名。 */
    String source();

    /** 允许保留的顶层字段名，大小写敏感。 */
    String[] fields() default {};

    /** 以枚举常量名补充白名单，适用于已有封闭字段字典的服务。 */
    Class<? extends Enum<?>>[] fieldEnums() default {};
}
