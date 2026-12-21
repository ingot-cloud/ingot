package com.ingot.cloud.iam.configuration;

import com.ingot.framework.commons.jackson.InJackson2ObjectMapperBuilderCustomizer;
import com.ingot.cloud.iam.application.catalog.model.ApplicationRecord;
import com.ingot.cloud.iam.application.catalog.model.AudienceMemberView;
import com.ingot.cloud.iam.domain.catalog.ApplicationSummary;
import com.ingot.cloud.iam.domain.account.CurrentProfile;
import com.ingot.cloud.iam.application.catalog.model.EntitlementRecord;
import com.ingot.cloud.iam.application.organization.model.MemberRecord;
import com.ingot.cloud.iam.application.organization.model.DepartmentLeaderRecord;
import com.ingot.cloud.iam.application.organization.model.OrganizationMemberPickerOption;
import com.ingot.cloud.iam.application.tenant.model.TenantRecord;
import com.ingot.cloud.iam.application.tenant.model.TenantWorkbenchStatistics;
import com.ingot.framework.commons.model.common.FileRef;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * <p>已通过字段裁剪的行只输出引用，不访问对象存储。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
public class IamOssJacksonConfiguration {
    @Bean
    public InJackson2ObjectMapperBuilderCustomizer iamOssAvatarMixins() {
        return builder -> {
            builder.mixIn(MemberRecord.class, RestrictedAvatar.class);
            builder.mixIn(AudienceMemberView.class, RestrictedAvatar.class);
            builder.mixIn(DepartmentLeaderRecord.class, RestrictedAvatar.class);
            builder.mixIn(OrganizationMemberPickerOption.class, RestrictedAvatar.class);
            builder.mixIn(TenantRecord.class, ReadAvatar.class);
            builder.mixIn(TenantWorkbenchStatistics.class, ReadTenantAvatar.class);
            builder.mixIn(CurrentProfile.class, ReadAvatar.class);
            builder.mixIn(ApplicationRecord.class, ReadIcon.class);
            builder.mixIn(ApplicationSummary.class, ReadIcon.class);
            builder.mixIn(EntitlementRecord.class, ReadIcon.class);
        };
    }

    private abstract static class RestrictedAvatar {
        @JsonSerialize(using=FileRef.Avatar.class)
        abstract String avatar();
    }

    private abstract static class ReadTenantAvatar {
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        @JsonSerialize(using=FileRef.Avatar.class)
        abstract String tenantAvatar();
    }

    private abstract static class ReadAvatar {
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        @JsonSerialize(using=FileRef.Avatar.class)
        abstract String avatar();
    }

    private abstract static class ReadIcon {
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
        @JsonSerialize(using=FileRef.Icon.class)
        abstract String icon();
    }
}
