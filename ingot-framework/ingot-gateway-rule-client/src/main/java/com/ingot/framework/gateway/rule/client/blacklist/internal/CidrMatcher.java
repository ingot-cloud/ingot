package com.ingot.framework.gateway.rule.client.blacklist.internal;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import lombok.experimental.UtilityClass;

/**
 * CIDR 匹配工具：判断 IPv4/IPv6 是否在 CIDR 网段内。
 *
 * <p>实现简单、零依赖；只支持标准 CIDR 表达式如 {@code 192.168.1.0/24}、
 * {@code fe80::/10}。非法表达式或地址 IP 形态不匹配时返回 false。</p>
 *
 * @author jy
 * @since 2026/5/26
 */
@UtilityClass
public class CidrMatcher {

    /**
     * 判断 IP 是否在 CIDR 网段内。
     *
     * @param cidr 标准 CIDR 表达式，如 {@code 192.168.1.0/24}、{@code fe80::/10}
     * @param ip   待匹配 IP 地址
     * @return 匹配返回 true；非法表达式、IP 形态不匹配（v4 vs v6）或解析失败返回 false
     */
    public static boolean matches(String cidr, String ip) {
        try {
            return compile(cidr).test(ip);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static final Pattern LITERAL = Pattern.compile("[0-9.]+|[0-9a-fA-F.]*:[0-9a-fA-F:.]*");
    private static final Pattern PREFIX = Pattern.compile("[0-9]{1,3}");

    static Predicate<String> compile(String cidr) {
        int slash = cidr == null ? -1 : cidr.indexOf('/');
        if (slash <= 0 || !PREFIX.matcher(cidr.substring(slash + 1)).matches()) {
            throw new IllegalArgumentException("名单网段格式无效");
        }
        byte[] network = address(cidr.substring(0, slash));
        int prefix = Integer.parseInt(cidr.substring(slash + 1));
        if (network == null || prefix > network.length * Byte.SIZE) {
            throw new IllegalArgumentException("名单网段前缀无效");
        }
        int bytes = prefix / Byte.SIZE;
        int bits = prefix % Byte.SIZE;
        int mask = 0xff << (Byte.SIZE - bits);
        return ip -> {
            byte[] candidate = address(ip);
            if (candidate == null || network.length != candidate.length) return false;
            for (int i = 0; i < bytes; i++) {
                if (network[i] != candidate[i]) return false;
            }
            return bits == 0 || (network[bytes] & mask) == (candidate[bytes] & mask);
        };
    }

    private static byte[] address(String literal) {
        if (literal == null || !LITERAL.matcher(literal).matches()) return null;
        try {
            return InetAddress.getByName(literal).getAddress();
        } catch (UnknownHostException invalid) {
            return null;
        }
    }
}
