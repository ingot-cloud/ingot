package com.ingot.framework.gateway.rule.client.blacklist.internal;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.ingot.framework.gateway.rule.client.blacklist.model.IpKeyType;
import com.ingot.framework.gateway.rule.client.blacklist.model.IpListItem;
import com.ingot.framework.gateway.rule.client.blacklist.model.IpListType;

/**
 * <p>按名单和维度编译索引。只缓存规则，不缓存生效结论，读路径不修改索引。</p>
 */
public class CompiledIpList {

    private static final CompiledIpList EMPTY = new CompiledIpList();
    private final Index black = new Index();
    private final Index white = new Index();
    private final Clock clock;

    /** 创建空的 UTC 索引。 */
    public CompiledIpList() {
        this(Clock.systemUTC());
    }

    private CompiledIpList(Clock clock) {
        this.clock = clock;
    }

    /** 空索引。 */
    public static CompiledIpList empty() {
        return EMPTY;
    }

    /** 编译所有启用项。非法规则使整份索引不可用，避免部分放行。 */
    public static CompiledIpList compile(List<IpListItem> items) {
        return compile(items, Clock.systemUTC());
    }

    static CompiledIpList compile(List<IpListItem> items, Clock clock) {
        CompiledIpList compiled = new CompiledIpList(clock);
        if (items == null) return compiled;
        for (IpListItem item : items) {
            if (!item.isEnabled()) continue;
            if (item.getListType() == null || item.getKeyType() == null || !notBlank(item.getKeyValue())) {
                throw new IllegalStateException("名单条目不完整");
            }
            Index index = item.getListType() == IpListType.BLACK ? compiled.black : compiled.white;
            index.add(item);
        }
        return compiled;
    }

    /**
     * 黑名单匹配：IP / 设备 / 用户 / CIDR / UA / Referer 任一维度命中即 true。
     */
    public boolean isBlocked(String ip, String device, String user, String clientId, String ua, String referer) {
        return match(true, ip, device, user, clientId, ua, referer);
    }

    /**
     * 白名单匹配：逻辑同 {@link #isBlocked}，查 white 侧索引。
     */
    public boolean isWhitelisted(String ip, String device, String user, String clientId, String ua, String referer) {
        return match(false, ip, device, user, clientId, ua, referer);
    }

    /** @deprecated 请使用含 {@code clientId} 的重载。 */
    @Deprecated
    public boolean isBlocked(String ip, String device, String user, String ua, String referer) {
        return isBlocked(ip, device, user, null, ua, referer);
    }

    /** @deprecated 请使用含 {@code clientId} 的重载。 */
    @Deprecated
    public boolean isWhitelisted(String ip, String device, String user, String ua, String referer) {
        return isWhitelisted(ip, device, user, null, ua, referer);
    }

    /**
     * 精确键查询：判断指定 keyType + keyValue 是否在黑/白名单精确集合中（不含 CIDR / 正则）。
     */
    public boolean contains(IpKeyType keyType, String keyValue, boolean blacklist) {
        return (blacklist ? black : white).contains(keyType, keyValue, LocalDateTime.now(clock));
    }

    private boolean match(boolean blacklist, String ip, String device, String user, String clientId,
                          String ua, String referer) {
        Index index = blacklist ? black : white;
        LocalDateTime now = LocalDateTime.now(clock);
        return index.contains(IpKeyType.IP, ip, now)
                || index.contains(IpKeyType.DEVICE, device, now)
                || index.contains(IpKeyType.USER, user, now)
                || index.contains(IpKeyType.CLIENT, clientId, now)
                || index.matches(IpKeyType.CIDR, ip, now)
                || index.matches(IpKeyType.USER_AGENT, ua, now)
                || index.matches(IpKeyType.REFERER, referer, now);
    }

    /** UTC 左闭右开区间。 */
    private record Window(LocalDateTime start, LocalDateTime end) {
        Window {
            if (start != null && end != null && !end.isAfter(start)) {
                throw new IllegalStateException("名单生效时间无效");
            }
        }

        boolean active(LocalDateTime now) {
            return (start == null || !now.isBefore(start)) && (end == null || now.isBefore(end));
        }
    }

    /** 同一个精确键可能有多个独立的有效区间。 */
    private static final class Index {
        private final Map<IpKeyType, Map<String, List<Window>>> exact = new EnumMap<>(IpKeyType.class);
        private final Map<IpKeyType, List<Rule>> rules = new EnumMap<>(IpKeyType.class);

        void add(IpListItem item) {
            String key = item.getKeyValue();
            Window window = new Window(item.getEffectiveAt(), item.getExpiresAt());
            IpKeyType type = item.getKeyType();
            switch (type) {
                case IP, DEVICE, USER, CLIENT -> exact.computeIfAbsent(type, ignored -> new HashMap<>())
                        .computeIfAbsent(key, ignored -> new ArrayList<>()).add(window);
                case CIDR, USER_AGENT, REFERER -> rules.computeIfAbsent(type, ignored -> new ArrayList<>())
                        .add(new Rule(window, matcher(type, key)));
            }
        }

        private static Predicate<String> matcher(IpKeyType type, String key) {
            if (type == IpKeyType.CIDR) return CidrMatcher.compile(key);
            try {
                return Pattern.compile(key).asPredicate();
            } catch (PatternSyntaxException invalid) {
                throw new IllegalStateException("名单正则无效");
            }
        }

        boolean contains(IpKeyType type, String value, LocalDateTime now) {
            if (!notBlank(value)) return false;
            var keys = exact.get(type);
            if (keys == null) return false;
            for (Window window : keys.getOrDefault(value, List.of())) {
                if (window.active(now)) return true;
            }
            return false;
        }

        boolean matches(IpKeyType type, String value, LocalDateTime now) {
            if (!notBlank(value)) return false;
            for (Rule rule : rules.getOrDefault(type, List.of())) {
                if (rule.window.active(now) && rule.matcher.test(value)) return true;
            }
            return false;
        }

        void describe(String prefix, Map<String, Integer> result) {
            exact.forEach((type, keys) -> result.put(prefix + type.name(), keys.size()));
            result.put(prefix + "CIDR", rules.getOrDefault(IpKeyType.CIDR, List.of()).size());
            result.put(prefix + "UA", rules.getOrDefault(IpKeyType.USER_AGENT, List.of()).size());
            result.put(prefix + "REFERER", rules.getOrDefault(IpKeyType.REFERER, List.of()).size());
        }
    }

    /** 带有效期的网段或正则匹配器。 */
    private record Rule(Window window, Predicate<String> matcher) {}

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** 已编译键及匹配器总数，含暂未生效的条目。 */
    public int size() {
        return describe().values().stream().mapToInt(Integer::intValue).sum();
    }

    /** 已编译条目明细。 */
    public Map<String, Integer> describe() {
        Map<String, Integer> result = new LinkedHashMap<>();
        black.describe("black:", result);
        white.describe("white:", result);
        return result;
    }
}
