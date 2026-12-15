package com.ingot.framework.data.mybatis.common.crypto;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * <p>标注需要按表、列、租户与主键认证的文本或二进制字段。实体须提供 id，租户行须同时查询 tenantId。</p>
 * @author jy
 * @since 1.0.0
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface EncryptedField {
    /** 启用等值查询时，实体需另有同名加 Idx 的索引属性。 */
    boolean searchable() default false;
    /** 邮箱等按小写建立索引，原文保持原样。 */
    boolean ignoreCase() default false;
    /** 为手机号后四位建立独立的 Last4Idx 索引。 */
    boolean lastFour() default false;
    /** 租户字段必须提供行的 tenantId，缺失时停止。 */
    boolean tenantRequired() default false;
}
