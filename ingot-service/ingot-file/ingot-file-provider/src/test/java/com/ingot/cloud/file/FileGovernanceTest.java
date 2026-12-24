package com.ingot.cloud.file;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;

import com.alibaba.druid.pool.DruidDataSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.api.FileAccessProvider;
import com.ingot.cloud.file.api.FileManagement;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import com.ingot.framework.file.ImageUse;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.RemoteFileSource;
import com.ingot.framework.oss.common.S3Client;
import com.ingot.framework.oss.minio.service.MinioService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.AuditDocument;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * <p>真实表、事务及文件授权入口。仅替换业务来源 RPC 和对象存储。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class FileGovernanceTest {
    private final Actor actor=new Actor("PLATFORM",null,"1","2","USER","platform");
    private final Clock clock=Clock.systemUTC();
    private final FileConfiguration.Settings config=new FileConfiguration.Settings("MINIO","http://localhost","a","b","r","bucket","x".repeat(32));
    private final BusinessSources business=mock(BusinessSources.class);
    private final RemoteFileSource remote=mock(RemoteFileSource.class);
    private final S3Client storage=mock(S3Client.class);
    private final Set<String> denied=new HashSet<>();
    private boolean explicit=true;
    private Set<String> tenants=Set.of();
    private final Map<String,FileManagement.Range> ranges=new HashMap<>();
    private FileData data;
    private ManagementGate gate;
    private FileDirectory dir;
    private FileSources sources;
    private Uploads uploads;
    private FileManagementWrites writes;
    private ManagedContent content;
    private GovernanceQueries queries;
    private final FileAuditRetention retention=new FileAuditRetention(true,90,180,365,180);
    private FileStorages spaces;
    private JdbcTemplate admin;
    private String schema;
    private DruidDataSource pool;

    /** 传入隔离 MySQL 端口时逐例建库，用真实驱动和 SQL 防护执行相同断言。 */
    private DataSource database() throws java.sql.SQLException {
        String port=System.getenv("FC1_GOVERNANCE_MYSQL");
        if (port==null) return new DriverManagerDataSource("jdbc:h2:mem:"+uuid()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("需要本机隔离库端口");
        String url="jdbc:mysql://127.0.0.1:"+port+"/";
        String options="?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC";
        String password=Objects.requireNonNull(System.getenv("FC1_TEST_PASSWORD"));
        admin=new JdbcTemplate(new DriverManagerDataSource(url+"mysql"+options,"root",password));
        String name="fc1_governance_"+uuid().replace("-","");
        admin.execute("CREATE DATABASE "+name+" CHARACTER SET utf8mb4");
        schema=name;
        pool=new DruidDataSource();
        pool.setUrl(url+name+options);
        pool.setUsername("root");
        pool.setPassword(password);
        pool.setFilters("wall");
        return pool;
    }

    @AfterEach void cleanupDatabase() {
        if (pool!=null) pool.close();
        if (schema!=null) admin.execute("DROP DATABASE "+schema);
    }

    @BeforeEach void setup() throws java.sql.SQLException {
        var ds=database();
        new ResourceDatabasePopulator(new FileSystemResource(System.getProperty("fc1.schema"))).execute(ds);
        data=new FileData(new JdbcTemplate(ds),new TransactionTemplate(new DataSourceTransactionManager(ds)),
                new ObjectMapper().findAndRegisterModules(),clock,
                new FileConfiguration.Spaces(true,FileCapacity.MAX_BYTES,Map.of("backup",FileConfiguration.Driver.MINIO),
                        Map.of("backup","fc4-"+uuid()),true,true,true));
        when(business.source(anyString())).thenReturn(remote);
        when(remote.management(any(),any())).thenAnswer(invocation->{
            FileManagement.Check check=invocation.getArgument(1);
            return check.actions().stream().map(action->new FileManagement.Result(action,!denied.contains(action),
                    explicit,action.equals("cross-tenant")?new FileManagement.Range("TENANTS",tenants):
                            ranges.getOrDefault(action,new FileManagement.Range("GLOBAL",null)),Instant.now().plusSeconds(60))).toList();
        });
        gate=new ManagementGate(business,data);
        sources=new FileSources(List.of(new LocalFiles(gate,data).localUpload()),List.of(),clock);
        var transfers=new Transfers(data,config);
        dir=new FileDirectory(data,sources);
        uploads=new Uploads(sources,data,config,storage,transfers,mock(Thumbnails.class));
        spaces=new FileStorages(data,dir,gate,config);
        writes=new FileManagementWrites(data,dir,gate,new FilePolicies(data),spaces);
        content=new ManagedContent(dir,data,business,transfers,gate);
        queries=new GovernanceQueries(gate,data,dir,retention);
    }
    private String uuid() { return UUID.randomUUID().toString(); }
    private JsonNode json(Object value) { return data.json.valueToTree(value); }
    private ObjectNode node() { return data.json.createObjectNode(); }
    private MockHttpServletRequest edge() {
        var req=new MockHttpServletRequest("GET","/");
        req.addHeader("X-FC-Request",uuid());
        req.addHeader("X-FC-Site","platform");
        req.addHeader("X-FC-Edge",config.edgeSecret());
        return req;
    }
    private String upload() throws Exception {
        var bytes="%PDF-1.7\nexample\n%%EOF".getBytes();
        var hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var input=new UploadInput(FileManagement.UPLOAD,null,"test.pdf","application/pdf",bytes.length,hash,null,"PUBLIC_RESOURCE");
        String id=((Upload)uploads.create(actor,uuid(),input)).uploadId();
        var row=data.get(id,actor);
        when(storage.bucketExists(config.bucket())).thenReturn(true);
        new OriginalWrites(data,config,storage).write(row,hash,bytes);
        when(storage.getObject(anyString(),eq(row.path()))).thenAnswer(call->new ByteArrayInputStream(bytes));
        var result=json(uploads.complete(actor,uuid(),id,hash));
        assertEquals("BOUND",result.required("state").asText());
        return result.required("fileId").asText();
    }
    private ManagementGate.Rights auth() { return gate.check(actor,FileManagement.OBJECT); }
    private ObjectNode intent(String id) {
        var row=dir.detail(auth(),id,"read");
        return node().put("expectedVersion",""+row.version()).put("expectedPolicyVersion",""+row.policy().version()).put("reason","测试");
    }
    private JsonNode action(String id,String action) {
        var input=intent(id).put("action",action);
        if ("PURGE".equals(action)) input.put("confirmation","永久删除");
        return json(writes.change(actor,"actions",id,uuid(),input));
    }
    @Test void expiredPublicationNeverReturnsOnExtensionOrClear() throws Exception {
        for (boolean clear:List.of(true,false)) {
            String id=upload();
            String old=action(id,"PUBLISH").required("publicPath").asText();
            data.db.update("UPDATE file_catalog SET ends_at=1 WHERE file_id=?",id);
            var patch=intent(id);
            if (clear) patch.putNull("accessibleUntil");
            else patch.put("accessibleUntil",clock.instant().plusSeconds(3600).toString());
            writes.change(actor,"patch",id,uuid(),patch);
            assertFalse(dir.detail(auth(),id,"read").published());
            assertNotEquals(old,action(id,"PUBLISH").required("publicPath").asText());
        }
    }

    @Test void lostReceiptFenceRollsBackBusinessUpdate() throws Exception {
        String id=upload(),request=uuid();
        assertThrows(FileFailure.class,()->data.tx.execute(tx->data.write(request,actor,request,"manage:test",work->{
            data.db.update("UPDATE file_catalog SET published=true WHERE file_id=?",id);
            data.db.update("UPDATE file_operation SET lease_until=0 WHERE request_id=?",FileData.storageKey(actor,request));
            return Map.of();
        })));
        assertFalse(dir.detail(auth(),id,"read").published());
        assertThrows(FileFailure.class,()->data.operation(request,actor));
    }

    @Test void previewSizeRequiresSingleKnownValue() {
        var request=edge();
        assertNull(FileController.previewSize(request));
        request.setParameter("size","SMALL");
        assertEquals(Size.SMALL,FileController.previewSize(request));
        request.addParameter("size","SMALL");
        assertThrows(FileFailure.class,()->FileController.previewSize(request));
        request.setParameter("size","other");
        assertThrows(FileFailure.class,()->FileController.previewSize(request));
    }

    @Test void admissionReferenceAndPublicationAreIndependent() throws Exception {
        String id=upload();
        var detail=json(content.detail(actor,id));
        assertFalse(detail.has("publicPath"));
        var refs=json(content.list(actor,id,Map.of()));
        String ref=refs.required("items").get(0).required("refId").asText();
        assertTrue(content.issue(actor,edge(),id,"download",ref,null).startsWith("/_ingot_file/read/"));
        assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,"download",uuid(),null));
        explicit=false;
        assertThrows(FileFailure.class,()->action(id,"PUBLISH"));
        assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,"download",ref,null));
        explicit=true;
        denied.add("references");
        assertFalse(json(content.detail(actor,id)).has("referenceCount"));
        assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,"download",ref,null));
        assertThrows(FileFailure.class,()->action(id,"PUBLISH"));
        denied.clear();
        var publish=action(id,"PUBLISH");
        String[] path=publish.required("publicPath").asText().split("/");
        assertTrue(content.published(edge(),path[4],path[5]).startsWith("/_ingot_file/read/"));
        assertEquals("1",json(dir.list(auth(),Map.of("access","PUBLIC"),false,true)).required("count").asText());
        denied.add("download");
        action(id,"UNPUBLISH");
        assertThrows(FileFailure.class,()->content.published(edge(),path[4],path[5]));
        denied.clear();
        action(id,"PUBLISH");
        action(id,"DISABLE");
        assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,"download",ref,null));
        action(id,"ENABLE");
        assertFalse(json(content.detail(actor,id)).has("publicPath"));
    }
    @Test void scopedQueriesVersionsAndPartialBatch() throws Exception {
        String id=upload(),other=upload();
        assertEquals("0",json(dir.list(auth(),Map.of("tenantId","42"),false,true)).required("count").asText());
        assertEquals("2",json(dir.list(auth(),Map.of("keyword","test","pageSize","1"),false,false)).required("total").asText());
        var old=intent(id).put("access","PRIVATE");
        assertThrows(FileFailure.class,()->writes.change(actor,"patch",id,uuid(),intent(id).put("access","PUBLIC")));
        writes.change(actor,"patch",id,uuid(),old);
        assertEquals("RevisionConflict",assertThrows(FileFailure.class,()->writes.change(actor,"patch",id,uuid(),old)).code);
        assertThrows(FileFailure.class,()->action(id,"PUBLISH"));
        writes.change(actor,"patch",id,uuid(),intent(id).putNull("access"));
        var batch=node().put("action","DELETE").put("reason","测试");
        var items=batch.putArray("items");
        items.addObject().put("fileId",id).put("expectedVersion",intent(id).get("expectedVersion").asText());
        items.addObject().put("fileId",other).put("expectedVersion","99");
        var result=json(writes.change(actor,"batch",null,uuid(),batch)).required("items");
        assertTrue(result.get(0).required("ok").asBoolean());
        assertFalse(result.get(1).required("ok").asBoolean());
        assertEquals("1",json(dir.list(auth(),Map.of(),true,false)).required("total").asText());
        assertEquals("DISABLED",action(id,"RESTORE").required("status").asText());
        assertEquals("ACTIVE",dir.detail(auth(),other,"read").state());
        var audit=json(queries.audit(actor,Map.of("limit","1")));
        assertTrue(audit.has("nextCursor"));
        assertFalse(json(queries.audit(actor,Map.of("cursor",audit.get("nextCursor").asText()))).get("items").isEmpty());
    }
    @Test void policyPreviewIsBoundToDraftAndCurrentImpact() throws Exception {
        String policy="PUBLIC_RESOURCE";
        var draft=node().put("expectedVersion","1").put("trashDays",10);
        explicit=false;
        assertThrows(FileFailure.class,()->writes.preview(actor,policy,draft));
        explicit=true;
        var preview=json(writes.preview(actor,policy,draft));
        var change=draft.deepCopy().put("previewId",preview.required("previewId").asText()).put("reason","测试");
        assertThrows(FileFailure.class,()->writes.change(actor,"policy",policy,uuid(),change.deepCopy().put("trashDays",11)));
        upload();
        assertThrows(FileFailure.class,()->writes.change(actor,"policy",policy,uuid(),change));
        change.put("previewId",json(writes.preview(actor,policy,draft)).required("previewId").asText());
        writes.change(actor,"policy",policy,uuid(),change);
        assertEquals(2,FilePolicies.find(data,policy,false).version());
        var logs=json(queries.audit(actor,Map.of("action","UPDATE_POLICY")));
        var event=logs.at("/items/0");
        assertEquals(180,logs.at("/retention/archiveDays").intValue());
        assertEquals(5,logs.required("retention").size());
        assertEquals(policy,event.required("targetId").asText());
        assertEquals(7,event.at("/changes/before/trashDays").intValue());
        assertEquals(10,event.at("/changes/after/trashDays").intValue());
        assertEquals(2,event.at("/changes/after").size());
        ranges.put("read",new FileManagement.Range("PLATFORM",null));
        var limited=json(queries.audit(actor,Map.of("action","UPDATE_POLICY"))).at("/items/0");
        assertEquals(event.required("id"),limited.required("id"));
        assertFalse(limited.has("changes"));
        assertFalse(limited.has("targetId"));
    }

    @Test void policyAuditKeepsExplicitClearAndFiltersUnknownHistoricalValues() {
        retain(7);
        var draft=node().put("expectedVersion","2").putNull("retentionDays");
        var preview=json(writes.preview(actor,"PUBLIC_RESOURCE",draft));
        String request=uuid();
        writes.change(actor,"policy","PUBLIC_RESOURCE",request,draft.put("previewId",preview.required("previewId").asText())
                .put("reason","测试"));
        var filter=Map.of("action","UPDATE_POLICY","requestId",request);
        var logs=json(queries.audit(actor,filter));
        assertEquals(1,logs.required("items").size());
        var event=logs.at("/items/0");
        assertEquals(7,event.at("/changes/before/retentionDays").intValue());
        assertTrue(event.at("/changes/after/retentionDays").isNull());
        assertEquals(2,event.at("/changes/after").size());
        var stored=data.db.queryForObject("SELECT changes_json FROM file_policy_audit WHERE audit_id=?",
                String.class,event.required("id").asText());
        assertFalse(stored.contains("previewId"));
        assertFalse(stored.contains("reason"));
        var legacy=data.decode(stored,ObjectNode.class);
        legacy.put("extra","hidden");
        ((ObjectNode)legacy.required("before")).put("unknown","hidden").put("previewId","hidden");
        data.db.update("UPDATE file_policy_audit SET changes_json=? WHERE audit_id=?",data.encode(legacy),event.required("id").asText());
        assertEquals(event.required("changes"),json(queries.audit(actor,filter)).at("/items/0/changes"));
    }

    @Test void configurationProofIsRecheckedAtSaveAndNeverReplacesTenantScope() throws Exception {
        var id=businessImage();
        var policy="MEMBER_AVATAR";
        var draft=node().put("expectedVersion","1").put("trashDays",10);
        var preview=json(writes.preview(actor,policy,draft));
        assertEquals("1",preview.required("affectedFiles").asText());
        var change=draft.deepCopy().put("previewId",preview.required("previewId").asText()).put("reason","测试");
        explicit=false;
        assertEquals(403,assertThrows(FileFailure.class,()->writes.change(actor,"policy",policy,uuid(),change)).status);
        assertEquals(1,FilePolicies.find(data,policy,false).version());
        explicit=true;
        data.db.update("UPDATE file_catalog SET tenant_id='42' WHERE file_id=?",id);
        assertEquals(403,assertThrows(FileFailure.class,()->writes.preview(actor,policy,draft)).status);
        assertFalse(gate.check(actor,FileManagement.STORAGE).permits("quota","42"));
        tenants=Set.of("42");
        assertTrue(gate.check(actor,FileManagement.STORAGE).permits("quota","42"));
        assertEquals("1",json(writes.preview(actor,policy,draft)).required("affectedFiles").asText());
    }
    private void retain(int days) {
        var draft=node().put("expectedVersion",""+FilePolicies.find(data,"PUBLIC_RESOURCE",false).version())
                .put("retentionDays",days);
        var preview=json(writes.preview(actor,"PUBLIC_RESOURCE",draft));
        writes.change(actor,"policy","PUBLIC_RESOURCE",uuid(),draft.put("previewId",preview.required("previewId").asText())
                .put("reason","测试"));
    }

    @Test void retentionOnlyExtendsAndScopeIsBoundToPreview() throws Exception {
        String id=upload();
        retain(7);
        action(id,"DELETE");
        retain(365);
        retain(7);
        Long duration=data.db.queryForObject("""
                SELECT c.retain_until-o.created_at FROM file_catalog c JOIN file_object o ON c.file_id=o.file_id
                WHERE c.file_id=?
                """,Long.class,id);
        assertEquals(365L*86400000,duration.longValue());
        data.db.update("UPDATE file_catalog SET purge_after=1 WHERE file_id=?",id);
        assertThrows(FileFailure.class,()->action(id,"PURGE"));
        var draft=node().put("expectedVersion","4").put("trashDays",15);
        tenants=Set.of("42","43");
        var preview=json(writes.preview(actor,"PUBLIC_RESOURCE",draft));
        tenants=Set.of("42");
        var save=draft.deepCopy().put("previewId",preview.required("previewId").asText()).put("reason","测试");
        assertThrows(FileFailure.class,()->writes.change(actor,"policy","PUBLIC_RESOURCE",uuid(),save));
        data.db.update("UPDATE file_catalog SET tenant_id='43' WHERE file_id=?",id);
        assertThrows(FileFailure.class,()->writes.preview(actor,"PUBLIC_RESOURCE",draft));
    }

    @Test void committedAndFailedReceiptsSurviveRetryAndRespectRevocation() throws Exception {
        String id=upload(),second=upload(),request=uuid(),failure=uuid();
        var invalid=intent(id).put("expectedVersion","99").put("action","DISABLE");
        assertThrows(FileFailure.class,()->writes.change(actor,"actions",id,failure,invalid));
        assertEquals("FAILED",json(writes.lookup(actor,failure)).required("state").asText());
        var batch=node().put("action","DELETE").put("reason","测试");
        var items=batch.putArray("items");
        for (String key:List.of(id,second,uuid())) items.addObject().put("fileId",key)
                .put("expectedVersion",key.equals(id)?intent(id).get("expectedVersion").asText():"99");
        var direct=json(writes.change(actor,"batch",null,request,batch));
        assertEquals(3,direct.required("items").size());
        var recovered=json(writes.lookup(actor,request)).required("result");
        assertEquals(2,recovered.required("items").size());
        assertEquals(1,recovered.required("success").asInt());
        assertEquals(1,recovered.required("failed").asInt());
        assertThrows(FileFailure.class,()->writes.change(actor,"batch",null,request,batch));
        denied.add("delete");
        assertThrows(FileFailure.class,()->writes.lookup(actor,request));
    }

    @Test void batchReceiptsFollowCurrentTenantOperationAndSourceIntersection() throws Exception {
        String resource=com.ingot.framework.file.ImageUse.TENANT;
        String first=upload(),second=upload(),request=uuid();
        when(remote.source()).thenReturn("iam");
        sources.register(new FileSources.Route("logo","PLATFORM",true,resource,"logo",remote,a->null,null));
        when(remote.metadata(eq(actor),eq(resource),anyString(),anySet())).thenAnswer(call->
                List.of(new Scope(resource,call.getArgument(3),Set.of(),Set.of(),Instant.now().plusSeconds(40),true)));
        tenants=Set.of("42","43");
        var batch=node().put("action","SET_POLICY").put("reason","测试")
                .put("policyId","TENANT_LOGO_STRICT").put("targetPolicyVersion","1");
        var items=batch.putArray("items");
        for (String id:List.of(first,second)) {
            data.db.update("UPDATE file_catalog SET tenant_id=?,media='image/png',resource_code=?,policy_id='TENANT_LOGO' WHERE file_id=?",
                    first.equals(id)?"42":"43",resource,id);
            data.db.update("UPDATE file_upload SET source_id='iam' WHERE file_id=?",id);
            var item=intent(id).put("fileId",id);
            item.remove("reason");
            items.add(item);
        }
        var result=json(writes.change(actor,"batch",null,request,batch)).required("items");
        assertTrue(result.get(0).required("ok").asBoolean());
        assertTrue(result.get(1).required("ok").asBoolean());
        tenants=Set.of("42");
        var current=json(writes.lookup(actor,request)).required("result");
        assertEquals(1,current.required("total").asInt());
        assertEquals(first,current.required("items").get(0).required("fileId").asText());
        assertFalse(current.toString().contains(second));
        assertEquals(404,assertThrows(FileFailure.class,()->content.detail(actor,second)).status);
        tenants=Set.of("42","43");
        ranges.put("configure",new FileManagement.Range("TENANTS",Set.of("43")));
        current=json(writes.lookup(actor,request)).required("result");
        assertEquals(1,current.required("success").asInt());
        assertEquals(second,current.required("items").get(0).required("fileId").asText());
        when(remote.metadata(eq(actor),eq(resource),eq("CONFIGURE"),anySet())).thenReturn(
                List.of(new Scope(resource,tenants,Set.of(),Set.of(),Instant.now().plusSeconds(60),false)));
        current=json(writes.lookup(actor,request)).required("result");
        assertEquals(0,current.required("total").asInt());
        assertTrue(current.required("items").isEmpty());
        assertEquals(0,current.required("success").asInt()+current.required("failed").asInt());
        tenants=Set.of();
        var q=Map.of("tenantId","43","from","2026-01-01T00:00:00Z");
        assertEquals(0,json(dir.list(auth(),q,false,false)).required("total").asInt());
        assertEquals("0",json(dir.list(auth(),q,false,true)).required("bytes").asText());
        assertTrue(json(queries.audit(actor,q)).required("items").isEmpty());
        assertEquals(403,assertThrows(FileFailure.class,()->writes.lookup(actor,request)).status);
        assertNull(writes.lookup(new Actor("PLATFORM",null,"9","2","USER","platform"),request));
    }

    @Test void policyAndStorageRequireGlobalScopeEvenWithCrossTenantGrants() {
        tenants=Set.of("42","43");
        ranges.put("read",new FileManagement.Range("TENANTS",tenants));
        assertEquals(403,assertThrows(FileFailure.class,()->gate.check(actor,FileManagement.POLICY)).status);
        assertEquals(403,assertThrows(FileFailure.class,()->spaces.list(actor,Map.of(),false)).status);
        ranges.clear();
        ranges.put("update",new FileManagement.Range("TENANTS",tenants));
        var rights=gate.check(actor,FileManagement.POLICY);
        assertFalse(rights.any("update"));
        assertFalse(rights.operations(null).contains(FileManagement.code(FileManagement.POLICY,"update")));
        assertEquals(403,assertThrows(FileFailure.class,()->writes.preview(actor,"PUBLIC_RESOURCE",node())).status);
    }

    @Test void incompleteAuthorityResponseIsUnavailableAndDoesNotChangeTheFile() throws Exception {
        var id=upload();
        var disable=intent(id).put("action","DISABLE");
        var original=auth().grants().values().stream().toList();
        var partial=original.subList(1,original.size());
        String request=uuid();
        doReturn(null,partial,original).when(remote).management(eq(actor),any());
        for (int i=0;i<2;i++)
            assertEquals(503,assertThrows(FileFailure.class,()->writes.change(actor,"actions",id,request,disable)).status);
        assertNull(writes.lookup(actor,request));
        assertEquals("ACTIVE",dir.detail(auth(),id,"read").state());
        assertEquals("DISABLED",json(writes.change(actor,"actions",id,request,disable)).required("status").asText());
    }

    @Test void auditFailureInLaterItemRollsBackWholeBatchAndAllowsOriginalRequestAfterRecovery() throws Exception {
        String first=upload(),second=upload(),request=uuid();
        var batch=node().put("action","DELETE").put("reason","测试");
        var items=batch.putArray("items");
        for (String id:List.of(first,second))
            items.addObject().put("fileId",id).set("expectedVersion",intent(id).get("expectedVersion"));
        data.db.execute("ALTER TABLE file_audit ADD CONSTRAINT reject_second CHECK (file_id<>'"+second+"' OR action_code<>'DELETE')");
        assertThrows(org.springframework.dao.DataAccessException.class,()->writes.change(actor,"batch",null,request,batch));
        assertNull(writes.lookup(actor,request));
        for (String id:List.of(first,second)) assertEquals("ACTIVE",dir.detail(auth(),id,"read").state());
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_audit WHERE request_id=?",Integer.class,request));
        data.db.execute("ALTER TABLE file_audit DROP CONSTRAINT reject_second");
        writes.change(actor,"batch",null,request,batch);
        assertEquals(2,json(writes.lookup(actor,request)).required("result").required("success").asInt());
        assertEquals(409,assertThrows(FileFailure.class,()->writes.change(actor,"batch",null,request,batch)).status);
        assertEquals(2,data.db.queryForObject("SELECT COUNT(*) FROM file_audit WHERE request_id=?",Integer.class,request));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="FC1_TEST_MINIO",matches="http://127\\.0\\.0\\.1:[0-9]+")
    void missingBucketPreventsClaimButLostWriterStillNeedsTheExactOriginal() throws Exception {
        String endpoint=System.getenv("FC1_TEST_MINIO");
        var store=new MinioService(endpoint,"asset-fixture","asset-fixture-secret","us-east-1",Duration.ofSeconds(5));
        store.afterPropertiesSet();
        String bucket="fc1-"+uuid();
        var settings=new FileConfiguration.Settings("MINIO",endpoint,"a","b","us-east-1",bucket,config.edgeSecret());
        var original=new OriginalWrites(data,settings,store);
        var bytes="%PDF-1.7\nlate\n%%EOF".getBytes();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var input=new UploadInput(FileManagement.UPLOAD,null,"late.pdf","application/pdf",bytes.length,hash,null,"PUBLIC_RESOURCE");
        String id=((Upload)uploads.create(actor,uuid(),input)).uploadId();
        var row=data.get(id,actor);
        assertFalse(store.bucketExists(bucket));
        var rejected=assertThrows(FileFailure.class,()->original.write(row,hash,bytes));
        assertEquals(503,rejected.status);
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_put WHERE upload_id=?",Integer.class,id));
        assertEquals("CREATED",data.get(id,actor).state());
        store.createBucket(bucket);
        try {
            original.claim(row,hash); // 模拟已经领取、但失去写入结果的历史单
            original.terminate(row,"CANCELLED");
            for (int step=0;step<3;step++) {
                // 模拟存储恢复后原件迟到。补偿只能读，不能自行重放 PUT。
                if (step>0) store.putObject(bucket,row.path(),new ByteArrayInputStream(step==1?new byte[bytes.length]:bytes),
                        bytes.length,"application/pdf");
                data.db.update("UPDATE file_put SET next_check=0 WHERE upload_id=?",id);
                original.reconcile();
                assertEquals("CANCELLED",data.get(id,actor).state());
                assertEquals(step==2?0:1,data.db.queryForObject("SELECT COUNT(*) FROM file_put WHERE upload_id=?",Integer.class,id));
                var snapshot=dir.detail(auth(),row.file(),"read");
                assertEquals(step==2?"ORPHAN":"STAGED",snapshot.state());
                assertEquals(step!=2,snapshot.reserved());
                assertEquals(0,snapshot.links());
            }
            original.reconcile();
            assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_put_slot WHERE units>0",Integer.class));
        } finally {
            store.removeObject(bucket,row.path());
            store.removeBucket(bucket);
        }
    }

    @Test void expiredUploadNeedsTerminalSourceDecisionAndAutomaticSwitch() {
        var input=new UploadInput(FileManagement.UPLOAD,null,"test.pdf","application/pdf",12,"a".repeat(64),null,"PUBLIC_RESOURCE");
        String id=((Upload)uploads.create(actor,uuid(),input)).uploadId();
        data.db.update("UPDATE file_upload SET expires_at=1,source_id='iam' WHERE upload_id=?",id);
        when(remote.references(any())).thenReturn(node().put("uploadId",id).put("state","UNKNOWN"),
                node().put("uploadId",id).put("state","EXPIRED"));
        new FileCleanup(data,dir,business,storage,config,false).expireUploads();
        verify(remote,never()).references(any());
        var worker=new FileCleanup(data,dir,business,storage,config,true);
        worker.expireUploads();
        assertEquals("CREATED",data.get(id,actor).state());
        worker.expireUploads();
        verify(remote,times(1)).references(any());
        data.db.update("UPDATE file_expiry_check SET next_check=0");
        worker.expireUploads();
        assertEquals("EXPIRED",data.get(id,actor).state());
        assertNotNull(data.db.queryForObject("SELECT orphan_at FROM file_catalog",Long.class));
    }

    @Test void unresolvedFirstPageCannotStarveLaterUploads() {
        var input=new UploadInput(FileManagement.UPLOAD,null,"test.pdf","application/pdf",12,"a".repeat(64),null,"PUBLIC_RESOURCE");
        for (int i=0;i<50;i++) uploads.create(actor,uuid(),input);
        data.db.update("UPDATE file_upload SET expires_at=1,source_id='iam'");
        String last=((Upload)uploads.create(actor,uuid(),input)).uploadId();
        data.db.update("UPDATE file_upload SET expires_at=2 WHERE upload_id=?",last);
        when(remote.references(any())).thenReturn(node().put("state","UNKNOWN"));
        var worker=new FileCleanup(data,dir,business,storage,config,true);
        worker.expireUploads();
        assertEquals("CREATED",data.get(last,actor).state());
        worker.expireUploads();
        assertEquals("EXPIRED",data.get(last,actor).state());
        verify(remote,times(50)).references(any());
    }

    @Test void purgeJobRequiresCurrentGrantsBeforeLookingUpTheId() throws Exception {
        String id=upload();
        action(id,"DELETE");
        data.db.update("UPDATE file_catalog SET purge_after=1 WHERE file_id=?",id);
        String job=action(id,"PURGE").required("jobId").asText();
        String missing=uuid();
        for (String permission:List.of("read","trash","purge")) {
            denied.add(permission);
            for (String target:List.of(job,missing)) {
                var failure=assertThrows(FileFailure.class,()->queries.job(actor,target));
                assertEquals(403,failure.status,permission);
                assertEquals("ActionDenied",failure.code);
            }
            denied.remove(permission);
        }
        explicit=false;
        assertEquals(403,assertThrows(FileFailure.class,()->queries.job(actor,job)).status);
        explicit=true;
        assertEquals(job,json(queries.job(actor,job)).required("jobId").asText());
        assertEquals(404,assertThrows(FileFailure.class,()->queries.job(actor,missing)).status);
        tenants=Set.of("42","43");
        ranges.put("trash",new FileManagement.Range("TENANTS",Set.of("42")));
        // 仅在组织 42 能同时查回收站与清理作业，平台自有作业与未知编号均不可见。
        for (String target:List.of(job,missing)) {
            var failure=assertThrows(FileFailure.class,()->queries.job(actor,target));
            assertEquals(404,failure.status);
            assertEquals("ObjectNotFound",failure.code);
        }
        ranges.put("purge",new FileManagement.Range("TENANTS",Set.of("43")));
        for (String target:List.of(job,missing)) {
            assertEquals(403,assertThrows(FileFailure.class,()->queries.job(actor,target)).status);
        }
    }

    @Test void abandonedImageJobsWaitForLeasesAndBlockedCleanupCanBeRetried() throws Exception {
        String id=upload();
        action(id,"DELETE");
        data.db.update("UPDATE file_catalog SET purge_after=1 WHERE file_id=?",id);
        String job=action(id,"PURGE").required("jobId").asText();
        var worker=new FileCleanup(data,dir,business,storage,config,false);
        var free=json(Map.of("state","FREE","checkedAt",Instant.now().toString(),"refs",List.of(),"pendingUploadIds",List.of(),
                "pendingOperationIds",List.of(),"watermarks",List.of()));
        when(remote.references(any())).thenReturn(free);
        data.db.update("INSERT INTO file_image_job VALUES(?,0,2)",id);
        data.db.update("INSERT INTO file_variant VALUES(?,1,'SMALL',1,0,NULL,?)",id,clock.millis()+60000);
        worker.run();
        verify(storage,never()).removeObject(anyString(),anyString());
        assertEquals("SourcePending",data.db.queryForObject("SELECT error_code FROM file_cleanup",String.class));
        data.db.update("UPDATE file_cleanup SET next_run=0,attempts=5 WHERE job_id=?",job);
        worker.run();
        assertEquals("CleanupBlocked",data.db.queryForObject("SELECT error_code FROM file_cleanup",String.class));
        assertNull(dir.detail(auth(),id,"read").cleanup());
        assertEquals(job,json(dir.list(auth(),Map.of(),true,false)).at("/items/0/cleanupJobId").asText());
        denied.add("purge");
        assertTrue(json(dir.list(auth(),Map.of(),true,false)).at("/items/0/cleanupJobId").isMissingNode());
        denied.remove("purge");
        data.db.update("UPDATE file_variant SET lease_until=0");
        data.db.update("INSERT INTO file_variant_put VALUES(?,'SMALL',?,3,0)",id,"a".repeat(64));
        String retry=action(id,"PURGE").required("jobId").asText();
        worker.run();
        verify(storage,never()).removeObject(anyString(),anyString());
        assertTrue(json(queries.job(actor,retry)).has("retryAt"));
        data.db.update("DELETE FROM file_variant_put");
        data.db.update("UPDATE file_cleanup SET next_run=0 WHERE job_id=?",retry);
        worker.run();
        assertTrue(data.encode(queries.job(actor,retry)).contains("SUCCEEDED"));
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_image_job",Integer.class));
    }

    @Test void permanentDeletionWaitsForAllSourcesAndRetriesStorageFailure() throws Exception {
        var id=upload();
        action(id,"DELETE");
        assertThrows(FileFailure.class,()->action(id,"PURGE"));
        data.db.update("UPDATE file_catalog SET purge_after=1 WHERE file_id=?",id);
        explicit=false;
        assertThrows(FileFailure.class,()->action(id,"PURGE"));
        explicit=true;
        String job=action(id,"PURGE").required("jobId").asText();
        var worker=new FileCleanup(data,dir,business,storage,config,false);
        var free=json(Map.of("state","FREE","checkedAt",Instant.now().toString(),"refs",List.of(),"pendingUploadIds",List.of(),
                "pendingOperationIds",List.of(),"watermarks",List.of()));
        when(remote.references(any())).thenReturn(free,node().put("state","UNKNOWN"),free);
        worker.run();
        verify(storage,never()).removeObject(anyString(),anyString());
        assertTrue(data.encode(queries.job(actor,job)).contains("FAILED"));
        doThrow(new IllegalStateException()).doNothing().when(storage).removeObject(anyString(),anyString());
        for (int i=0;i<2;i++) {
            data.db.update("UPDATE file_cleanup SET next_run=0 WHERE job_id=?",job);
            worker.run();
        }
        assertEquals("PURGED",data.db.queryForObject("SELECT state FROM file_object WHERE file_id=?",String.class,id));
        assertEquals(0,data.db.queryForObject("SELECT used_bytes FROM file_catalog WHERE file_id=?",Long.class,id));
        assertEquals(0,new FileCapacity(data).discrepancies());
        assertTrue(data.encode(queries.job(actor,job)).contains("SUCCEEDED"));
    }
    private String businessImage() throws Exception {
        String id=upload();
        String resource=com.ingot.framework.file.ImageUse.PLATFORM_MEMBER;
        when(remote.source()).thenReturn("iam");
        sources.register(new FileSources.Route("profile","PLATFORM",true,resource,"avatar",remote,a->null,null));
        when(remote.metadata(eq(actor),eq(resource),anyString(),isNull()))
                .thenReturn(List.of(new Scope(resource,null,Set.of(),Set.of(),Instant.now().plusSeconds(60))));
        data.db.update("UPDATE file_catalog SET media='image/png',resource_code=?,policy_id='MEMBER_AVATAR' WHERE file_id=?",resource,id);
        data.db.update("UPDATE file_upload SET source_id='iam' WHERE file_id=?",id);
        data.db.update("DELETE FROM file_reference WHERE file_id=?",id);
        data.db.update("DELETE FROM file_link_history WHERE file_id=?",id);
        for (int i=1;i<=2;i++) {
            var key=new Key("iam",resource,null,""+i,"avatar");
            data.db.update("INSERT INTO file_reference VALUES(?,?,1,?,?,'iam')","key"+i,data.encode(key),"ref"+i,id);
            data.db.update("INSERT INTO file_link_history VALUES(?,?,?,?,?)",id,"key"+i,i,resource,null);
        }
        return id;
    }

    @Test void platformAvatarAppearsOnceInListAndStatisticsOnlyWhileSourceAllowsIt() throws Exception {
        var id=businessImage();
        explicit=false;
        var page=json(dir.list(auth(),Map.of(),false,false));
        assertEquals("1",page.required("total").asText());
        var row=page.at("/items/0");
        assertEquals(id,row.required("fileId").asText());
        assertEquals("MEMBER_AVATAR",row.required("purpose").asText());
        assertFalse(row.has("filename"));
        assertFalse(row.required("operations").toString().contains("download"));
        assertEquals("1",json(dir.list(auth(),Map.of(),false,true)).required("count").asText());
        when(remote.metadata(actor,ImageUse.PLATFORM_MEMBER,"LIST",null)).thenReturn(List.of());
        assertEquals("0",json(dir.list(auth(),Map.of(),false,false)).required("total").asText());
        assertEquals("0",json(dir.list(auth(),Map.of(),false,true)).required("count").asText());
        when(remote.metadata(actor,ImageUse.PLATFORM_MEMBER,"LIST",null)).thenThrow(new IllegalStateException());
        assertEquals(503,assertThrows(FileFailure.class,()->dir.list(auth(),Map.of(),false,false)).status);
    }

    @Test void missingDecisionDeadlineNeverCreatesManagementTicketOrAudit() throws Exception {
        String id=businessImage();
        when(remote.access(eq(actor),anyString(),anyString(),anyList(),anyLong()))
                .thenReturn(List.of(new Decision("ref1","ALLOW",null)));
        for (String op:List.of("preview","download")) {
            assertEquals(503,assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,op,"ref1",null)).status);
        }
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_ticket",Integer.class));
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_audit WHERE outcome='AUTHORIZED'",Integer.class));
    }

    @Test void managementTicketUsesEarliestDetailReferenceAndContentDeadline() throws Exception {
        String id=businessImage();
        var resource=com.ingot.framework.file.ImageUse.PLATFORM_MEMBER;
        when(remote.access(eq(actor),anyString(),anyString(),anyList(),anyLong()))
                .thenReturn(List.of(new Decision("ref1","ALLOW",Instant.now().plusSeconds(60))));
        for (String action:List.of("DETAIL","REFERENCES")) {
            var deadline=Instant.now().plusSeconds(5);
            when(remote.metadata(eq(actor),eq(resource),anyString(),isNull())).thenAnswer(call->
                    List.of(new Scope(resource,null,Set.of(),Set.of(),action.equals(call.getArgument(2))
                            ?deadline:Instant.now().plusSeconds(60))));
            var req=edge();
            content.issue(actor,req,id,"download","ref1",null);
            assertEquals(deadline.toEpochMilli(),data.db.queryForObject(
                    "SELECT expires_at FROM file_ticket WHERE request_id=?",Long.class,req.getHeader("X-FC-Request")));
        }
    }

    @Test void businessLinksMustBeAuthorizedSeparatelyAndAreNeverSearchableByHiddenName() throws Exception {
        String id=businessImage();
        String resource=com.ingot.framework.file.ImageUse.PLATFORM_MEMBER;
        when(remote.access(eq(actor),anyString(),anyString(),anyList(),anyLong())).thenAnswer(call->{
            List<Item> items=call.getArgument(3);
            String only="MANAGE_PREVIEW".equals(call.getArgument(1))?"ref1":"ref2";
            return items.stream().map(i->new Decision(i.refId(),only.equals(i.refId())?"ALLOW":"DENY",Instant.now().plusSeconds(60))).toList();
        });
        var detail=json(content.detail(actor,id));
        assertFalse(detail.has("filename"));
        assertEquals("2",detail.required("referenceCount").asText());
        assertEquals("0",json(dir.list(auth(),Map.of("keyword","test"),false,true)).get("count").asText());
        var second=json(content.list(actor,id,Map.of("page","2","pageSize","1"))).required("items").get(0);
        assertEquals("ref1",second.get("refId").asText());
        assertEquals(json(List.of("iam-platform:file-object:preview")),second.get("operations"));
        assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,"download","ref1",null));
        assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,"preview","ref2",null));
        assertNotNull(content.issue(actor,edge(),id,"download","ref2",null));
        assertFalse(detail.required("operations").toString().contains("disable"));
        assertThrows(FileFailure.class,()->action(id,"DISABLE"));
        when(remote.metadata(eq(actor),eq(resource),anyString(),isNull()))
                .thenReturn(List.of(new Scope(resource,null,Set.of(),Set.of(),Instant.now().plusSeconds(60),true)));
        assertEquals("FileInUse",assertThrows(FileFailure.class,()->action(id,"DELETE")).code);
        data.db.update("UPDATE file_link_history SET tenant_id='4321' WHERE key_hash='key2'");
        var cut=json(content.list(actor,id,Map.of("pageSize","1")));
        assertEquals(1,cut.required("total").asInt());
        assertEquals("ref1",cut.required("items").get(0).required("refId").asText());
        data.db.update("UPDATE file_reference SET generation=2,file_id=NULL,ref_id=NULL WHERE ref_id='ref1'");
        assertThrows(FileFailure.class,()->content.issue(actor,edge(),id,"preview","ref1",null));
    }

    @Test void automaticCleanupIsOptInAndNeverDeletesThroughAnIncompleteReservationOrHistory() throws Exception {
        var id=upload();
        data.db.update("DELETE FROM file_reference WHERE file_id=?",id);
        data.db.update("DELETE FROM file_link_history WHERE file_id=?",id);
        data.db.update("UPDATE file_object SET state='ORPHAN',reservation='pending' WHERE file_id=?",id);
        data.db.update("UPDATE file_catalog SET orphan_at=1 WHERE file_id=?",id);
        var worker=new FileCleanup(data,dir,business,storage,config,true);
        worker.automatic();
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_cleanup",Integer.class));
        data.db.update("UPDATE file_object SET reservation=NULL WHERE file_id=?",id);
        new FileCleanup(data,dir,business,storage,config,false).automatic();
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_cleanup",Integer.class));
        data.db.update("UPDATE file_upload SET source_id='iam' WHERE file_id=?",id);
        worker.automatic();
        worker.run();
        assertEquals("FAILED",data.db.queryForObject("SELECT job_state FROM file_cleanup",String.class));
        verify(remote,never()).references(any());
        verify(storage,never()).removeObject(anyString(),anyString());
    }

    @Test void replicasCannotConsumeOnePutTwiceOrFreeTheSuccessor() throws Exception {
        var first=new Transfers(data,config);
        var second=new Transfers(data,config);
        var request=edge();
        request.setMethod("PUT");
        request.addHeader("X-FC-Method","PUT");
        var command=new Transfers.Command("PUT","platform",actor.key(),null,null,null,null,
                uuid(),1024,"a".repeat(64),Long.MAX_VALUE);
        var barrier=new java.util.concurrent.CyclicBarrier(2);
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            String permit=first.issue(request,command,Long.MAX_VALUE);
            var outcomes=pool.<Transfers.Lease>invokeAll(List.of(
                    ()->receive(first,request,permit,barrier),
                    ()->receive(second,request,permit,barrier)));
            var left=outcomes.getFirst().get();
            var right=outcomes.getLast().get();
            assertNotEquals(left==null,right==null);
            var owner=left!=null?left:right;
            assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_ticket",Integer.class));
            assertEquals(429,assertThrows(FileFailure.class,()->second.issue(request,command,Long.MAX_VALUE)).status);

            // 模拟原接收者在暂停期间失租。恢复后既不能续租，也不能归还新一代的槽位。
            assertEquals(1,data.db.update("UPDATE file_put_slot SET expires_at=1 WHERE upload_id=?",command.uploadId()));
            try (var successor=second.receiving(request,first.issue(request,command,Long.MAX_VALUE))) {
                owner.renew();
                assertEquals(503,assertThrows(FileFailure.class,owner::check).status);
                owner.close();
                successor.renew();
                successor.check();
                assertEquals(1,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
            }
            assertEquals(0,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
        } finally {
            first.stopHeartbeats();
            second.stopHeartbeats();
        }
    }

    private Transfers.Lease receive(Transfers receiver,MockHttpServletRequest request,String token,
                                    java.util.concurrent.CyclicBarrier barrier) throws Exception {
        barrier.await(3,java.util.concurrent.TimeUnit.SECONDS);
        try { return receiver.receiving(request,token); }
        catch (FileFailure consumed) { assertEquals(404,consumed.status); return null; }
    }

    @Test void simultaneousRestoreAndPurgeCannotBothCommit() throws Exception {
        String id=upload();
        action(id,"DELETE");
        data.db.update("UPDATE file_catalog SET purge_after=1 WHERE file_id=?",id);
        var intent=intent(id);
        var barrier=new java.util.concurrent.CyclicBarrier(2);
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var outcomes=pool.invokeAll(List.<java.util.concurrent.Callable<Boolean>>of(
                    ()->contest(id,intent.deepCopy().put("action","PURGE").put("confirmation","永久删除"),barrier),
                    ()->contest(id,intent.deepCopy().put("action","RESTORE"),barrier)));
            assertNotEquals(outcomes.getFirst().get(),outcomes.getLast().get());
        }
        assertEquals(1,data.db.queryForObject("SELECT COUNT(*) FROM file_audit WHERE action_code IN ('PURGE','RESTORE')",Integer.class));
    }

    private boolean contest(String id,ObjectNode payload,java.util.concurrent.CyclicBarrier barrier) throws Exception {
        barrier.await(3,java.util.concurrent.TimeUnit.SECONDS);
        try { writes.change(actor,"actions",id,uuid(),payload); return true; }
        catch (FileFailure conflict) { assertEquals(409,conflict.status); return false; }
    }

    @Test void authorizationExpiryOperationLookupAndAuditFailureFailClosed() throws Exception {
        String id=upload(),request=uuid();
        var body=intent(id).put("action","PUBLISH");
        writes.change(actor,"actions",id,request,body);
        assertFalse(data.encode(writes.lookup(actor,request)).contains("publicPath"));
        denied.add("references");
        assertThrows(FileFailure.class,()->writes.lookup(actor,request));
        denied.clear();
        assertThrows(FileFailure.class,()->gate.check(new Actor("TENANT","43","1","2","USER","org"),FileManagement.OBJECT));
        var invalid=intent(id).put("action","DISABLE");
        data.db.execute("ALTER TABLE file_audit ADD CONSTRAINT reject_disable CHECK (action_code<>'DISABLE')");
        assertThrows(org.springframework.dao.DataAccessException.class,()->writes.change(actor,"actions",id,uuid(),invalid));
        assertEquals("ACTIVE",dir.detail(auth(),id,"read").state());
        var draft=node().put("expectedVersion","1").put("trashDays",10);
        var preview=json(writes.preview(actor,"PUBLIC_RESOURCE",draft));
        data.db.update("UPDATE file_policy_preview SET expires_at=1");
        var change=draft.deepCopy().put("previewId",preview.required("previewId").asText()).put("reason","测试");
        assertThrows(FileFailure.class,()->writes.change(actor,"policy","PUBLIC_RESOURCE",uuid(),change));
    }
    private ObjectNode change(String version) {
        return node().put("expectedVersion",version).put("reason","测试容量");
    }

    private Upload reserve(long size) {
        return (Upload)uploads.create(actor,uuid(),new UploadInput(FileManagement.UPLOAD,null,
                "test.pdf","application/pdf",size,null,null,null));
    }

    @Test void registeredAliasesOnlyAndImmediateWithdrawal() {
        var body=node().put("name","备用").put("driver","MINIO").put("configRef","backup").put("reason","新空间");
        for (var invalid:List.of(body.deepCopy().put("driver","RUSTFS"),body.deepCopy().put("configRef","https://bucket"),
                body.deepCopy().put("secretKey","bad"),body.deepCopy().put("quotaBytes","4"),
                body.deepCopy().put("quotaBytes",FileCapacity.MAX_BYTES+1))) {
            assertThrows(FileFailure.class,()->writes.change(actor,"storageCreate","storages",uuid(),invalid));
        }
        explicit=false;
        assertEquals(403,assertThrows(FileFailure.class,()->writes.change(actor,"storageCreate","storages",uuid(),body)).status);
        assertEquals(1,json(spaces.list(actor,Map.of(),false)).at("/items/0/operations").size());
        explicit=true;
        var created=json(writes.change(actor,"storageCreate","storages",uuid(),body.put("quotaBytes",1024)));
        assertEquals("backup",created.get("configRef").asText());
        assertEquals(1024,created.get("quotaBytes").longValue());
        assertEquals("FileStateConflict",assertThrows(FileFailure.class,
                ()->writes.change(actor,"storageCreate","storages",uuid(),body)).code);
        var id=created.get("id").asText();
        assertEquals("2",json(spaces.list(actor,Map.of("pageSize","1"),false)).get("total").asText());
        var patch=change("1").put("status","DRAINING").putNull("quotaBytes");
        var changed=json(writes.change(actor,"storageUpdate",id,uuid(),patch));
        assertEquals("备用",changed.get("name").asText());
        assertFalse(changed.has("quotaBytes"));
        assertEquals(id,json(spaces.list(actor,Map.of("status","DRAINING"),false)).at("/items/0/id").asText());
        assertEquals("RevisionConflict",assertThrows(FileFailure.class,()->writes.change(actor,"storageUpdate",id,uuid(),patch)).code);
        assertEquals("DISABLED",json(writes.change(actor,"storageUpdate",id,uuid(),
                change("2").put("status","DISABLED"))).get("status").asText());
    }

    @Test void quotasAndReceiptsFollowCurrentTenantAuthority() {
        var request=uuid();
        var body=change("0").put("tenantId","42").put("limitBytes",100);
        assertEquals(403,assertThrows(FileFailure.class,()->writes.change(actor,"quota","default",request,body)).status);
        tenants=Set.of("42");
        var result=json(writes.change(actor,"quota","default",request,body));
        assertEquals("1",result.get("version").asText());
        assertEquals("42",result.get("tenantId").asText());
        assertEquals("COMMITTED",json(writes.lookup(actor,request)).get("state").asText());
        assertEquals("IdempotencyConflict",assertThrows(FileFailure.class,
                ()->writes.change(actor,"quota","default",request,body.deepCopy().put("limitBytes",99))).code);
        assertEquals("RevisionConflict",assertThrows(FileFailure.class,()->writes.change(actor,"quota","default",uuid(),body)).code);
        var filter=Map.of("tenantId","42","storageId","default");
        assertEquals("1",json(spaces.list(actor,filter,true)).get("total").asText());
        assertEquals(1,json(queries.audit(actor,Map.of("tenantId","42"))).get("items").size());
        tenants=Set.of();
        assertEquals("0",json(spaces.list(actor,Map.of(),true)).get("total").asText());
        assertEquals(0,json(queries.audit(actor,Map.of())).get("items").size());
        assertEquals(403,assertThrows(FileFailure.class,()->writes.lookup(actor,request)).status);
    }

    @Test void lastBytesAreSerializedAndReleasedOnce() throws Exception {
        writes.change(actor,"quota","default",uuid(),change("0").put("limitBytes",17));
        var start=new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<String> attempt=()->{
            start.await(5,java.util.concurrent.TimeUnit.SECONDS);
            try { return reserve(17).uploadId(); }
            catch (FileFailure full) { assertEquals(413,full.status); return ""; }
        };
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(attempt);
            var second=pool.submit(attempt);
            var ids=List.of(first.get(),second.get());
            assertEquals(1,ids.stream().filter(String::isEmpty).count());
            var id=ids.stream().filter(v->!v.isEmpty()).findFirst().orElseThrow();
            var row=json(spaces.list(actor,Map.of(),true)).at("/items/0");
            assertFalse(row.has("tenantId"));
            assertEquals(17,row.get("reservedBytes").intValue());
            String key=uuid();
            assertEquals(413,assertThrows(FileFailure.class,()->writes.change(actor,"quota","default",key,
                    change("1").put("limitBytes",16))).status);
            assertEquals("FAILED",json(writes.lookup(actor,key)).get("state").asText());
            assertEquals("FileInUse",assertThrows(FileFailure.class,()->writes.change(actor,"storageUpdate","default",uuid(),
                    change("1").put("status","DISABLED"))).code);
            uploads.cancel(actor,uuid(),id);
            uploads.cancel(actor,uuid(),id);
        }
        writes.change(actor,"storageUpdate","default",uuid(),change("1").put("quotaBytes",10));
        assertEquals(413,assertThrows(FileFailure.class,()->reserve(11)).status);
        reserve(10);
        data.db.update("UPDATE file_upload SET expires_at=1 WHERE state='CREATED'");
        new FileCleanup(data,dir,business,storage,config,true).expireUploads();
        assertEquals(0,data.db.queryForObject("SELECT reserved_bytes FROM file_storage",Long.class));
        assertEquals(0,new FileCapacity(data).discrepancies());
        data.db.update("UPDATE file_quota SET reserved_bytes=1");
        assertTrue(new FileCapacity(data).discrepancies()>0);
    }

    @Test void usedBytesAreCountedOnceAndDrainingStopsNewUploads() throws Exception {
        String file=upload();
        var size=dir.detail(auth(),file,"read").bytes();
        assertEquals(size,json(spaces.list(actor,Map.of(),false)).at("/items/0/usedBytes").longValue());
        assertEquals(size,json(spaces.list(actor,Map.of(),true)).at("/items/0/usedBytes").longValue());
        assertEquals(413,assertThrows(FileFailure.class,()->writes.change(actor,"storageUpdate","default",uuid(),
                change("1").put("quotaBytes",size-1))).status);
        writes.change(actor,"storageUpdate","default",uuid(),change("1").put("status","DRAINING"));
        assertEquals(409,assertThrows(FileFailure.class,()->reserve(1)).status);
        assertEquals(0,new FileCapacity(data).discrepancies());
        assertEquals("ACTIVE",dir.detail(auth(),file,"read").state());
    }

    @Test void storageHttpIsStrictNumericAndCanBeSwitchedOff() throws Exception {
        var controller=new FileManagementController(()->actor,gate,data,dir,writes,content,queries,new FilePolicies(data),spaces);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        String root="/v1/platform/storages";
        var result=mvc.perform(post(root).contentType("application/json").header("Idempotency-Key",uuid())
                .content("""
                {"name":"归档","driver":"MINIO","configRef":"backup","quotaBytes":4294967296,"reason":"测试空间"}
                """)).andReturn().getResponse();
        assertEquals(200,result.getStatus());
        assertEquals("private, no-store",result.getHeader("Cache-Control"));
        var created=data.json.readTree(result.getContentAsByteArray()).required("data");
        assertTrue(created.required("quotaBytes").isIntegralNumber());
        assertEquals(4294967296L,created.get("quotaBytes").longValue());
        String path=root+"/"+created.required("id").asText();
        mvc.perform(patch(path).contentType("application/json").header("Idempotency-Key",uuid())
                .content(change("1").putNull("quotaBytes").toString())).andExpect(status().isOk());
        mvc.perform(put(path+"/quota").contentType("application/json").content(change("0").put("limitBytes",1).toString()))
                .andExpect(status().isBadRequest());
        mvc.perform(put(path+"/quota").contentType("application/json").header("Idempotency-Key",uuid())
                .content(change("0").put("limitBytes",1).put("actorId","2").toString())).andExpect(status().isBadRequest());
        mvc.perform(put(path+"/quota").contentType("application/json").header("Idempotency-Key",uuid())
                .content(change("0").put("limitBytes",1).toString())).andExpect(status().isOk());
        var list=mvc.perform(get("/v1/platform/quotas").param("storageId",created.get("id").asText()))
                .andReturn().getResponse();
        assertEquals(200,list.getStatus());
        var row=data.json.readTree(list.getContentAsByteArray()).at("/data/items/0");
        assertEquals("1",row.required("version").textValue());
        assertEquals(1,row.required("limitBytes").intValue());
        assertFalse(row.has("tenantId"));
        var off=new FileData(data.db,data.tx,data.json,clock,new FileConfiguration.Spaces(false,10,Map.of()));
        var disabled=new FileStorages(off,dir,gate,config);
        assertTrue(json(disabled.list(actor,Map.of(),false)).at("/items/0/operations").isEmpty());
        assertEquals(404,assertThrows(FileFailure.class,()->disabled.list(actor,Map.of(),true)).status);
        var disabledWrites=new FileManagementWrites(off,dir,gate,new FilePolicies(off),disabled);
        assertEquals(404,assertThrows(FileFailure.class,()->disabledWrites.change(actor,"quota","default",
                uuid(),change("0").put("limitBytes",0))).status);
    }

    @Test void newTenantLogoMovesBothBalancesOnlyOnSuccessfulBinding() {
        tenants=Set.of("42");
        writes.change(actor,"quota","default",uuid(),change("0").put("tenantId","42").put("limitBytes",4));
        writes.change(actor,"storageUpdate","default",uuid(),change("1").put("quotaBytes",5));
        var use=ImageUse.of(ImageUploadPurpose.PLATFORM_TENANT_CREATE);
        var provider=mock(FileAccessProvider.class);
        when(provider.source()).thenReturn("iam");
        var route=new FileSources.Route(use.code(),use.domain(),false,use.resource(),use.field(),provider,
                a->null,use.rule().conversion());
        var inbox=new ReferenceInbox(data,new FileSources(List.of(route),List.of(),clock));
        var input=new UploadInput(use.code(),null,"logo.png","image/png",3,null,null);
        var grant=use.grant(actor,null);
        var key=use.key(actor,"42");
        String file=uuid(),upload=uuid();
        long expires=clock.millis()+60000;
        data.tx.executeWithoutResult(tx->{
            data.db.update("INSERT INTO file_upload VALUES(?,?,?,?,?,?,'READY',?,?,3)",upload,file,
                    actor.key(),"iam",data.encode(input),data.encode(grant),expires,"digest");
            data.db.update("INSERT INTO file_object VALUES(?,'STAGED',1,?,?,?,?)",file,grant.ownerKey(),
                    expires,upload,clock.millis());
            GovernanceData.index(data,file,input,grant,clock.millis());
            FileCapacity.confirm(data,file,3);
            FileCapacity.reserve(data,file,2);
        });
        var event=new Event(uuid(),key,actor.key(),ImageUse.owner(key),1,null,
                new Binding(uuid(),file,upload),"intent",clock.instant());
        assertEquals(413,assertThrows(FileFailure.class,()->inbox.apply("iam",event)).status);
        assertEquals("READY",data.db.queryForObject("SELECT state FROM file_upload",String.class));
        assertNull(data.db.queryForObject("SELECT tenant_id FROM file_catalog",String.class));
        assertEquals(0,new FileCapacity(data).discrepancies());
        writes.change(actor,"quota","default",uuid(),change("1").put("tenantId","42").put("limitBytes",5));
        assertEquals("APPLIED",inbox.apply("iam",event).state());
        assertEquals("DUPLICATE",inbox.apply("iam",event).state());
        assertEquals(3,data.db.queryForObject("SELECT used_bytes FROM file_quota WHERE tenant_key='42'",Long.class));
        assertEquals(2,data.db.queryForObject("SELECT reserved_bytes FROM file_quota WHERE tenant_key='42'",Long.class));
        assertEquals(0,data.db.queryForObject("SELECT used_bytes+reserved_bytes FROM file_quota WHERE tenant_key=''",Long.class));
        assertEquals(0,new FileCapacity(data).discrepancies());
        data.tx.executeWithoutResult(tx->FileCapacity.confirm(data,file,2));
        assertEquals(5,data.db.queryForObject("SELECT used_bytes FROM file_storage",Long.class));
        assertEquals(0,new FileCapacity(data).discrepancies());
    }

    @Test void organizationAndSpaceHaveIndependentLimitsAndHiddenUsageIsNotCounted() {
        tenants=Set.of("42");
        writes.change(actor,"quota","default",uuid(),change("0").put("tenantId","42").put("limitBytes",7));
        writes.change(actor,"storageUpdate","default",uuid(),change("1").put("quotaBytes",11));
        var input=new UploadInput("avatar",null,"image.png","image/png",7,null,null);
        var grant=new Grant("owner","member","avatar","42",7,clock.instant().plusSeconds(10));
        data.tx.executeWithoutResult(tx->GovernanceData.index(data,uuid(),input,grant,clock.millis()));
        assertEquals(413,assertThrows(FileFailure.class,()->data.tx.executeWithoutResult(
                tx->GovernanceData.index(data,uuid(),input,grant,clock.millis()))).status);
        reserve(4);
        assertEquals(413,assertThrows(FileFailure.class,()->reserve(1)).status);
        assertEquals(0,new FileCapacity(data).discrepancies());
        assertEquals(7,data.db.queryForObject("SELECT reserved_bytes FROM file_quota WHERE tenant_key='42'",Long.class));
        assertEquals(0,json(spaces.list(actor,Map.of("tenantId","42"),true)).at("/items/0/reservedBytes").longValue());
        assertEquals(403,assertThrows(FileFailure.class,()->writes.change(actor,"quota","default",uuid(),
                change("1").put("tenantId","42").put("limitBytes",1))).status);
        assertEquals(403,assertThrows(FileFailure.class,()->writes.change(actor,"storageUpdate","default",uuid(),
                change("2").put("quotaBytes",5))).status);
        writes.change(actor,"quota","default",uuid(),change("0").put("limitBytes",4));
        data.db.update("UPDATE file_quota SET created_at=0 WHERE tenant_key=''");
        var page=json(spaces.list(actor,Map.of("storageId","default","pageSize","1"),true));
        assertEquals("2",page.get("total").asText());
        assertFalse(page.at("/items/0").has("tenantId"));
        assertEquals(4,page.at("/items/0/limitBytes").longValue());
        tenants=Set.of();
        assertEquals(403,assertThrows(FileFailure.class,()->spaces.list(actor,Map.of("tenantId","42"),true)).status);
        assertEquals("1",json(spaces.list(actor,Map.of(),true)).get("total").asText());
    }
    @Test void migrationVisibilityFollowsCurrentScopeForProgressAndReceipt() throws Exception {
        String file=upload(),request=uuid(),resource=com.ingot.framework.file.ImageUse.TENANT;
        when(remote.source()).thenReturn("iam");
        sources.register(new FileSources.Route("logo","PLATFORM",true,resource,"logo",remote,a->null,null));
        when(remote.metadata(eq(actor),eq(resource),eq("LIST"),anySet())).thenAnswer(call->
                List.of(new Scope(resource,call.getArgument(3),Set.of(),Set.of(),Instant.now().plusSeconds(40),true)));
        tenants=Set.of("42","43");
        data.db.update("UPDATE file_catalog SET tenant_id='42',resource_code=? WHERE file_id=?",resource,file);
        data.db.update("UPDATE file_upload SET source_id='iam' WHERE file_id=?",file);
        var target=json(writes.change(actor,"storageCreate","storages",uuid(),node().put("name","归档")
                .put("driver","MINIO").put("configRef","backup").put("reason","测试"))).required("id").asText();
        writes.change(actor,"storageUpdate","default",uuid(),change("1").put("status","DRAINING"));
        String job=json(writes.change(actor,"migrate","default",request,change("2").put("targetStorageId",target)))
                .required("jobId").asText();
        assertEquals("QUEUED",json(queries.job(actor,job)).required("state").asText());
        assertEquals(job,json(writes.lookup(actor,request)).at("/result/jobId").asText());

        tenants=Set.of("43");
        assertAll(
                ()->assertEquals(404,assertThrows(FileFailure.class,()->queries.job(actor,job)).status),
                ()->assertEquals(404,assertThrows(FileFailure.class,()->queries.job(actor,"m-"+uuid())).status),
                ()->assertEquals(404,assertThrows(FileFailure.class,()->writes.lookup(actor,request)).status));
        tenants=Set.of("42");
        denied.add("migrate");
        assertEquals(403,assertThrows(FileFailure.class,()->queries.job(actor,job)).status);
        assertEquals(403,assertThrows(FileFailure.class,()->writes.lookup(actor,request)).status);
        denied.clear();
        assertEquals(job,json(writes.lookup(actor,request)).at("/result/jobId").asText());
        when(remote.metadata(eq(actor),eq(resource),eq("LIST"),anySet())).thenReturn(List.of());
        assertEquals(404,assertThrows(FileFailure.class,()->queries.job(actor,job)).status);
        assertEquals(404,assertThrows(FileFailure.class,()->writes.lookup(actor,request)).status);
    }

    private String migrate(String from,String version,String to) {
        var result=json(writes.change(actor,"migrate",from,uuid(),change(version).put("targetStorageId",to)));
        return result.required("jobId").asText();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="FC1_TEST_MINIO",matches="http://127\\.0\\.0\\.1:[0-9]+")
    void migrateAndSwitchBackAfterAnInterruptedCopy() throws Exception {
        String file=upload(),path="original/"+file;
        String endpoint=System.getenv("FC1_TEST_MINIO"),source="fc4-"+uuid(),dest=data.spaces.buckets().get("backup");
        var store=new MinioService(endpoint,"asset-fixture","asset-fixture-secret","us-east-1",Duration.ofSeconds(5));
        store.afterPropertiesSet();
        var cfg=new FileConfiguration.Settings("MINIO",endpoint,"a","b","us-east-1",source,config.edgeSecret());
        var service=new FileManagementWrites(data,dir,gate,new FilePolicies(data),new FileStorages(data,dir,gate,cfg));
        writes=service;
        var worker=new FileMigrations(data,cfg,store);
        var bytes="%PDF-1.7\nexample\n%%EOF".getBytes();
        byte[] variant="derived-object".getBytes();
        String key="v1/"+file+"/SMALL.png";
        String hash=checksum(variant);
        data.tx.executeWithoutResult(tx->{
            FileCapacity.reserve(data,file,variant.length);
            FileCapacity.confirm(data,file,variant.length);
            data.db.update("INSERT INTO file_variant VALUES(?,1,'SMALL',1,?,?,0)",file,variant.length,hash);
        });
        store.createBucket(source);
        store.createBucket(dest);
        try {
            String id=json(writes.change(actor,"storageCreate","storages",uuid(),node().put("name","归档")
                    .put("driver","MINIO").put("configRef","backup").put("quotaBytes",1).put("reason","测试"))).get("id").asText();
            assertEquals(409,assertThrows(FileFailure.class,()->migrate("default","1",id)).status);
            writes.change(actor,"storageUpdate","default",uuid(),change("1").put("status","DRAINING"));
            assertEquals(413,assertThrows(FileFailure.class,()->migrate("default","2",id)).status);
            assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_migration",Integer.class));
            writes.change(actor,"storageUpdate",id,uuid(),change("1").putNull("quotaBytes"));
            String job=migrate("default","2",id);
            var paused=new FileData(data.db,data.tx,data.json,clock,
                    new FileConfiguration.Spaces(true,FileCapacity.MAX_BYTES,data.spaces.aliases(),data.spaces.buckets(),false,true,true));
            new FileMigrations(paused,cfg,store).run();
            assertEquals("QUEUED",json(new GovernanceQueries(gate,paused,dir,retention).job(actor,job)).get("state").asText());
            assertEquals(0,new FileCapacity(data).discrepancies());
            assertEquals(409,assertThrows(FileFailure.class,()->writes.change(actor,"storageUpdate",id,uuid(),
                    change("2").put("status","DISABLED"))).status);
            worker.run();
            assertTrue(json(queries.job(actor,job)).has("retryAt"));
            assertEquals(source,FileMigrations.bucketFor(data,cfg,file));
            store.putObject(source,path,new ByteArrayInputStream(bytes),bytes.length,"application/pdf");
            store.putObject(source,key,new ByteArrayInputStream(variant),variant.length,"image/png");
            data.db.update("UPDATE file_migration SET next_run=0");
            worker.run();
            assertEquals("SUCCEEDED",json(queries.job(actor,job)).get("state").asText());
            assertEquals(dest,FileMigrations.bucketFor(data,cfg,file));
            assertEquals(0,new FileCapacity(data).discrepancies());
            for (var b:List.of(source,dest)) try(var in=store.getObject(b,path)) { assertArrayEquals(bytes,in.readAllBytes()); }
            for (var b:List.of(source,dest)) try(var in=store.getObject(b,key)) { assertArrayEquals(variant,in.readAllBytes()); }
            writes.change(actor,"storageUpdate","default",uuid(),change("3").put("status","ACTIVE"));
            writes.change(actor,"storageUpdate",id,uuid(),change("2").put("status","DRAINING"));
            var reverse=migrate(id,"3","default");
            worker.run();
            assertEquals("SUCCEEDED",json(queries.job(actor,reverse)).get("state").asText());
            assertEquals(source,FileMigrations.bucketFor(data,cfg,file));
            assertEquals(0,new FileCapacity(data).discrepancies());
            data.db.update("UPDATE file_replica SET retire_at=1");
            worker.run();
            assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_replica",Integer.class));
            assertEquals(0,new FileCapacity(data).discrepancies());
            writes.change(actor,"storageUpdate",id,uuid(),change("4").put("status","ACTIVE"));
            writes.change(actor,"storageUpdate","default",uuid(),change("4").put("status","DRAINING"));
            var conflict=migrate("default","5",id);
            action(file,"DISABLE");
            worker.run();
            assertEquals("RevisionConflict",json(queries.job(actor,conflict)).get("errorCode").asText());
            assertEquals(Long.MAX_VALUE,data.db.queryForObject("SELECT retire_at FROM file_replica WHERE file_id=?",Long.class,file));
            var again=migrate("default","6",id);
            action(file,"DELETE");
            worker.run();
            assertEquals("RevisionConflict",json(queries.job(actor,again)).get("errorCode").asText());
            var trashed=dir.detail(auth(),file,"read");
            assertThrows(FileFailure.class,()->FileCleanup.schedule(data,trashed,actor.member(),uuid(),"PURGE"));
            assertEquals(source,FileMigrations.bucketFor(data,cfg,file));
            assertEquals(0,new FileCapacity(data).discrepancies());
        } finally {
            for (var b:List.of(source,dest)) { store.removeObject(b,path); store.removeObject(b,key); store.removeBucket(b); }
        }
    }
    private String checksum(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private JsonNode sendPart(Transfers tickets,String id,int no,byte[] bytes) throws Exception {
        var req=edge();
        req.setMethod("PUT");
        req.setContentType("application/pdf");
        req.setContent(bytes);
        req.addHeader("X-FC-Method","PUT");
        req.addHeader("X-FC-Upload",id);
        req.addHeader("X-FC-Part",""+no);
        req.addHeader("X-FC-Type",req.getContentType());
        req.addHeader("X-FC-Length",""+bytes.length);
        req.addHeader("In-File-Sha256",checksum(bytes));
        try (var lease=tickets.receiving(req,uploads.check(actor,req))) {
            return json(uploads.receive(lease,req));
        }
    }

    private JsonNode sharing(boolean allow) {
        var id="BUSINESS_ATTACHMENT";
        var draft=node().put("expectedVersion",""+FilePolicies.find(data,id,false).version()).put("allowShare",allow)
                .put("shareMaxSeconds",allow?7200:0).put("access",allow?"SHARED":"PRIVATE");
        var preview=json(writes.preview(actor,id,draft));
        writes.change(actor,"policy",id,uuid(),draft.put("reason","核验分享").put("previewId",preview.get("previewId").asText()));
        return preview;
    }

    @Test void shareOnlyOnceAndRecheckBeforeDelivery() throws Exception {
        var file=upload();
        var ref=data.db.queryForObject("SELECT ref_id FROM file_reference WHERE file_id=?",String.class,file);
        var authority=mock(ShareAuthority.class);
        var proof=new FileManagement.Authority(true,"e".repeat(64),clock.instant().plusSeconds(60).toString());
        when(authority.check(actor.account(),actor.member())).thenReturn(proof);
        var tickets=new Transfers(data,config);
        var service=new FileShares(()->actor,data,dir,gate,authority,tickets);
        var input=node().put("reason","交付合同").put("expiresAt",clock.instant().plusSeconds(1800).toString());
        data.db.update("UPDATE file_catalog SET policy_id='BUSINESS_ATTACHMENT' WHERE file_id=?",file);
        sharing(true);
        assertThrows(FileFailure.class,()->service.create(ref,uuid(),input));
        writes.change(actor,"patch",file,uuid(),intent(file).put("access","SHARED"));
        var late=input.deepCopy().put("expiresAt",clock.instant().plusSeconds(8000).toString());
        assertEquals(400,assertThrows(FileFailure.class,()->service.create(ref,uuid(),late)).status);
        denied.add("download");
        assertThrows(FileFailure.class,()->service.create(ref,uuid(),input));
        denied.clear();
        var key=uuid();
        var response=service.create(ref,key,input);
        assertTrue(response.getHeaders().getCacheControl().contains("no-store"));
        var result=json(response.getBody()).get("data");
        String id=result.at("/share/id").asText(),token=result.get("path").asText().substring("/files/v1/shared/".length());
        assertEquals(43,token.length());
        assertFalse(String.valueOf(response.getBody()).contains(token));
        assertFalse(response.toString().contains(token));
        assertThrows(FileFailure.class,()->service.create(ref,uuid(),input.deepCopy().put("reason",result.get("path").asText())));
        assertEquals(409,assertThrows(FileFailure.class,()->service.create(ref,key,input)).status);
        assertEquals(id,json(writes.lookup(actor,key)).at("/result/shareId").asText());
        assertFalse(data.db.queryForObject("SELECT result_json FROM file_operation WHERE request_id=?",String.class,
                FileData.storageKey(actor,key)).contains(token));
        assertFalse(json(service.own(id)).toString().contains(token));
        assertFalse(json(service.list(Map.of("state","ACTIVE"))).toString().contains(token));
        assertNotNull(service.download(token,edge()).getHeaders().getFirst("X-Accel-Redirect"));
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(service).build();
        mvc.perform(delete("/v1/shares/"+id).header("Idempotency-Key",uuid())).andExpect(status().isBadRequest());
        assertThrows(FileFailure.class,()->service.revoke(id,"\"2\"",uuid(),edge()));
        denied.add("revoke");
        var off=new FileData(data.db,data.tx,data.json,clock,new FileConfiguration.Spaces(true,FileCapacity.MAX_BYTES,Map.of()));
        var closed=new FileShares(()->actor,off,dir,gate,authority,tickets);
        assertThrows(FileFailure.class,()->closed.create(ref,uuid(),input));
        assertEquals(404,assertThrows(FileFailure.class,()->closed.download(token,edge())).status);
        assertNotNull(closed.own(id));
        closed.revoke(id,"\"1\"",uuid(),edge());
        assertEquals(404,assertThrows(FileFailure.class,()->service.download(token,edge())).status);
        assertThrows(FileFailure.class,()->service.live(id,ref));
        denied.clear();
        java.util.function.Supplier<String> issue=()->json(service.create(ref,uuid(),input).getBody())
                .at("/data/path").asText().substring("/files/v1/shared/".length());
        var offline=issue.get();
        doThrow(FileFailure.unavailable()).when(authority).check(anyString(),anyString());
        assertEquals(503,assertThrows(FileFailure.class,()->service.download(offline,edge())).status);
        doReturn(proof).when(authority).check(anyString(),anyString());
        assertEquals(200,service.download(offline,edge()).getStatusCode().value());
        var expired=issue.get();
        data.db.update("UPDATE file_share SET expires_at=1 WHERE revoked_at IS NULL");
        assertEquals(410,assertThrows(FileFailure.class,()->service.download(expired,edge())).status);
        for (var revoked:List.of(FileManagement.Authority.denied(),new FileManagement.Authority(true,"b".repeat(64),proof.until()))) {
            var lost=issue.get();
            when(authority.check(anyString(),anyString())).thenReturn(revoked);
            assertEquals(404,assertThrows(FileFailure.class,()->service.download(lost,edge())).status);
            when(authority.check(anyString(),anyString())).thenReturn(proof);
            assertThrows(FileFailure.class,()->service.download(lost,edge()));
        }
        var old=issue.get();
        assertTrue(sharing(false).toString().contains("\"affectedShares\":\"1\""));
        sharing(true);
        assertThrows(FileFailure.class,()->service.download(old,edge()));
        var stale=issue.get();
        action(file,"DISABLE");
        action(file,"ENABLE");
        assertThrows(FileFailure.class,()->service.download(stale,edge()));
        tickets.stopHeartbeats();
    }

    private String startParts(byte[] bytes,String digest) {
        var input=new UploadInput(FileManagement.UPLOAD,null,"part.pdf","application/pdf",bytes.length,digest,"MULTIPART",null);
        var created=json(uploads.create(actor,uuid(),input));
        assertTrue(Math.abs(86400-Duration.between(clock.instant(),Instant.parse(created.get("expiresAt").asText())).toSeconds())<=2);
        return created.get("uploadId").asText();
    }

    @Test void multipartAvailabilityRequiresPlatformUploadAndAnEnabledService() {
        var allowed=json(dir.list(auth(),Map.of(),false,false));
        assertTrue(allowed.required("multipartEnabled").booleanValue());
        assertEquals("0",allowed.required("total").asText());
        assertFalse(json(dir.list(auth(),Map.of(),true,false)).has("multipartEnabled"));
        assertFalse(json(dir.list(auth(),Map.of(),false,true)).has("multipartEnabled"));
        var query=Map.of("mode","MULTIPART","page","2","pageSize","10");
        var empty=json(uploads.list(actor,query));
        assertTrue(empty.required("multipartEnabled").booleanValue());
        assertEquals("0",empty.required("total").asText());

        denied.add("upload");
        var readOnly=json(dir.list(auth(),Map.of(),false,false));
        assertEquals(json(false),readOnly.required("multipartEnabled"));
        assertTrue(readOnly.required("operations").isEmpty());
        assertEquals(403,assertThrows(FileFailure.class,()->uploads.list(actor,query)).status);
    }

    @Test void disabledMultipartReturnsAnAuthorizedEmptyPageOverHttp() throws Exception {
        var off=new FileData(data.db,data.tx,data.json,clock,new FileConfiguration.Spaces(false,FileCapacity.MAX_BYTES,Map.of()));
        var closed=new Uploads(sources,off,config,storage,mock(Transfers.class),mock(Thumbnails.class));
        var controller=new FileController(()->actor,closed,mock(Transfers.class),mock(FileReads.class),
                mock(FileEvents.class),Optional.empty());
        var management=new FileManagementController(()->actor,gate,off,new FileDirectory(off,sources),
                writes,content,queries,new FilePolicies(off),spaces);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller,management).build();
        var files=mvc.perform(get("/v1/platform/files")).andExpect(status().isOk()).andReturn().getResponse();
        var ordinary=data.json.readTree(files.getContentAsByteArray()).required("data");
        assertEquals(json(false),ordinary.required("multipartEnabled"));
        assertEquals(json(List.of(FileManagement.code(FileManagement.OBJECT,"upload"))),ordinary.required("operations"));

        String path="/v1/uploads?mode=MULTIPART&page=2&pageSize=10";
        var response=mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse();
        assertEquals("private, no-store",response.getHeader("Cache-Control"));
        var body=data.json.readTree(response.getContentAsByteArray());
        assertEquals("S0200",body.required("code").asText());
        assertEquals(json(Map.of("page",2,"pageSize",10,"items",List.of(),"total","0","multipartEnabled",false)),
                body.required("data"));
        mvc.perform(get("/v1/uploads?mode=SINGLE")).andExpect(status().isBadRequest());
        mvc.perform(get("/v1/uploads?mode=MULTIPART&page=0")).andExpect(status().isBadRequest());
        var input=new UploadInput(FileManagement.UPLOAD,null,"part.pdf","application/pdf",10,"a".repeat(64),"MULTIPART",null);
        assertEquals(404,assertThrows(FileFailure.class,()->closed.create(actor,uuid(),input)).status);
        denied.add("upload");
        mvc.perform(get(path)).andExpect(status().isForbidden());
    }

    @Test void partsResumeAndCompleteOnce() throws Exception {
        var bytes=Arrays.copyOf("%PDF-1.7".getBytes(),MultipartUploads.SIZE+5);
        System.arraycopy("%%EOF".getBytes(),0,bytes,MultipartUploads.SIZE,5);
        String digest=checksum(bytes),id=startParts(bytes,digest);
        var tickets=new Transfers(data,config);
        var query=Map.of("mode","MULTIPART","page","1");
        assertEquals("1",json(uploads.list(actor,query)).get("total").asText());
        var other=new Actor("PLATFORM",null,"3","4","USER","platform");
        assertEquals("0",json(uploads.list(other,query)).get("total").asText());
        assertEquals(404,assertThrows(FileFailure.class,()->uploads.lookup(other,id)).status);
        assertThrows(FileFailure.class,()->sendPart(tickets,id,1,new byte[4]));
        var last=sendPart(tickets,id,2,"%%EOF".getBytes());
        assertEquals(last,sendPart(tickets,id,2,"%%EOF".getBytes()));
        assertEquals(409,assertThrows(FileFailure.class,()->sendPart(tickets,id,2,"wrong".getBytes())).status);
        assertEquals(5,json(uploads.detail(uploads.lookup(actor,id))).get("receivedBytes").intValue());
        denied.add("upload");
        assertThrows(FileFailure.class,()->uploads.list(actor,query));
        assertThrows(FileFailure.class,()->sendPart(tickets,id,2,"%%EOF".getBytes()));
        denied.clear();
        var first=sendPart(tickets,id,1,Arrays.copyOf(bytes,MultipartUploads.SIZE));
        var body=node().put("sha256",digest);
        body.putArray("parts").add(last).add(first);
        assertEquals(409,assertThrows(FileFailure.class,()->uploads.completeRequest(actor,uuid(),id,body)).status);
        body.putArray("parts").add(first).add(last);
        when(storage.bucketExists(config.bucket())).thenReturn(true);
        when(storage.getObject(anyString(),anyString())).thenAnswer(c->new ByteArrayInputStream(bytes));
        var key=uuid();
        var entered=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        doAnswer(call->{
            entered.countDown();
            assertTrue(resume.await(10,java.util.concurrent.TimeUnit.SECONDS));
            assertArrayEquals(bytes,call.<java.io.InputStream>getArgument(2).readAllBytes());
            return null;
        }).when(storage).putObject(anyString(),anyString(),any(),anyLong(),anyString());
        try (var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var submitted=executor.submit(()->uploads.completeRequest(actor,key,id,body));
            try {
                assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS));
                assertThrows(FileFailure.class,()->uploads.cancel(actor,uuid(),id));
                assertThrows(FileFailure.class,()->uploads.completeRequest(actor,uuid(),id,body));
                assertThrows(FileFailure.class,()->sendPart(tickets,id,2,"%%EOF".getBytes()));
                uploads.expireParts();
                assertEquals(2,data.db.queryForObject("SELECT COUNT(*) FROM file_upload_part",Integer.class));
            } finally { resume.countDown(); }
            assertEquals("BOUND",json(submitted.get()).get("state").asText());
        }
        assertThrows(FileFailure.class,()->uploads.completeRequest(actor,uuid(),id,body));
        assertEquals("COMMITTED",uploads.operation(actor,key).get("state"));
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_upload_part",Integer.class));
        assertEquals("0",json(uploads.list(actor,query)).get("total").asText());
        assertEquals(0,new FileCapacity(data).discrepancies());
        tickets.stopHeartbeats();
    }

    @Test void partsReleaseOnInvalidTotalCancellationAndExpiry() throws Exception {
        byte[] bytes="%PDF-1.7 test %%EOF".getBytes();
        String digest="a".repeat(64);
        var tickets=new Transfers(data,config);
        var bad=startParts(bytes,digest);
        var body=node().put("sha256",digest);
        body.putArray("parts").add(sendPart(tickets,bad,1,bytes));
        assertThrows(FileFailure.class,()->uploads.completeRequest(actor,uuid(),bad,body));
        assertEquals("FAILED",data.get(bad,actor).state());
        var cancel=startParts(bytes,digest);
        sendPart(tickets,cancel,1,bytes);
        var off=new FileData(data.db,data.tx,data.json,clock,new FileConfiguration.Spaces(true,FileCapacity.MAX_BYTES,Map.of()));
        var closed=new Uploads(sources,off,config,storage,tickets,mock(Thumbnails.class));
        var hidden=json(closed.list(actor,Map.of("mode","MULTIPART")));
        assertFalse(hidden.required("multipartEnabled").booleanValue());
        assertEquals("0",hidden.required("total").asText());
        assertTrue(hidden.required("items").isEmpty());
        assertEquals("CREATED",closed.lookup(actor,cancel).state());
        closed.cancel(actor,uuid(),cancel);
        assertThrows(FileFailure.class,()->sendPart(tickets,cancel,1,bytes));
        var expired=startParts(bytes,digest);
        sendPart(tickets,expired,1,bytes);
        data.db.update("UPDATE file_upload SET expires_at=0 WHERE upload_id=?",expired);
        uploads.expireParts();
        assertEquals("EXPIRED",data.get(expired,actor).state());
        assertEquals(410,assertThrows(FileFailure.class,()->uploads.lookup(actor,expired)).status);
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_upload_part",Integer.class));
        assertEquals(0,data.db.queryForObject("SELECT reserved_bytes FROM file_storage",Long.class));
        assertEquals(0,new FileCapacity(data).discrepancies());
        tickets.stopHeartbeats();
    }

    @Test void auditRetentionSeparatesOnlineAndArchiveClocksAndPreservesDetails() {
        long day=86_400_000L;
        long now=clock.millis();
        Map.of("PREVIEW",90,"DOWNLOAD",89,"UPLOAD",179,"SHARE_DOWNLOAD",180,
                "UPDATE_POLICY",550,"STORAGE_MIGRATE",365,"PURGE",364,"FUTURE",200).forEach((action,age)->
                data.db.update("INSERT INTO file_audit VALUES(?,?,?,?,?,?,?,?)",
                        action,now-age*day,uuid(),"1",null,action,"COMMITTED","测试"));
        data.db.update("INSERT INTO file_storage_audit VALUES('STORAGE_MIGRATE','space-1','42')");
        data.db.update("INSERT INTO file_policy_audit VALUES('UPDATE_POLICY','MEMBER_AVATAR','{}')");
        new FileAuditMaintenance(data,new FileAuditRetention(false,1,1,1,1)).maintain();
        new FileAuditMaintenance(data,new FileAuditRetention(true,0,0,0,0)).maintain();
        assertEquals(8,data.db.queryForObject("SELECT COUNT(*) FROM file_audit",Integer.class));
        var task=new FileAuditMaintenance(data,retention);
        task.maintain();
        task.maintain();
        assertEquals(List.of("DOWNLOAD","FUTURE","PURGE","UPLOAD"),
                data.db.queryForList("SELECT audit_id FROM file_audit ORDER BY audit_id",String.class));
        assertEquals("42",data.db.queryForObject("SELECT tenant_id FROM file_audit_archive WHERE storage_id='space-1'",String.class));
        assertEquals("{}",data.db.queryForObject("SELECT changes_json FROM file_audit_archive WHERE policy_id='MEMBER_AVATAR'",String.class));
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_policy_audit",Integer.class));
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_storage_audit",Integer.class));
        data.db.update("UPDATE file_audit_archive SET archived_at=? WHERE audit_id='PREVIEW'",now-180*day);
        new FileAuditMaintenance(data,new FileAuditRetention(true,0,0,0,0)).maintain();
        assertEquals(4,data.db.queryForObject("SELECT COUNT(*) FROM file_audit_archive",Integer.class));
        task.maintain();
        assertEquals(3,data.db.queryForObject("SELECT COUNT(*) FROM file_audit_archive",Integer.class));
    }

    @Test void auditArchiveFailureRollsBackAllDetails() {
        data.db.update("INSERT INTO file_audit VALUES('old',1,'request','1',null,'UPDATE_POLICY','COMMITTED',null)");
        data.db.update("INSERT INTO file_policy_audit VALUES('old','MEMBER_AVATAR','{}')");
        data.db.execute("ALTER TABLE file_audit_archive ADD CONSTRAINT reject_archive CHECK (audit_id<>'old')");
        assertThrows(org.springframework.dao.DataAccessException.class,()->new FileAuditMaintenance(data,retention).maintain());
        assertEquals(1,data.db.queryForObject("SELECT COUNT(*) FROM file_policy_audit",Integer.class));
        assertEquals(1,data.db.queryForObject("SELECT COUNT(*) FROM file_audit",Integer.class));
    }

    @Test
    void centralAuditRechecksCatalogAndMasksOtherActorsReasons() throws Exception {
        var file = upload();
        var client = mock(AuditClient.class);
        when(client.mode()).thenReturn(AuditMode.CENTRAL);
        var remoteData = new FileData(data.db, data.tx, data.json, data.fileClock, data.spaces, client);
        var remoteQueries = new GovernanceQueries(gate, remoteData, dir, retention);
        when(client.enqueue(any())).thenReturn(1);
        FileAuditWriter.file(remoteData, uuid(), actor.member(), file, "UPLOAD", "COMMITTED", null);
        var queued = org.mockito.ArgumentCaptor.forClass(AuditDocument.class);
        verify(client).enqueue(queued.capture());
        assertEquals(file, queued.getValue().targetId());
        assertEquals(0, queued.getValue().micros() % 1000);
        var hidden = new AuditDocument(uuid(), "PLATFORM", null, "3", FileManagement.OBJECT, uuid(),
                "UPLOAD", "COMMITTED", "request", 1000L, Map.of("reason", "隐藏文件"));
        var visible = new AuditDocument(uuid(), "PLATFORM", null, "3", FileManagement.OBJECT, file,
                "UPLOAD", "COMMITTED", "request", 1000L, Map.of("reason", "其他操作者"));
        when(client.search(any())).thenReturn(List.of(hidden, visible));
        var items = json(remoteQueries.audit(actor, Map.of())).required("items");
        assertEquals(1, items.size());
        assertEquals(file, items.get(0).required("fileId").asText());
        assertFalse(items.get(0).has("reason"));
        when(client.mode()).thenReturn(AuditMode.OFF);
        assertTrue(json(remoteQueries.audit(actor, Map.of())).required("items").isEmpty());
        verify(client, times(1)).search(any());
    }
}
