package com.ingot.cloud.auth.ledger;

import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.*;
import lombok.RequiredArgsConstructor;

/**
 * <p>兼容原在线会话查询端口，身份与撤销均读取Auth账本，不回退Redis。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerOnlineTokens implements OnlineTokenService, SessionTokenAuthority {
    private final LedgerAuthorizations authorizations;

    /** JWT定制器不能在授权事务之前注册正式身份。 */
    @Override public boolean requiresAtomicAuthorizationRegistration() { return true; }
    /** 身份只能随OAuth授权事务生效，拒绝独立upsert。 */
    @Override public void save(InUser user, OnlineSessionRegistration registration) {
        throw new IllegalStateException("Session registration requires a ledger authorization transaction");
    }
    /** 只返回当前有效代次。 */
    @Override public Optional<OnlineToken> getBySid(String sid) { return sid == null ? Optional.empty() : authorizations.session(sid); }
    /** 资源身份必须核对实际已登记AT。 */
    @Override public Optional<OnlineToken> resolveAccessToken(String actual, String sid) { return authorizations.resolveAccessToken(actual, sid); }
    /** 按现有租户/客户端/账号作用域查询。 */
    @Override public List<String> listSids(Long tenantId, String clientId, Long userId) {
        return listUserSessions(tenantId, clientId, userId).stream().map(OnlineToken::getSid).toList();
    }
    /** 当前租户下全部客户端。 */
    @Override public List<String> listSids(Long tenantId, Long userId) { return listSids(tenantId, null, userId); }
    /** IP索引仅为筛选，返回前仍核对每个权威会话。 */
    @Override public List<String> listSidsByIp(Long tenantId, String ip) {
        if (ip == null || ip.isBlank()) return List.of();
        return authorizations.sessions(tenantId, null, null).stream().filter(value -> ip.equals(value.getIpAddress())).map(OnlineToken::getSid).toList();
    }
    /** 按创建时间倒序返回有效会话。 */
    @Override public List<OnlineToken> listUserSessions(Long tenantId, String clientId, Long userId) {
        if (userId == null) return List.of();
        return authorizations.sessions(tenantId, clientId, userId);
    }
    /** 当前租户下全部客户端，不跨租户。 */
    @Override public List<OnlineToken> listUserSessions(Long tenantId, Long userId) { return listUserSessions(tenantId, null, userId); }
    /** 只取指定用户集合，不以Redis用户集合证明在线。 */
    @Override public List<OnlineToken> listUserSessions(Long tenantId, String clientId, Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) return List.of();
        return userIds.stream().distinct().flatMap(id -> listUserSessions(tenantId, clientId, id).stream())
                .sorted(Comparator.comparing(OnlineToken::getIssuedAt).reversed()).toList();
    }
    /** 会话存在和当前代次有效必须同时成立。 */
    @Override public boolean isOnlineSid(String sid) { return getBySid(sid).isPresent(); }
    /** 持久撤销，而非删除缓存主键。 */
    @Override public void removeBySid(String sid) { if (sid != null) authorizations.revoke(sid); }
    /** 沿用在线用户分页口径，同一用户多会话只计一次。 */
    @Override public List<Long> getOnlineUsers(Long tenantId, String clientId, long offset, long limit) {
        if (offset < 0 || limit <= 0) return List.of();
        return onlineUsers(tenantId, clientId).stream().skip(offset).limit(limit).toList();
    }
    /** 不包含过期、关闭或已被范围撤销的用户。 */
    @Override public long getOnlineUserCount(Long tenantId, String clientId) { return onlineUsers(tenantId, clientId).size(); }
    /** 到期由每次认证严格判定；保留墓碑的物理清理由独立保留任务负责。 */
    @Override public long cleanExpiredOnlineUsers(Long tenantId, String clientId) { return 0; }
    /** 不提前删除安全墓碑，不扫描Redis恢复身份。 */
    @Override public long cleanAllExpiredOnlineUsers() { return 0; }

    private List<Long> onlineUsers(Long tenantId, String clientId) {
        var users = new LinkedHashMap<Long, Boolean>();
        authorizations.sessions(tenantId, clientId, null).stream().sorted(Comparator.comparing(OnlineToken::getExpiresAt).reversed())
                .forEach(session -> users.putIfAbsent(session.getUserId(), true));
        return List.copyOf(users.keySet());
    }
}
