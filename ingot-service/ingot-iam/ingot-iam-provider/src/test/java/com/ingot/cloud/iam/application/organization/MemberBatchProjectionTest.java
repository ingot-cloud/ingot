package com.ingot.cloud.iam.application.organization;

import java.util.List;
import java.util.Map;

import com.ingot.cloud.iam.application.authorization.evaluation.ObjectCapabilities;
import com.ingot.cloud.iam.application.catalog.model.ResourceDetail;
import com.ingot.cloud.iam.application.organization.model.MemberRecord;
import com.ingot.cloud.iam.application.policy.FieldAccessEvaluator;
import com.ingot.cloud.iam.application.policy.FieldPolicySnapshot;
import com.ingot.cloud.iam.application.shared.model.ObjectCapability;
import com.ingot.framework.commons.model.iam.FieldAccess;
import com.ingot.framework.commons.model.iam.FieldVisibility;
import com.ingot.framework.commons.model.iam.IamAction;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MemberBatchProjectionTest {
    private static final String FIELD = "displayName";
    private static final FieldAccess FULL = new FieldAccess(FieldVisibility.FULL, true);
    private static final FieldAccess HIDDEN = new FieldAccess(FieldVisibility.HIDDEN, false);

    private final ObjectCapabilities capabilities = mock(ObjectCapabilities.class);
    private final ObjectCapabilities.Snapshot viewer = mock(ObjectCapabilities.Snapshot.class);
    private final FieldAccessEvaluator fields = mock(FieldAccessEvaluator.class);
    private final MemberQueryService service = new MemberQueryService(null, null, null, null, capabilities, fields,
            null, null, null);
    private final List<MemberRecord> rows = List.of(member("11"), member("12"), member("13"));

    @Test
    void uniformFieldsStillRespectEachCapabilityAndExpireAtTheEndOfThePage() {
        var batch = batch(List.of());
        when(fields.memberAccess(eq(batch), anyLong())).thenReturn(Map.of(FIELD, FULL));
        var result = project(batch);
        assertThat(result).extracting(item -> item.fieldAccess().get(FIELD))
                .containsExactly(FULL, new FieldAccess(FieldVisibility.FULL, false), FULL);
        assertThat(result).extracting(ResourceDetail::record).containsExactlyElementsOf(rows);
        verify(fields, times(2)).memberAccess(eq(batch), anyLong());
        when(fields.memberAccess(eq(batch), anyLong())).thenReturn(Map.of(FIELD, HIDDEN));
        assertThat(project(batch)).allSatisfy(item -> assertThat(item.fieldAccess().get(FIELD)).isEqualTo(HIDDEN));
        verify(fields, times(4)).memberAccess(eq(batch), anyLong());
    }

    @Test
    void targetRuleRequiresSeparateProjectionEvenForTheSameCapability() {
        var batch = batch(List.of(mock(FieldAccessEvaluator.CompiledRule.class)));
        when(fields.memberAccess(eq(batch), anyLong())).thenReturn(Map.of(FIELD, FULL));
        when(fields.memberAccess(batch, 13L)).thenReturn(Map.of(FIELD, HIDDEN));
        assertThat(project(batch)).extracting(item -> item.fieldAccess().get(FIELD))
                .containsExactly(FULL, new FieldAccess(FieldVisibility.FULL, false), HIDDEN);
        verify(fields, times(3)).memberAccess(eq(batch), anyLong());
    }

    private FieldAccessEvaluator.FieldBatch batch(List<FieldAccessEvaluator.CompiledRule> rules) {
        var update = Map.of(IamAction.VALUE_TENANT_MEMBER_UPDATE, new ObjectCapability(true, null, null));
        when(capabilities.tenantMembers(viewer, rows)).thenReturn(Map.of("11", update, "12", Map.of(), "13", update));
        when(fields.project(any(), anyMap(), any(), anyMap())).thenAnswer(call -> call.getArgument(0));
        return new FieldAccessEvaluator.FieldBatch(mock(FieldPolicySnapshot.class), rules, Map.of(), Map.of());
    }

    private List<ResourceDetail<MemberRecord>> project(FieldAccessEvaluator.FieldBatch batch) {
        return ReflectionTestUtils.invokeMethod(service, "projectMembers", batch, viewer, rows, List.of("1", "2", "3"));
    }

    private static MemberRecord member(String id) {
        var record = mock(MemberRecord.class);
        when(record.id()).thenReturn(id);
        return record;
    }
}
