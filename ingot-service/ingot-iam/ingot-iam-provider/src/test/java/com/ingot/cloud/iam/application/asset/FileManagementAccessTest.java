package com.ingot.cloud.iam.application.asset;

import java.time.Instant;
import java.util.*;

import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.iam.domain.authorization.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>文件管理不得通过动态 ALL、动作替代或扩大筛选获得显式权限。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class FileManagementAccessTest {
    private AuthorizationView grants(String action, ScopeClause clause) {
        String code=FileManagement.code("file-object", action);
        return new AuthorizationView(List.of(code), List.of(code),
                Map.of(code, new ResolvedActionScope(List.of(clause))), "1", Instant.now().plusSeconds(30));
    }
    private ScopeClause scoped(String... ids) {
        return new ScopeClause(false,false,false,false,List.of(),false,List.of(ids));
    }
    private FileManagement.Result check(String action, AuthorizationView normal, AuthorizationView direct) {
        return FileManagementAccess.decide(new FileManagement.Check("test","file-object",List.of(action),
                "GLOBAL",null),action,normal,direct);
    }
    @Test void exactExplicitGrantAndOrdinaryAdmissionAreBothRequired() {
        var read=grants("read",ScopeClause.universe());
        assertTrue(check("read",read,read).allowed());
        for (String action:List.of("preview","download","purge","publish","unpublish","cross-tenant")) {
            var system=grants(action,ScopeClause.universe());
            assertFalse(check(action,system,read).allowed());
            assertFalse(check(action,read,system).allowed());
            var exact=check(action,grants(action,scoped("43","44")),grants(action,scoped("44","45")));
            assertTrue(exact.explicit());
            assertEquals(Set.of("44"),exact.scope().tenantIds());
        }
    }
    @Test void crossTenantNeverUsesAllEvenWhenFiltering() {
        String action="cross-tenant";
        var all=grants(action,ScopeClause.universe());
        assertFalse(check(action,all,all).allowed());
        var req=new FileManagement.Check("test","file-object",List.of(action),"TENANTS",Set.of("45","46"));
        assertFalse(FileManagementAccess.decide(req,action,all,all).allowed());
        assertEquals(Set.of("45"),FileManagementAccess.decide(req,action,all,grants(action,scoped("44","45"))).scope().tenantIds());
    }
}
