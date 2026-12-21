package com.ingot.cloud.auth.web.inner;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.model.bff.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GatewayReplyTest {
    @Test void onlySendRelayFieldsAndKeepBffRefresh() throws Exception {
        var s=new BffSession();
        s.setAccessToken("access"); s.setRefreshToken("secret"); s.setAuthCookie("secret");
        s.setBindingId("secret"); s.setSessionId("secret"); s.setSid("sid");
        var result=new BffLedgerResult();
        result.setSession(s); result.setAccepted(true);
        result.setRelayIdentity(new AuthorityIdentity("sid",1L,null,"client","secret",null,"type",
                null,Set.of("secret"),List.of(12L),Instant.now(),Instant.now().plusSeconds(30)));
        var mapper=new ObjectMapper().findAndRegisterModules();
        var reply=InnerSessionAuthorityAPI.GatewayReply.from(result);
        String json=mapper.writeValueAsString(reply);
        for (String field:List.of("secret","refreshToken","authCookie","sessionId","authorities","deptIds","username"))
            assertFalse(json.contains(field));
        var parsed=mapper.readValue(json,BffLedgerResult.class);
        assertEquals("access",parsed.getSession().getAccessToken());
        assertEquals("type",parsed.getRelayIdentity().userType());
        assertEquals("secret",s.getRefreshToken());
    }
}
