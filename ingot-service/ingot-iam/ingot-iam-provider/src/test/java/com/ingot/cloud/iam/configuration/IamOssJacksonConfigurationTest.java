package com.ingot.cloud.iam.configuration;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.iam.application.catalog.model.ApplicationRecord;
import com.ingot.cloud.iam.application.catalog.model.AudienceMemberView;
import com.ingot.cloud.iam.domain.catalog.ApplicationSummary;
import com.ingot.cloud.iam.application.catalog.model.EntitlementRecord;
import com.ingot.cloud.iam.domain.catalog.EntitlementSource;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.cloud.iam.domain.shared.ConfigurationStatus;
import com.ingot.cloud.iam.application.organization.model.MemberRecord;
import com.ingot.cloud.iam.domain.organization.MemberStatus;
import com.ingot.cloud.iam.application.organization.model.DepartmentLeaderRecord;
import com.ingot.cloud.iam.application.organization.model.OrganizationMemberPickerOption;
import com.ingot.cloud.iam.application.tenant.model.TenantWorkbenchStatistics;
import com.ingot.framework.commons.oss.OssService;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IamOssJacksonConfigurationTest {

    private static final String REF="ab1cd123-1234-4567-8690-123456789012";

    @Test
    void noStorageLookupOnBusinessProjections() throws Exception {
        ObjectMapper mapper=mapper();
        MemberRecord record = new MemberRecord("1", "成员", REF, null, null, "alice",
                MemberStatus.ACTIVE, List.of());
        String json = mapper.writeValueAsString(record);
        assertEquals(REF,mapper.readTree(json).path("avatar").path("refId").asText());
        assertEquals("1",mapper.readTree(json).path("avatar").path("version").asText());
        assertTrue(!mapper.writeValueAsString(new AudienceMemberView("50","成员","https://example.test/secret")).contains("example.test"));
        var leader = new DepartmentLeaderRecord("1", "成员", MemberStatus.ACTIVE, true, true,
                List.of(), REF);
        var candidate = new OrganizationMemberPickerOption("1", "成员", MemberStatus.ACTIVE, true,
                List.of(), null, REF);
        assertTrue(mapper.writeValueAsString(leader).contains(REF));
        assertTrue(mapper.writeValueAsString(candidate).contains(REF));
        var audienceMember = new AudienceMemberView("50", "张三", REF);
        assertTrue(mapper.writeValueAsString(audienceMember).contains(REF));
    }

    @Test
    void applicationFileRefAndIconify() throws Exception {
        ObjectMapper mapper = mapper();
        ApplicationRecord record = new ApplicationRecord("1", "contacts", AuthorizationDomain.TENANT, "通讯录",
                null, REF, 0, false, ConfigurationStatus.ENABLED);
        ApplicationSummary named = new ApplicationSummary("2", "iam-platform", "平台治理", "ep:menu", 0);
        EntitlementRecord entitlement = new EntitlementRecord("3", "1", "通讯录", REF,
                ConfigurationStatus.ENABLED, EntitlementSource.INITIALIZATION, null, null, null);
        EntitlementRecord namedEntitlement = new EntitlementRecord("4", "2", "平台治理", "ep:menu",
                ConfigurationStatus.ENABLED, EntitlementSource.MANUAL, null, null, null);
        assertTrue(mapper.writeValueAsString(record).contains(REF));
        assertTrue(mapper.writeValueAsString(named).contains("ep:menu"));
        assertTrue(mapper.writeValueAsString(entitlement).contains(REF));
        assertTrue(mapper.writeValueAsString(namedEntitlement).contains("ep:menu"));
    }

    @Test
    void workbenchAvatarIsReferencedAndUnauthorizedCountsAreOmitted() throws Exception {
        ObjectMapper mapper = mapper();
        var statistics = new TenantWorkbenchStatistics("10", "组织", REF, null, 0L, null, 1L);
        var json = mapper.readTree(mapper.writeValueAsString(statistics));
        assertEquals(REF, json.path("tenantAvatar").path("refId").asText());
        assertEquals(0L, json.path("departmentCount").asLong());
        assertTrue(!json.has("memberCount"));
        assertTrue(!json.has("groupCount"));
    }

    private static ObjectMapper mapper() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new IamOssJacksonConfiguration().iamOssAvatarMixins().customize(builder);
        return builder.build();
    }
}
