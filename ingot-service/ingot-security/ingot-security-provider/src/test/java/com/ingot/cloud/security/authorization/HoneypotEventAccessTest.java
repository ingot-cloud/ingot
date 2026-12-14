package com.ingot.cloud.security.authorization;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.security.service.policy.HoneypotEventQueryService;
import com.ingot.cloud.security.web.platform.security.HoneypotEventAPI;
import com.ingot.framework.authorization.AuthorizationAccess;
import com.ingot.framework.authorization.AuthorizationClient;
import com.ingot.framework.authorization.SdkAuthorizationErrorHandler;
import com.ingot.framework.authorization.SdkAuthorizationException;
import com.ingot.framework.commons.jackson.InApiTimeModule;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.iam.extension.*;
import com.ingot.framework.security.recording.model.CursorPage;
import com.ingot.framework.security.recording.model.CursorPageRequest;
import com.ingot.framework.security.recording.model.SecurityEventQuery;
import com.ingot.framework.security.recording.model.SecurityEventRecord;
import com.ingot.framework.security.recording.spi.SecurityEventQueryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * <p>验证蜜罐记录的授权、游标、投影与 HTTP 时间契约。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class HoneypotEventAccessTest {
    private static final String URL = "/platform/security/policy/honeypot-events";
    private static final String READ = "platform-security:honeypot-event:read";
    private static final Instant TIME = Instant.parse("2026-12-14T01:02:03Z");
    private static final List<ScopeCondition> ALL = List.of(new ScopeCondition(true, List.of(), null, List.of()));
    private final AuthorizationClient client = mock(AuthorizationClient.class);
    private final SecurityEventQueryRepository repository = mock(SecurityEventQueryRepository.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new HoneypotEventAPI(
                    new SecurityGlobalAccess(new AuthorizationAccess(client)), new HoneypotEventQueryService(repository)))
            .setMessageConverters(new MappingJackson2HttpMessageConverter(new ObjectMapper().registerModule(new InApiTimeModule())))
            .setControllerAdvice(new SdkAuthorizationErrorHandler()).build();

    private void grant(AuthorizationDomain domain, boolean allowed, List<ScopeCondition> scopes, int seconds) {
        var key = new ResourceKey(AuthorizationDomain.PLATFORM, "platform-security", "honeypot-event");
        var deadline = Instant.now().plusSeconds(seconds);
        var fields = new FieldPolicyDecision(Map.of(), Map.of(), List.of(), Map.of(), Map.of(), FieldMergeMode.GRANTS, deadline);
        doReturn(new AuthorizationDecision(key,
                new AuthorizationContext(domain, domain == AuthorizationDomain.TENANT ? "9" : null, "1", "2"),
                Map.of(READ, new ActionDecision(allowed, false, scopes, fields)), "1", deadline))
                .when(client).evaluate(new AuthorizationRequest(key, List.of(READ)));
    }

    @Test
    void fixesWindowCategoryAndSourceAndOnlyProjectsSafeFields() throws Exception {
        grant(AuthorizationDomain.PLATFORM, true, ALL, 30);
        var hit = SecurityEventRecord.builder().eventId("01234567890123456789012345678901")
                .occurredAt(TIME).receivedAt(TIME).requestUri("/.env").appId("tenant-admin").clientIp("192.0.2.4")
                .extension(Map.of("method", "HEAD", "extra", "private")).sessionId("private").userAgent("private").build();
        var bad = hit.toBuilder().requestUri("/.env?private").appId("private").clientIp("private")
                .extension(Map.of("method", "private")).build();
        when(repository.query(any(), any())).thenAnswer(invocation -> {
            SecurityEventQuery q = invocation.getArgument(0);
            assertThat(q.eventCategory()).isEqualTo("ACCESS");
            assertThat(q.eventType()).isEqualTo("HONEYPOT_HIT");
            assertThat(q.sourceModule()).isEqualTo("GATEWAY");
            assertThat(Duration.between(q.receivedFrom(), q.receivedTo())).isEqualTo(Duration.ofHours(24));
            assertThat((CursorPageRequest) invocation.getArgument(1)).isEqualTo(CursorPageRequest.firstPage(20));
            return new CursorPage<>(List.of(hit, bad), TIME, Long.MAX_VALUE, true);
        });
        var response = mvc.perform(get(URL).param("eventType", "LOGIN_SUCCESS").param("size", "999"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("S0200"))
                .andExpect(jsonPath("$.data.nextCursorReceivedAt").value(TIME.toString()))
                .andExpect(jsonPath("$.data.nextCursorId").value(Long.toString(Long.MAX_VALUE)))
                .andExpect(jsonPath("$.data.items[0].appId").value("tenant-admin"))
                .andExpect(jsonPath("$.data.items[0].method").value("HEAD"))
                .andExpect(jsonPath("$.data.items[0].path").value("/.env"))
                .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("private", "sessionId", "extension", "userAgent");
    }

    @Test
    void validatesPairedCursorWithoutRounding() throws Exception {
        grant(AuthorizationDomain.PLATFORM, true, ALL, 30);
        for (String id : List.of("", "0", "-1", "+3", " 1", "9223372036854775808")) {
            mvc.perform(get(URL).param("cursorId", id).param("cursorReceivedAt", TIME.toString()))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("InvalidArgument"));
        }
        for (String time : List.of("", "2026-12-14T01:02:03", "garbage")) {
            mvc.perform(get(URL).param("cursorId", "5").param("cursorReceivedAt", time))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get(URL).param("cursorId", "1")).andExpect(status().isBadRequest());
        mvc.perform(get(URL).param("cursorReceivedAt", TIME.toString())).andExpect(status().isBadRequest());
        mvc.perform(get(URL).param("cursorId", "1", "2").param("cursorReceivedAt", TIME.toString()))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(repository);
        var expected = new CursorPageRequest(20, TIME, Long.MAX_VALUE);
        when(repository.query(any(), eq(expected))).thenReturn(CursorPage.empty());
        mvc.perform(get(URL).param("cursorId", Long.toString(Long.MAX_VALUE))
                        .param("cursorReceivedAt", "2026-12-14T09:02:03+08:00"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.hasMore").value(false))
                .andExpect(jsonPath("$.data.nextCursorId").doesNotExist());
    }

    @Test
    void rejectsWrongDomainMissingRevokedExpiredOrUnavailableGrantsBeforeQuery() throws Exception {
        grant(AuthorizationDomain.TENANT, true, ALL, 30);
        mvc.perform(get(URL)).andExpect(status().isForbidden());
        grant(AuthorizationDomain.PLATFORM, false, ALL, 30);
        mvc.perform(get(URL)).andExpect(status().isForbidden());
        grant(AuthorizationDomain.PLATFORM, true, List.of(), 30);
        mvc.perform(get(URL)).andExpect(status().isForbidden());
        grant(AuthorizationDomain.PLATFORM, true, ALL, -1);
        mvc.perform(get(URL)).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AuthorizationUnavailable"));
        doThrow(new SdkAuthorizationException(IamReasonCode.AUTHORIZATION_UNAVAILABLE)).when(client).evaluate(any());
        mvc.perform(get(URL)).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(repository);
    }
}
