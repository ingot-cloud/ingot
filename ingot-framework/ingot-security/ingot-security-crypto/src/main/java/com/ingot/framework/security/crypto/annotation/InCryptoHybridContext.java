package com.ingot.framework.security.crypto.annotation;

import java.lang.annotation.*;

/**
 * 标记接口的请求和响应都走 h2 整体加密。
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
public @interface InCryptoHybridContext {
}
