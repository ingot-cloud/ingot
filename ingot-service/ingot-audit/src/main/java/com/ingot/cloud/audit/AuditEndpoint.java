package com.ingot.cloud.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditSearch;
import com.ingot.framework.audit.AuditSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * <p>各来源使用独立的内部凭据，仅能访问自己的数据。网关不公开这些端点。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequestMapping("/internal/audits/{source}")
class AuditEndpoint {
    private final AuditStore store;
    private final Map<AuditSource, String> keys;

    AuditEndpoint(AuditStore store, @Value("${AUDIT_IAM_KEY}") String iam, @Value("${AUDIT_FILE_KEY}") String file) {
        if (iam.isBlank() || file.isBlank() || iam.length() < 32 || file.length() < 32 || iam.equals(file)) {
            throw new IllegalArgumentException("请分别配置独立的审计来源密钥");
        }
        this.store = store;
        keys = Map.of(AuditSource.IAM, iam, AuditSource.FILE, file);
    }

    private void authenticate(AuditSource source, String key) {
        if (!MessageDigest.isEqual(keys.get(source).getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    @PostMapping("/batch")
    int append(@PathVariable("source") AuditSource source, @RequestHeader(AuditClient.KEY_HEADER) String key,
               @RequestBody List<AuditDocument> events) {
        authenticate(source, key);
        if (events.isEmpty() || events.size() > 64) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        store.append(source, events);
        return events.size();
    }

    @PostMapping("/search")
    List<AuditDocument> search(@PathVariable("source") AuditSource source, @RequestHeader(AuditClient.KEY_HEADER) String key,
                               @RequestBody AuditSearch query) {
        authenticate(source, key);
        return store.search(source, query);
    }
}
