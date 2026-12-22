package com.ingot.cloud.iam.application.asset;

import java.time.Instant;
import java.util.*;

import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.iam.domain.authorization.*;
import com.ingot.cloud.iam.application.authorization.evaluation.AuthorizationEvaluator;
import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>文件管理不得通过动态 ALL、动作替代或扩大筛选获得显式权限。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class FileManagementAccessTest {
    private AuthorizationView grants(String action, ScopeClause clause) {
        return grants("file-object",action,clause);
    }
    private AuthorizationView grants(String resource,String action,ScopeClause clause) {
        String code=FileManagement.code(resource,action);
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

    @Test void storageChangesAndSharingRequireTheExactDirectGrant() {
        for (var resource:List.of(FileManagement.STORAGE,FileManagement.SHARE)) {
            for (String action:FileManagement.ACTIONS.get(resource)) {
                if (Set.of("read","revoke").contains(action)) continue;
                var all=grants(resource,action,ScopeClause.universe());
                var read=grants(resource,"read",ScopeClause.universe());
                var check=new FileManagement.Check("test",resource,List.of(action),"GLOBAL",null);
                assertFalse(FileManagementAccess.decide(check,action,all,read).allowed());
                assertFalse(FileManagementAccess.decide(check,action,read,all).allowed());
                assertTrue(FileManagementAccess.decide(check,action,all,all).explicit());
            }
        }
    }

    @Test void anonymousShareRechecksCreatorAndDirectGrantVersions() {
        var actor=new AuthorizationContext(AuthorizationDomain.PLATFORM,null,"1","2");
        var identity=new ActiveIdentity(actor,"1","1",null);
        var evaluator=mock(AuthorizationEvaluator.class);
        var service=new FileManagementAccess(null,evaluator);
        var rules=new HashMap<String,ResolvedActionScope>();
        FileManagement.ACTIONS.forEach((resource,actions)->actions.forEach(action->
                rules.put(FileManagement.code(resource,action),new ResolvedActionScope(List.of(ScopeClause.universe())))));
        var codes=List.copyOf(rules.keySet());
        var until=Instant.now().plusSeconds(10);
        var all=new AuthorizationView(codes,codes,rules,"1",until);
        when(evaluator.evaluateForExecution(actor,true)).thenReturn(all);
        when(evaluator.explicitPlatformGrants(actor)).thenReturn(all);
        var proof=service.shareAuthority(identity);
        assertTrue(proof.allowed());
        assertEquals(until.toString(),proof.until());
        assertNotEquals(proof.version(),service.shareAuthority(new ActiveIdentity(actor,"2","1",null)).version());
        when(evaluator.explicitPlatformGrants(actor)).thenReturn(new AuthorizationView(codes,codes,rules,"2",until));
        assertNotEquals(proof.version(),service.shareAuthority(identity).version());
        when(evaluator.explicitPlatformGrants(actor)).thenReturn(grants("download",ScopeClause.universe()));
        assertFalse(service.shareAuthority(identity).allowed());
    }
}
