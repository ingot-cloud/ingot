package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.*;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>服务认证覆盖伪造来源、请求篡改、过期和密钥轮换；用户token仍独立验证。</p>
 * @author jy
 * @since 1.0.0
 */
class AuthorityServiceVerifierTest {
    private final String secret = Base64.getEncoder().encodeToString(new byte[32]);
    private final AuthorityServiceVerifier verifier = verifier();
    @Test void rolesAreBoundToAuthenticatedCaller() {
        var roles = Map.of("bff", AuthorityServiceRole.BFF, "gateway", AuthorityServiceRole.GATEWAY,
                "iam", AuthorityServiceRole.RESOURCE, "member", AuthorityServiceRole.RESOURCE,
                "security", AuthorityServiceRole.RESOURCE);
        var properties = new AuthorityServiceProperties();
        var callers = new java.util.HashMap<String, AuthorityServiceProperties.Caller>();
        roles.forEach((name, role) -> callers.put(name, new AuthorityServiceProperties.Caller(secret, role)));
        properties.setCallers(callers);
        var verifier = new AuthorityServiceVerifier(properties);
        roles.forEach((name, role) -> {
            var body = Map.of("probe", name);
            var request = new MockHttpServletRequest("POST", SessionAuthorityConstants.RESOLVE_ACCESS);
            String at = Instant.now().toString();
            request.addHeader(SessionAuthorityConstants.KEY_ID_HEADER, name);
            request.addHeader(SessionAuthorityConstants.SIGNED_AT_HEADER, at);
            request.addHeader(SessionAuthorityConstants.SIGNATURE_HEADER, SessionAuthoritySignature.sign(
                    secret, name, at, "POST", SessionAuthorityConstants.RESOLVE_ACCESS, body));
            assertEquals(role, verifier.verify(request, body));
        });
    }

    @Test void insideHeaderAloneCannotAuthorize() { assertThrows(BizException.class, () -> verifier.verify(new MockHttpServletRequest(), Map.of())); }
    @Test void signatureBindsMethodPathTimeAndPayload() {
        var proof = new AuthorityAccessProof("actual-token", "sid"); var request = signed(proof, Instant.now());
        assertEquals(AuthorityServiceRole.RESOURCE, verifier.verify(request, proof));
        assertThrows(BizException.class, () -> verifier.verify(request, new AuthorityAccessProof("another-token", "sid")));
        request.setRequestURI(SessionAuthorityConstants.BFF_COMMAND);
        assertThrows(BizException.class, () -> verifier.verify(request, proof));
    }
    @Test void expiredAndFutureSignaturesAreRejected() {
        assertThrows(BizException.class, () -> verifier.verify(signed(Map.of(), Instant.now().minusSeconds(31)), Map.of()));
        assertThrows(BizException.class, () -> verifier.verify(signed(Map.of(), Instant.now().plusSeconds(31)), Map.of()));
    }
    @Test void encodedDtoAndSemanticDtoHaveSameSignatureWithoutLoggingCredentials() {
        var command = new BffLedgerCommand(); command.setAction(BffLedgerAction.READ_SESSION); command.setId("cookie");
        String json = new LedgerBffCodec().encode(command);
        var decoded = SessionAuthoritySignature.decode(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), BffLedgerCommand.class);
        assertEquals(SessionAuthoritySignature.sign(secret, "resource", Instant.EPOCH.toString(), "POST", "/", command),
                SessionAuthoritySignature.sign(secret, "resource", Instant.EPOCH.toString(), "POST", "/", decoded));
        assertFalse(command.toString().contains("cookie"));
    }
    private AuthorityServiceVerifier verifier() { var properties = new AuthorityServiceProperties(); properties.setCallers(Map.of("resource", new AuthorityServiceProperties.Caller(secret, AuthorityServiceRole.RESOURCE))); return new AuthorityServiceVerifier(properties); }
    private MockHttpServletRequest signed(Object payload, Instant instant) {
        var request = new MockHttpServletRequest("POST", SessionAuthorityConstants.RESOLVE_ACCESS); String at = instant.toString();
        request.addHeader(SessionAuthorityConstants.KEY_ID_HEADER, "resource"); request.addHeader(SessionAuthorityConstants.SIGNED_AT_HEADER, at);
        request.addHeader(SessionAuthorityConstants.SIGNATURE_HEADER, SessionAuthoritySignature.sign(secret, "resource", at, "POST", SessionAuthorityConstants.RESOLVE_ACCESS, payload)); return request;
    }
}
