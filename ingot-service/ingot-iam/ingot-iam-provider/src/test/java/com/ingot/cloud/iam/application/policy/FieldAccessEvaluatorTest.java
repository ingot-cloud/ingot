package com.ingot.cloud.iam.application.policy;

import java.util.List;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.FieldAccess;
import com.ingot.cloud.iam.application.policy.model.FieldPolicyDraft;
import com.ingot.framework.commons.model.iam.FieldProjection;
import com.ingot.cloud.iam.application.policy.model.FieldRule;
import com.ingot.framework.commons.model.iam.FieldVisibility;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.cloud.iam.domain.policy.MemberFieldKey;
import com.ingot.cloud.iam.application.organization.model.MemberRecord;
import com.ingot.cloud.iam.domain.organization.MemberStatus;
import com.ingot.framework.commons.model.iam.ScopeExpression;
import com.ingot.framework.commons.model.iam.ScopeKind;
import com.ingot.framework.commons.model.iam.Selection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>验证默认脱敏、更严规则合并、写入拒绝与原值筛选拒绝。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FieldAccessEvaluatorTest {
    private JdbcTemplate jdbc;
    private FieldAccessEvaluator evaluator;

    @Test
    void avatarUsesTheSameFieldProjectionAndHiddenPathsNeverEscape() {
        var raw = new MemberRecord("102", "成员", "ingot/member/avatar.png", null, null, null,
                MemberStatus.ACTIVE, List.of());
        var resource = com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE;
        var full = evaluator.project(raw, Map.of(MemberFieldKey.VALUE_AVATAR,
                new FieldAccess(FieldVisibility.FULL, false)), resource, Map.of());
        assertEquals("ingot/member/avatar.png", full.avatar());
        var hidden = evaluator.project(raw, Map.of(MemberFieldKey.VALUE_AVATAR,
                new FieldAccess(FieldVisibility.HIDDEN, false)), resource, Map.of());
        assertNull(hidden.avatar());
        assertEquals("ingot/member/avatar.png", raw.avatar());
    }

    @BeforeAll
    void database() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE iam_department(id BIGINT PRIMARY KEY, tenant_id BIGINT, parent_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_member_department(tenant_id BIGINT, member_id BIGINT, department_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_policy_selector_member(tenant_id BIGINT, selector_id BIGINT, member_id BIGINT)");
        jdbc.execute("""
                CREATE TABLE iam_policy_selector_department(tenant_id BIGINT, selector_id BIGINT,
                  department_id BIGINT, include_descendants BOOLEAN)
                """);
        jdbc.execute("""
                CREATE TABLE iam_field_rule(id BIGINT, tenant_id BIGINT, resource_id BIGINT, field_key VARCHAR(64),
                  viewer_selector_id BIGINT, target_scope VARCHAR(512), scope_bindings VARCHAR(512),
                  visibility VARCHAR(16))
                """);
        jdbc.execute("CREATE TABLE iam_default_policy_revision(id BIGINT PRIMARY KEY, resource_id BIGINT, kind VARCHAR(16),"
                + " revision BIGINT, definition VARCHAR(1024))");
        jdbc.execute("CREATE TABLE iam_field_policy(tenant_id BIGINT, resource_id BIGINT, default_revision_id BIGINT,"
                + " default_kind VARCHAR(16), version BIGINT, operation_rules VARCHAR(4096) DEFAULT '[]',"
                + " PRIMARY KEY(tenant_id, resource_id))");
        jdbc.execute("CREATE TABLE iam_policy_selector(id BIGINT PRIMARY KEY, tenant_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_tenant_member(id BIGINT PRIMARY KEY, tenant_id BIGINT, status VARCHAR(16))");
        jdbc.update("""
                INSERT INTO iam_default_policy_revision(id, resource_id, kind, revision, definition) VALUES (22,10,'FIELD',1,
                  '{"fields":{"displayName":"FULL","avatar":"FULL","phone":"MASKED","email":"MASKED"},"operations":{"displayName":{"editable":true,"filterable":false},"avatar":{"editable":true,"filterable":false},"phone":{"editable":false,"filterable":true},"email":{"editable":false,"filterable":true}}}')
                """);
        jdbc.update("INSERT INTO iam_department VALUES (11,10,NULL),(12,10,11)");
        jdbc.update("INSERT INTO iam_member_department VALUES (10,101,11),(10,102,12)");
        jdbc.execute("CREATE TABLE iam_tenant(id BIGINT PRIMARY KEY,owner_member_id BIGINT,enabled BOOLEAN DEFAULT TRUE,deleted_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE iam_account(id BIGINT PRIMARY KEY,enabled BOOLEAN DEFAULT TRUE,deleted_at TIMESTAMP)");
        jdbc.execute("ALTER TABLE iam_tenant_member ADD account_id BIGINT");
        evaluator = com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.fields(dataSource);
    }

    @Test
    void ownerIgnoresTenantMaskAndRulesButStillRespectsPlatformCeiling() {
        jdbc.update("INSERT INTO iam_account(id,enabled) VALUES(1,TRUE)");
        jdbc.update("INSERT INTO iam_tenant(id,owner_member_id) VALUES(10,101)");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,status,account_id) VALUES(101,10,'ACTIVE',1)");
        try {
            var snapshot=evaluator.snapshotFresh(10,com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE);
            assertEquals(com.ingot.framework.commons.model.iam.FieldVisibility.FULL,evaluator.memberAccess(snapshot,101,102).get("phone").visibility());
            assertEquals(com.ingot.framework.commons.model.iam.FieldVisibility.MASKED,evaluator.memberAccess(snapshot,102,101).get("phone").visibility());
            var read = com.ingot.framework.commons.model.iam.IamAction.VALUE_TENANT_MEMBER_READ;
            var update = com.ingot.framework.commons.model.iam.IamAction.VALUE_TENANT_MEMBER_UPDATE;
            var scope = com.ingot.cloud.iam.domain.authorization.ObjectScope.all();
            var context = evaluator.context(snapshot, 101, List.of(read, update), java.util.Set.of(read), scope);
            assertEquals(FieldVisibility.FULL, context.fieldVisibility().get(MemberFieldKey.VALUE_PHONE));
            assertTrue(context.fieldOperations().get(update).values().stream()
                    .noneMatch(com.ingot.framework.commons.model.iam.FieldOperations::editable));
            jdbc.update("UPDATE iam_account SET enabled=FALSE WHERE id=1");
            assertEquals(com.ingot.framework.commons.model.iam.FieldVisibility.MASKED,evaluator.memberAccess(snapshot,101,102).get("phone").visibility());
            assertEquals(FieldVisibility.MASKED, evaluator.context(snapshot, 101, List.of(read, update),
                    java.util.Set.of(read), scope).fieldVisibility().get(MemberFieldKey.VALUE_PHONE));
        } finally {
            jdbc.update("DELETE FROM iam_tenant_member WHERE id=101");jdbc.update("DELETE FROM iam_tenant WHERE id=10");jdbc.update("DELETE FROM iam_account WHERE id=1");
        }
    }
    @AfterEach
    void clearRules() {
        jdbc.update("DELETE FROM iam_field_rule");
        jdbc.update("DELETE FROM iam_field_policy");
        jdbc.update("DELETE FROM iam_policy_selector_member");
        jdbc.update("DELETE FROM iam_default_policy_revision WHERE id <> 22");
    }

    @Test
    void nameSearchRequiresFilterGrantAndFullVisibilityWhileOwnerRespectsExplicitCeiling() {
        var scope = com.ingot.cloud.iam.domain.authorization.ObjectScope.all();
        assertThrows(BizException.class, () -> evaluator.requireOriginalLookup(evaluator.snapshotFresh(10, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE), 101,
                MemberFieldKey.VALUE_DISPLAY_NAME, "张", scope));
        jdbc.update("INSERT INTO iam_field_policy(tenant_id,resource_id,default_revision_id,default_kind,version,operation_rules) VALUES(10,10,22,'FIELD',0,?)",
                com.ingot.cloud.iam.infrastructure.serialization.IamJsonCodec.array(List.of(new com.ingot.cloud.iam.application.policy.model.FieldOperationRule(
                        com.ingot.framework.commons.model.iam.IamAction.VALUE_TENANT_MEMBER_READ, MemberFieldKey.VALUE_DISPLAY_NAME,
                        new Selection(List.of("101"),List.of()), new com.ingot.framework.commons.model.iam.FieldOperations(false,true)))));
        evaluator.requireOriginalLookup(evaluator.snapshotFresh(10, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE), 101,
                MemberFieldKey.VALUE_DISPLAY_NAME, "张", scope);
        jdbc.update("INSERT INTO iam_policy_selector_member VALUES(10,601,101)");
        jdbc.update("INSERT INTO iam_field_rule VALUES(601,10,10,'displayName',601,'[{\"kind\":\"ALL\"}]','{}','MASKED')");
        assertThrows(BizException.class, () -> evaluator.requireOriginalLookup(evaluator.snapshotFresh(10, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE), 101,
                MemberFieldKey.VALUE_DISPLAY_NAME, "张", scope));
        jdbc.update("UPDATE iam_field_rule SET visibility='HIDDEN' WHERE id=601");
        assertThrows(BizException.class, () -> evaluator.requireOriginalLookup(evaluator.snapshotFresh(10, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE), 101,
                MemberFieldKey.VALUE_DISPLAY_NAME, "张", scope));
        jdbc.update("INSERT INTO iam_account(id,enabled) VALUES(1,TRUE)");
        jdbc.update("INSERT INTO iam_tenant(id,owner_member_id) VALUES(10,101)");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,status,account_id) VALUES(101,10,'ACTIVE',1)");
        try {
            evaluator.requireOriginalLookup(evaluator.snapshotFresh(10, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE), 101,
                    MemberFieldKey.VALUE_DISPLAY_NAME, "张", scope);
            jdbc.update("INSERT INTO iam_default_policy_revision(id, resource_id, kind, revision, definition) VALUES(23,10,'FIELD',2,?)",
                    "{\"operationCeiling\":{\"displayName\":{\"editable\":true,\"filterable\":false}}}");
            assertThrows(BizException.class, () -> evaluator.requireOriginalLookup(evaluator.snapshotFresh(10, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE), 101,
                    MemberFieldKey.VALUE_DISPLAY_NAME, "张", scope));
        } finally {
            jdbc.update("DELETE FROM iam_tenant_member WHERE id=101");jdbc.update("DELETE FROM iam_tenant WHERE id=10");jdbc.update("DELETE FROM iam_account WHERE id=1");
        }
    }

    @Test
    void draftSnapshotParticipatesWithoutWritingRules() {
        FieldPolicyDraft draft = new FieldPolicyDraft("22", List.of(
                new FieldRule(MemberFieldKey.VALUE_PHONE,
                        new Selection(List.of("101"), List.of()),
                        List.of(new ScopeExpression(ScopeKind.ALL, null, null)), Map.of(),
                        FieldVisibility.HIDDEN)));
        FieldPolicySnapshot snapshot = evaluator.snapshot(10, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, draft);
        assertEquals(FieldVisibility.HIDDEN,
                evaluator.access(snapshot, 101, 102, MemberFieldKey.VALUE_PHONE).visibility());
        assertEquals(FieldVisibility.MASKED,
                evaluator.access(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE).visibility());
    }

    @Test
    void memberMetadataSurvivesHiddenAndMaskedProfileProjection() {
        var joined = Instant.parse("2026-10-01T01:00:00Z");
        var login = Instant.parse("2026-10-08T02:00:00Z");
        var updated = Instant.parse("2026-10-08T03:00:00Z");
        var raw = new MemberRecord("102", "成员", null, "13800000000", "a@b.c", "alice",
                MemberStatus.ACTIVE, List.of(), joined, login, updated);
        var projected = evaluator.project(raw, Map.of(
                MemberFieldKey.VALUE_PHONE, new FieldAccess(FieldVisibility.HIDDEN, false),
                MemberFieldKey.VALUE_EMAIL, new FieldAccess(FieldVisibility.MASKED, false)), com.ingot.cloud.iam.domain.organization.MemberResources.TENANT_MEMBER, Map.of(MemberFieldKey.VALUE_PHONE, com.ingot.framework.commons.model.iam.MaskSpec.PHONE, MemberFieldKey.VALUE_EMAIL, com.ingot.framework.commons.model.iam.MaskSpec.EMAIL));
        assertNull(projected.phone());
        assertEquals("***@b.c", projected.email());
        assertNull(projected.joinedAt());
        assertNull(projected.lastLoginAt());
        assertNull(projected.updatedAt());
        assertEquals(joined, raw.joinedAt());
        assertEquals(login, raw.lastLoginAt());
        assertEquals(updated, raw.updatedAt());
    }

    @Test
    void noTargetRulesStillAppliesViewerOperationRestrictionsAndDefaults() {
        var resource = com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE;
        var field = MemberFieldKey.VALUE_DISPLAY_NAME;
        var rule = new com.ingot.cloud.iam.application.policy.model.FieldOperationRule(
                com.ingot.framework.commons.model.iam.IamAction.VALUE_TENANT_MEMBER_UPDATE, field,
                new Selection(List.of("101"), List.of()), com.ingot.framework.commons.model.iam.FieldOperations.NONE);
        jdbc.update("""
                INSERT INTO iam_field_policy(tenant_id,resource_id,default_revision_id,default_kind,version,operation_rules)
                VALUES(10,10,22,'FIELD',0,?)
                """, com.ingot.cloud.iam.infrastructure.serialization.IamJsonCodec.array(List.of(rule)));
        var snapshot = evaluator.snapshotFresh(10, resource);
        var batch = evaluator.prepare(snapshot, 101, List.of(102L));
        assertTrue(batch.departments().isEmpty());
        assertEquals(new FieldAccess(FieldVisibility.FULL, false), evaluator.memberAccess(batch, 102).get(field));
        assertTrue(evaluator.memberAccess(snapshot, 102, 101).get(field).editable());
    }

    @Test
    void phoneAndEmailDefaultToMaskedAndNotEditable() {
        FieldAccess phone = evaluator.access(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.MASKED, phone.visibility());
        assertFalse(phone.editable());
        MemberRecord projected = evaluator.project(new MemberRecord("102", "成员", "a", "13800000000", "a@b.c",
                null, MemberStatus.ACTIVE, List.of()), evaluator.memberAccess(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE), com.ingot.cloud.iam.domain.organization.MemberResources.TENANT_MEMBER, Map.of(MemberFieldKey.VALUE_PHONE, com.ingot.framework.commons.model.iam.MaskSpec.PHONE, MemberFieldKey.VALUE_EMAIL, com.ingot.framework.commons.model.iam.MaskSpec.EMAIL));
        assertEquals("138****0000", projected.phone());
        assertEquals("***@b.c", projected.email());
        assertEquals("成员", projected.displayName());
    }

    @Test
    void hiddenRuleWinsAndRejectsWriteAndOriginalLookup() {
        insertRule(1, 101, "[{\"kind\":\"ALL\"}]", FieldVisibility.HIDDEN, false);
        insertRule(2, 101, "[{\"kind\":\"ALL\"}]", FieldVisibility.MASKED, false);
        FieldAccess phone = evaluator.access(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.HIDDEN, phone.visibility());
        MemberRecord projected = evaluator.project(new MemberRecord("102", "成员", null, "13800000000", null,
                null, MemberStatus.ACTIVE, List.of()), Map.of(MemberFieldKey.VALUE_PHONE, phone,
                MemberFieldKey.VALUE_DISPLAY_NAME, new FieldAccess(FieldVisibility.FULL, true),
                MemberFieldKey.VALUE_AVATAR, new FieldAccess(FieldVisibility.FULL, true),
                MemberFieldKey.VALUE_EMAIL, new FieldAccess(FieldVisibility.MASKED, false)), com.ingot.cloud.iam.domain.organization.MemberResources.TENANT_MEMBER, Map.of(MemberFieldKey.VALUE_PHONE, com.ingot.framework.commons.model.iam.MaskSpec.PHONE, MemberFieldKey.VALUE_EMAIL, com.ingot.framework.commons.model.iam.MaskSpec.EMAIL));
        assertNull(projected.phone());
        BizException write = assertThrows(BizException.class,
                () -> evaluator.requireWritable(10, 101, 102, MemberFieldKey.VALUE_PHONE, "13900000000"));
        assertEquals(IamReasonCode.ACTION_DENIED.getCode(), write.getCode());
        BizException lookup = assertThrows(BizException.class,
                () -> evaluator.requireOriginalLookup(10, 101, MemberFieldKey.VALUE_PHONE, "13800000000"));
        assertEquals(IamReasonCode.ACTION_DENIED.getCode(), lookup.getCode());
    }

    @Test
    void fullEditableRuleAllowsWriteAndOriginalLookupWhenCeilingOpen() {
        insertRule(3, 101, "[{\"kind\":\"ALL\"}]", FieldVisibility.FULL, true);
        FieldAccess phone = evaluator.access(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.FULL, phone.visibility());
        assertTrue(phone.editable());
        evaluator.requireWritable(10, 101, 102, MemberFieldKey.VALUE_PHONE, "13900000000");
        evaluator.requireOriginalLookup(10, 101, MemberFieldKey.VALUE_PHONE, "13800000000");
        evaluator.requireWritable(10, 101, 102, MemberFieldKey.VALUE_PHONE,
                FieldProjection.MASKED_PLACEHOLDER);
    }

    @Test
    void originalLookupRejectsWhenOnlySelfIsFullyVisible() {
        insertRule(5, 101, "[{\"kind\":\"SELF\"}]", FieldVisibility.FULL, true);
        FieldAccess self = evaluator.access(10, 101, 101, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.FULL, self.visibility());
        FieldAccess other = evaluator.access(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.MASKED, other.visibility());
        BizException lookup = assertThrows(BizException.class,
                () -> evaluator.requireOriginalLookup(10, 101, MemberFieldKey.VALUE_PHONE, "13800000000"));
        assertEquals(IamReasonCode.ACTION_DENIED.getCode(), lookup.getCode());
    }

    @Test
    void platformCeilingCapsTenantFullRule() {
        jdbc.update("""
                INSERT INTO iam_default_policy_revision(id, resource_id, kind, revision, definition) VALUES (23,10,'FIELD',2,
                  '{"fields":{"phone":"MASKED"},"ceiling":{"phone":"MASKED"}}')
                """);
        insertRule(6, 101, "[{\"kind\":\"ALL\"}]", FieldVisibility.FULL, true);
        FieldAccess phone = evaluator.access(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.MASKED, phone.visibility());
        assertTrue(phone.editable());
        BizException lookup = assertThrows(BizException.class,
                () -> evaluator.requireOriginalLookup(10, 101, MemberFieldKey.VALUE_PHONE, "13800000000"));
        assertEquals(IamReasonCode.ACTION_DENIED.getCode(), lookup.getCode());
    }

    @Test
    void ruleOnAnotherResourceDoesNotChangeMemberFields() {
        jdbc.update("INSERT INTO iam_policy_selector_member VALUES (10,?,?)", 77, 101);
        jdbc.update("""
                INSERT INTO iam_field_rule VALUES (?,?,?,?,?,?,'{}',?)
                """, 77, 10, 99, MemberFieldKey.VALUE_PHONE, 77, "[{\"kind\":\"ALL\"}]",
                FieldVisibility.HIDDEN.name());
        FieldAccess phone = evaluator.access(10, 101, 102,
                com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE,
                MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.MASKED, phone.visibility());
    }

    @Test
    void unmatchedViewerDoesNotApplyRule() {
        insertRule(4, 999, "[{\"kind\":\"ALL\"}]", FieldVisibility.FULL, true);
        FieldAccess phone = evaluator.access(10, 101, 102, com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders.TENANT_MEMBER_RESOURCE, MemberFieldKey.VALUE_PHONE);
        assertEquals(FieldVisibility.MASKED, phone.visibility());
        assertFalse(phone.editable());
    }

    private void insertRule(long id, long viewerMemberId, String targetScope, FieldVisibility visibility,
                            boolean editable) {
        jdbc.update("""
                INSERT INTO iam_field_policy(tenant_id, resource_id, default_revision_id, default_kind, version, operation_rules)
                SELECT 10,10,22,'FIELD',0,'[]' WHERE NOT EXISTS (
                  SELECT 1 FROM iam_field_policy WHERE tenant_id=10 AND resource_id=10)
                """);
        jdbc.update("INSERT INTO iam_policy_selector_member VALUES (10,?,?)", id, viewerMemberId);
        jdbc.update("""
                INSERT INTO iam_field_rule VALUES (?,?,?,?,?,?,'{}',?)
                """, id, 10, 10, MemberFieldKey.VALUE_PHONE, id, targetScope,
                visibility.name());
        if (editable) {
            var selection = new Selection(List.of(Long.toString(viewerMemberId)), List.of());
            var operations = List.of(
                    new com.ingot.cloud.iam.application.policy.model.FieldOperationRule(
                            com.ingot.framework.commons.model.iam.IamAction.VALUE_TENANT_MEMBER_UPDATE,
                            MemberFieldKey.VALUE_PHONE, selection, new com.ingot.framework.commons.model.iam.FieldOperations(true, false)),
                    new com.ingot.cloud.iam.application.policy.model.FieldOperationRule(
                            com.ingot.framework.commons.model.iam.IamAction.VALUE_TENANT_MEMBER_READ,
                            MemberFieldKey.VALUE_PHONE, selection, new com.ingot.framework.commons.model.iam.FieldOperations(false, true)));
            jdbc.update("MERGE INTO iam_field_policy(tenant_id, resource_id, default_revision_id, default_kind, version, operation_rules) KEY(tenant_id, resource_id) VALUES (10,10,22,'FIELD',1,?)",
                    com.ingot.cloud.iam.infrastructure.serialization.IamJsonCodec.object(operations));
        }
    }
}
