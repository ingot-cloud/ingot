package com.ingot.cloud.auth.ledger;

import java.util.List;
import com.ingot.framework.commons.model.security.SessionRevokeReason;
import com.ingot.framework.security.oauth2.server.authorization.session.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <p>范围撤销先持久推进代次，再发送提交后通知；通知失败不能复活身份。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor
public final class LedgerSessionRevocations implements SessionRevocationService {
    private final LedgerAuthorizations authorizations;
    private final List<SessionRevocationListener> listeners;
    /** 单sid原子撤销授权与AT/RT，旧sid清理不关闭新组织代次。 */
    @Override public boolean revokeBySid(String sid, SessionRevokeReason reason, Long actorId) {
        if (sid == null || sid.isBlank()) return false;
        var before = authorizations.session(sid).orElse(null);
        boolean revoked = authorizations.revoke(sid, reason, actorId);
        if (revoked && before != null) notify(new SessionRevokedEvent(sid, reason, actorId, before));
        return revoked;
    }
    /** 不先枚举旧sid作为撤销边界，使用范围epoch保证并发安全。 */
    @Override public int revokeByUser(Long tenantId, String clientId, Long userId, SessionRevokeReason reason, Long actorId) {
        var revoked = authorizations.revokeUser(tenantId, clientId, userId, reason, actorId);
        revoked.forEach(value -> notify(new SessionRevokedEvent(value.getSid(), reason, actorId, value)));
        return revoked.size();
    }
    private void notify(SessionRevokedEvent event) {
        for (var listener : listeners) {
            try { listener.onRevoked(event); }
            catch (RuntimeException exception) { log.warn("[SecurityLedger] committed revocation notification pending, listener={}", listener.getClass().getSimpleName()); }
        }
    }
}
