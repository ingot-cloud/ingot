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
import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.RemoteFileSource;
import com.ingot.framework.oss.common.S3Client;
import com.ingot.framework.oss.minio.service.MinioService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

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
                new ObjectMapper().findAndRegisterModules(),clock);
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
        writes=new FileManagementWrites(data,dir,gate,new FilePolicies(data));
        content=new ManagedContent(dir,data,business,transfers,gate);
        queries=new GovernanceQueries(gate,data,dir,config);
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
        assertEquals(403,assertThrows(FileFailure.class,()->queries.storage(actor,Map.of())).status);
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
}
