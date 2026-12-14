package com.ingot.cloud.security.service.admission;

import java.time.Instant;
import java.util.Map;
import com.ingot.cloud.security.api.model.enums.SecurityEventAdmissionCode;
import com.ingot.cloud.security.api.model.enums.SecurityEventType;
import com.ingot.framework.security.recording.config.SecurityEventProperties;
import com.ingot.framework.security.recording.model.SecurityEventRecord;
import com.ingot.framework.security.recording.runtime.DefaultPriorityClassifier;
import com.ingot.framework.security.recording.support.SecurityEventRecordValidator;
import com.ingot.framework.security.recording.transport.feign.SecurityEventReportMapper;
import com.ingot.framework.security.recording.model.PublishOutcome;
import com.ingot.framework.security.recording.model.RecordPriority;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityEventAdmissionServiceTest {

    @Test
    void acceptsGatewayHoneypotThroughTransport() {
        var type = SecurityEventType.HONEYPOT_HIT;
        var hit = SecurityEventRecord.builder().eventId("01234567890123456789012345678901")
                .eventType(type.getCode()).eventCategory(type.getCategory().getCode())
                .sourceModule("GATEWAY").appId("tenant-admin").clientIp("192.0.2.1")
                .occurredAt(Instant.parse("2026-12-14T00:00:00Z")).priority(RecordPriority.BEST_EFFORT)
                .requestUri("/.env").extension(Map.of("method", "GET")).build();
        var records = new java.util.ArrayList<SecurityEventRecord>();
        var service = new SecurityEventAdmissionService(record -> {
            records.add(record);
            return PublishOutcome.ACCEPTED;
        }, new SecurityEventRecordValidator(null), new DefaultPriorityClassifier(new SecurityEventProperties()));
        assertThat(service.admit(SecurityEventReportMapper.toDto(hit)).ok()).isTrue();
        assertThat(records).containsExactly(hit);
        assertThat(type.getCategory().getCode()).isEqualTo("ACCESS");
    }

    @Test
    void durableFailedIsRetryable() {
        SecurityEventAdmissionService.AdmissionResult result =
                SecurityEventAdmissionService.mapOutcome(PublishOutcome.FAILED, RecordPriority.DURABLE);
        assertThat(result.ok()).isFalse();
        assertThat(result.retryable()).isTrue();
        assertThat(result.code()).isEqualTo(SecurityEventAdmissionCode.ADMISSION_RETRYABLE);
    }

    @Test
    void bestEffortDroppedIsNonRetryable() {
        SecurityEventAdmissionService.AdmissionResult result =
                SecurityEventAdmissionService.mapOutcome(PublishOutcome.DROPPED, RecordPriority.BEST_EFFORT);
        assertThat(result.ok()).isFalse();
        assertThat(result.retryable()).isFalse();
        assertThat(result.code()).isEqualTo(SecurityEventAdmissionCode.ADMISSION_REJECTED);
    }

    @Test
    void acceptedIsOk() {
        SecurityEventAdmissionService.AdmissionResult result =
                SecurityEventAdmissionService.mapOutcome(PublishOutcome.ACCEPTED, RecordPriority.DURABLE);
        assertThat(result.ok()).isTrue();
        assertThat(result.retryable()).isFalse();
    }
}
