package com.ingot.cloud.iam.application.policy;

import com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.FieldVisibility;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.extension.ResourceKey;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>静态定义可淘汰且按定义内容隔离，不能从坏定义回退到历史策略。</p>
 * @author jy
 * @since 1.0.0
 */
class AvatarFieldDefinitionsTest {
    private static final ResourceKey RESOURCE = BuiltinResourceProviders.TENANT_MEMBER_RESOURCE;
    private static final IamAction READ = IamAction.TENANT_MEMBER_READ;
    private static final String OPEN = """
            {"fields":{"avatar":"FULL"},"operations":{"avatar":{"editable":true,"filterable":false}}}
            """;
    private final AvatarFieldDefinitions definitions = new AvatarFieldDefinitions();

    @Test
    void keySeparatesTenantResourceActionAndReplacement() {
        var first = definitions.parse(1, RESOURCE, READ, OPEN);
        assertSame(first, definitions.parse(1, RESOURCE, READ, OPEN));
        assertNotSame(first, definitions.parse(2, RESOURCE, READ, OPEN));
        assertNotSame(first, definitions.parse(1, BuiltinResourceProviders.PLATFORM_MEMBER_RESOURCE, READ, OPEN));
        assertNotSame(first, definitions.parse(1, RESOURCE, IamAction.PLATFORM_MEMBER_READ, OPEN));
        var changed = definitions.parse(1, RESOURCE, READ, OPEN.replace("FULL", "HIDDEN"));
        assertEquals(FieldVisibility.HIDDEN, changed.fields().get("avatar"));
        assertEquals(FieldVisibility.FULL, first.fields().get("avatar"));
        assertThrows(UnsupportedOperationException.class, () -> first.fields().clear());
        assertThrows(UnsupportedOperationException.class, () -> first.operations().remove("avatar"));
        assertThrows(BizException.class, () -> definitions.parse(1, RESOURCE, READ, "{"));
        assertNull(definitions.parse(1, RESOURCE, READ, null));
    }

    @Test
    void evictionAndOversizeFallBackToCurrentDefinition() {
        var first = definitions.parse(1, RESOURCE, READ, OPEN);
        for (int i = 0; i < AvatarFieldDefinitions.MAX_ENTRIES; i++) {
            definitions.parse(2L + i, RESOURCE, READ, OPEN);
        }
        var recompiled = definitions.parse(1, RESOURCE, READ, OPEN);
        assertNotSame(first, recompiled);
        assertEquals(first, recompiled);
        var large = OPEN + " ".repeat(AvatarFieldDefinitions.MAX_BYTES);
        var uncached = definitions.parse(1, RESOURCE, READ, large);
        assertEquals(first, uncached);
        assertNotSame(uncached, definitions.parse(1, RESOURCE, READ, large));
    }
}
