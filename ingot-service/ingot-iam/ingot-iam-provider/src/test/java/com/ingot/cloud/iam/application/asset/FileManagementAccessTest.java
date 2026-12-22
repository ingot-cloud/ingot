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
 * <p>验证文件管理按精确操作核验直接授权和平台系统角色的配置资格。</p>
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

    @Test void verifiedAdministratorOnlyProvidesProofForFourConfigurationActions() {
        var empty=new AuthorizationView(List.of(),List.of(),Map.of(),"empty",Instant.now().plusSeconds(60));
        var expected=Set.of("iam-platform:file-policy:update","iam-platform:file-storage:create",
                "iam-platform:file-storage:update","iam-platform:file-storage:quota");
        FileManagement.ACTIONS.forEach((resource,actions)->{
            for (var action:actions) {
                if (!FileManagement.EXPLICIT.contains(action)) continue;
                var code=FileManagement.code(resource,action);
                var ordinary=grants(resource,action,ScopeClause.universe());
                var admin=new AuthorizationView(ordinary.actionCodes(),ordinary.governedCodes(),ordinary.scopes(),
                        "verified",ordinary.expiresAt(),List.of(),true);
                var check=new FileManagement.Check("test",resource,List.of(action),"GLOBAL",null);
                var result=FileManagementAccess.decide(check,action,admin,empty);
                assertEquals(expected.contains(code),result.allowed(),code);
                assertEquals(expected.contains(code),result.explicit(),code);
                assertEquals(expected.contains(code)?"GLOBAL":"NONE",result.scope().kind(),code);
                assertEquals(admin.expiresAt(),result.until());
                assertFalse(FileManagementAccess.decide(check,action,ordinary,empty).allowed(),code);
                if (expected.contains(code)) {
                    assertTrue(FileManagementAccess.decide(check,action,ordinary,ordinary).explicit());
                    var filtered=new FileManagement.Check("test",resource,List.of(action),"TENANTS",Set.of("7"));
                    assertFalse(FileManagementAccess.decide(filtered,action,admin,empty).allowed());
                }
            }
        });
    }

    @Test void administratorCannotReplaceADisabledOrPartialActionWithAnotherGrant() {
        var check=new FileManagement.Check("test",FileManagement.POLICY,List.of("update"),"GLOBAL",null);
        var other=grants(FileManagement.STORAGE,"update",ScopeClause.universe());
        var partial=grants(FileManagement.POLICY,"update",scoped("43"));
        var foreign="other:file-policy:update";
        var differentApp=new AuthorizationView(List.of(foreign),List.of(foreign),
                Map.of(foreign,new ResolvedActionScope(List.of(ScopeClause.universe()))),"other",other.expiresAt());
        for (var view:List.of(other,partial,differentApp)) {
            var admin=new AuthorizationView(view.actionCodes(),view.governedCodes(),view.scopes(),
                    "verified",view.expiresAt(),List.of(),true);
            assertFalse(FileManagementAccess.decide(check,"update",admin,other).allowed());
        }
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
