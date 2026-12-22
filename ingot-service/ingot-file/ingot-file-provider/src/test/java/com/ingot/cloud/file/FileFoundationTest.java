package com.ingot.cloud.file;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileAccessProvider;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.Artifact;
import com.ingot.framework.file.ImageUse;
import com.ingot.framework.file.FileBindings;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import com.ingot.framework.file.FileClient;
import com.ingot.framework.oss.common.S3Client;
import com.ingot.framework.security.oauth2.core.InOAuth2ResourceProperties;
import com.ingot.framework.security.oauth2.core.PermitResolver;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>验证授权失败封闭、一次性许可与派生图合并读取。</p>
 * @author jy
 * @since 1.0.0
 */
class FileFoundationTest {
    private final Clock clock=Clock.systemUTC();
    private final FileConfiguration.Settings config=new FileConfiguration.Settings("MINIO","http://localhost","a","b","r","bucket","x".repeat(32));
    private final FileAccessProvider provider=mock(FileAccessProvider.class);
    private final FileSources.Route route=new FileSources.Route("avatar","TENANT",true,"member","avatar",provider,a->null,null);
    private final FileSources.Read reader=new FileSources.Read("TENANT","member","avatar","THUMBNAIL",provider,a->null);
    private final FileSources sources=new FileSources(List.of(route),List.of(reader),clock);
    private final Actor actor=new Actor("TENANT","43","1","2","USER","tenant");
    private final Actor platform=new Actor("PLATFORM",null,"1","2","USER","platform");

    @Test void sourceMustProveOwnershipAndAnswerEveryItemEveryTime() {
        var input=new UploadInput("avatar","1","a.png","image/png",13,null,null);
        assertThrows(FileFailure.class,()->sources.route("other"));
        assertThrows(FileFailure.class,()->sources.check(platform,input));
        when(provider.check(actor,input)).thenReturn(new Grant("owner","member","avatar","44",1024,null));
        assertThrows(FileFailure.class,()->sources.check(actor,input));
        var items=List.of(new Item("ref","file","member","43","1","avatar",1));
        var allow=new Decision("ref","ALLOW",Instant.now().plusSeconds(60));
        when(provider.access(eq(actor),eq("THUMBNAIL"),eq("SMALL"),eq(items),anyLong())).thenReturn(List.of(allow))
                .thenReturn(List.of(new Decision("ref","DENY",null))).thenReturn(List.of(new Decision("ref","ALLOW",null)))
                .thenReturn(List.of(allow,allow))
                .thenReturn(List.of()).thenThrow(new IllegalStateException());
        assertEquals(1,sources.authorize(actor,reader,"THUMBNAIL","SMALL",items,Long.MAX_VALUE).size());
        assertTrue(sources.authorize(actor,reader,"THUMBNAIL","SMALL",items,Long.MAX_VALUE).isEmpty());
        for (int i=0;i<4;i++) assertEquals(503,assertThrows(FileFailure.class,
                ()->sources.authorize(actor,reader,"THUMBNAIL","SMALL",items,Long.MAX_VALUE)).status);
        assertTrue(sources.authorize(actor,reader,"DOWNLOAD","ORIGINAL",items,Long.MAX_VALUE).isEmpty());
    }
    @Test void directoryIsIntersectionBeforeSearch() {
        var valid=new Scope("member",Set.of("43","44"),Set.of("filename"),Set.of("filename"),Instant.now().plusSeconds(60));
        var invalid=new Scope("member",Set.of("43"),Set.of("filename"),Set.of("private"),Instant.now().plusSeconds(60));
        when(provider.metadata(platform,"member","LIST",Set.of("43"))).thenReturn(List.of(valid)).thenReturn(List.of(invalid));
        assertEquals(Set.of("43"),sources.metadata(platform,List.of(route),"LIST",Set.of("43")).getFirst().tenantIds());
        assertThrows(FileFailure.class,()->sources.metadata(platform,List.of(route),"LIST",Set.of("43")));
        assertThrows(FileFailure.class,()->sources.metadata(actor,List.of(route),"LIST",Set.of("43")));
    }
    private FileData database() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new FileSystemResource(System.getProperty("fc1.schema"))).execute(ds);
        return new FileData(new JdbcTemplate(ds),new TransactionTemplate(new DataSourceTransactionManager(ds)),
                new ObjectMapper().findAndRegisterModules(),clock,
                new FileConfiguration.Spaces(false,FileCapacity.MAX_BYTES,Map.of()));
    }

    private MockHttpServletRequest signed(FileClient.Proof proof) {
        var req=new MockHttpServletRequest();
        req.addHeader("X-FC-Caller",proof.caller());
        req.addHeader("X-FC-Time",Long.toString(proof.timestamp()));
        req.addHeader("X-FC-Nonce",proof.nonce());
        req.addHeader("X-FC-Signature",proof.signature());
        return req;
    }

    @Test
    void workbooksRequireDedicatedProofAndExpireOutsideThePlatformCatalog() throws Exception {
        var data = database();
        var storage = mock(S3Client.class);
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        var client = new FileClient("iam", "file", key, clock);
        var api = new PrivateWorkbooks(data, storage, config, Base64.getEncoder().encodeToString(key));
        String id = UUID.randomUUID().toString();
        String path = FileClient.WORKBOOKS + id + "/";
        byte[] bytes = {1, 2, 3};
        var wrong = signed(client.sign(path + "put", bytes, ""));
        wrong.setContent(bytes);
        assertEquals(403, assertThrows(FileFailure.class, () -> api.transfer(id, "put", wrong)).status);
        verifyNoInteractions(storage);
        var proof = client.workbooks().sign(path + "put", bytes, "");
        var put = signed(proof);
        put.setContent(bytes);
        assertEquals(204, api.transfer(id, "put", put).getStatusCode().value());
        var replay = signed(proof);
        replay.setContent(bytes);
        assertEquals(403, assertThrows(FileFailure.class, () -> api.transfer(id, "put", replay)).status);
        assertEquals(0, data.db.queryForObject("SELECT COUNT(*) FROM file_object", Integer.class));
        when(storage.getObject(config.bucket(), "private/workbooks/" + id)).thenReturn(new ByteArrayInputStream(bytes));
        var read = signed(client.workbooks().sign(path + "read", new byte[0], ""));
        read.setContent(new byte[0]);
        assertArrayEquals(bytes, api.transfer(id, "read", read).getBody());
        data.db.update("UPDATE file_private_workbook SET expires_at=0 WHERE id=?", id);
        var expired = signed(client.workbooks().sign(path + "read", new byte[0], ""));
        expired.setContent(new byte[0]);
        assertEquals(404, assertThrows(FileFailure.class, () -> api.transfer(id, "read", expired)).status);
        api.expire();
        verify(storage).removeObject(config.bucket(), "private/workbooks/" + id);
        assertEquals(0, data.db.queryForObject("SELECT COUNT(*) FROM file_private_workbook", Integer.class));
    }

    @Test void exportRetryAndAmbiguousResolutionNeverDiscardBytes() throws Exception {
        var data=database();
        var storage=mock(S3Client.class);
        when(storage.bucketExists(config.bucket())).thenReturn(true);
        byte[] key=new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        var secret=Base64.getEncoder().encodeToString(key);
        var client=new FileClient("iam","file",key,clock);
        var api=new FileArtifacts(data,storage,config,secret);
        byte[] bytes={1,2,3};
        var hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var op=UUID.randomUUID().toString();
        var declaration=new Artifact(op,"iam.member-workbook","51","TENANT/43/2",Artifact.PURPOSE,
                "members.xlsx",bytes.length,hash,clock.instant().plusSeconds(600));
        byte[] body=data.json.writeValueAsBytes(declaration);
        var request=signed(client.sign(FileClient.ARTIFACTS,body,""));
        var first=api.reserve(request,body);
        assertThrows(FileFailure.class,()->api.reserve(request,body));
        assertEquals(first,api.reserve(signed(client.sign(FileClient.ARTIFACTS,body,"")),body));
        String upload=data.json.valueToTree(first).path("data").required("uploadId").asText();
        for (int i=0;i<3;i++) {
            var put=signed(client.signPut(FileClient.ARTIFACTS+"/"+upload,hash));
            put.addHeader("X-FC-Sha256",hash);
            put.setContent(i==0?new byte[]{1,2,4}:bytes);
            if (i==0) {
                assertThrows(FileFailure.class,()->api.upload(upload,put));
                verifyNoInteractions(storage);
            } else api.upload(upload,put);
        }
        verify(storage).bucketExists(config.bucket());
        verify(storage).putObject(eq(config.bucket()),anyString(),any(java.io.InputStream.class),eq(3L),eq(Artifact.TYPE));
        var probe=new Artifact.Probe(op,"51",upload,"CANCEL");
        try (var checks=new FileArtifactChecks(data,java.net.URI.create("http://127.0.0.1:1"),secret,secret)) {
            for (var result:List.of(Artifact.Resolution.unknown(),new Artifact.Resolution("PENDING",2L,null,null),
                    new Artifact.Resolution("EXPIRED",4L,null,2L),
                    new Artifact.Resolution("COMMITTED",3L,UUID.randomUUID().toString(),1L))) {
                checks.resolve(probe,result);
                assertEquals(upload,data.db.queryForObject("SELECT reservation FROM file_object",String.class));
            }
            var cancelled=new Artifact.Resolution("CANCELLED",3L,null,null);
            assertEquals("CANCELLED",checks.resolve(probe,cancelled));
            assertEquals("CANCELLED",checks.resolve(probe,cancelled));
            assertNull(data.db.queryForObject("SELECT reservation FROM file_object",String.class));
            assertEquals("ORPHAN",data.db.queryForObject("SELECT state FROM file_object",String.class));
            verifyNoMoreInteractions(storage);
        }
    }

    @Test void artifactCancelledDuringPutKeepsReservationUntilDigestConfirmed() throws Exception {
        var data=database();
        var storage=mock(S3Client.class);
        when(storage.bucketExists(config.bucket())).thenReturn(true);
        byte[] key=new byte[32];
        String secret=Base64.getEncoder().encodeToString(key);
        var client=new FileClient("iam","file",key,clock);
        var api=new FileArtifacts(data,storage,config,secret);
        byte[] bytes={1,2,3};
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String op=UUID.randomUUID().toString();
        var declaration=new Artifact(op,"iam.member-workbook","51","TENANT/43/2",Artifact.PURPOSE,
                "members.xlsx",bytes.length,hash,clock.instant().plusSeconds(600));
        byte[] body=data.json.writeValueAsBytes(declaration);
        var first=api.reserve(signed(client.sign(FileClient.ARTIFACTS,body,"")),body);
        String upload=data.json.valueToTree(first).path("data").required("uploadId").asText();
        var row=data.db.queryForObject("SELECT * FROM file_upload",data::row);
        var writes=new OriginalWrites(data,config,storage);
        String writer=writes.claim(row,hash);
        try (var checks=new FileArtifactChecks(data,java.net.URI.create("http://127.0.0.1:1"),secret,secret)) {
            checks.resolve(new Artifact.Probe(op,"51",upload,"CANCEL"),new Artifact.Resolution("CANCELLED",3L,null,null));
            assertEquals(upload,data.db.queryForObject("SELECT reservation FROM file_object",String.class));
            assertThrows(FileFailure.class,()->writes.claim(row,hash));
            assertFalse(writes.confirm(upload,writer));
            assertEquals("ORPHAN",data.db.queryForObject("SELECT state FROM file_object",String.class));
        }
    }

    @Test void sharedLogoSurvivesReorderingConsumerRestartClearAndRebind() {
        var data=database();
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource("file-binding.sql")).execute(ds);
        var db=new JdbcTemplate(ds);
        var manager=new DataSourceTransactionManager(ds);
        var tx=new TransactionTemplate(manager);
        var admin=ImageUse.of(ImageUploadPurpose.PLATFORM_TENANT_UPDATE);
        var settings=ImageUse.of(ImageUploadPurpose.TENANT_SETTINGS_UPDATE);
        var bindings=new FileBindings(db,manager,data.json,clock,Map.of(
                admin.code(),admin.rule(),settings.code(),settings.rule()));
        when(provider.source()).thenReturn("iam");
        for (var use:List.of(admin,settings)) {
            sources.register(new FileSources.Route(use.code(),use.domain(),use.targeted(),use.resource(),
                    use.field(),provider,a->null,use.rule().conversion()));
        }
        var events=new ArrayList<Event>();
        for (int i=1;i<=4;i++) {
            boolean platformUpdate=i%2==1;
            var user=platformUpdate?platform:actor;
            var use=platformUpdate?admin:settings;
            String target=platformUpdate?"43":null;
            String op=UUID.randomUUID().toString(), upload=i==3?null:UUID.randomUUID().toString();
            String fileId=UUID.randomUUID().toString();
            var key=use.key(user,"43");
            var grant=use.grant(user,target);
            var expires=clock.instant().plusSeconds(300);
            if (upload!=null) {
                var input=new UploadInput(use.code(),target,"logo.png","image/png",3,null,null);
                data.db.update("INSERT INTO file_upload VALUES(?,?,?,?,?,?,'READY',?,?,3)",upload,fileId,
                        user.key(),"iam",data.encode(input),data.encode(grant),expires.toEpochMilli(),"digest");
                data.db.update("INSERT INTO file_object VALUES(?,'STAGED',1,?,?,?,?)",fileId,grant.ownerKey(),
                        expires.toEpochMilli(),upload,clock.millis());
                var credential=new Registration(op,upload,fileId,user.key(),grant.ownerKey(),"43",use.code(),
                        target,expires,"digest");
                assertEquals("READY",bindings.register(credential));
            }
            assertTrue(bindings.begin(op,user.key(),FileBindings.hash(op),use.code(),target));
            var event=tx.execute(status->bindings.bind(op,1,user,key,ImageUse.owner(key),use.code(),target,upload,null));
            assertNotNull(event);
            assertEquals(i,event.generation());
            events.add(event);
        }
        var inbox=new ReferenceInbox(data,sources);
        for (int i=0;i<2;i++) {
            assertEquals("GAP",inbox.apply("iam",events.get(1)).state());
            assertEquals(0L,data.db.queryForObject("SELECT generation FROM file_reference",Long.class));
        }
        var restarted=new ReferenceInbox(data,sources);
        assertEquals(2L,restarted.apply("iam",events.getFirst()).appliedGeneration());
        assertEquals("DUPLICATE",restarted.apply("iam",events.get(1)).state());
        assertEquals(3L,restarted.apply("iam",events.get(2)).appliedGeneration());
        assertNull(data.db.queryForObject("SELECT ref_id FROM file_reference",String.class));
        assertEquals(4L,restarted.apply("iam",events.getLast()).appliedGeneration());
        String expected=events.getLast().current().refId();
        assertEquals(expected,data.db.queryForObject("SELECT ref_id FROM file_reference",String.class));
        assertEquals(expected,db.queryForObject("SELECT ref_id FROM fw_file_reference",String.class));
        assertEquals(4,bindings.deliver(event->restarted.apply("iam",event)));
        assertEquals(4L,db.queryForObject("SELECT confirmed_generation FROM fw_file_reference",Long.class));
    }

    @Test void gapIsRetainedAndDrainedBeforeAnAcknowledgement() {
        var data=database();
        var inbox=new ReferenceInbox(data,sources);
        Key key=new Key("source","member","43","1001","avatar");
        var first=new Event("first",key,actor.key(),"owner",1,null,null,"a",clock.instant());
        var next=new Event("second",key,actor.key(),"owner",2,null,null,"b",clock.instant());
        assertEquals("GAP",inbox.apply("source",next).state());
        assertEquals(2,inbox.apply("source",first).appliedGeneration());
        assertEquals("DUPLICATE",inbox.apply("source",next).state());
        assertThrows(FileFailure.class,()->inbox.apply("source",
                new Event("first",key,actor.key(),"changed",1,null,null,"a",first.occurredAt())));
        assertThrows(FileFailure.class,()->inbox.apply("other",first));
    }

    @Test void lostRegistrationResponseRecoversAndConcurrentCompleteDoesNotWriteTwice() throws Exception {
        FileData data=database();
        S3Client storage=mock(S3Client.class);
        var uploads=new Uploads(sources,data,config,storage,new Transfers(data,config),mock(Thumbnails.class));
        var bytes=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2,2,2),"png",bytes);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        var input=new UploadInput("avatar","1","a.png","image/png",bytes.size(),hash,null);
        when(provider.source()).thenReturn("test");
        when(provider.check(actor,input)).thenReturn(new Grant("owner","member","avatar","43",1024,clock.instant().plusSeconds(60)));
        String request=UUID.randomUUID().toString();
        Upload upload=(Upload)uploads.create(actor,request,input);
        String id=upload.uploadId();
        data.db.update("UPDATE file_upload SET state='RECEIVED',received=?,digest=? WHERE upload_id=?",bytes.size(),hash,id);
        var read=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        when(storage.getObject(anyString(),anyString())).thenAnswer(call->{
            read.countDown();release.await(5,TimeUnit.SECONDS);
            return new ByteArrayInputStream(bytes.toByteArray());
        });
        when(provider.resolve(id,id,"QUERY")).thenReturn("READY");
        when(provider.register(eq(actor),any())).thenThrow(new IllegalStateException("响应丢失"));
        String complete=UUID.randomUUID().toString();
        try (var pool=Executors.newSingleThreadExecutor()) {
            var first=pool.submit(()->uploads.complete(actor,complete,id,hash));
            assertTrue(read.await(2,TimeUnit.SECONDS));
            assertEquals(409,assertThrows(FileFailure.class,
                    ()->uploads.complete(actor,UUID.randomUUID().toString(),id,hash)).status);
            release.countDown();
            assertThrows(ExecutionException.class,()->first.get(5,TimeUnit.SECONDS));
        }
        assertEquals("PENDING",data.operation(complete,actor).get("state"));
        assertEquals("COMMITTED",uploads.operation(actor,complete).get("state"));
        assertEquals("READY",data.get(id,actor).state());
        verify(provider,times(1)).register(eq(actor),any());
        assertThrows(FileFailure.class,()->uploads.operation(platform,complete));
    }

    @Test void oversizedBatchReturnsDedicatedCodeBeforeCreatingTicket() {
        var data=database();
        when(provider.source()).thenReturn("test");
        List<Item> items=new ArrayList<>();
        var grant=new Grant("owner","member","avatar","43",5242880,clock.instant().plusSeconds(60));
        var input=new UploadInput("avatar","1","a.png","image/png",100,null,null);
        for (int i=1;i<=2;i++) {
            var key=new Key("test","member","43",""+i,"avatar");
            items.add(new Item("r"+i,"f"+i,"member","43",""+i,"avatar",1));
            data.db.update("INSERT INTO file_upload VALUES(?,?,?,?,?,?,'BOUND',?,NULL,100)",
                    "u"+i,"f"+i,actor.key(),"test",data.encode(input),data.encode(grant),Long.MAX_VALUE);
            data.db.update("INSERT INTO file_object VALUES(?,'ACTIVE',1,'owner',NULL,NULL,0)","f"+i);
            GovernanceData.index(data,"f"+i,input,grant,clock.millis());
            data.db.update("INSERT INTO file_reference VALUES(?,?,1,?,?,'test')","k"+i,data.encode(key),"r"+i,"f"+i);
            data.db.update("INSERT INTO file_variant VALUES(?,1,'LARGE',1,1100000,NULL,0)","f"+i);
        }
        when(provider.access(eq(actor),eq("THUMBNAIL"),eq("LARGE"),eq(items),anyLong()))
                .thenReturn(items.stream().map(i->new Decision(i.refId(),"ALLOW",Instant.now().plusSeconds(60))).toList());
        var images=new Thumbnails(config,data,null,new FileConfiguration.Limits(8,64,128,128,500,2000),null);
        var reads=new FileReads(data,new FileSources(List.of(route),List.of(reader),clock),config,new Transfers(data,config),images,null);
        var error=assertThrows(FileFailure.class,()->reads.authorize(new MockHttpServletRequest(),actor,
                "THUMBNAIL",List.of("r1","r2"),Size.LARGE));
        assertEquals(413,error.status);
        assertEquals("ThumbnailBatchTooLarge",error.code);
        assertEquals(1,error.suggested);
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_ticket",Integer.class));
    }

    @Test void headUsesTheSameTicketBoundaryAsGet() throws Exception {
        var handler=new FileController(null,null,null,null,null,Optional.empty());
        var mapping=new RequestMappingHandlerMapping() {
            void register() { detectHandlerMethods(handler); }
        };
        mapping.register();
        var context=mock(WebApplicationContext.class);
        when(context.getBean("requestMappingHandlerMapping",RequestMappingHandlerMapping.class)).thenReturn(mapping);
        var resolver=new PermitResolver(context,new InOAuth2ResourceProperties());
        resolver.afterPropertiesSet();
        var matcher=resolver.publicRequestMatcher();
        String transfer="/inner/file/v1/transfers/test";
        for (String method:List.of("GET","HEAD")) {
            assertTrue(matcher.matches(new MockHttpServletRequest(method,transfer)));
            assertFalse(matcher.matches(new MockHttpServletRequest(method,"/v1/references/test/download")));
        }
        assertFalse(matcher.matches(new MockHttpServletRequest("DELETE",transfer)));

        var tickets=new Transfers(database(),config);
        var req=new MockHttpServletRequest("HEAD",transfer);
        req.addHeader("X-FC-Edge",config.edgeSecret());
        req.addHeader("X-FC-Request","request");
        req.addHeader("X-FC-Site","test");
        req.addHeader("X-FC-Method","HEAD");
        var cmd=new Transfers.Command("HEAD","test","actor",null,null,List.of("r"),List.of(),null,0,"DOWNLOAD",Long.MAX_VALUE);
        String ticket=tickets.issue(req,cmd,Long.MAX_VALUE);
        var actual=tickets.consume(req,ticket);
        assertEquals(cmd.method(),actual.method());
        assertTrue(actual.deadline()<=clock.millis()+15000);
        assertThrows(FileFailure.class,()->tickets.consume(req,ticket));
        String another=tickets.issue(req,cmd,Long.MAX_VALUE);
        req.removeHeader("X-FC-Method");
        req.addHeader("X-FC-Method","GET");
        assertThrows(FileFailure.class,()->tickets.consume(req,another));
    }

    @Test void requestBoundTicketsExpireAndCannotReplay() {
        var data=database();
        var db=data.db;
        var transfers=new Transfers(data,config);
        var req=new MockHttpServletRequest();
        req.addHeader("X-FC-Request","request");
        req.addHeader("X-FC-Method","POST");
        req.addHeader("X-FC-Site","test");
        var cmd=new Transfers.Command("POST","test","actor",null,Size.SMALL,List.of("r"),List.of(),null,0,"THUMBNAIL",Long.MAX_VALUE);
        assertThrows(FileFailure.class,()->transfers.issue(req,cmd,Long.MAX_VALUE));
        req.addHeader("X-FC-Edge",config.edgeSecret());
        String once=transfers.issue(req,cmd,Long.MAX_VALUE);
        var peer=new Transfers(new FileData(db,data.tx,data.json,clock,data.spaces),config);
        var consumed=peer.consume(req,once);
        assertEquals(cmd.requested(),consumed.requested());
        assertTrue(consumed.deadline()<=clock.millis()+15000);
        var fixed=new Transfers(new FileData(db,data.tx,data.json,
                Clock.fixed(java.time.Instant.ofEpochMilli(consumed.deadline()),java.time.ZoneOffset.UTC),data.spaces),config);
        assertThrows(FileFailure.class,()->fixed.requireLive(consumed));
        assertThrows(FileFailure.class,()->transfers.consume(req,once));
        assertThrows(FileFailure.class,()->peer.consume(req,once));
        String expired=transfers.issue(req,cmd,Long.MAX_VALUE);
        db.update("UPDATE file_ticket SET expires_at=0");
        assertThrows(FileFailure.class,()->peer.consume(req,expired));
        transfers.expire();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM file_ticket",Integer.class));
    }
    @Test void deadlineReachedWhileCompletingTicketTransactionIsRejected() {
        var data=database();
        var tickets=new Transfers(data,config);
        var req=new MockHttpServletRequest();
        req.addHeader("X-FC-Request","locked");
        req.addHeader("X-FC-Method","HEAD");
        req.addHeader("X-FC-Site","test");
        req.addHeader("X-FC-Edge",config.edgeSecret());
        long now=clock.millis();
        long until=now+10000;
        var cmd=new Transfers.Command("HEAD","test","actor",null,null,List.of("r"),List.of(),null,0,"DOWNLOAD",until);
        String ticket=tickets.issue(req,cmd,Long.MAX_VALUE);
        var delayed=mock(Clock.class);
        when(delayed.millis()).thenReturn(now,until);
        var reader=new Transfers(new FileData(data.db,data.tx,data.json,delayed,data.spaces),config);
        assertThrows(FileFailure.class,()->reader.consume(req,ticket));
        assertThrows(FileFailure.class,()->tickets.consume(req,ticket));
    }

    @Test void simultaneousReadersShareOneCallAndValidateDigest() throws Exception {
        var storage=mock(S3Client.class);
        var origin=mock(ThumbnailOrigin.class);
        var images=new Thumbnails(config,database(),storage,new FileConfiguration.Limits(8,64,128,128,500,2000),origin);
        var release=new CountDownLatch(1);
        byte[] bytes={1,2};
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        when(origin.get("image",2,500)).thenAnswer(call->{release.await();return bytes;});
        try {
            var first=images.read("image",2,digest,Long.MAX_VALUE);
            var second=images.read("image",2,digest,Long.MAX_VALUE);
            release.countDown();
            assertArrayEquals(bytes,first.get(1,TimeUnit.SECONDS));
            assertArrayEquals(bytes,second.get(1,TimeUnit.SECONDS));
            verify(origin,times(1)).get("image",2,500);
        } finally { release.countDown(); images.close(); }
    }

    @Test void invalidGapCannotRollBackEarlierGeneration() {
        var data=database();
        var inbox=new ReferenceInbox(data,sources);
        var key=new Key("source","member","43","1001","avatar");
        var first=new Event("e1",key,actor.key(),"owner",1,null,null,"intent1",clock.instant());
        var bad=new Event("e2",key,actor.key(),"owner",2,"foreign",null,"intent2",clock.instant());
        assertEquals("GAP",inbox.apply("source",bad).state());
        assertEquals(1,inbox.apply("source",first).appliedGeneration());
        assertEquals("DUPLICATE",inbox.apply("source",first).state());
        assertEquals(1,data.db.queryForObject("SELECT COUNT(*) FROM file_inbox WHERE conflict=true AND generation=2",Integer.class));
        assertThrows(FileFailure.class,()->inbox.apply("source",bad));
        assertEquals(1,data.db.queryForObject("SELECT generation FROM file_reference",Long.class));
    }

    @Test void readSceneIsIndependentOfWriterDomainAndPurpose() {
        when(provider.source()).thenReturn("source");
        var upload=new FileSources.Route("platform-logo","PLATFORM",true,"org","logo",provider,a->null,null);
        var read=new FileSources.Read("TENANT","org","logo","THUMBNAIL",provider,a->null);
        var registry=new FileSources(List.of(upload),List.of(read),clock);
        var item=new Item("r","f","org","43","43","logo",1);
        assertEquals(503,assertThrows(FileFailure.class,()->registry.authorize(actor,read,"THUMBNAIL","SMALL",
                List.of(item),clock.millis()-1)).status);
        assertSame(read,registry.reader(actor,"source",item,"THUMBNAIL"));
        assertNull(registry.reader(platform,"source",item,"THUMBNAIL"));
        assertNull(registry.reader(actor,"source",item,"DOWNLOAD"));
        assertNull(registry.reader(actor,"other",item,"THUMBNAIL"));
        var foreign=new Item("r","f","org","44","44","logo",1);
        assertTrue(registry.authorize(actor,read,"THUMBNAIL","SMALL",List.of(foreign),Long.MAX_VALUE).isEmpty());
        verify(provider,never()).access(any(),any(),any(),any(),anyLong());
    }

    @Test void recoverBeforeValidationThenMissingRegistrationAndCancelReply() throws Exception {
        var data=database();
        var storage=mock(S3Client.class);
        var uploads=new Uploads(sources,data,config,storage,new Transfers(data,config),mock(Thumbnails.class));
        var bytes=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2,2,2),"png",bytes);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        var input=new UploadInput("avatar","1","a.png","image/png",bytes.size(),hash,null);
        when(provider.source()).thenReturn("test");
        when(provider.check(actor,input)).thenReturn(new Grant("owner","member","avatar","43",1024,clock.instant().plusSeconds(60)));
        String create=UUID.randomUUID().toString();
        String id=((Upload)uploads.create(actor,create,input)).uploadId();
        data.db.update("UPDATE file_upload SET state='RECEIVED',received=?,digest=? WHERE upload_id=?",bytes.size(),hash,id);
        String op=UUID.randomUUID().toString();
        when(storage.getObject(anyString(),anyString())).thenThrow(new IllegalStateException("暂时不可用"))
                .thenReturn(new ByteArrayInputStream(bytes.toByteArray()));
        when(provider.register(eq(actor),any())).thenThrow(new RuntimeException()).thenReturn("READY");
        when(provider.resolve(id,id,"QUERY")).thenReturn("UNKNOWN");
        assertThrows(FileFailure.class,()->uploads.complete(actor,op,id,hash));
        assertEquals("VALIDATE",data.pending(op,actor).phase());
        data.db.update("UPDATE file_operation SET lease_until=? WHERE state='PENDING'",clock.millis()+60000);
        assertEquals("PENDING",uploads.operation(actor,op).get("state"));
        data.db.update("UPDATE file_operation SET lease_until=0");
        assertThrows(FileFailure.class,()->uploads.operation(actor,op));
        assertEquals("REGISTER",data.pending(op,actor).phase());
        assertEquals("COMMITTED",uploads.operation(actor,op).get("state"));
        assertEquals("READY",data.get(id,actor).state());
        verify(storage,times(2)).getObject(anyString(),anyString());
        verify(provider,times(2)).register(eq(actor),argThat(r->id.equals(r.operationId())));
        String cancel=UUID.randomUUID().toString();
        when(provider.resolve(id,id,"CANCEL")).thenThrow(new RuntimeException()).thenReturn("CANCELLED");
        assertThrows(FileFailure.class,()->uploads.cancel(actor,cancel,id));
        assertEquals("COMMITTED",uploads.operation(actor,cancel).get("state"));
        assertEquals("CANCELLED",data.get(id,actor).state());
        data.db.update("UPDATE file_upload SET expires_at=0");
        assertEquals("COMMITTED",uploads.operation(actor,create).get("state"));
        assertThrows(FileFailure.class,()->uploads.operation(platform,create));
    }

    @Test void interruptedCreateRollsBackAndOldLeaseCannotCommit() {
        var data=database();
        String op=UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class,()->data.tx.execute(tx->data.write(op,actor,"u","create:x",w->{
            throw new IllegalStateException();
        })));
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_operation",Integer.class));
        assertThrows(FileFailure.class,()->data.write(op,actor,"u","complete:u",w->{
            data.db.update("UPDATE file_operation SET lease_version=lease_version+1");
            data.stage(w,"REGISTER",()->fail("租约已失效"));
            return Map.of();
        }));
        assertEquals("PENDING",data.operation(op,actor).get("state"));
    }

    @Test void slowResponseBodyIsCancelledAndOtherImagesComplete() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        var release=new CountDownLatch(1);
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(pool);
            server.createContext("/bucket/",ex->{
                try (ex) {
                    ex.sendResponseHeaders(200,2);
                    ex.getResponseBody().write(1);
                    ex.getResponseBody().flush();
                    if(ex.getRequestURI().getPath().endsWith("slow")) release.await(4,TimeUnit.SECONDS);
                    ex.getResponseBody().write(2);
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            server.start();
            String endpoint="http://127.0.0.1:"+server.getAddress().getPort();
            var cfg=new FileConfiguration.Settings("MINIO",endpoint,"a","b","r","bucket","x".repeat(32));
            var storage=mock(S3Client.class);
            when(storage.getPresignedObjectUrl(anyString(),anyString(),anyInt(),any()))
                    .thenAnswer(c->endpoint+"/bucket/"+c.getArgument(1)+"?test");
            var origin=new ThumbnailOrigin(storage,cfg);
            var images=new Thumbnails(cfg,database(),storage,new FileConfiguration.Limits(2,2,2,1,500,2000),origin);
            String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(new byte[]{1,2}));
            try {
                var slow=images.read("slow",2,digest,clock.millis()+2000);
                var fast=images.read("fast",2,digest,clock.millis()+2000);
                assertEquals(2,fast.get(1,TimeUnit.SECONDS).length);
                assertNull(slow.get(1,TimeUnit.SECONDS));
                assertNotNull(images.cached("fast"));
                assertNull(images.cached("slow"));
                assertEquals(1,images.metrics().get("failures").intValue());
                assertNull(images.read("expired",2,digest,0).get(1,TimeUnit.SECONDS));
                assertEquals(2,images.metrics().get("gets").intValue());
            } finally {
                release.countDown();
                images.close();
                origin.close();
                server.stop(0);
            }
        }
    }

    @Test void fc1UploadByteCountsAreNumbersEvenWithLongIdSerializer() throws Exception {
        var builder=new org.springframework.http.converter.json.Jackson2ObjectMapperBuilder();
        builder.modulesToInstall(new com.ingot.framework.commons.jackson.InModule());
        new FileConfiguration().uploadByteCounts().customize(builder);
        ObjectMapper mapper=builder.build();
        var upload=new Upload("id","avatar","SINGLE","RECEIVED",null,5242880L,12420L,null);
        var result=mapper.readTree(mapper.writeValueAsBytes(Map.of("data",upload,"id",42L)));
        assertTrue(result.get("id").isTextual());
        assertTrue(result.at("/data/maxBytes").isIntegralNumber());
        assertTrue(result.at("/data/receivedBytes").isIntegralNumber());
        assertEquals(12420,result.at("/data/receivedBytes").intValue());
    }

    private byte[] png() throws Exception {
        var bytes=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2,2,2),"png",bytes);
        return bytes.toByteArray();
    }

    private FileData.Row start(FileData data,Uploads uploads,byte[] bytes) throws Exception {
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var input=new UploadInput("avatar","1","a.png","image/png",bytes.length,hash,null);
        when(provider.source()).thenReturn("test");
        when(provider.check(actor,input)).thenReturn(new Grant("owner","member","avatar","43",1024,clock.instant().plusSeconds(60)));
        var id=((Upload)uploads.create(actor,UUID.randomUUID().toString(),input)).uploadId();
        return data.get(id,actor);
    }

    @Test void cancellationOrExpiryKeepsReservationWhilePutIsInFlight() throws Exception {
        for (String terminal:List.of("CANCELLED","EXPIRED")) {
            var data=database();
            var storage=mock(S3Client.class);
            when(storage.bucketExists(config.bucket())).thenReturn(true);
            var uploads=new Uploads(sources,data,config,storage,new Transfers(data,config),mock(Thumbnails.class));
            var bytes=png();
            var row=start(data,uploads,bytes);
            var entered=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            doAnswer(call->{ entered.countDown(); assertTrue(release.await(5,TimeUnit.SECONDS)); return null; })
                    .when(storage).putObject(anyString(),anyString(),any(),anyLong(),anyString());
            var writer=new OriginalWrites(data,config,storage);
            try (var pool=Executors.newSingleThreadExecutor()) {
                var future=pool.submit(()->assertThrows(FileFailure.class,()->writer.write(row,row.input().sha256(),bytes)));
                try {
                    assertTrue(entered.await(3,TimeUnit.SECONDS));
                    assertThrows(FileFailure.class,()->writer.write(row,row.input().sha256(),bytes));
                    String id=row.id();
                    if ("EXPIRED".equals(terminal)) {
                        data.db.update("UPDATE file_upload SET expires_at=0");
                        when(provider.resolve(id,id,"EXPIRE")).thenReturn(terminal);
                        assertEquals(410,assertThrows(FileFailure.class,()->uploads.lookup(actor,id)).status);
                    } else {
                        when(provider.resolve(id,id,"CANCEL")).thenReturn(terminal);
                        uploads.cancel(actor,UUID.randomUUID().toString(),id);
                    }
                    data.db.update("UPDATE file_put SET next_check=0");
                    new OriginalWrites(data,config,storage).reconcile();
                    assertEquals(id,data.db.queryForObject("SELECT reservation FROM file_object",String.class));
                    assertEquals(terminal,data.get(id,actor).state());
                    assertEquals(bytes.length,data.db.queryForObject("SELECT reserved_bytes FROM file_quota",Long.class));
                } finally { release.countDown(); }
                assertEquals(409,future.get().status);
                assertEquals(bytes.length,data.db.queryForObject("SELECT used_bytes FROM file_quota",Long.class));
                assertEquals(0,new FileCapacity(data).discrepancies());
            }
            assertEquals(1,data.db.queryForObject("SELECT COUNT(*) FROM file_object WHERE reservation IS NULL AND state='ORPHAN'",Integer.class));
            assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_put",Integer.class));
            verify(storage).putObject(anyString(),anyString(),any(),anyLong(),anyString());
        }
    }

    @Test void failedBucketProbeDoesNotClaimOrSendOriginal() throws Exception {
        var data=database();
        var storage=mock(S3Client.class);
        when(storage.bucketExists(config.bucket())).thenThrow(new RuntimeException("unreachable"));
        var uploads=new Uploads(sources,data,config,storage,new Transfers(data,config),mock(Thumbnails.class));
        var bytes=png();
        var row=start(data,uploads,bytes);
        var original=new OriginalWrites(data,config,storage);
        var error=assertThrows(FileFailure.class,()->original.write(row,row.input().sha256(),bytes));
        assertEquals(503,error.status);
        verify(storage).bucketExists(config.bucket());
        verifyNoMoreInteractions(storage);
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_put",Integer.class));
        original.terminate(row,"CANCELLED");
        assertEquals(1,data.db.queryForObject("SELECT COUNT(*) FROM file_object WHERE state='ORPHAN' AND reservation IS NULL",Integer.class));
    }

    @Test void lostPutReplyRecoveredByDigestOnlyWithoutRewriting() throws Exception {
        var data=database();
        var storage=mock(S3Client.class);
        when(storage.bucketExists(config.bucket())).thenReturn(true);
        var uploads=new Uploads(sources,data,config,storage,new Transfers(data,config),mock(Thumbnails.class));
        var bytes=png();
        var row=start(data,uploads,bytes);
        doThrow(new java.io.IOException()).when(storage).putObject(anyString(),anyString(),any(),anyLong(),anyString());
        assertThrows(java.io.IOException.class,()->new OriginalWrites(data,config,storage).write(row,row.input().sha256(),bytes));
        when(storage.getObject("bucket",row.path())).thenReturn(new ByteArrayInputStream(new byte[bytes.length]))
                .thenReturn(new ByteArrayInputStream(bytes));
        for (String expected:List.of("CREATED","RECEIVED")) {
            data.db.update("UPDATE file_put SET next_check=0");
            new OriginalWrites(data,config,storage).reconcile();
            assertEquals(expected,data.get(row.id(),actor).state());
        }
        assertEquals(bytes.length,data.get(row.id(),actor).received());
        verify(storage).putObject(anyString(),anyString(),any(),anyLong(),anyString());
    }

    @Test void validationPermitSharedByCompletionAndBothRecoveryPaths() throws Exception {
        var data=database();
        var storage=mock(S3Client.class);
        var uploads=new Uploads(sources,data,config,storage,new Transfers(data,config),mock(Thumbnails.class));
        var bytes=png();
        var ids=new ArrayList<String>();
        var ops=new ArrayList<String>();
        var entered=new CountDownLatch(2);
        var release=new CountDownLatch(1);
        var outage=new java.util.concurrent.atomic.AtomicBoolean(true);
        when(storage.getObject(anyString(),anyString())).thenAnswer(call->{
            if (outage.get()) throw new java.io.IOException();
            entered.countDown();
            assertTrue(release.await(5,TimeUnit.SECONDS));
            return new ByteArrayInputStream(bytes);
        });
        when(provider.register(eq(actor),any())).thenReturn("READY");
        for (int i=0;i<4;i++) {
            var row=start(data,uploads,bytes);
            data.db.update("UPDATE file_upload SET state='RECEIVED',received=?,digest=? WHERE upload_id=?",bytes.length,row.input().sha256(),row.id());
            String op=UUID.randomUUID().toString();
            ids.add(row.id());ops.add(op);
            if (i<3) assertEquals(503,assertThrows(FileFailure.class,()->uploads.complete(actor,op,row.id(),null)).status);
        }
        outage.set(false);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var status=pool.submit(()->uploads.lookup(actor,ids.get(0)));
            var operation=pool.submit(()->uploads.operation(actor,ops.get(1)));
            try {
                assertTrue(entered.await(3,TimeUnit.SECONDS));
                assertEquals(429,assertThrows(FileFailure.class,()->uploads.lookup(actor,ids.get(2))).status);
                assertEquals(429,assertThrows(FileFailure.class,()->uploads.operation(actor,ops.get(2))).status);
                assertEquals(429,assertThrows(FileFailure.class,()->uploads.complete(actor,ops.get(3),ids.get(3),null)).status);
                verify(storage,times(5)).getObject(anyString(),anyString());
                assertEquals(4,data.db.queryForObject("SELECT COUNT(*) FROM file_operation WHERE state='PENDING'",Integer.class));
            } finally { release.countDown(); }
            assertEquals("READY",status.get().state());
            assertEquals("COMMITTED",operation.get().get("state"));
        }
        for (String op:ops) assertEquals("COMMITTED",uploads.operation(actor,op).get("state"));
    }

    @Test void duplicateConflictIsRecordedAfterRollbackAndDoesNotChangeFacts() {
        var data=database();
        var inbox=new ReferenceInbox(data,sources);
        var registry=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        inbox.register(registry);
        var key=new Key("source","member","43","1001","avatar");
        var first=new Event("e1",key,actor.key(),"owner",1,null,null,"original",clock.instant());
        assertEquals("APPLIED",inbox.apply("source",first).state());
        for (String id:List.of("e1","e1","another")) {
            var bad=new Event(id,key,actor.key(),"owner",1,null,null,"changed",first.occurredAt());
            assertEquals(409,assertThrows(FileFailure.class,()->inbox.apply("source",bad)).status);
        }
        assertEquals(2,data.db.queryForObject("SELECT COUNT(*) FROM file_reference_conflict",Integer.class));
        assertEquals(3,data.db.queryForObject("SELECT SUM(occurrences) FROM file_reference_conflict",Integer.class));
        assertEquals(3,registry.get("ingot.file.reference.conflicts").functionCounter().count());
        assertEquals(data.encode(first),data.db.queryForObject("SELECT payload FROM file_inbox",String.class));
        assertEquals("DUPLICATE",inbox.apply("source",first).state());
    }

    @Test void recoverySkipsExportsAndBacksOffFailedJobsWithoutStarvingAvatar() throws Exception {
        var data=database();
        var storage=mock(S3Client.class);
        var images=new Thumbnails(config,data,storage,new FileConfiguration.Limits(2,2,2,1,500,2000),null);
        var uploads=new Uploads(sources,data,config,storage,new Transfers(data,config),images);
        var bytes=png();
        var registry=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        images.register(registry);
        try {
            for (int i=0;i<5;i++) {
                var row=start(data,uploads,bytes);
                data.db.update("UPDATE file_upload SET state='BOUND',received=?,digest=? WHERE file_id=?",bytes.length,row.input().sha256(),row.file());
                data.db.update("INSERT INTO file_image_job VALUES(?,?,0)",row.file(),i);
                if (i==4) when(storage.getObject("bucket",row.path())).thenReturn(new ByteArrayInputStream(bytes));
            }
            for (int i=0;i<4;i++) {
                data.db.update("INSERT INTO file_upload VALUES(?,?,?,?,?,?,'BOUND',?,NULL,100)",
                        "export"+i,"book"+i,"actor","iam","{}","{}",Long.MAX_VALUE);
                data.db.update("INSERT INTO file_object VALUES(?,'ACTIVE',1,'owner',NULL,NULL,0)","book"+i);
                data.db.update("INSERT INTO file_artifact VALUES(?,?,?,0)","export"+i,"op"+i,"task"+i);
            }
            images.recover();
            for (int i=0;i<100 && data.db.queryForObject("SELECT SUM(failures) FROM file_image_job",Integer.class)<4;i++) Thread.sleep(20);
            assertEquals(4,data.db.queryForObject("SELECT COUNT(*) FROM file_image_job WHERE failures=1 AND next_run>?",Integer.class,clock.millis()));
            images.recover();
            for (int i=0;i<100 && data.db.queryForObject("SELECT COUNT(*) FROM file_image_job",Integer.class)>4;i++) Thread.sleep(20);
            assertEquals(3,data.db.queryForObject("SELECT COUNT(*) FROM file_variant WHERE bytes>0",Integer.class));
            verify(storage,never()).getObject(anyString(),startsWith("original/book"));
            assertEquals(5,registry.get("ingot.file.thumbnail.original.gets").functionCounter().count());
            assertEquals(3,registry.get("ingot.file.thumbnail.generated").functionCounter().count());
            assertEquals(4,registry.get("ingot.file.thumbnail.generation.failures").functionCounter().count());
        } finally { images.close(); }
    }

    @Test void putUsesFreshGrantWithoutShorteningTheUploadAndRejectsLateConsumption() {
        var data=database();
        var tickets=new Transfers(data,config);
        var uploads=new Uploads(sources,data,config,mock(S3Client.class),tickets,mock(Thumbnails.class));
        var hash="a".repeat(64);
        var input=new UploadInput("avatar","1","a.png","image/png",13,hash,null);
        when(provider.source()).thenReturn("test");
        var end=clock.instant().plusSeconds(5);
        when(provider.check(actor,input))
                .thenReturn(new Grant("owner","member","avatar","43",1024,end.plusSeconds(5)))
                .thenReturn(new Grant("owner","member","avatar","43",1024,end))
                .thenReturn(new Grant("owner","member","avatar","43",1024,null));
        var upload=(Upload)uploads.create(actor,UUID.randomUUID().toString(),input);
        assertTrue(upload.expiresAt().isAfter(end.plusSeconds(15)));
        var req=new MockHttpServletRequest();
        req.addHeader("X-FC-Edge",config.edgeSecret());
        req.addHeader("X-FC-Request","preflight");
        req.addHeader("X-FC-Method","PUT");
        req.addHeader("X-FC-Site","test");
        req.addHeader("X-FC-Upload",upload.uploadId());
        req.addHeader("In-File-Sha256",hash);
        req.addHeader("X-FC-Type","image/png");
        req.addHeader("X-FC-Length","13");
        var permit=uploads.check(actor,req);
        assertEquals(end.toEpochMilli(),data.db.queryForObject("SELECT expires_at FROM file_ticket",Long.class));
        var late=new Transfers(new FileData(data.db,data.tx,data.json,Clock.fixed(end,ZoneOffset.UTC),data.spaces),config);
        assertThrows(FileFailure.class,()->late.consume(req,permit));
        assertThrows(FileFailure.class,()->uploads.check(actor,req));
        assertEquals(0,data.db.queryForObject("SELECT COUNT(*) FROM file_ticket",Integer.class));
    }


    private MockHttpServletRequest transferRequest() {
        var req=new MockHttpServletRequest("PUT","/");
        req.addHeader("X-FC-Request","edge");
        req.addHeader("X-FC-Method","PUT");
        req.addHeader("X-FC-Site","test");
        req.addHeader("X-FC-Edge",config.edgeSecret());
        return req;
    }

    private Transfers.Command putCommand(String upload) {
        return new Transfers.Command("PUT","test","actor",null,null,null,null,
                upload,64L<<20,"digest",Long.MAX_VALUE);
    }

    @Test void failedPutConsumptionReleasesOnlyTheClaimedGeneration() {
        var data=database();
        var tickets=new Transfers(data,config);
        var req=transferRequest();
        var ticket=tickets.issue(req,putCommand("upload"),Long.MAX_VALUE);
        req.addHeader("Range","bytes=0-1");
        assertThrows(FileFailure.class,()->tickets.consume(req,ticket));
        assertEquals(0,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));

        var next=tickets.issue(req,putCommand("upload"),Long.MAX_VALUE);
        req.removeHeader("Range");
        tickets.consume(req,next);
        assertThrows(FileFailure.class,()->tickets.consume(req,next));
        tickets.release(ticket);
        assertEquals(64,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
        tickets.release(next);
    }

    @Test void putDeadlineAtCommitReturnsSlotImmediately() {
        var data=database();
        var req=transferRequest();
        long now=clock.millis(),end=now+10000;
        var token=new Transfers(data,config).issue(req,putCommand("upload"),end);
        var delayed=mock(Clock.class);
        when(delayed.millis()).thenReturn(now,now,end);
        var consumer=new Transfers(new FileData(data.db,data.tx,data.json,delayed,data.spaces),config);
        assertThrows(FileFailure.class,()->consumer.consume(req,token));
        assertEquals(0,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
    }

    @Test void activePutAndValidationShareCapacityAcrossReplicasAndFenceStaleRelease() {
        var data=database();
        var req=transferRequest();
        var time=mock(Clock.class);
        long start=clock.millis();
        when(time.millis()).thenReturn(start);
        var shared=new FileData(data.db,data.tx,data.json,time,data.spaces);
        var first=new Transfers(shared,config);
        var second=new Transfers(shared,config);
        var token=first.issue(req,putCommand("slow"),Long.MAX_VALUE);
        try (var slow=second.receiving(req,token); var validation=first.validation("other",64L<<20)) {
            when(time.millis()).thenReturn(start+90_000);
            slow.renew();
            validation.renew();
            when(time.millis()).thenReturn(start+145_000);
            first.expire();
            slow.check();
            assertEquals(429,assertThrows(FileFailure.class,()->first.issue(req,putCommand("third"),Long.MAX_VALUE)).status);
            assertEquals(429,assertThrows(FileFailure.class,()->second.validation("fourth",1)).status);
            assertThrows(FileFailure.class,()->first.receiving(req,token));
            assertEquals(128,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
            when(time.millis()).thenReturn(start+211_000);
            String replacement=first.issue(req,putCommand("slow"),Long.MAX_VALUE);
            slow.renew();
            assertThrows(FileFailure.class,slow::check);
            slow.close();
            try (var fresh=first.receiving(req,replacement)) {
                fresh.check();
                assertEquals(64,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot WHERE expires_at>?",Integer.class,time.millis()));
            }
        } finally {
            first.stopHeartbeats();
            second.stopHeartbeats();
        }
        assertEquals(0,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
    }

    @Test void expiredPreflightAndAbortedReceiveDoNotStrandCapacity() {
        var data=database();
        var req=transferRequest();
        var tickets=new Transfers(data,config);
        var token=tickets.issue(req,putCommand("abort"),Long.MAX_VALUE);
        try {
            assertThrows(java.io.EOFException.class,()->{
                try (var lease=tickets.receiving(req,token)) {
                    lease.check();
                    throw new java.io.EOFException();
                }
            });
            assertEquals(0,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
            for (int i=0;i<8;i++) tickets.validation("reserved-"+i,1);
            assertEquals(429,assertThrows(FileFailure.class,()->tickets.validation("extra",1)).status);
            data.db.update("UPDATE file_put_slot SET expires_at=1");
            tickets.expire();
            assertEquals(0,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
        } finally { tickets.stopHeartbeats(); }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="FC1_SLOW_LEASE",matches="1")
    void liveHeartbeatProtectsSlowBodyBeyondTwoMinutes() throws Exception {
        var data=database();
        var issuer=new Transfers(data,config);
        var consumer=new Transfers(data,config);
        var storage=mock(S3Client.class);
        when(storage.bucketExists(config.bucket())).thenReturn(true);
        var uploads=new Uploads(sources,data,config,storage,consumer,mock(Thumbnails.class));
        byte[] bytes=png();
        var row=start(data,uploads,bytes);
        var cmd=new Transfers.Command("PUT","test",FileBindings.hash(row.actor()),null,null,null,null,
                row.id(),bytes.length,row.input().sha256(),Long.MAX_VALUE);
        var req=spy(transferRequest());
        req.setContentType(row.input().contentType());
        req.setContent(bytes);
        req.addHeader("In-File-Sha256",cmd.digest());
        var token=issuer.issue(req,cmd,Long.MAX_VALUE);
        var localhost=java.net.InetAddress.getLoopbackAddress();
        try (var listener=new java.net.ServerSocket(0,1,localhost);
             var writer=new java.net.Socket(localhost,listener.getLocalPort());
             var reader=listener.accept();
             var pool=Executors.newSingleThreadExecutor();
             var other=issuer.validation("validation",64L<<20)) {
            reader.setSoTimeout(10000);
            doReturn(new org.springframework.mock.web.DelegatingServletInputStream(reader.getInputStream())).when(req).getInputStream();
            var future=pool.submit(()->{
                try (var lease=consumer.receiving(req,token)) { return uploads.receive(lease,req); }
            });
            try {
                for (int i=0;i<25;i++) {
                    writer.getOutputStream().write(bytes[i]);
                    Thread.sleep(5000);
                    other.check();
                    assertFalse(future.isDone());
                }
                issuer.expire();
                assertEquals(429,assertThrows(FileFailure.class,()->issuer.issue(req,putCommand("excess"),Long.MAX_VALUE)).status);
                writer.getOutputStream().write(bytes,25,bytes.length-25);
            } finally { writer.shutdownOutput(); }
            assertNotNull(future.get(5,TimeUnit.SECONDS));
            assertEquals("RECEIVED",data.get(row.id(),actor).state());
        } finally {
            issuer.stopHeartbeats();
            consumer.stopHeartbeats();
        }
        assertEquals(0,data.db.queryForObject("SELECT SUM(units) FROM file_put_slot",Integer.class));
    }
}
