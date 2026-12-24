package com.ingot.cloud.bff.audit;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.commons.constants.SecurityConstants;
import com.ingot.framework.feign.OAuth2FeignRequestInterceptor;
import feign.Feign;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 实际解析 Feign 声明和请求头，避免把内部请求误发到仅供浏览器使用的文件控制路径。 */
class FileAuditReaderTest {
    private static Response success(Request request, String data) {
        return Response.builder().request(request).status(200)
                .headers(Map.of(AuditMode.RESPONSE_HEADER, List.of("CENTRAL")))
                .body("{\"code\":\"S0200\",\"data\":" + data + "}", StandardCharsets.UTF_8).build();
    }

    @Test void sendsOnlyInternalReadsWithTheForwardedAccessToken() {
        var paths = new ArrayList<String>();
        var reader = Feign.builder().contract(new SpringMvcContract())
                .requestInterceptor(new OAuth2FeignRequestInterceptor())
                .client((request, options) -> {
                    paths.add(request.url());
                    assertEquals("GET", request.httpMethod().name());
                    assertEquals(List.of("Bearer test"), List.copyOf(request.headers().get("Authorization")));
                    assertEquals(List.of(SecurityConstants.HEADER_FROM_INSIDE_VALUE),
                            List.copyOf(request.headers().get(SecurityConstants.HEADER_FROM)));
                    assertFalse(request.headers().containsKey("Cookie"));
                    if (request.url().endsWith("/capability")) return success(request, "\"CENTRAL\"");
                    return success(request, """
                            {"items":[{"id":"a1","occurredAt":"2026-12-20T00:00:00Z","action":"UPLOAD",
                            "fileId":"f1","result":"COMMITTED","actorLabel":"17","reason":"private"}]}
                            """);
                }).target(FileAuditReader.class, "http://file");
        var inbound = new MockHttpServletRequest();
        inbound.addHeader("Authorization", "Bearer test");
        inbound.addHeader("Cookie", "ignored");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(inbound));
        try {
            var iam = mock(IamAuditReader.class);
            var request = Request.create(Request.HttpMethod.GET, "http://iam", Map.of(), null, StandardCharsets.UTF_8, null);
            when(iam.capability("platform")).thenReturn(success(request, "\"CENTRAL\""));
            when(iam.page("platform", Map.of("limit", "20"))).thenReturn(success(request, "{\"items\":[]}"));
            when(iam.fileActors("17")).thenAnswer(call -> success(request, """
                    {"member:17":{"state":"VISIBLE","name":"文件管理员"}}
                    """));
            var mapper = new ObjectMapper();
            var api = new AuditQueryAPI(AuditMode.CENTRAL, iam, reader, mapper);
            JsonNode capability = mapper.valueToTree(api.capabilities("PLATFORM").getBody());
            assertTrue(capability.at("/data/supportsAllSources").asBoolean());
            JsonNode file = mapper.valueToTree(api.page(Map.of("source", "FILE", "fileId", "f1")).getBody());
            assertEquals("f1", file.at("/data/items/0/fileId").asText());
            JsonNode all = mapper.valueToTree(api.page(Map.of("source", "ALL", "limit", "20")).getBody());
            assertEquals("FILE", all.at("/data/items/0/source").asText());
            assertFalse(all.at("/data/items/0").has("reason"));
            assertEquals("文件管理员", file.at("/data/items/0/actorLabel").asText());
            assertEquals("文件管理员", all.at("/data/items/0/actor").asText());
            assertEquals("17", all.at("/data/items/0/actorId").asText());
            assertEquals(List.of("http://file/inner/file/v1/platform/audits/capability",
                    "http://file/inner/file/v1/platform/audits?fileId=f1",
                    "http://file/inner/file/v1/platform/audits?limit=20"), paths);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }
}
