package com.ingot.cloud.iam.infrastructure.persistence;

import com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders;
import com.ingot.cloud.iam.application.authorization.extension.FieldManifestService;
import com.ingot.cloud.iam.application.authorization.extension.ResourceFieldMetadata;
import com.ingot.framework.authorization.field.DefaultMaskStrategy;
import com.ingot.framework.authorization.field.FieldBindingRegistry;
import com.ingot.framework.authorization.field.FieldProjectionEngine;
import com.ingot.framework.commons.model.iam.extension.FieldBindingManifest;
import com.ingot.framework.commons.model.iam.extension.ResourceKey;

import com.ingot.cloud.iam.application.organization.model.MemberProfileInput;
import com.ingot.cloud.iam.application.organization.model.MemberRecord;
import com.ingot.cloud.iam.domain.organization.MemberCreateInput;
import com.ingot.cloud.iam.domain.organization.MemberResources;
import com.ingot.cloud.iam.domain.policy.MemberFieldKey;

import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.AuthorizationCandidateMapper;
import com.ingot.framework.authorization.field.*;
import com.ingot.framework.commons.annotation.field.FieldUse;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.iam.extension.*;
import org.springframework.beans.factory.ObjectProvider;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * <p>测试共用启动绑定；模拟对象仅代替无关缓存及目录持久化。</p>
 * @author jy
 * @since 1.0.0
 */
public final class FieldTestSupport {
    private FieldTestSupport() { }
    /** 无配置缓存，与生产缺省同义。 */
    @SuppressWarnings("unchecked")
    public static <T> ObjectProvider<T> noCache() { return mock(ObjectProvider.class); }
    /** 编译首轮 DTO 的真实投影器。 */
    public static FieldProjectionEngine projection() {
        var mapper = new ObjectMapper().findAndRegisterModules();
        mapper.setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);
        var registry = new FieldBindingRegistry(mapper);
        for (var resource : List.of(MemberResources.PLATFORM_MEMBER, MemberResources.TENANT_MEMBER)) {
            String prefix = resource.applicationCode() + ":" + resource.resourceCode() + ":";
            registry.register(MemberRecord.class, resource, prefix + "read", FieldUse.READ);
            registry.register(MemberProfileInput.class, resource, prefix + "update", FieldUse.WRITE);
            registry.register(MemberCreateInput.class, resource, prefix + "create", FieldUse.WRITE);
        }
        return new FieldProjectionEngine(mapper, registry, new DefaultMaskStrategy());
    }
    /** 精确操作清单，覆盖多个业务测试资源。 */
    public static FieldManifestService manifests() {
        var service = mock(FieldManifestService.class);
        when(service.require(any())).thenAnswer(invocation -> {
            ResourceKey resource = invocation.getArgument(0);
            String prefix = resource.applicationCode() + ":" + resource.resourceCode() + ":";
            List<FieldBindingManifest.Binding> bindings = new ArrayList<>();
            for (var field : MemberFieldKey.values()) {
                bindings.add(new FieldBindingManifest.Binding(prefix + "read", FieldUse.READ, "Read", field.getValue(), field.getValue(), true));
                bindings.add(new FieldBindingManifest.Binding(prefix + "update", FieldUse.WRITE, "Patch", field.getValue(), field.getValue(), true));
                bindings.add(new FieldBindingManifest.Binding(prefix + "create", FieldUse.WRITE, "Create", field.getValue(), field.getValue(), true));
                bindings.add(new FieldBindingManifest.Binding(prefix + "read", FieldUse.FILTER, "Query", field.getValue(), field.getValue(), true));
            }
            return new FieldBindingManifest(resource, "test-version", bindings);
        });
        return service;
    }
    /** 单元策略测试中的当前平台上限。 */
    public static ResourceFieldMetadata metadata() {
        var registry = new BuiltinResourceProviders(new FixtureFields(), mock(AuthorizationCandidateMapper.class)).registry(List.of());
        // 仅提供字段目录，不做交互验证。长稳测试中不要为每次查目录保留调用栈。
        var service = mock(ResourceFieldMetadata.class, withSettings().stubOnly());
        when(service.requireFresh(any(), anyBoolean())).thenAnswer(invocation ->
                new ResourceFieldMetadata.Entry("10", registry.require(invocation.getArgument(0)).descriptor()));
        return service;
    }
}
