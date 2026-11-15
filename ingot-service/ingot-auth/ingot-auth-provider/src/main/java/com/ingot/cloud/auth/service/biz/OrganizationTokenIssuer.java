package com.ingot.cloud.auth.service.biz;

import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import com.ingot.cloud.auth.api.model.dto.TenantSwitchIssueRequest;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import com.ingot.cloud.iam.api.model.dto.user.OrganizationIdentity;
import com.ingot.cloud.auth.ledger.LedgerAuthorizations;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.token.*;
import org.springframework.stereotype.Service;

/**
 * <p>为经当前 token 证明的账号签发目标成员会话，不执行密码登录或登录成功副作用。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class OrganizationTokenIssuer {
    private final RegisteredClientRepository clients;
    private final OAuth2TokenGenerator<? extends OAuth2Token> generator;
    private final OAuth2AuthorizationService authorizations;
    private final OnlineTokenService sessions;
    private final AuthorizationServerSettings settings;

    /** 使用预登记 sid 签发独立授权，目标身份与原认证期限均由服务端固定。 */
    public IssuedOrganizationSession issue(TenantSwitchIssueRequest request, OnlineToken source,
            OrganizationIdentity identity, Instant deadline) {
        if (authorizations instanceof LedgerAuthorizations) throw new BizException(BffErrorCode.TRANSACTION_CONFLICT);
        return generate(null, request, source, identity, deadline);
    }

    /** 只有预登记操作持有有效执行栅栏时才能保存候选；候选尚不具备资源访问身份。 */
    public IssuedOrganizationSession issueCandidate(String operationId, long fence, String rootId, long generation,
            TenantSwitchIssueRequest request, OnlineToken source, OrganizationIdentity identity, Instant deadline) {
        if (!(authorizations instanceof LedgerAuthorizations)) throw new BizException(BffErrorCode.AUTH_UNAVAILABLE);
        return generate(new Candidate(operationId, fence, rootId, generation), request, source, identity, deadline);
    }

    private IssuedOrganizationSession generate(Candidate candidate, TenantSwitchIssueRequest request, OnlineToken source,
            OrganizationIdentity identity, Instant deadline) {
        var client = clients.findByClientId(source.getClientId());
        if (client == null || !deadline.isAfter(Instant.now())) throw new BizException(BffErrorCode.TOKEN_INVALID);
        var user = InUser.stateless(source.getUserId(), Long.valueOf(identity.context().tenantId()), source.getClientId(),
                source.getAuthType(), UserTypeEnum.ADMIN.getValue(), identity.username(), List.of(), identity.deptIds(), Map.of())
                .toBuilder().authorizationContext(identity.context()).build();
        var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        var method = client.getClientAuthenticationMethods().contains(ClientAuthenticationMethod.NONE)
                ? ClientAuthenticationMethod.NONE : client.getClientAuthenticationMethods().iterator().next();
        var clientPrincipal = new OAuth2ClientAuthenticationToken(client, method, null);
        var grant = new OAuth2AuthorizationCodeAuthenticationToken(request.resultSid(), clientPrincipal, null, Map.of());
        var sourceAuthorization = authorizations.findById(source.getSid());
        if (sourceAuthorization == null) throw new BizException(BffErrorCode.TOKEN_INVALID);
        var builder = OAuth2Authorization.withRegisteredClient(client).id(request.resultSid())
                .principalName(user.getUsername()).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizedScopes(client.getScopes()).attribute(Principal.class.getName(), principal)
                .attribute(AbsoluteTokenExpiry.ATTRIBUTE, deadline.getEpochSecond());
        java.util.Map<String, Long> credentialProof = sourceAuthorization.getAttribute(com.ingot.cloud.auth.ledger.LedgerCredentialAdmission.PROOF_ATTRIBUTE);
        if (credentialProof != null) builder.attribute(com.ingot.cloud.auth.ledger.LedgerCredentialAdmission.PROOF_ATTRIBUTE, credentialProof);
        if (candidate != null) builder.attribute(LedgerAuthorizations.OPERATION, candidate.operationId())
                .attribute(LedgerAuthorizations.ISSUANCE_FENCE, candidate.fence())
                .attribute(LedgerAuthorizations.ROOT, candidate.rootId()).attribute(LedgerAuthorizations.GENERATION, candidate.generation());
        var context = DefaultOAuth2TokenContext.builder().registeredClient(client).principal(principal)
                .authorizationServerContext(new FixedAuthorizationServerContext(settings))
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizationGrant(grant)
                .authorizedScopes(client.getScopes()).authorization(builder.build());
        OAuth2Token generated = generator.generate(context.tokenType(OAuth2TokenType.ACCESS_TOKEN).build());
        if (generated == null || !generated.getExpiresAt().isAfter(Instant.now())) throw new BizException(BffErrorCode.AUTH_UNAVAILABLE);
        var access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, generated.getTokenValue(),
                generated.getIssuedAt(), generated.getExpiresAt(), client.getScopes());
        builder.token(access, metadata -> {
            if (generated instanceof ClaimAccessor claims) metadata.put(OAuth2Authorization.Token.CLAIMS_METADATA_NAME, claims.getClaims());
        });
        if (sourceAuthorization.getRefreshToken() != null && client.getAuthorizationGrantTypes().contains(AuthorizationGrantType.REFRESH_TOKEN)
                && !ClientAuthenticationMethod.NONE.equals(method)) {
            var refresh = generator.generate(context.tokenType(OAuth2TokenType.REFRESH_TOKEN).build());
            if (!(refresh instanceof OAuth2RefreshToken token)) throw new BizException(BffErrorCode.AUTH_UNAVAILABLE);
            builder.refreshToken(token);
        }
        authorizations.save(builder.build());
        if (candidate != null) {
            var saved = authorizations.findById(request.resultSid());
            if (saved == null || saved.getAccessToken() == null) throw new BizException(BffErrorCode.AUTH_UNAVAILABLE);
            return new IssuedOrganizationSession(saved.getId(), saved.getAccessToken().getToken().getTokenValue(),
                    saved.getRefreshToken() == null ? null : saved.getRefreshToken().getToken().getTokenValue(), deadline);
        }
        IssuedOrganizationSession result = result(request.resultSid());
        if (result == null) throw new BizException(BffErrorCode.AUTH_UNAVAILABLE);
        return result;
    }

    /** 读取已完整持久化的原结果，不会重新生成 token 或延长期限。 */
    public IssuedOrganizationSession result(String sid) {
        var authorization = authorizations.findById(sid);
        var online = sessions.getBySid(sid).orElse(null);
        if (authorization == null || online == null || authorization.getAccessToken() == null
                || !authorization.getAccessToken().isActive() || online.getExpiresAt() == null
                || !online.getExpiresAt().isAfter(Instant.now())) return null;
        return new IssuedOrganizationSession(sid, authorization.getAccessToken().getToken().getTokenValue(),
                authorization.getRefreshToken() == null ? null : authorization.getRefreshToken().getToken().getTokenValue(),
                online.getExpiresAt());
    }

    /**
     * <p>本次签名工作者持有的内部操作证明，不是用户认证凭据。</p>
     * @param operationId 已登记操作
     * @param fence 执行栅栏
     * @param rootId 原登录上下文
     * @param generation 目标组织代次
     * @author jy
     * @since 1.0.0
     */
    private record Candidate(String operationId, long fence, String rootId, long generation) {
        /** 不输出内部会话标识。 */
        @Override public String toString() { return "OrganizationCandidate[redacted]"; }
    }

    /** 内部接口不经过 OAuth 端点过滤器，显式提供相同 issuer 与设置。 */
    private record FixedAuthorizationServerContext(AuthorizationServerSettings settings) implements AuthorizationServerContext {
        @Override public String getIssuer() { return settings.getIssuer(); }
        @Override public AuthorizationServerSettings getAuthorizationServerSettings() { return settings; }
    }
}
