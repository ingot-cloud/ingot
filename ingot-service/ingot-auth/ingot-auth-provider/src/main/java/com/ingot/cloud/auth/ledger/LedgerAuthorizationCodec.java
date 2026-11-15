package com.ingot.cloud.auth.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.security.oauth2.server.authorization.AuthorizationSnapshot;
import com.ingot.framework.security.oauth2.server.authorization.AuthorizationSnapshotMapper;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.jackson2.RedisObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;

/**
 * <p>为加密账本编码版本化 OAuth/身份快照，保留已有安全类型白名单和部门只读契约。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerAuthorizationCodec {
    private static final int SCHEMA = 1;
    private final RegisteredClientRepository clients;
    private final ObjectMapper envelopeMapper = new ObjectMapper();
    private final ObjectMapper oauthMapper = oauthMapper();

    /** 结果包含凭据，只能送入账本加密，不用于 HTTP 或普通日志。 */
    public String encode(OAuth2Authorization authorization, OnlineToken online) {
        try {
            return envelopeMapper.writeValueAsString(new Envelope(SCHEMA,
                    oauthMapper.writeValueAsString(AuthorizationSnapshotMapper.toSnapshot(authorization)),
                    online == null ? null : oauthMapper.writeValueAsString(online)));
        } catch (JsonProcessingException exception) { throw invalid(); }
    }

    /** 未知结构、客户端或类型一律失败，不能转换为空会话继续签发。 */
    public State decode(String payload) {
        try {
            Envelope value = envelopeMapper.readValue(payload, Envelope.class);
            if (value.schemaVersion() != SCHEMA) throw invalid();
            AuthorizationSnapshot snapshot = oauthMapper.readValue(value.authorization(), AuthorizationSnapshot.class);
            OnlineToken online = value.online() == null ? null : oauthMapper.readValue(value.online(), OnlineToken.class);
            return new State(AuthorizationSnapshotMapper.fromSnapshot(snapshot, clients), online);
        } catch (JsonProcessingException exception) { throw invalid(); }
    }

    private static ObjectMapper oauthMapper() { var mapper = new ObjectMapper(); RedisObjectMapper.config(mapper); return mapper; }
    private IllegalStateException invalid() { return new IllegalStateException("Invalid security ledger authorization schema"); }

    /**
     * <p>已解码的服务端凭据及在线身份，不提供日志中的明文形式。</p>
     * @param authorization 标准 OAuth 授权，包含原凭据
     * @param online 成员/部门/客户端身份，授权码阶段可为空
     * @author jy
     * @since 1.0.0
     */
    public record State(OAuth2Authorization authorization, OnlineToken online) {
        /** 默认日志不输出凭据或 sid。 */
        @Override public String toString() { return "LedgerAuthorizationState[redacted]"; }
    }

    /**
     * <p>只用于存储的外层版本结构，与 HTTP mapper 隔离。</p>
     * @param schemaVersion 存储编码版本
     * @param authorization 使用既有安全白名单编码的授权
     * @param online 同一编码器保存的身份
     * @author jy
     * @since 1.0.0
     */
    private record Envelope(int schemaVersion, String authorization, String online) {
        @Override public String toString() { return "LedgerAuthorizationEnvelope[redacted]"; }
    }
}
