package com.ingot.cloud.iam.interfaces.http.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.iam.application.catalog.model.ApplicationPurgeInput;
import com.ingot.cloud.iam.domain.shared.SensitiveConfirmationKind;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 清除应用的确认口令随整个请求体进入明文，不再单独做字段解密。
 */
class ApplicationPurgeRequestDecryptTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void secretIsPlaintextInsideTheRequestBody() throws Exception {
        ApplicationPurgeRequest request = objectMapper.readValue("""
                {"expectedVersion":"1","confirmation":{"kind":"LOGIN_PASSWORD","secret":"correct-password"}}
                """, ApplicationPurgeRequest.class);
        assertEquals("1", request.getExpectedVersion());
        assertEquals(SensitiveConfirmationKind.LOGIN_PASSWORD, request.getConfirmation().getKind());
        assertEquals("correct-password", request.getConfirmation().getSecret());
        assertEquals("correct-password", request.toInput().confirmation().secret());
    }

    @Test
    void commonsInputKeepsTheSamePlaintext() throws Exception {
        ApplicationPurgeInput input = objectMapper.readValue("""
                {"expectedVersion":"1","confirmation":{"kind":"LOGIN_PASSWORD","secret":"correct-password"}}
                """, ApplicationPurgeInput.class);
        assertEquals("correct-password", input.confirmation().secret());
    }
}
