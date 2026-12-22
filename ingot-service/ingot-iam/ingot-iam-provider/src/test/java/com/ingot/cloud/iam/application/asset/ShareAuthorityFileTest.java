package com.ingot.cloud.iam.application.asset;

import java.time.Clock;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.iam.application.identity.ActiveIdentityService;
import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.cloud.iam.interfaces.http.common.ShareAuthorityAPI;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.file.FileClient;
import com.ingot.framework.file.SourceFiles;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>匿名分享复核只接受来自文件通道、绑定指定路径和创建者的单次请求。</p>
 * @author jy
 * @since 1.0.0
 */
class ShareAuthorityFileTest {
    @Test void verifyCreatorOnlyOnce() throws Exception {
        var json=new ObjectMapper();
        var bytes=new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        var identity=mock(ActiveIdentityService.class);
        var access=mock(FileManagementAccess.class);
        var source=mock(SourceFiles.class);
        var api=new ShareAuthorityAPI(identity,access,source,json,Base64.getEncoder().encodeToString(bytes));
        var signer=new FileClient("file","iam",bytes,Clock.systemUTC());
        var body=json.writeValueAsBytes(new FileManagement.Creator("1","2"));
        var proof=signer.sign(FileManagement.SHARE_AUTHORITY,body,"");
        var context=new AuthorizationContext(AuthorizationDomain.PLATFORM,null,"1","2");
        var creator=new ActiveIdentity(context,"1","1",null);
        when(identity.requireActive(context)).thenReturn(creator);
        when(access.shareAuthority(creator)).thenReturn(FileManagement.Authority.denied());
        when(source.claim(anyString(),anyLong())).thenReturn(true,false);
        var changed=json.writeValueAsBytes(new FileManagement.Creator("1","3"));
        assertEquals(403,api.verify(proof.caller(),proof.timestamp(),proof.nonce(),proof.signature(),changed).getStatusCode().value());
        var other=signer.sign("/inner/file/v1/artifacts/resolve",body,"");
        assertEquals(403,api.verify(other.caller(),other.timestamp(),other.nonce(),other.signature(),body).getStatusCode().value());
        verifyNoInteractions(identity,access);
        assertEquals(FileManagement.Authority.denied(),api.verify(proof.caller(),proof.timestamp(),proof.nonce(),proof.signature(),body).getBody());
        assertEquals(403,api.verify(proof.caller(),proof.timestamp(),proof.nonce(),proof.signature(),body).getStatusCode().value());
        verify(identity).requireActive(context);
        verify(access).shareAuthority(creator);
    }
}
