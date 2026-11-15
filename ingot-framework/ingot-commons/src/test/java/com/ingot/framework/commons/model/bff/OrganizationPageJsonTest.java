package com.ingot.framework.commons.model.bff;

import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.jackson.InModule;
import com.ingot.framework.commons.model.support.R;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>用应用的Long字符串规则验证组织统计JSON类型，区分真实零候选和搜索空态。</p>
 * @author jy
 * @since 1.0.0
 */
class OrganizationPageJsonTest {
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new InModule());

    @Test
    void noOtherOrganizationsEmitsNumericZeroAndPreservesStringIdentity() throws Exception {
        var response = mapper.readTree(mapper.writeValueAsBytes(R.ok(new OrganizationPage(
                new OrganizationSummary("9007199254740993", "A"), true, List.of(), 0, 0, 1, 20)))).path("data");
        assertTrue(response.path("total").isIntegralNumber());
        assertTrue(response.path("switchableTotal").isIntegralNumber());
        assertEquals(0, response.path("switchableTotal").longValue());
        assertEquals("9007199254740993", response.path("currentTenant").path("id").textValue());
        assertTrue(response.path("records").isArray());
    }

    @Test
    void searchEmptyRetainsUnfilteredNumericCountAndInactiveMembershipFlag() throws Exception {
        var response = mapper.readTree(mapper.writeValueAsBytes(new OrganizationPage(
                new OrganizationSummary("2", "A"), false, List.of(), 0, 2, 1, 20)));
        assertTrue(response.path("total").isIntegralNumber());
        assertTrue(response.path("switchableTotal").isIntegralNumber());
        assertEquals(0, response.path("total").longValue());
        assertEquals(2, response.path("switchableTotal").longValue());
        assertFalse(response.path("currentTenantAccessible").booleanValue());
    }
}
