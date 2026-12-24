package com.ingot.cloud.file;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.file.api.FileProtocol.Actor;
import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.constants.SecurityConstants;
import com.ingot.framework.commons.model.bff.BffAppRegistration;
import com.ingot.framework.commons.model.bff.FileSession;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.file.FileChannels;
import com.ingot.framework.security.oauth2.server.resource.authentication.InJwtAuthenticationToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证内部路由、在线身份及来源授权互相独立，不能用来源头代替登录。 */
class InternalFileAuditControllerTest {
    private final ManagementGate gate = mock(ManagementGate.class);
    private final GovernanceQueries queries = mock(GovernanceQueries.class);
    private final Actor platform = new Actor("PLATFORM", null, "1", "2", "USER", "platform-client");
    private MockMvc mvc;

    @BeforeEach void setUp() {
        var sites = mock(FileChannels.Sites.class);
        var app = new BffAppRegistration();
        app.setAppId(BffConstants.APP_PLATFORM);
        app.setOauthClientId(platform.app());
        when(sites.apps()).thenReturn(List.of(app));
        var data = new FileData(null, null, null, Clock.systemUTC(), null, AuditClient.local());
        var controller = new InternalFileAuditController(sites, new FileConfiguration().fileIdentity(), gate, queries, data);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
    }

    private void login(String app, String client, Instant until) {
        boolean tenant = BffConstants.APP_TENANT.equals(app);
        var context = new AuthorizationContext(tenant ? AuthorizationDomain.TENANT : AuthorizationDomain.PLATFORM,
                tenant ? "42" : null, "1", "2");
        var meta = new HashMap<String, Object>();
        meta.put("onlineSessionUntil", until);
        if (app != null) meta.put("sessionBinding", new FileSession.Binding(app, "1", null));
        var user = InUser.stateless(1L, tenant ? 42L : null, client, "password", platform.type(), "member",
                List.of(), List.of(), Map.of()).toBuilder().authorizationContext(context).meta(meta).build();
        var jwt = Jwt.withTokenValue("test").header("alg", "RS256").subject("member")
                .audience(List.of(client)).expiresAt(Instant.now().plusSeconds(120)).build();
        SecurityContextHolder.getContext().setAuthentication(new InJwtAuthenticationToken(jwt, user, List.of()));
    }

    private MockHttpServletRequestBuilder internal(String path) {
        return get(path).header(SecurityConstants.HEADER_FROM, SecurityConstants.HEADER_FROM_INSIDE_VALUE);
    }

    @Test void onlyInternalRequestsWithLivePlatformSessionReachTheSource() throws Exception {
        mvc.perform(internal(FileManagement.AUDIT_CAPABILITY)).andExpect(status().isUnauthorized());
        login(BffConstants.APP_PLATFORM, platform.app(), Instant.now().minusSeconds(1));
        mvc.perform(internal(FileManagement.AUDIT_QUERY)).andExpect(status().isUnauthorized());
        var until = Instant.now().plusSeconds(90);
        login(BffConstants.APP_TENANT, "tenant-client", until);
        mvc.perform(internal(FileManagement.AUDIT_QUERY)).andExpect(status().isForbidden());
        login(null, platform.app(), until);
        mvc.perform(internal(FileManagement.AUDIT_CAPABILITY)).andExpect(status().isForbidden());
        login(BffConstants.APP_PLATFORM, "other-client", until);
        mvc.perform(internal(FileManagement.AUDIT_QUERY)).andExpect(status().isForbidden());
        login(BffConstants.APP_PLATFORM, platform.app(), until);
        mvc.perform(get(FileManagement.AUDIT_QUERY)).andExpect(status().is4xxClientError());
        mvc.perform(get(FileManagement.AUDIT_CAPABILITY)).andExpect(status().is4xxClientError());
        verifyNoInteractions(gate, queries);
    }

    @Test void grantsAndFiltersAreRecheckedByFileForEachRead() throws Exception {
        login(BffConstants.APP_PLATFORM, platform.app(), Instant.now().plusSeconds(90));
        mvc.perform(internal(FileManagement.AUDIT_CAPABILITY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("LOCAL"));
        verify(gate).check(platform, FileManagement.AUDIT);
        var filter = Map.of("fileId", "f1", "limit", "20");
        when(queries.audit(platform, filter)).thenReturn(Map.of("items", List.of()))
                .thenThrow(new FileFailure(403, "ActionDenied"));
        mvc.perform(internal(FileManagement.AUDIT_QUERY).param("fileId", "f1").param("limit", "20"))
                .andExpect(status().isOk()).andExpect(header().string(AuditMode.RESPONSE_HEADER, "LOCAL"))
                .andExpect(jsonPath("$.data.items").isArray());
        mvc.perform(internal(FileManagement.AUDIT_QUERY).param("fileId", "f1").param("limit", "20"))
                .andExpect(status().isForbidden());
        when(gate.check(platform, FileManagement.AUDIT)).thenThrow(FileFailure.unavailable());
        mvc.perform(internal(FileManagement.AUDIT_CAPABILITY)).andExpect(status().isServiceUnavailable());
    }
}
