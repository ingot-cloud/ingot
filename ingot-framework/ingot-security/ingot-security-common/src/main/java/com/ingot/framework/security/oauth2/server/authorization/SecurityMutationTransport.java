package com.ingot.framework.security.oauth2.server.authorization;

import java.time.Instant;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * <p>只传递固定安全变更元数据；无自动重试、凭据日志或未知结果的成功降级。</p>
 * @author jy
 * @since 1.0.0
 */
@lombok.extern.slf4j.Slf4j
public final class SecurityMutationTransport {
    /** IAM发起持久阻断的内部端口。 */
    public static final String BLOCK_PATH = com.ingot.framework.commons.constants.SecurityMutationConstants.BLOCK_PATH;
    /** Auth读取IAM持久事务结果的内部端口。 */
    public static final String RESULT_PATH = com.ingot.framework.commons.constants.SecurityMutationConstants.RESULT_PATH;
    private final SecurityMutationPeerProperties properties;
    private final RestClient client;
    /** 服务端双向地址与密钥缺失时启动失败。 */
    public SecurityMutationTransport(SecurityMutationPeerProperties properties) {
        properties.validate();
        if (properties.getCallers().isEmpty()) throw new IllegalArgumentException("Mutation peer capabilities are required");
        properties.getCallers().forEach((id, key) -> SessionAuthoritySignature.validate(key));
        this.properties = properties;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getConnectTimeout()); factory.setReadTimeout(properties.getReadTimeout());
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .registerModule(new com.ingot.framework.commons.jackson.InApiTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        client = RestClient.builder().baseUrl(properties.getBaseUrl().toString()).requestFactory(factory)
                .messageConverters(converters -> {
                    converters.removeIf(converter -> converter instanceof org.springframework.http.converter.json.MappingJackson2HttpMessageConverter);
                    converters.add(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper));
                }).build();
    }
    /** 只有Auth确定提交阻断，IAM才可进入业务写事务。 */
    public void block(SecurityMutationRequest request) {
        R<Boolean> result = post(BLOCK_PATH, request, new ParameterizedTypeReference<>() {});
        if (result == null || !result.isSuccess() || !Boolean.TRUE.equals(result.getData())) throw unavailable();
    }
    /** 依赖故障、未知操作和缺失终态保持阻断。 */
    public SecurityMutationResult result(SecurityMutationRequest request) {
        R<SecurityMutationResult> result = post(RESULT_PATH, request, new ParameterizedTypeReference<>() {});
        if (result == null || !result.isSuccess() || result.getData() == null) throw unavailable();
        return result.getData();
    }
    public static final String RESERVE_PATH = "/inner/credential-grace/reserve";
    public static final String RESOLVE_PATH = "/inner/credential-grace/resolve";

    /** 仅对同一摘要的确定响应交付给账本。 */
    public CredentialGrace.Reply reserve(CredentialGrace.Request request) {
        return grace(RESERVE_PATH, request, request.digest());
    }

    public CredentialGrace.Reply resolve(CredentialGrace.Resolution outcome) {
        return grace(RESOLVE_PATH, outcome, outcome.request().digest());
    }

    private CredentialGrace.Reply grace(String path, Object body, String digest) {
        R<CredentialGrace.Reply> result = post(path, body, new ParameterizedTypeReference<>() {});
        if (result == null || !result.isSuccess() || result.getData() == null
                || !digest.equals(result.getData().digest())) throw unavailable();
        return result.getData();
    }

    public void verifyGrace(HttpServletRequest servlet, CredentialGrace.Request request) {
        if (!RESERVE_PATH.equals(servlet.getRequestURI()) || !isAuth(servlet)) throw denied();
        verifySignature(servlet, request);
    }

    public void verifyGrace(HttpServletRequest servlet, CredentialGrace.Resolution outcome) {
        if (!RESOLVE_PATH.equals(servlet.getRequestURI()) || !isAuth(servlet)) throw denied();
        verifySignature(servlet, outcome);
    }

    /** 固定终态确认路径，不经网关。 */
    public static final String CONFIRM_PATH = com.ingot.framework.commons.constants.SecurityMutationConstants.CONFIRM_PATH;

    /** 仅在本地完成事务提交后调用，任何不确定结果均留给原声明重试。 */
    public SecurityMutationConfirmation.Receipt confirm(SecurityMutationConfirmation proof) {
        R<SecurityMutationConfirmation.Receipt> result = post(CONFIRM_PATH, proof, new ParameterizedTypeReference<>() {});
        if (result == null || !result.isSuccess()) throw unavailable();
        proof.verify(result.getData());
        return result.getData();
    }

    /** 确认端点不接受其他已登记的服务身份。 */
    public void verifyConfirmation(HttpServletRequest servlet, SecurityMutationConfirmation proof) {
        if (!CONFIRM_PATH.equals(servlet.getRequestURI()) || !isAuth(servlet)) throw denied();
        verifySignature(servlet, proof);
    }

    private boolean isAuth(HttpServletRequest servlet) {
        return "auth-mutation".equals(servlet.getHeader(SessionAuthorityConstants.KEY_ID_HEADER));
    }

    /** 精确验证路径、方法、时间和DTO，来源头与操作ID本身没有认证能力。 */
    public void verify(HttpServletRequest servlet, SecurityMutationRequest request) {
        verifySignature(servlet, request);
    }
    private void verifySignature(HttpServletRequest servlet, Object request) {
        if (!"POST".equals(servlet.getMethod())) throw denied();
        try {
            String id = servlet.getHeader(SessionAuthorityConstants.KEY_ID_HEADER);
            String key = id == null ? null : properties.getCallers().get(id);
            String time = servlet.getHeader(SessionAuthorityConstants.SIGNED_AT_HEADER);
            if (key == null || time == null) throw denied();
            Instant signed = Instant.parse(time), now = Instant.now();
            if (signed.isBefore(now.minusSeconds(SessionAuthorityConstants.SIGNATURE_WINDOW_SECONDS))
                    || signed.isAfter(now.plusSeconds(SessionAuthorityConstants.SIGNATURE_WINDOW_SECONDS))) throw denied();
            if (!SessionAuthoritySignature.verify(key, id, time, servlet.getMethod(), servlet.getRequestURI(), request,
                    servlet.getHeader(SessionAuthorityConstants.SIGNATURE_HEADER))) throw denied();
        } catch (IllegalArgumentException invalid) { throw denied(); }
    }
    private <T> T post(String path, Object body, ParameterizedTypeReference<T> type) {
        String time = Instant.now().toString(), id = properties.getClientId();
        try {
            return client.post().uri(path)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON).accept(org.springframework.http.MediaType.APPLICATION_JSON)
                    .header(com.ingot.framework.commons.constants.SecurityConstants.HEADER_FROM, com.ingot.framework.commons.constants.SecurityConstants.HEADER_FROM_INSIDE_VALUE).header(SessionAuthorityConstants.KEY_ID_HEADER, id)
                    .header(SessionAuthorityConstants.SIGNED_AT_HEADER, time)
                    .header(SessionAuthorityConstants.SIGNATURE_HEADER, SessionAuthoritySignature.sign(properties.getClientSecret(), id, time, "POST", path, body))
                    .body(body).retrieve().body(type);
        } catch (RuntimeException failure) {
            Throwable root = failure;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            log.warn("[SecurityMutation] peer request unavailable, type={}, cause={}", failure.getClass().getSimpleName(), root.getClass().getSimpleName());
            throw unavailable();
        }
    }
    private static DataAccessResourceFailureException unavailable() { return new DataAccessResourceFailureException("Security mutation peer is unavailable"); }
    private static org.springframework.security.access.AccessDeniedException denied() { return new org.springframework.security.access.AccessDeniedException("Mutation service authentication required"); }
}
