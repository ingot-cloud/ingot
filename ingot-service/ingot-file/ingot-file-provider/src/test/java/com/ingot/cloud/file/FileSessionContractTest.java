package com.ingot.cloud.file;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.model.bff.BffAppRegistration;
import com.ingot.framework.commons.model.bff.FileSession;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FileSessionContractTest {
    private static final String SITE = "https://tenant.test";
    private static final String VERSION = "v".repeat(22);
    private final BffAppRegistration app = new BffAppRegistration();

    FileSessionContractTest() {
        app.setAppId(BffConstants.APP_TENANT);
        app.setOrigin(SITE);
        app.setDomain(AuthorizationDomain.TENANT);
        app.setOauthClientId("client");
    }

    private FileSession.Request input(String origin, String path) {
        return new FileSession.Request(UUID.randomUUID().toString(), app.getAppId(), SITE,
                "POST", path, origin, "a".repeat(22), VERSION, "127.0.0.1", "browser", "device");
    }

    @Test
    void rejectUnboundCommandAndAmbiguousJson() throws Exception {
        String path = "/api/file/v1/thumbnails/batch";
        var input = input(SITE, path);
        assertSame(app, input.application(List.of(app)));
        assertEquals(input, FileSession.decode(FileSession.encode(input), FileSession.Request.class));
        assertThrows(IllegalArgumentException.class, () -> input(null,path).application(List.of(app)));
        assertThrows(IllegalArgumentException.class, () -> input(SITE+":443",path).application(List.of(app)));
        for (String other : List.of(path+"?q=x", "/inner/file/v1/transfer-checks", "/api/file/v1/platform/files/batch",
                "/api/bff/auth/me", "/api/file/v1/thumbnails/%62atch"))
            assertThrows(IllegalArgumentException.class, () -> input(SITE,other).application(List.of(app)));
        for (String json : List.of("{\"sessionId\":1}", "{\"sid\":\"x\"}", "{\"appId\":\"x\",\"appId\":\"y\"}",
                "{}{}", "{\"action\":\"READ_SESSION\"}"))
            assertThrows(IOException.class, () -> FileSession.decode(json.getBytes(), FileSession.Request.class));
        assertFalse(input.toString().contains(input.sessionId()));
    }

    @Test
    void resultMustBelongToThisAttemptAndIdentity() {
        var input = input(SITE, "/api/file/v1/thumbnails/batch");
        var now = Instant.now();
        var result = new FileSession.Result(input.requestId(), app.getAppId(), app.getDomain().getValue(),
                "client", "sid", "1", UserTypeEnum.ADMIN.getValue(), "2", VERSION, "1", "token", now.plusSeconds(1).toString());
        FileSessionClient.validate(input,app,result,now);
        assertThrows(FileFailure.class, () -> FileSessionClient.validate(input,app,result,now.plusSeconds(1)));
        assertThrows(FileFailure.class, () -> FileSessionClient.validate(input(SITE,input.originalPath()),app,result,now));
        app.setOauthClientId("other");
        assertThrows(FileFailure.class, () -> FileSessionClient.validate(input,app,result,now));
        assertFalse(result.toString().contains("token"));
    }
}
