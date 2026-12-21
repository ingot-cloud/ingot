package com.ingot.cloud.iam.interfaces.http.common;

import java.time.Clock;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.iam.domain.download.ArtifactResolver;
import com.ingot.framework.file.*;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * <p>仅供 File 内网服务按原任务号核对登记结果。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequestMapping("/inner/file/v1/artifacts")
@ConditionalOnProperty(name="ingot.file.source.enabled",havingValue="true")
public class ArtifactResolutionAPI {
    private final ArtifactResolver artifacts;
    private final SourceFiles files;
    private final ObjectMapper json;
    private final FileClient signer;

    public ArtifactResolutionAPI(ArtifactResolver artifacts, SourceFiles files,ObjectMapper json,
            @Value("${ingot.file.source.resolve-key}") String key) {
        this.artifacts=artifacts;
        this.files=files;
        this.json=json;
        signer=new FileClient("file","iam",Base64.getDecoder().decode(key),Clock.systemUTC());
    }

    @Permit
    @PostMapping("/resolve")
    public ResponseEntity<?> resolve(@RequestHeader("X-FC-Caller") String caller,@RequestHeader("X-FC-Time") long time,
            @RequestHeader("X-FC-Nonce") String nonce,@RequestHeader("X-FC-Signature") String signature,
            @RequestBody byte[] body) throws java.io.IOException {
        var proof=new FileClient.Proof(caller,time,nonce,signature);
        if (body.length>2048 || !signer.verify(proof,Artifact.RESOLVE,body,"",files::claim))
            return ResponseEntity.status(403).body(Map.of("code","ActionDenied","message","拒绝访问"));
        var result=artifacts.resolve(json.readValue(body,Artifact.Probe.class));
        return ResponseEntity.ok(Map.of("code","S0200","message","Success","data",result));
    }
}
