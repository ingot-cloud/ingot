package com.ingot.cloud.auth.web;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import com.ingot.cloud.auth.ledger.JwtKeyMode;
import com.ingot.cloud.auth.ledger.JwtKeyOperations;
import com.ingot.framework.authorization.AuthorizationAccess;
import com.ingot.framework.authorization.AuthorizationClient;
import com.ingot.framework.authorization.SdkAuthorizationErrorHandler;
import com.ingot.framework.authorization.SdkAuthorizationException;
import com.ingot.framework.commons.jackson.InApiTimeModule;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.iam.extension.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 平台资源和精确写权限独立，租户和只有读权限的账户不能登记。 */
class PlatformJwtKeyApiTest {
    private static final String ROOT = "/platform/jwt-keys";
    private final JwtKeyOperations operations = mock(JwtKeyOperations.class);
    private final AuthorizationClient client = mock(AuthorizationClient.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new PlatformJwtKeyAPI(new AuthorizationAccess(client), client, operations))
            .setMessageConverters(new MappingJackson2HttpMessageConverter(new ObjectMapper().registerModule(new InApiTimeModule())))
            .setControllerAdvice(new SdkAuthorizationErrorHandler()).build();

    private void permission(IamAction action, AuthorizationDomain domain, boolean allowed) {
        permission(action, domain, allowed, true);
    }

    private void permission(IamAction action, AuthorizationDomain domain, boolean allowed, boolean canRead) {
        var until = Instant.now().plusSeconds(60);
        var fields = new FieldPolicyDecision(Map.of(), Map.of(), List.of(), Map.of(), Map.of(), FieldMergeMode.GRANTS, until);
        var resource = SecurityResources.JWT_KEYS.key();
        var context = new AuthorizationContext(domain, domain == AuthorizationDomain.PLATFORM ? null : "42", "123", "456");
        var scope = List.of(new ScopeCondition(true, List.of(), null, List.of()));
        var actions = new java.util.LinkedHashMap<String, ActionDecision>();
        actions.put(IamAction.PLATFORM_JWT_KEY_READ.getCode(), new ActionDecision(canRead, false, scope, fields));
        actions.put(action.getCode(), new ActionDecision(allowed, false, scope, fields));
        when(client.evaluate(new AuthorizationRequest(resource, List.copyOf(actions.keySet()))))
                .thenReturn(new AuthorizationDecision(resource, context, actions, "1", until));
    }

    @Test void tenantCannotRead() throws Exception {
        permission(IamAction.PLATFORM_JWT_KEY_READ, AuthorizationDomain.TENANT, true);
        mvc.perform(get(ROOT)).andExpect(status().isForbidden());
        verifyNoInteractions(operations);
    }

    @Test void writeRequiresReadAndMutationInTheSameLiveDecision() throws Exception {
        permission(IamAction.PLATFORM_JWT_KEY_READ, AuthorizationDomain.PLATFORM, true);
        permission(IamAction.PLATFORM_JWT_KEY_ROTATE, AuthorizationDomain.PLATFORM, true, false);
        permission(IamAction.PLATFORM_JWT_KEY_REVOKE, AuthorizationDomain.TENANT, true);
        mvc.perform(post(ROOT + "/rotate").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(ROOT + "/revoke").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        verify(client, times(2)).evaluate(argThat(request -> request.actionCodes().size() == 2));
        verify(client, never()).evaluate(argThat(request -> request.actionCodes().size() == 1));
        verifyNoInteractions(operations);
    }

    @Test void unavailableDecisionDoesNotPermitMutation() throws Exception {
        mvc.perform(post(ROOT + "/rotate").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(operations);
    }

    @Test void operationTimeAndFailuresUseStableContract() throws Exception {
        permission(IamAction.PLATFORM_JWT_KEY_READ, AuthorizationDomain.PLATFORM, true);
        var issued = Instant.parse("2026-12-15T03:04:05Z");
        var id = java.util.UUID.randomUUID().toString();
        when(operations.lookup(id)).thenReturn(new JwtKeyOperations.Operation(id, "rotate", "before", "after",
                "PENDING", issued, issued.plusSeconds(86400), JwtKeyMode.APPROVAL))
                .thenThrow(new SdkAuthorizationException(IamReasonCode.OBJECT_NOT_FOUND))
                .thenThrow(new IllegalStateException("internal"));
        String lookup = ROOT + "/operations/" + id;
        mvc.perform(get(lookup)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requestedAt").value(issued.toString()))
                .andExpect(jsonPath("$.data.reason").doesNotExist());
        mvc.perform(get(lookup)).andExpect(status().isNotFound());
        mvc.perform(get(lookup)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("JwkUnavailable"));
    }

    @Test void exactActionsAndPublicFields() throws Exception {
        permission(IamAction.PLATFORM_JWT_KEY_READ, AuthorizationDomain.PLATFORM, true);
        permission(IamAction.PLATFORM_JWT_KEY_ROTATE, AuthorizationDomain.PLATFORM, true);
        permission(IamAction.PLATFORM_JWT_KEY_REVOKE, AuthorizationDomain.PLATFORM, false);
        when(operations.inventory()).thenReturn(new JwtKeyOperations.Inventory(false, JwtKeyMode.DIRECT, List.of(
                new JwtKeyOperations.KeyInfo("current", "SIGNING", null, null)), List.of()));
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.data.keys[0].kid").value("current"))
                .andExpect(jsonPath("$.data.mode").value("DIRECT"))
                .andExpect(jsonPath("$.data.keys[0].payload").doesNotExist());
        mvc.perform(post(ROOT + "/revoke").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        verify(operations, never()).submit(any(), any(), any(), any());
        mvc.perform(post(ROOT + "/rotate").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"kid":"current","reason":"maintenance","mode":"DIRECT","expectedStatus":"SIGNING","confirmation":"确认轮换"}
                        """)).andExpect(status().isOk());
        verify(operations).submit(eq("rotate"), eq(new JwtKeyOperations.Command(null, "current",
                "maintenance", "确认轮换", "DIRECT", "SIGNING")), any(), any());
    }
}
