package com.ingot.cloud.iam.interfaces.http.common;

import java.time.Clock;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.iam.application.asset.FileManagementAccess;
import com.ingot.cloud.iam.application.identity.ActiveIdentityService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.file.*;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * <p>仅校验 File 记录的创建者当前是否可代管分享。调用方不能指定动作或代替该成员发起业务请求。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@ConditionalOnProperty(name={"ingot.file.source.enabled","ingot.file.management-enabled","ingot.file.sharing-enabled"},havingValue="true")
public class ShareAuthorityAPI {
    private final ActiveIdentityService identities;
    private final FileManagementAccess access;
    private final SourceFiles files;
    private final ObjectMapper json;
    private final FileClient signer;

    public ShareAuthorityAPI(ActiveIdentityService identities,FileManagementAccess access,SourceFiles files,ObjectMapper json,
                             @Value("${ingot.file.source.resolve-key}") String key) {
        this.identities=identities;
        this.access=access;
        this.files=files;
        this.json=json;
        signer=new FileClient("file","iam",Base64.getDecoder().decode(key),Clock.systemUTC());
    }

    /** 复用可信来源通道和一次性签名，拒绝重放与跨路径复用。 */
    @Permit
    @PostMapping(FileManagement.SHARE_AUTHORITY)
    public ResponseEntity<?> verify(@RequestHeader("X-FC-Caller") String caller,@RequestHeader("X-FC-Time") long time,
            @RequestHeader("X-FC-Nonce") String nonce,@RequestHeader("X-FC-Signature") String signature,
            @RequestBody byte[] body) throws java.io.IOException {
        if (body.length>1024 || !signer.verify(new FileClient.Proof(caller,time,nonce,signature),
                FileManagement.SHARE_AUTHORITY,body,"",files::claim)) return ResponseEntity.status(403).build();
        var request=json.readValue(body,FileManagement.Creator.class);
        var actor=new AuthorizationContext(AuthorizationDomain.PLATFORM,null,request.accountId(),request.memberId());
        try {
            var identity=identities.requireActive(actor);
            return ResponseEntity.ok(access.shareAuthority(identity));
        } catch (BizException e) {
            if (IamReasonCode.IDENTITY_INVALID.getCode().equals(e.getCode()))
                return ResponseEntity.ok(FileManagement.Authority.denied());
            throw e;
        }
    }
}
