package com.ingot.cloud.bff.audit;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.AuditUnavailable;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>按域隔离来源，验证模式、权限、故障和合并游标。</p>
 * @author jy
 * @since 1.0.0
 */
class AuditQueryAPITest {
    private final IamAuditReader iam = mock(IamAuditReader.class);
    private final FileAuditReader file = mock(FileAuditReader.class);
    private final ObjectMapper mapper = new ObjectMapper();

    private AuditQueryAPI api(AuditMode mode) {
        return new AuditQueryAPI(mode, iam, file, mapper);
    }

    private static Response response(int status, String data) {
        var request = Request.create(Request.HttpMethod.GET, "http://test", Map.of(), null, StandardCharsets.UTF_8, null);
        return Response.builder().status(status).request(request).headers(Map.of("x-ingot-audit-mode", java.util.List.of("LOCAL")))
                .body("{\"code\":\"S0200\",\"data\":" + data + "}", StandardCharsets.UTF_8).build();
    }

    private JsonNode data(ResponseEntity<?> response) {
        return mapper.valueToTree(response.getBody()).required("data");
    }

    @Test
    void disabledNeverCallsSources() {
        var api = api(AuditMode.OFF);
        assertFalse(data(api.capabilities("PLATFORM")).required("enabled").asBoolean());
        assertTrue(data(api.page(Map.of("source", "IAM"))).required("items").isEmpty());
        verifyNoInteractions(iam, file);
    }

    @Test
    void localTenantCannotAskForFilesOrOverrideTenant() {
        var api = api(AuditMode.LOCAL);
        when(iam.capability("tenant")).thenReturn(response(200, "\"LOCAL\""));
        assertFalse(data(api.capabilities("TENANT")).required("supportsAllSources").asBoolean());
        assertEquals(403, api.page(Map.of("domain", "TENANT", "source", "FILE")).getStatusCode().value());
        assertEquals(400, api.page(Map.of("source", "ALL")).getStatusCode().value());
        assertEquals(400, api.page(Map.of("source", "IAM", "tenantId", "22")).getStatusCode().value());
        verifyNoInteractions(file);
    }

    @Test
    void allNeedsBothSourcesAndErrorsNeverBecomeEmptyPages() {
        var api = api(AuditMode.CENTRAL);
        when(iam.capability("platform")).thenAnswer(i -> response(200, "\"CENTRAL\""));
        when(file.capability()).thenReturn(response(403, "null"), response(200, "\"CENTRAL\""),
                response(200, "\"LOCAL\""), response(503, "null"));
        var first = data(api.capabilities("PLATFORM"));
        assertEquals(1, first.required("sources").size());
        assertFalse(first.required("supportsAllSources").asBoolean());
        assertTrue(data(api.capabilities("PLATFORM")).required("supportsAllSources").asBoolean());
        assertThrows(AuditUnavailable.class, () -> api.capabilities("PLATFORM"));
        assertThrows(AuditUnavailable.class, () -> api.capabilities("PLATFORM"));
    }

    @Test
    void nativePagesKeepFiltersAndRejectMixedModes() {
        var params = Map.of("source", "IAM", "domain", "TENANT", "actorMemberId", "7");
        when(iam.page("tenant", Map.of("actorMemberId", "7"))).thenAnswer(i -> response(200, "{\"items\":[]}"));
        assertTrue(data(api(AuditMode.LOCAL).page(params)).required("items").isEmpty());
        assertThrows(AuditUnavailable.class, () -> api(AuditMode.CENTRAL).page(params));
    }

    @Test
    void fileActorsComeOnlyFromVisiblePageAndUseOneScopedLookup() {
        var query = Map.of("actorId", "99");
        when(file.page(query)).thenReturn(response(200, """
                {"items":[{"actorLabel":"11"},{"actorLabel":"11"},{"actorLabel":"12"},{"actorLabel":"13"},
                 {"actorLabel":"file-cleanup"},{"actorLabel":"anonymous"},{"actorLabel":"unknown"}],"nextCursor":"after"}
                """));
        when(iam.fileActors("11,12,13")).thenReturn(response(200, """
                {"member:11":{"state":"VISIBLE","name":"张三"},"member:12":{"state":"DELETED"},
                 "member:13":{"state":"HIDDEN","name":"不可展示"}}
                """));
        var page = data(api(AuditMode.LOCAL).page(Map.of("source","FILE","actorId","99")));
        assertEquals("after", page.path("nextCursor").asText());
        var items = page.path("items");
        var names = java.util.List.of("张三", "张三", "已删除的成员", "无权查看的成员", "系统自动清理", "匿名用户", "未知操作者");
        for (int n = 0; n < names.size(); n++) {
            assertEquals(names.get(n), items.get(n).path("actorLabel").asText());
            assertEquals(n < 2, items.get(n).has("actorId"));
        }
        verify(iam).fileActors("11,12,13");
        verifyNoMoreInteractions(iam);
    }

    @Test
    void actorLookupFailureDoesNotDiscloseRawIds() {
        when(file.page(Map.of())).thenReturn(response(200, "{\"items\":[{\"actorLabel\":\"42\"}]}"));
        when(iam.fileActors("42")).thenReturn(response(503, "null"));
        assertThrows(AuditUnavailable.class, () -> api(AuditMode.LOCAL).page(Map.of("source","FILE")));
    }

    @Test
    void cursorMovesOnlyForConsumedRecordsAndRetainsMicroseconds() throws Exception {
        var left = mapper.readTree("""
                {"items":[{"record":{"id":"10","timestamp":"2026-03-01T00:00:00.000001Z","actor":{"memberId":"8"},
                "target":{"resource":"role","id":"4"},"changeType":"CREATE","before":{"secret":"hidden"}}}]}
                """);
        var right = mapper.readTree("""
                {"items":[{"id":"00000000-0000-0000-0000-000000000001","occurredAt":"2026-03-01T00:00:00Z",
                "action":"UPLOAD","result":"COMMITTED","actorLabel":"2","fileId":"4","reason":"hidden"}]}
                """);
        var page = AuditOverview.parse(1, null).merge(left, right);
        var next = AuditOverview.parse(1, (String) page.get("nextCursor"));
        assertEquals("", next.file());
        assertEquals("无权查看的成员", mapper.valueToTree(page).at("/items/0/actor").asText());
        assertEquals("1772323200000001.10", new String(java.util.Base64.getUrlDecoder().decode(next.iam()),
                StandardCharsets.US_ASCII));
        assertFalse(page.toString().contains("hidden"));
        assertFalse(mapper.valueToTree(page).at("/items/0").has("actorId"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) left).putObject("references")
                .putObject("member:8").put("state", "VISIBLE").put("name", "审计员");
        var named = mapper.valueToTree(AuditOverview.parse(1, null).merge(left, right));
        assertEquals("审计员", named.at("/items/0/actor").asText());
        assertEquals("8", named.at("/items/0/actorId").asText());
        var last = next.merge(mapper.readTree("{\"items\":[]}"), right);
        assertFalse(last.containsKey("nextCursor"));
        assertFalse(last.toString().contains("hidden"));
    }
}
