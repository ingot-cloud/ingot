package com.ingot.cloud.auth.web.inner;

import com.ingot.cloud.auth.config.OrganizationJwtDecoder;
import com.ingot.cloud.auth.ledger.*;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.model.bff.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * <p>HTTP请求边界拒绝缺失/无效命令，Gateway只读能力不能注销或创建身份。</p>
 * @author jy
 * @since 1.0.0
 */
class InnerLedgerRequestContractTest {
    @Test void fileEntryCannotBorrowOtherRoles() throws Exception {
        var verifier = mock(AuthorityServiceVerifier.class);
        when(verifier.verify(any(),any())).thenReturn(AuthorityServiceRole.FILE_ENTRY);
        var bff = mock(LedgerBffTransactions.class);
        var ledger = mock(JdbcSecurityLedger.class);
        var mvc = MockMvcBuilders.standaloneSetup(new InnerSessionAuthorityAPI(verifier,bff,
                mock(LedgerAuthorizations.class),mock(OrganizationJwtDecoder.class),ledger)).build();
        mvc.perform(post(SessionAuthorityConstants.RESOLVE_ACCESS).contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andExpect(status().isForbidden());
        for (var action : BffLedgerAction.values()) {
            mvc.perform(post(SessionAuthorityConstants.BFF_COMMAND).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"action\":\"" + action.name() + "\"}")).andExpect(status().isForbidden());
        }
        verifyNoInteractions(bff, ledger);
    }

    @Test void missingMalformedAndMissingActionAre400WithoutCallingAuthority() throws Exception {
        var services = mock(AuthorityServiceVerifier.class); var transactions = mock(LedgerBffTransactions.class);
        var mvc = MockMvcBuilders.standaloneSetup(new InnerSessionAuthorityAPI(services, transactions,
                mock(LedgerAuthorizations.class), mock(OrganizationJwtDecoder.class), mock(JdbcSecurityLedger.class))).build();
        for (String body : new String[]{"", "{", "{}"})
            mvc.perform(post(SessionAuthorityConstants.BFF_COMMAND).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        verifyNoInteractions(services, transactions);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LOGOUT", "RECOVER_SESSION"})
    void gatewayCapabilityCannotInvokeLogoutOrRecovery(String action) throws Exception {
        var services = mock(AuthorityServiceVerifier.class); var transactions = mock(LedgerBffTransactions.class);
        when(services.verify(any(), any())).thenReturn(AuthorityServiceRole.GATEWAY);
        var mvc = MockMvcBuilders.standaloneSetup(new InnerSessionAuthorityAPI(services, transactions,
                mock(LedgerAuthorizations.class), mock(OrganizationJwtDecoder.class), mock(JdbcSecurityLedger.class))).build();
        mvc.perform(post(SessionAuthorityConstants.BFF_COMMAND).contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"" + action + "\",\"appId\":\"tenant-admin\"}")).andExpect(status().isUnauthorized());
        verifyNoInteractions(transactions);
    }
}
