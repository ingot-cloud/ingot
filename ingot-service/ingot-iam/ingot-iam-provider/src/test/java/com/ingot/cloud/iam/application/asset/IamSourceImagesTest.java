package com.ingot.cloud.iam.application.asset;

import java.math.BigInteger;
import java.net.URI;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.cloud.iam.application.authorization.IamAccess;
import com.ingot.cloud.iam.application.authorization.evaluation.AuthorizationEvaluator;
import com.ingot.cloud.iam.application.authorization.evaluation.ResourceScopeAccessService;
import com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders;
import com.ingot.cloud.iam.application.authorization.extension.RoleFieldPermissionService;
import com.ingot.cloud.iam.application.policy.FieldAccessEvaluator;
import com.ingot.cloud.iam.application.policy.FieldPolicySnapshot;
import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.cloud.iam.domain.authorization.AuthorizationView;
import com.ingot.cloud.iam.domain.authorization.ObjectScope;
import com.ingot.cloud.iam.infrastructure.persistence.AuthorizationScopeTransportCompiler;
import com.ingot.cloud.iam.infrastructure.persistence.FieldTestSupport;
import com.ingot.cloud.iam.infrastructure.persistence.RoleRepository;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper;
import com.ingot.framework.commons.model.common.FileRef;
import com.ingot.framework.commons.model.download.DownloadTask;
import com.ingot.framework.download.DownloadCenter;
import com.ingot.framework.download.DownloadOwner;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.iam.extension.FieldPolicyDecision;
import com.ingot.framework.commons.model.iam.extension.ResolvedFieldRule;
import com.ingot.framework.commons.model.iam.extension.ScopeCondition;
import com.ingot.framework.file.*;
import com.ingot.framework.security.core.userdetails.InUser;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import com.ingot.framework.security.oauth2.server.resource.authentication.InJwtAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>以真实凭证、事务、水位和委托签名调用 IAM 来源，隔离授权基础数据和业务行查询。</p>
 * @author jy
 * @since 1.0.0
 */
class IamSourceImagesTest {
    private static final String PATH="/inner/file/v1/access/batch";
    private static final String AUTH="Bearer test-session";
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final AuthorizationContext ctx=new AuthorizationContext(AuthorizationDomain.TENANT,"10","5","99");
    private final IamAccess access=mock(IamAccess.class);
    private final ResourceScopeAccessService scopes=mock(ResourceScopeAccessService.class);
    private final FieldAccessEvaluator fields=mock(FieldAccessEvaluator.class);
    private final IamTenantMemberMapper members=mock(IamTenantMemberMapper.class);

    private final Instant end=Instant.now().plusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    private void request(InUser principal,String path) {
        when(principal.getMetaValue("onlineSessionUntil",Instant.class)).thenReturn(end);
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("test").header("alg","RS256")
                .subject("5").expiresAt(end.plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new InJwtAuthenticationToken(jwt,principal,List.of()));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest("POST",path)));
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
    }

    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
        TransactionSynchronizationManager.clear();
    }

    @Test void downloadCannotOutliveTaskOrSession() {
        request(mock(InUser.class),PATH);
        var actor=new Actor("TENANT","10","5","99","USER","tenant");
        var item=new Item("ref","file",Artifact.RESOURCE,"10","23","content",1);
        var center=mock(DownloadCenter.class);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<DownloadCenter> provider=mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getObject()).thenReturn(center);
        var source=new IamSourceImages(null,access,scopes,null,null,provider,null,members,null,null,null,null);
        var task=mock(DownloadTask.class);
        when(center.get(new DownloadOwner(AuthorizationDomain.TENANT,10L,99L),23L)).thenReturn(task);
        when(task.fileRef()).thenReturn(new FileRef("ref","1"));
        when(task.expiresAt()).thenReturn(end.minusSeconds(5));
        var result=source.read(actor,List.of(item),false,true);
        assertEquals(Set.of("ref"),result.refs());
        assertEquals(end.minusSeconds(5),result.until());
        when(task.expiresAt()).thenReturn(end.plusSeconds(5));
        assertEquals(end,source.read(actor,List.of(item),false,true).until());
        when(task.expiresAt()).thenReturn(null);
        assertTrue(source.read(actor,List.of(item),false,true).refs().isEmpty());
        when(task.fileRef()).thenReturn(null);
        assertTrue(source.read(actor,List.of(item),false,true).refs().isEmpty());
    }

    @Test void metadataSeparatesImageVisibilityFromWritesAndHonorsScope() {
        var platform=new AuthorizationContext(AuthorizationDomain.PLATFORM,null,"5","99");
        var principal=mock(InUser.class);
        when(principal.getAuthorizationContext()).thenReturn(platform);
        request(principal,"/inner/file/v1/metadata/scope");
        when(access.requireCurrent()).thenReturn(new ActiveIdentity(platform,"1","1","1"));
        var avatars=mock(MemberAvatarAccess.class);
        var source=new IamSourceImages(null,access,scopes,avatars,null,null,null,members,null,null,null,null);
        when(avatars.directory(platform)).thenReturn(true);
        assertFalse(source.metadata(ImageUse.PLATFORM_MEMBER,"LIST",null).getFirst().writable());
        assertTrue(source.metadata(ImageUse.PLATFORM_MEMBER,"DISABLE",null).isEmpty());
        when(avatars.directory(platform,true)).thenReturn(true);
        assertTrue(source.metadata(ImageUse.PLATFORM_MEMBER,"DISABLE",null).getFirst().writable());
        when(access.allows(eq(platform.domain()),any(),eq(false))).thenReturn(true);
        var all=com.ingot.cloud.iam.domain.authorization.ObjectScope.all();
        var none=com.ingot.cloud.iam.domain.authorization.ObjectScope.none();
        when(scopes.objectsForExecution(platform,IamAction.PLATFORM_TENANT_READ)).thenReturn(all);
        when(scopes.objectsForExecution(platform,IamAction.PLATFORM_TENANT_UPDATE)).thenReturn(none,all);
        assertTrue(source.metadata(ImageUse.TENANT,"CONFIGURE",Set.of("42")).isEmpty());
        assertEquals(Set.of("42"),source.metadata(ImageUse.TENANT,"CONFIGURE",Set.of("42")).getFirst().tenantIds());
        assertTrue(source.metadata(ImageUse.TENANT_MEMBER,"LIST",Set.of("42")).isEmpty());
        when(scopes.objectsForExecution(platform,IamAction.PLATFORM_APPLICATION_READ)).thenReturn(all);
        when(scopes.objectsForExecution(platform,IamAction.PLATFORM_APPLICATION_UPDATE)).thenReturn(none);
        assertTrue(source.metadata(ImageUse.APPLICATION,"PURGE",null).isEmpty());
    }

    @Test void compiledSystemFieldGrantsExposePlatformAvatarMetadataUntilRevocation() {
        var platform=new AuthorizationContext(AuthorizationDomain.PLATFORM,null,"5","99");
        var principal=mock(InUser.class);
        when(principal.getAuthorizationContext()).thenReturn(platform);
        request(principal,"/inner/file/v1/metadata/scope");
        when(access.requireCurrent()).thenReturn(new ActiveIdentity(platform,"1","1","1"));
        when(access.allows(eq(platform.domain()),any(),eq(false))).thenReturn(true);
        when(scopes.memberReadForExecution(eq(platform),any())).thenReturn(ObjectScope.all());
        var evaluator=mock(AuthorizationEvaluator.class);
        var codes=List.of(IamAction.PLATFORM_MEMBER_READ.getCode(),IamAction.PLATFORM_MEMBER_UPDATE.getCode());
        when(evaluator.evaluateForExecution(platform,true)).thenReturn(
                new AuthorizationView(codes,codes,Map.of(),"admin",end,List.of(),true));
        var platformFields=new RoleFieldPermissionService(FieldTestSupport.metadata(),mock(RoleRepository.class),
                new AuthorizationScopeTransportCompiler(null,null),evaluator,FieldTestSupport.manifests(),FieldTestSupport.noCache());
        var avatars=new MemberAvatarAccess(access,scopes,platformFields,fields);
        var source=new IamSourceImages(null,access,scopes,avatars,null,null,null,members,null,null,null,null);
        var scope=source.metadata(ImageUse.PLATFORM_MEMBER,"LIST",null).getFirst();
        assertTrue(scope.writable());
        assertTrue(scope.fields().isEmpty());
        assertTrue(source.metadata(ImageUse.PLATFORM_MEMBER,"LIST",Set.of("10")).isEmpty());
        when(evaluator.evaluateForExecution(platform,true)).thenReturn(
                new AuthorizationView(codes,codes,Map.of(),"revoked",end));
        assertTrue(source.metadata(ImageUse.PLATFORM_MEMBER,"LIST",null).isEmpty());
    }

    @Test void directoryRequiresAllMembersAndUniformAvatarGrantsForTheExactAction() {
        var platform=new AuthorizationContext(AuthorizationDomain.PLATFORM,null,"5","99");
        var platformFields=mock(RoleFieldPermissionService.class);
        var avatars=new MemberAvatarAccess(access,scopes,platformFields,fields);
        var key=BuiltinResourceProviders.PLATFORM_MEMBER_RESOURCE;
        var read=IamAction.PLATFORM_MEMBER_READ;
        var update=IamAction.PLATFORM_MEMBER_UPDATE;
        when(access.allows(eq(platform.domain()),any(),eq(false))).thenReturn(true);
        when(scopes.memberReadForExecution(eq(platform),any())).thenReturn(ObjectScope.all());
        var all=new ScopeCondition(true,List.of(),null,List.of());
        var self=new ScopeCondition(false,List.of("99"),null,List.of());
        var full=new FieldAccess(FieldVisibility.FULL,true);
        var readOnly=new FieldAccess(FieldVisibility.FULL,false);
        var hidden=new FieldAccess(FieldVisibility.HIDDEN,false);
        var universal=new ResolvedFieldRule("avatar",List.of(all),full);
        var local=new ResolvedFieldRule("avatar",List.of(self),full);
        var other=new ResolvedFieldRule("phone",List.of(all),full);
        var partial=avatarPolicy(full,local,other);
        when(platformFields.fresh(key,platform,read)).thenReturn(partial,avatarPolicy(hidden,universal),
                avatarPolicy(full,universal,other));
        assertFalse(avatars.directory(platform));
        assertFalse(avatars.directory(platform));
        assertTrue(avatars.directory(platform));
        when(platformFields.fresh(key,platform,update)).thenReturn(avatarPolicy(readOnly,universal),
                avatarPolicy(full,new ResolvedFieldRule("avatar",List.of(all),readOnly),local));
        assertFalse(avatars.directory(platform,true));
        assertFalse(avatars.directory(platform,true));
        when(scopes.memberReadForExecution(platform,read)).thenReturn(ObjectScope.none());
        assertFalse(avatars.directory(platform));
        assertFalse(avatars.directory(ctx));
    }

    private FieldPolicyDecision avatarPolicy(FieldAccess ceiling,ResolvedFieldRule... rules) {
        return new FieldPolicyDecision(Map.of("avatar",new FieldAccess(FieldVisibility.HIDDEN,false)),
                Map.of("avatar",ceiling),List.of(rules),Map.of(),Map.of(),FieldMergeMode.GRANTS,end);
    }

    @Test void avatarVisibilityStaysWithinScopeAndIsRecomputedForEachBatchAndTargetRule() {
        var avatars=new MemberAvatarAccess(access,scopes,null,fields);
        var snapshot=mock(FieldPolicySnapshot.class);
        var batch=mock(FieldAccessEvaluator.FieldBatch.class);
        var ids=List.of(BigInteger.ONE,BigInteger.TWO,BigInteger.TEN);
        when(access.allows(AuthorizationDomain.TENANT,IamAction.TENANT_MEMBER_READ,false)).thenReturn(true);
        when(scopes.visibleMembers(eq(ctx),any(),eq(ids))).thenReturn(Set.of(BigInteger.ONE,BigInteger.TWO));
        when(fields.tenantAvatar(10L)).thenReturn(snapshot);
        when(fields.prepare(eq(snapshot),eq(99L),any())).thenReturn(batch);
        var full=Map.of("avatar",new FieldAccess(FieldVisibility.FULL,false));
        var hidden=Map.of("avatar",new FieldAccess(FieldVisibility.HIDDEN,false));
        when(fields.memberAccess(eq(batch),anyLong())).thenReturn(full);
        assertEquals(Set.of(BigInteger.ONE,BigInteger.TWO),avatars.visible(ctx,ids));
        verify(fields).memberAccess(eq(batch),anyLong());
        when(fields.memberAccess(eq(batch),anyLong())).thenReturn(hidden);
        assertTrue(avatars.visible(ctx,ids).isEmpty());
        when(batch.rules()).thenReturn(List.of(mock(FieldAccessEvaluator.CompiledRule.class)));
        when(fields.memberAccess(batch,2L)).thenReturn(full);
        assertEquals(Set.of(BigInteger.TWO),avatars.visible(ctx,ids));
        verify(fields,times(4)).memberAccess(eq(batch),anyLong());
        verify(fields,times(3)).tenantAvatar(10L);
    }

    @Test void fiftyActiveMembersUseOneScopeOneFieldBatchAndOneFetch() throws Exception {
        var principal=mock(InUser.class);
        when(principal.getId()).thenReturn(5L);
        when(principal.getAuthorizationContext()).thenReturn(ctx);
        when(principal.getUserType()).thenReturn("ADMIN");
        when(principal.getClientId()).thenReturn("web");
        request(principal,PATH);
        var actor=FileActor.current();
        var source=new IamSourceImages(null,access,scopes,new MemberAvatarAccess(access,scopes,null,fields),null,null,null,members,null,null,null,null);
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("file-binding.sql")).execute(ds);
        var manager=new DataSourceTransactionManager(ds);
        var db=new JdbcTemplate(ds);
        var tx=new TransactionTemplate(manager);
        var key=new byte[32];
        var encoder=Base64.getEncoder();
        try (var files=new SourceFiles(source,db,manager,json,URI.create("http://127.0.0.1:1"),
                encoder.encodeToString(new byte[33]),encoder.encodeToString(new byte[34]),encoder.encodeToString(key))) {
            var batch=mock(FieldAccessEvaluator.FieldBatch.class);
            var snapshot=mock(FieldPolicySnapshot.class);
            when(access.requireCurrent()).thenReturn(new ActiveIdentity(ctx,"1","1","1"));
            when(access.allows(AuthorizationDomain.TENANT,IamAction.TENANT_MEMBER_READ,false)).thenReturn(true);
            var ids=IntStream.rangeClosed(1,50).mapToObj(BigInteger::valueOf).collect(Collectors.toSet());
            when(scopes.visibleMembers(eq(ctx),any(),any())).thenReturn(ids);
            when(fields.tenantAvatar(10L)).thenReturn(snapshot);
            when(fields.prepare(eq(snapshot),eq(99L),any())).thenReturn(batch);
            when(fields.memberAccess(eq(batch),anyLong())).thenReturn(Map.of("avatar",new FieldAccess(FieldVisibility.FULL,false)));
            var rows=new ArrayList<IamTenantMemberEntity>();
            var items=new ArrayList<Item>();
            var use=ImageUse.of(ImageUploadPurpose.TENANT_MEMBER_UPDATE);
            var bindings=files.bindings();
            for (var id:ids) {
                String target=id.toString(),op=uuid(),upload=uuid(),file=uuid();
                var business=use.key(actor,target);
                var owner=ImageUse.owner(business);
                assertTrue(bindings.begin(op,actor.key(),FileBindings.hash(op)));
                var reg=new Registration(op,upload,file,actor.key(),owner,"10",use.code(),target,Instant.now().plusSeconds(60),"hash");
                assertEquals("READY",bindings.register(reg));
                var event=tx.execute(status->bindings.bind(op,1,actor,business,owner,use.code(),target,upload,"1"));
                var row=new IamTenantMemberEntity();
                row.setId(id);
                row.setTenantId(BigInteger.TEN);
                row.setAvatar(event.current().refId());
                rows.add(row);
                items.add(new Item(row.getAvatar(),file,use.resource(),"10",target,"avatar",event.generation()));
            }
            when(members.avatarReferences(org.mockito.ArgumentMatchers.eq(BigInteger.TEN),anyCollection())).thenReturn(rows);
            var signer=new FileClient("file","iam",key,Clock.systemUTC());
            var payload=json.writeValueAsBytes(Map.of("requestId",uuid(),"items",items,"action","THUMBNAIL","variant","SMALL"));
            var req=new MockHttpServletRequest("POST",PATH);
            req.addHeader("Authorization",AUTH);
            var proof=signer.sign(PATH,payload,new RemoteFileSource.Identity(actor,AUTH).binding());
            request(principal,PATH);
            var answer=files.delegate(req,payload,proof.caller(),proof.timestamp(),proof.nonce(),proof.signature());
            var result=json.valueToTree(answer.getBody()).path("data").path("items");
            assertEquals(50,result.size());
            result.forEach(item->{
                assertEquals("ALLOW",item.path("decision").asText());
                assertEquals(end,json.convertValue(item.required("until"),Instant.class));
            });
            verify(scopes).visibleMembers(eq(ctx),any(),any());
            verify(fields).prepare(eq(snapshot),eq(99L),any());
            verify(fields).memberAccess(eq(batch),anyLong());
            verify(members).avatarReferences(org.mockito.ArgumentMatchers.eq(BigInteger.TEN),anyCollection());
            assertThrows(RuntimeException.class,()->files.delegate(req,payload,proof.caller(),proof.timestamp(),proof.nonce(),proof.signature()));
            db.update("UPDATE fw_file_reference SET generation=generation+1,ref_id=NULL WHERE ref_id=?",items.getFirst().refId());
            // 本次新增逐人规则。无规则时同一查看者在整批使用统一的字段基线。
            when(batch.rules()).thenReturn(List.of(mock(FieldAccessEvaluator.CompiledRule.class)));
            when(fields.memberAccess(batch,Long.parseLong(items.get(1).targetId()))).thenReturn(Map.of());
            var next=signer.sign(PATH,payload,new RemoteFileSource.Identity(actor,AUTH).binding());
            var denied=files.delegate(req,payload,next.caller(),next.timestamp(),next.nonce(),next.signature());
            var checked=json.valueToTree(denied.getBody()).path("data").path("items");
            for (int i=0;i<50;i++) assertEquals(i<2?"DENY":"ALLOW",checked.get(i).path("decision").asText());
        }
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
}
