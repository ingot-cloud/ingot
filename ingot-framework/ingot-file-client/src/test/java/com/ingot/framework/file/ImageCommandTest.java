package com.ingot.framework.file;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import com.ingot.cloud.file.api.FileProtocol.Actor;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>对所有业务入口在反序列化前检查原始写入矩阵。</p>
 * @author jy
 * @since 1.0.0
 */
class ImageCommandTest {
    private static final String ID="7b4bcfc7-be88-410b-ad48-26eb67cb56a8";
    private static final String[] ROUTES={
        "POST platform/members","PATCH platform/members/42","POST tenant/members",
        "PATCH tenant/members/42","POST tenant/members/42/rejoin","POST platform/tenants",
        "PATCH platform/tenants/42","PUT tenant/settings","POST platform/applications",
        "POST platform/applications/bundles","PUT platform/applications/42","POST platform/member/user",
        "PUT platform/member/user","PUT platform/member/user/42/base-info","PUT app/user"
    };

    private ImageCommand parse(String route,String fragment) throws IOException {
        String[] parts=route.split(" ");
        String path="/v1/"+parts[1];
        String body=path.endsWith("/bundles")?"{\"application\":{"+fragment+"}}":"{"+fragment+"}";
        var use=ImageCommand.route(parts[0],path);
        assertNotNull(use);
        return ImageCommand.parse(use,path,body.getBytes(StandardCharsets.UTF_8));
    }

    @Test void rawPresenceAndDuplicatesAcrossAllRoutes() throws IOException {
        for (String route:ROUTES) {
            String name=route.contains("applications")?"icon":"avatar";
            String field="\""+name+"\":", upload="\""+name+"UploadId\":";
            String value="\""+ID+"\"", target="\"id\":\"42\"";
            var unchanged=parse(route,target);
            assertFalse(unchanged.supplied());
            var replacement=parse(route,target+","+upload+value);
            assertEquals(ID,replacement.uploadId());
            assertTrue(replacement.supplied());
            var dto=new com.fasterxml.jackson.databind.ObjectMapper().readTree(replacement.dto());
            if (route.endsWith("/bundles")) dto=dto.required("application");
            assertFalse(dto.has(name+"UploadId"));
            assertEquals(ID,dto.required(name).textValue());
            assertTrue(new String(replacement.canonical(),StandardCharsets.UTF_8).contains(upload));
            assertEquals(replacement.use().targeted()?"42":null,replacement.target());
            assertArrayEquals(replacement.canonical(),parse(route,upload+value+","+target).canonical());
            if (replacement.use().code().endsWith("-create"))
                assertThrows(IllegalArgumentException.class,()->parse(route,field+"null"));
            else {
                var cleared=parse(route,target+","+field+"null");
                assertTrue(cleared.supplied());
                assertFalse(Arrays.equals(cleared.canonical(),unchanged.canonical()));
            }
            for (String invalid:List.of(field+"null,"+upload+value,upload+"null",upload+"\"\"",
                    field+"{}",field+"\"https://example.test/a\"",field+value,field+"\"bucket/key\""))
                assertThrows(IllegalArgumentException.class,()->parse(route,target+","+invalid));
            assertThrows(IOException.class,()->parse(route,upload+value+","+upload+value));
            if (name.equals("icon")) assertEquals("ep:user",parse(route,field+"\"ep:user\"").icon());
        }
    }

    @Test void sourceDerivesOwnerAndSharedLogoFromBothActors() {
        var tenant=new Actor("TENANT","42","7","9","ADMIN","web");
        var platform=new Actor("PLATFORM",null,"1","2","ADMIN","platform");
        var own=ImageCommand.route("PUT","/v1/tenant/settings");
        var managed=ImageCommand.route("PATCH","/v1/platform/tenants/42");
        assertEquals(own.key(tenant,"42"),managed.key(platform,"42"));
        var original=own.grant(tenant,null);
        assertEquals(original,managed.grant(platform,"42"));
        assertFalse(own.rule().accepts(own.key(tenant,"43"),original.ownerKey(),original.ownerKey(),"42",null));
        assertNotEquals(tenant.key(),platform.key());
    }
}
