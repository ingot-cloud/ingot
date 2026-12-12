package com.ingot.framework.security.crypto.web;

import com.ingot.framework.commons.constants.SecurityConstants;
import com.ingot.framework.security.crypto.h2.H2KeySetRegistry;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 下发已经验签的传输公钥清单。正文是紧凑 JWS，不是 {@code R<>}。
 */
@RestController
public class HybridPublicKeyController {

    private final H2KeySetRegistry registry;

    public HybridPublicKeyController(H2KeySetRegistry registry) {
        this.registry = registry;
    }

    @GetMapping(SecurityConstants.HYBRID_PUBLIC_KEYS_PATH)
    public ResponseEntity<String> publicKeys() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("application/jose"))
                .body(registry.current().wire());
    }
}
