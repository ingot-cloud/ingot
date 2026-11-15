package com.ingot.cloud.auth.service.biz;

import java.time.Instant;
import java.util.Objects;
import com.ingot.cloud.auth.api.model.dto.TenantSessionProof;
import com.ingot.cloud.auth.config.OrganizationJwtDecoder;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.oauth2.jwt.JwtClaimNamesExtension;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.stereotype.Service;

/**
 * <p>组织切换专用的严格 JWT 与在线会话验证，不使用资源读取的 JWT-only 宽限。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class StrictOrganizationTokenVerifier {
    private final OrganizationJwtDecoder decoder;
    private final AuthorizationServerSettings settings;
    private final OnlineTokenService sessions;
    private final OAuth2AuthorizationService authorizations;
    private final RegisteredClientRepository clients;

    /** 验签、验证期限和归属，并从权威存储返回当前租户会话；存储异常原样交由 API 映射为 503。 */
    public OnlineToken verify(TenantSessionProof proof) {
        if (proof == null || proof.accessToken() == null || proof.sid() == null || proof.userId() == null
                || proof.tenantId() == null || proof.clientId() == null || proof.notAfter() == null) throw invalid();
        Jwt jwt;
        try { jwt = decoder.decode(proof.accessToken()); }
        catch (JwtException exception) {
            for (Throwable cause = exception; cause != null; cause = cause.getCause())
                if (cause instanceof org.springframework.dao.DataAccessException unavailable) throw unavailable;
            throw invalid();
        }
        Instant now = Instant.now();
        if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(now) || !proof.notAfter().isAfter(now)
                || (jwt.getNotBefore() != null && jwt.getNotBefore().isAfter(now))
                || jwt.getIssuer() == null || !Objects.equals(settings.getIssuer(), jwt.getIssuer().toString())
                || jwt.getAudience().size() != 1 || !jwt.getAudience().contains(proof.clientId())
                || !Objects.equals(proof.sid(), JwtClaimNamesExtension.getSid(jwt))
                || !Objects.equals(proof.userId(), JwtClaimNamesExtension.getId(jwt))
                || !Objects.equals(proof.tenantId(), String.valueOf(JwtClaimNamesExtension.getTenantId(jwt)))) throw invalid();
        OnlineToken session = sessions.getBySid(proof.sid()).orElseThrow(StrictOrganizationTokenVerifier::invalid);
        var context = session.getAuthorizationContext();
        if (session.getExpiresAt() == null || !session.getExpiresAt().isAfter(now)
                || !Objects.equals(session.getUserId(), proof.userId())
                || !Objects.equals(session.getClientId(), proof.clientId())
                || !Objects.equals(String.valueOf(session.getTenantId()), proof.tenantId())
                || !Objects.equals(session.getUserType(), UserTypeEnum.ADMIN.getValue())
                || context == null || context.domain() != AuthorizationDomain.TENANT
                || !Objects.equals(context.accountId(), proof.userId().toString())
                || !Objects.equals(context.tenantId(), proof.tenantId())) throw invalid();
        var authorization = authorizations.findById(proof.sid());
        var client = clients.findByClientId(proof.clientId());
        if (authorization == null || client == null || !Objects.equals(client.getId(), authorization.getRegisteredClientId())
                || authorization.getAccessToken() == null || !authorization.getAccessToken().isActive()
                || !Objects.equals(proof.accessToken(), authorization.getAccessToken().getToken().getTokenValue())) throw invalid();
        if (authorizations instanceof com.ingot.cloud.auth.ledger.LedgerAuthorizations ledger) {
            try { ledger.validateDerivation(proof.sid()); }
            catch (org.springframework.security.authentication.BadCredentialsException changed) { throw invalid(); }
        }
        return session;
    }

    /** 来源 BFF 与 Auth 凭据链的较早截止，重复切换只能保持或缩短。 */
    public Instant deadline(TenantSessionProof proof, OnlineToken session) {
        return proof.notAfter().isBefore(session.getExpiresAt()) ? proof.notAfter() : session.getExpiresAt();
    }

    private static BizException invalid() { return new BizException(BffErrorCode.TOKEN_INVALID); }
}
