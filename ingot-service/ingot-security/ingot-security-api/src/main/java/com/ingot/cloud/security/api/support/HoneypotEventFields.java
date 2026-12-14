package com.ingot.cloud.security.api.support;

import java.util.Set;
import com.google.common.net.InetAddresses;
import com.ingot.framework.commons.constants.BffConstants;

/**
 * <p>网关采集和平台投影共用的蜜罐事件字段白名单。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class HoneypotEventFields {
    /** 来源仅限网关。 */
    public static final String SOURCE_MODULE = "GATEWAY";
    /** extension 中唯一的蜜罐业务字段。 */
    public static final String METHOD = "method";

    private static final Set<String> PATHS = Set.of("/.env", "/.git/config", "/wp-login.php", "/phpmyadmin/index.php");
    private static final Set<String> METHODS = Set.of("GET", "POST", "HEAD");
    private static final int MAX_IP_LENGTH = 45;

    private HoneypotEventFields() {
    }

    /** 只接受不含查询参数的精确预留路径。 */
    public static boolean allowsPath(String path) {
        return path != null && PATHS.contains(path);
    }

    /** 不采集预检或任意自定义方法。 */
    public static boolean allowsMethod(Object method) {
        return method instanceof String && METHODS.contains(method);
    }

    /** 仅返回双入口应用的稳定编码。 */
    public static String appId(String value) {
        return BffConstants.APP_PLATFORM.equals(value) || BffConstants.APP_TENANT.equals(value) ? value : null;
    }

    /** 规范化 IP 字面量，不解析主机名，不接受区域标识。 */
    public static String ip(String value) {
        if (value == null || value.length() > MAX_IP_LENGTH || value.contains("%") || !InetAddresses.isInetAddress(value)) {
            return null;
        }
        return InetAddresses.toAddrString(InetAddresses.forString(value));
    }
}
