package com.ingot.framework.security.oauth2.server.authorization;

import java.time.Instant;
import com.ingot.framework.security.file.FileIsolation;
import java.util.*;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import com.ingot.framework.security.core.userdetails.InUser;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.*;

/**
 * <p>资源服务器只读身份权威客户端，实际AT和sid同时校验，不读Redis身份副本。</p>
 * @author jy
 * @since 1.0.0
 */
public final class RemoteSessionAuthority implements OnlineTokenService, SessionTokenAuthority {
    private static final ParameterizedTypeReference<R<AuthorityIdentity>> RESPONSE = new ParameterizedTypeReference<>() { };
    private final SessionAuthorityClientProperties properties;
    private final RestClient client;
    private final FileIsolation.Transport files;
    /** 禁止凭据日志、自动重放和缓存身份成功结果。 */
    public RemoteSessionAuthority(SessionAuthorityClientProperties properties) {
        this(properties,null);
    }
    public RemoteSessionAuthority(SessionAuthorityClientProperties properties,FileIsolation.Transport files) {
        this.files=files;
        properties.validate(); this.properties = properties;
        var factory = new SimpleClientHttpRequestFactory(); factory.setConnectTimeout(properties.getConnectTimeout()); factory.setReadTimeout(properties.getReadTimeout());
        client = RestClient.builder().baseUrl(properties.getBaseUrl().toString()).requestFactory(factory).build();
    }
    /** 只接受实际AT；一次响应不能用于另一身份或后续请求。 */
    @Override public Optional<OnlineToken> resolveAccessToken(String accessToken, String sid) {
        if (accessToken == null || sid == null) return Optional.empty();
        var proof = new AuthorityAccessProof(accessToken, sid); String at = Instant.now().toString();
        try {
            String signature = SessionAuthoritySignature.sign(properties.getClientSecret(), properties.getClientId(), at,
                    HttpMethod.POST.name(), SessionAuthorityConstants.RESOLVE_ACCESS, proof);
            AuthorityIdentity value;
            if (files != null && FileWork.active()) {
                value = files.resolve(proof, properties.getClientId(), at, signature);
            } else {
                var response = client.post().uri(SessionAuthorityConstants.RESOLVE_ACCESS)
                        .header(SecurityConstants.HEADER_FROM, SecurityConstants.HEADER_FROM_INSIDE_VALUE)
                        .header(SessionAuthorityConstants.KEY_ID_HEADER, properties.getClientId())
                        .header(SessionAuthorityConstants.SIGNED_AT_HEADER, at)
                        .header(SessionAuthorityConstants.SIGNATURE_HEADER, signature)
                        .body(proof).retrieve().body(RESPONSE);
                if (response == null || !response.isSuccess()) throw new SessionAuthorityUnavailableException();
                value = response.getData();
            }
            if (value == null) return Optional.empty();
            if (!sid.equals(value.sid()) || value.expiresAt() == null || value.userId() == null || value.clientId() == null)
                throw new SessionAuthorityUnavailableException();
            if (!value.expiresAt().isAfter(Instant.now())) return Optional.empty();
            return Optional.of(OnlineToken.builder().sid(value.sid()).userId(value.userId()).tenantId(value.tenantId()).clientId(value.clientId())
                    .principalName(value.username()).authType(value.authType()).userType(value.userType()).authorizationContext(value.context())
                    .authorities(value.authorities()).deptIds(value.deptIds()).issuedAt(value.issuedAt()).expiresAt(value.expiresAt()).sessionBinding(value.sessionBinding()).build());
        // Auth 只有成功且无在线身份才表示用户失效。服务签名或角色被拒不能触发用户注销。
        } catch (RestClientException | IllegalArgumentException unavailable) { throw new SessionAuthorityUnavailableException(); }
    }
    /** 资源进程不能绕过实际AT建立身份。 */
    @Override public Optional<OnlineToken> getBySid(String sid) { throw unsupported(); }
    /** Auth独占注册。 */
    @Override public void save(InUser user, OnlineSessionRegistration registration) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public List<String> listSids(Long tenant, String client, Long user) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public List<String> listSids(Long tenant, Long user) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public List<String> listSidsByIp(Long tenant, String ip) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public List<OnlineToken> listUserSessions(Long tenant, String client, Long user) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public List<OnlineToken> listUserSessions(Long tenant, Long user) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public List<OnlineToken> listUserSessions(Long tenant, String client, Collection<Long> users) { throw unsupported(); }
    /** 不能以sid代替实际token验证。 */
    @Override public boolean isOnlineSid(String sid) { throw unsupported(); }
    /** Auth独占持久注销。 */
    @Override public void removeBySid(String sid) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public List<Long> getOnlineUsers(Long tenant, String client, long offset, long limit) { throw unsupported(); }
    /** 管理查询由Auth管理接口提供。 */
    @Override public long getOnlineUserCount(Long tenant, String client) { throw unsupported(); }
    /** Auth独占持久清理。 */
    @Override public long cleanExpiredOnlineUsers(Long tenant, String client) { throw unsupported(); }
    /** Auth独占持久清理。 */
    @Override public long cleanAllExpiredOnlineUsers() { throw unsupported(); }
    private UnsupportedOperationException unsupported() { return new UnsupportedOperationException("Use the Auth session management contract"); }
}
