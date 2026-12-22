package com.ingot.cloud.file;

import java.nio.file.Path;
import java.time.Clock;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.*;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.iam.extension.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.ingot.framework.oss.common.S3Client;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * <p>隔离测试入口。只使用本机临时库与模拟业务身份，不加载任何站点配置。</p>
 * @author jy
 * @since 1.0.0
 */
@EnableWebMvc
@org.springframework.scheduling.annotation.EnableScheduling
@Import({FileData.class,FileSources.class,FileReads.class,Uploads.class,Thumbnails.class,Transfers.class,
        ReferenceInbox.class,FileEvents.class,FileController.class,IsolatedFileSite.Fixture.class})
class IsolatedFileSite implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer {
    @Override public void extendMessageConverters(List<org.springframework.http.converter.HttpMessageConverter<?>> converters) {
        converters.forEach(c->{
            if (c instanceof org.springframework.http.converter.json.MappingJackson2HttpMessageConverter jsonConverter)
                jsonConverter.setObjectMapper(json());
        });
    }

    private static final Actor ACTOR=new Actor("TENANT","43","1","2","USER","tenant-admin");
    private static final String PURPOSE="tenant-member-avatar-update";

    /** 使用专用端口启动，进程终止后由联调脚本销毁数据库。 */
    public static void main(String[] args) throws Exception {
        System.setProperty("ingot.file.enabled","true");
        var context=new AnnotationConfigWebApplicationContext();
        context.register(IsolatedFileSite.class);
        var server=new TomcatServletWebServerFactory(19414).getWebServer(servlet->{
            var dispatcher=servlet.addServlet("file",new DispatcherServlet(context));
            dispatcher.setLoadOnStartup(1);
            dispatcher.addMapping("/");
        });
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
    }
    /** 只替换指定派生键以模拟单对象超时，其余 GET 使用真实存储。 */
    static class IsolatedOrigin extends ThumbnailOrigin {
        volatile String delayed;
        IsolatedOrigin(S3Client storage,FileConfiguration.Settings settings){super(storage,settings);}
        @Override byte[] get(String path,int bytes,long timeout) throws Exception {
            if (path.equals(delayed)) {
                Thread.sleep(timeout);
                throw new java.util.concurrent.TimeoutException();
            }
            return super.get(path,bytes,timeout);
        }
    }
    @Bean IsolatedOrigin origin(S3Client storage,FileConfiguration.Settings settings){return new IsolatedOrigin(storage,settings);}
    @Bean FileConfiguration.Limits limits(){return new FileConfiguration.Limits(8,64,128,128,500,2000);}
    @Bean FileConfiguration.Spaces spaces(){return new FileConfiguration.Spaces(false,FileCapacity.MAX_BYTES,Map.of());}
    @Bean Clock fileClock(){return Clock.systemUTC();}
    @Bean ObjectMapper json(){return new ObjectMapper().findAndRegisterModules()
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);}
    @Bean FileConfiguration.Settings settings() {
        boolean rust="RUSTFS".equals(System.getenv("FC1_DRIVER"));
        return new FileConfiguration.Settings(rust?"RUSTFS":"MINIO","http://127.0.0.1:"+(rust?19411:19410),
                System.getenv("FC1_TEST_ACCESS"),System.getenv("FC1_TEST_KEY"),"us-east-1","fc1-test",System.getenv("FC1_EDGE_SECRET"));
    }
    @Bean S3Client storage(FileConfiguration.Settings s) throws Exception {
        S3Client storage=new FileConfiguration().privateStorage(s);
        ((org.springframework.beans.factory.InitializingBean)storage).afterPropertiesSet();
        if (!storage.bucketExists(s.bucket())) storage.createBucket(s.bucket());
        return storage;
    }
    @Bean JdbcTemplate db(){
        return new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://127.0.0.1:19412/fc1_p1?allowPublicKeyRetrieval=true&useSSL=false","root",System.getenv("FC1_TEST_KEY")));
    }
    @Bean org.springframework.transaction.support.TransactionTemplate tx(JdbcTemplate db){
        return new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
    }
    @Bean FileConfiguration.Identity identity(){
        return ()->{
            var req=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();
            if (!("Bearer "+System.getenv("FC1_MOCK_TOKEN")).equals(req.getHeader("Authorization")))
                throw new FileFailure(401,"IdentityInvalid");
            return ACTOR;
        };
    }
    @Bean FileEvents.Peer peer(Fixture fixture) {
        return new FileEvents.Peer(fixture.source(),fixture.client);
    }

    private static final String REJOIN="tenant-member-avatar-rejoin";
    private static final String RESOURCE="iam-tenant:member";
    @Bean RemoteFileSource remote(Fixture source,FileConfiguration.Identity identity,ObjectMapper json) {
        return new RemoteFileSource(source.instance,java.net.URI.create("http://127.0.0.1:19414"),source.delegate,
                ()->new RemoteFileSource.Identity(identity.current(),((ServletRequestAttributes)
                        RequestContextHolder.currentRequestAttributes()).getRequest().getHeader("Authorization")),json);
    }

    @Bean FileSources.Route route(RemoteFileSource remote,Fixture source){
        return new FileSources.Route(PURPOSE,"TENANT",true,RESOURCE,"avatar",remote,source.gate("update"),null);
    }
    @Bean FileSources.Route rejoin(RemoteFileSource remote,Fixture source){
        return new FileSources.Route(REJOIN,"TENANT",true,RESOURCE,"avatar",remote,source.gate("rejoin"),null);
    }
    @Bean FileSources.Read thumbnail(RemoteFileSource remote,Fixture source) { return source.read(remote,"THUMBNAIL"); }
    @Bean FileSources.Read preview(RemoteFileSource remote,Fixture source) { return source.read(remote,"PREVIEW"); }
    @Bean FileSources.Read download(RemoteFileSource remote,Fixture source) { return source.read(remote,"DOWNLOAD"); }

    /** 用真实 HTTP 委托到隔离来源，身份账本和精确操作快照为夹具。 */
    @RestController
    static class Fixture {
        final JdbcTemplate db;
        final FileBindings bindings;
        final FileClient client,delegate;
        final ObjectMapper mapper;
        final DataSourceTransactionManager manager;
        final AtomicInteger rpc=new AtomicInteger(),sql=new AtomicInteger(),items=new AtomicInteger(),evaluations=new AtomicInteger();
        final Set<String> nonce=java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile boolean revoked,partial,offline;
        final String instance = "isolation-" + UUID.randomUUID();
        final Thumbnails thumbnails;
        final FileData files;
        final IsolatedOrigin origin;
        final Clock clock;
        String source() { return instance; }

        Fixture(ObjectMapper json,Clock clock,Thumbnails thumbnails,FileData files,IsolatedOrigin origin) {
            this.origin=origin;
            this.clock=clock;
            this.thumbnails=thumbnails;
            this.files=files;
            mapper=json;
            byte[] secret=new byte[32];
            new java.security.SecureRandom().nextBytes(secret);
            client=new FileClient(instance,"file",secret,clock);
            new java.security.SecureRandom().nextBytes(secret);
            delegate=new FileClient("file",instance,secret,clock);
            var ds=new DriverManagerDataSource("jdbc:h2:mem:source;MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
            new ResourceDatabasePopulator(new ClassPathResource("file-binding.sql")).execute(ds);
            manager=new DataSourceTransactionManager(ds);
            db=new JdbcTemplate(ds);
            var rule=new FileBindings.BindingRule(instance,RESOURCE,"avatar",true,null);
            bindings=new FileBindings(db,manager,json,clock,Map.of(PURPOSE,rule,REJOIN,rule));
        }

        FileSources.Read read(RemoteFileSource remote,String action) {
            return new FileSources.Read("TENANT",RESOURCE,"avatar",action,remote,gate(action));
        }

        FileSources.Gate gate(String action) {
            return new FileSources.Fresh(request->{
                if (!request.fresh() || offline) throw new IllegalStateException();
                evaluations.incrementAndGet();
                var fields=Map.of("avatar",new FieldAccess(FieldVisibility.FULL,true));
                var decision=new ActionDecision(true,true,List.of(new ScopeCondition(true,null,null,null)),
                        new FieldPolicyDecision(fields,fields,List.of()));
                return new AuthorizationDecision(request.resource(),new AuthorizationContext(AuthorizationDomain.TENANT,
                        "43","1","2"),Map.of(action,decision),"1",clock.instant().plusSeconds(60));
            },new ResourceKey(AuthorizationDomain.TENANT,"iam-tenant","member"),action,clock);
        }

        @PostMapping({"/inner/file/v1/uploads/check","/inner/file/v1/uploads/register",
                "/inner/file/v1/uploads/resolve","/inner/file/v1/access/batch"})
        Object delegated(jakarta.servlet.http.HttpServletRequest request,@RequestBody byte[] body) throws Exception {
            var bearer=request.getHeader("Authorization");
            FileFailure.access(ACTOR.tenant().equals(request.getHeader("Tenant")));
            FileFailure.access(("Bearer "+System.getenv("FC1_MOCK_TOKEN")).equals(bearer));
            var proof=new FileClient.Proof(request.getHeader("X-FC-Caller"),Long.parseLong(request.getHeader("X-FC-Time")),
                    request.getHeader("X-FC-Nonce"),request.getHeader("X-FC-Signature"));
            var subject=new RemoteFileSource.Identity(ACTOR,bearer);
            String path=request.getRequestURI();
            FileFailure.access(delegate.verify(proof,path,body,subject.binding(),(key,expiry)->nonce.add(key)));
            var input=mapper.readTree(body);
            Object result=switch (path) {
                case "/inner/file/v1/uploads/check" -> {
                    var u=mapper.treeToValue(input,UploadInput.class);
                    FileFailure.access(Set.of(PURPOSE,REJOIN).contains(u.purpose()) && u.targetId().matches("1[0-9]{3}"));
                    yield Map.of("source",source(),"actorKey",ACTOR.key(),"ownerKey","org/43","resource",RESOURCE,
                            "field","avatar","resourceTenantId","43","limits",Map.of("maxBytes",5242880));
                }
                case "/inner/file/v1/uploads/register" -> {
                    var reg=mapper.treeToValue(input,Registration.class);
                    FileFailure.access(reg.actorKey().equals(ACTOR.key()) && "43".equals(reg.resourceTenantId()) &&
                            "org/43".equals(reg.ownerKey()) && reg.targetId().matches("1[0-9]{3}"));
                    yield Map.of("uploadId",reg.uploadId(),"state",bindings.register(reg));
                }
                case "/inner/file/v1/uploads/resolve" -> {
                    String id=input.required("uploadId").asText();
                    yield Map.of("uploadId",id,"state",bindings.resolve(id,input.required("intent").asText()));
                }
                default -> Map.of("items",access(input.required("action").asText(),
                        List.of(mapper.treeToValue(input.required("items"),Item[].class))));
            };
            return Map.of("code","S0200","message","Success","data",result);
        }

        List<Decision> access(String action,List<Item> batch) {
            FileFailure.access(Set.of("THUMBNAIL","PREVIEW","DOWNLOAD").contains(action));
            rpc.incrementAndGet();
            items.addAndGet(batch.size());
            var current=new HashSet<Item>();
            String marks=String.join(",",Collections.nCopies(batch.size(),"?"));
            sql.incrementAndGet();
            db.query("SELECT * FROM fw_file_reference WHERE ref_id IN ("+marks+")",
                    (org.springframework.jdbc.core.RowCallbackHandler)r->{
                        var key=files.decode(r.getString("business_key"),Key.class);
                        if (instance.equals(key.source()) && "43".equals(key.resourceTenantId()) &&
                                RESOURCE.equals(key.resource()) && "avatar".equals(key.field()))
                            current.add(new Item(r.getString("ref_id"),r.getString("file_id"),key.resource(),
                                    key.resourceTenantId(),key.targetId(),key.field(),r.getLong("generation")));
                    },batch.stream().map(Item::refId).toArray());
            return batch.stream().map(i->new Decision(i.refId(),!revoked && current.contains(i) &&
                    !(partial && Integer.parseInt(i.targetId())<=1006)?"ALLOW":"DENY",java.time.Instant.now().plusSeconds(30))).toList();
        }

        @PostMapping("/fixture/{id}")
        Object bind(@PathVariable String id, @RequestHeader("X-Test") String key) {
            FileFailure.access(key.equals(System.getenv("FC1_MOCK_TOKEN")));
            switch (id) {
                case "revoke": revoked=true; return Map.of();
                case "offline": offline=true; return Map.of();
                case "partial": partial=true; return Map.of();
                case "restore": origin.delayed=null; partial=false; revoked=false; offline=false; return Map.of();
                case "cold": thumbnails.evict(); return Map.of();
                case "stats": return Map.of("rpc",rpc.get(),"sql",sql.get(),"items",items.get(),
                        "evaluations",evaluations.get(),"storage",thumbnails.metrics(),
                        "ready",files.db.queryForObject("SELECT COUNT(*) FROM file_variant v JOIN file_upload u ON u.file_id=v.file_id WHERE v.variant='SMALL' AND v.bytes>0 AND u.source_id=?",Integer.class,instance));
                case "list": return db.query("SELECT business_key,ref_id FROM fw_file_reference WHERE ref_id IS NOT NULL",
                        (r,n)->Map.of("target",files.decode(r.getString(1),Key.class).targetId(),"refId",r.getString(2),"version","1"));
            }
            if (id.startsWith("slow-")) {
                String file=db.queryForObject("SELECT file_id FROM fw_file_reference WHERE ref_id=?",String.class,id.substring(5));
                origin.delayed="v1/"+file+"/SMALL.png";
                thumbnails.evict();
                return Map.of();
            }
            var declaration=files.get(id,ACTOR).input();
            String target=declaration.targetId();
            String op=UUID.randomUUID().toString();
            FileFailure.state(bindings.begin(op,ACTOR.key(),client.intent("POST","/fixture",ACTOR.key(),
                    id.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
            var event=new org.springframework.transaction.support.TransactionTemplate(manager).execute(s->
                    bindings.bind(op,1,ACTOR,new Key(source(),RESOURCE,"43",target,"avatar"),
                            "org/43",declaration.purpose(),target,id,"1"));
            int sent=bindings.deliver(e->{
                try {
                    byte[] payload=mapper.writeValueAsBytes(e);
                    String path=com.ingot.framework.file.FileClient.EVENTS;
                    var proof=client.sign(path,payload,"");
                    var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:19414"+path))
                            .headers("X-FC-Caller",source(),"X-FC-Time",Long.toString(proof.timestamp()),
                                    "X-FC-Nonce",proof.nonce(),"X-FC-Signature",proof.signature(),"Content-Type","application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(payload)).build();
                    try (var http=java.net.http.HttpClient.newHttpClient()) {
                        var result=http.send(request,java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                        return mapper.treeToValue(mapper.readTree(result.body()).required("data"),Receipt.class);
                    }
                } catch (Exception unavailable) { throw new IllegalStateException(unavailable); }
            });
            FileFailure.state(sent==1);
            return Map.of("refId",event.current().refId(),"version","1");
        }
    }
}
