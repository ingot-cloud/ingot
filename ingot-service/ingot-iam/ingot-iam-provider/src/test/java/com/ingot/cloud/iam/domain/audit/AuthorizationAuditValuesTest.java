package com.ingot.cloud.iam.domain.audit;

import com.ingot.cloud.iam.application.audit.AuthorizationAuditWriter;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAuthorizationAuditEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAuthorizationAuditMapper;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.AuditDocument;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>验证真实审计 Writer 统一字符串契约，并兼容历史结构值且不披露未知字段。</p>
 * @author jy
 * @since 1.0.0
 */
class AuthorizationAuditValuesTest {
    @Test
    void writerNormalizesStructuredAndNullValuesWithoutChangingText() throws Exception {
        var mapper = mock(IamAuthorizationAuditMapper.class);
        when(mapper.insert(any(IamAuthorizationAuditEntity.class))).thenReturn(1);
        var fields = new LinkedHashMap<AuditField, Object>();
        fields.put(AuditField.NAME, "名称");
        fields.put(AuditField.FIELD_CAPABILITIES, List.of(Map.of("key", "displayName", "passwordHash", "sensitive")));
        fields.put(AuditField.SCOPE, "{\"kind\":\"ALL\",\"secretKey\":\"sensitive\"}");
        fields.put(AuditField.STATUS, true);
        fields.put(AuditField.REMARK, null);
        new AuthorizationAuditWriter(mapper).write(new AuthorizationContext(AuthorizationDomain.PLATFORM, null, "1", "2"),
                9, "resource", "3", AuditChangeType.UPDATE, Map.of(), fields, Map.of("resource", "1"));
        var row = ArgumentCaptor.forClass(IamAuthorizationAuditEntity.class);
        verify(mapper).insert(row.capture());
        var stored = new ObjectMapper().readTree(row.getValue().getSafeAfter());
        assertTrue(stored.get("FIELD_CAPABILITIES").isTextual());
        assertTrue(stored.get("SCOPE").isTextual());
        assertFalse(stored.toString().contains("sensitive"));
        assertEquals("true", stored.get("STATUS").asText());
        assertTrue(stored.get("REMARK").isNull());
        var values = AuthorizationAuditValues.readFields("9", AuthorizationAuditValues.AFTER_COLUMN, row.getValue().getSafeAfter());
        assertEquals("名称", values.get(AuditField.NAME));
        assertEquals("[{\"key\":\"displayName\"}]", values.get(AuditField.FIELD_CAPABILITIES));
        assertNull(values.get(AuditField.REMARK));
    }

    @Test
    void readsExistingArrayObjectScalarAndStringAndDropsUnknownKeys() {
        var values = AuthorizationAuditValues.readFields("1000604", AuthorizationAuditValues.AFTER_COLUMN,
                "{\"FIELD_CAPABILITIES\":[],\"SCOPE\":{\"kind\":\"ALL\",\"access_token\":\"sensitive\"},\"STATUS\":1,\"NAME\":\"[]\",\"REMARK\":null,\"UNKNOWN\":{\"hidden\":true}}");
        assertEquals("[]", values.get(AuditField.FIELD_CAPABILITIES));
        assertEquals("{\"kind\":\"ALL\"}", values.get(AuditField.SCOPE));
        assertEquals("1", values.get(AuditField.STATUS));
        assertEquals("[]", values.get(AuditField.NAME));
        assertEquals(5, values.size());
    }

    @Test
    void filtersHistoricalJsonStringsWithoutParsingOrdinaryText() throws Exception {
        var json = new ObjectMapper().writeValueAsString(Map.of(
                "FIELD_CAPABILITIES", "[{\"key\":\"name\",\"api_key\":\"sensitive\"}]",
                "SCOPE", "{\"accessToken\":\"sensitive\"} trailing",
                "NAME", "[original text]"));
        var fields = AuthorizationAuditValues.readFields("9", AuthorizationAuditValues.BEFORE_COLUMN, json);
        assertEquals("[{\"key\":\"name\"}]", fields.get(AuditField.FIELD_CAPABILITIES));
        assertFalse(fields.containsKey(AuditField.SCOPE));
        assertEquals("[original text]", fields.get(AuditField.NAME));
    }

    @Test
    void corruptStorageAndInvalidRevisionsUseServerErrorAndSafeMessage() {
        for (String value : List.of("not-json", "[]", "null")) {
            BizException error = assertThrows(BizException.class,
                    () -> AuthorizationAuditValues.readFields("9", AuthorizationAuditValues.AFTER_COLUMN, value));
            assertEquals(BaseErrorCode.INTERNAL_SERVER_ERROR.getCode(), error.getCode());
            assertFalse(error.getMessage().contains(value));
        }
        BizException error = assertThrows(BizException.class,
                () -> AuthorizationAuditValues.readRevisions("9", "{\"role\":[]} "));
        assertEquals(BaseErrorCode.INTERNAL_SERVER_ERROR.getCode(), error.getCode());
        assertEquals(Map.of("role", "1"), AuthorizationAuditValues.readRevisions("9", "{\"role\":\"1\"}"));
        assertEquals(500, new com.ingot.cloud.iam.interfaces.http.IamErrorHandler().bizException(error, new org.springframework.mock.web.MockHttpServletRequest()).getStatusCode().value());
    }

    @Test
    void disablingAuditsPreservesAssignmentProvenanceAndCentralSkipsLocalAudit() {
        var mapper = mock(IamAuthorizationAuditMapper.class);
        var client = mock(AuditClient.class);
        var actor = new AuthorizationContext(AuthorizationDomain.PLATFORM, null, "1", "2");
        var writer = new AuthorizationAuditWriter(mapper, client);
        when(client.mode()).thenReturn(AuditMode.OFF);
        writer.write(actor, 9, "assignment", "3", AuditChangeType.CREATE, Map.of(), Map.of(), Map.of());
        var member = java.math.BigInteger.TWO;
        verify(mapper).recordAssignmentOrigin(java.math.BigInteger.valueOf(3), member, member);
        verify(client, never()).enqueue(any());
        when(client.mode()).thenReturn(AuditMode.CENTRAL);
        when(client.enqueue(any())).thenReturn(1);
        writer.write(actor, 10, "role", "4", AuditChangeType.UPDATE, Map.of(), Map.of(AuditField.NAME, "角色"), Map.of());
        var event = ArgumentCaptor.forClass(AuditDocument.class);
        verify(client).enqueue(event.capture());
        assertEquals("PLATFORM", event.getValue().domain());
        assertTrue(event.getValue().detail().get("after").contains("角色"));
        verifyNoMoreInteractions(mapper);
    }
}
