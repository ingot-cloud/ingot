package com.ingot.framework.file;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import com.ingot.framework.commons.model.bff.FileWork;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.*;
import static com.ingot.framework.file.ImageWriteAdvice.Problem;

/**
 * <p>IAM、Member 各自从业务库登记凭证、裁决查单并重投事务事件。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@EnableScheduling
@Import(com.ingot.framework.security.file.FileReceiver.class)
@ConditionalOnProperty(name="ingot.file.source.enabled",havingValue="true")
public class SourceFiles implements AutoCloseable {
    final FileBindings bindings;
    public FileBindings bindings() { return bindings; }
    public URI origin() { return endpoint.resolve("/"); }
    final FileClient intent;
    final SourceImages access;
    private final JdbcTemplate db;
    private final FileClient events, verifier;
    private final ObjectMapper json;
    private final URI endpoint;
    private final URI replica;
    private final HttpClient http;

    /** 单实例来源，沿用已有的事件地址。 */
    public SourceFiles(SourceImages access, JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper mapper,
            URI origin, String intentKey, String eventKey, String requestKey) {
        this(access, db, manager, mapper, origin, intentKey, eventKey, requestKey, "");
    }

    /** 第二地址只供已提交的发件箱事件在后续轮次使用。 */
    @Autowired
    public SourceFiles(SourceImages access, JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper mapper,
            @Value("${ingot.file.source.origin}") URI origin,
            @Value("${ingot.file.source.intent-key}") String intentKey,
            @Value("${ingot.file.source.event-key}") String eventKey,
            @Value("${ingot.file.source.request-key}") String requestKey,
            @Value("${ingot.file.source.event-replica:}") String eventReplica) {
        this.db=db;
        snapshot=new org.springframework.transaction.support.TransactionTemplate(manager);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.access=access;
        json=mapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        String source=access.source();
        Clock clock=Clock.systemUTC();
        if (origin.getHost()==null || origin.getUserInfo()!=null || !origin.getPath().isEmpty()
                || origin.getRawQuery()!=null || origin.getFragment()!=null ||
                !("https".equals(origin.getScheme()) || "http".equals(origin.getScheme()) && "127.0.0.1".equals(origin.getHost())))
            throw new IllegalArgumentException("File 服务地址无效");
        endpoint=origin.resolve(FileClient.EVENTS);
        replica=eventReplica(origin, eventReplica);
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
                .followRedirects(HttpClient.Redirect.NEVER);
        // 部署清单中的两个私网服务名必须经站点 DNS 直连，不向系统代理转发来源事件。
        if (origin.equals(FILE_SERVICE)) client.proxy(HttpClient.Builder.NO_PROXY);
        http = client.build();
        Set.of(intentKey,requestKey,eventKey);
        var decoder=Base64.getDecoder();
        events=new FileClient(source,"file",decoder.decode(eventKey),clock);
        intent=new FileClient(source,"intent",decoder.decode(intentKey),clock);
        verifier=new FileClient("file",source,decoder.decode(requestKey),clock);
        var rules=new HashMap<String,FileBindings.BindingRule>();
        for (var p:ImageUploadPurpose.values()) {
            var use=ImageUse.of(p);
            if (source.equals(use.source())) rules.put(use.code(),use.rule());
        }
        if ("iam".equals(source)) rules.put(Artifact.PURPOSE,new FileBindings.BindingRule("iam",Artifact.RESOURCE,"artifact",true,null));
        bindings=new FileBindings(db,manager,json,clock,rules);
    }

    @GetMapping("/v1/file-operations/{id}")
    public ResponseEntity<?> operation(@PathVariable("id") String id) {
        Actor actor=FileActor.current();
        if (!ImageCommand.validId(id)) throw new Problem(404,"ObjectNotFound");
        var records=db.query("SELECT purpose,target_id FROM fw_file_source_request WHERE actor_hash=? AND request_id=?",
                (r,n)->new String[]{r.getString(1),r.getString(2)}, FileBindings.hash(actor.key()),id);
        if (records.isEmpty()) throw new Problem(404,"ObjectNotFound");
        var row=records.getFirst();
        if (Artifact.PURPOSE.equals(row[0])) throw new Problem(404,"ObjectNotFound");
        var use=ImageUse.of(ImageUploadPurpose.getEnum(row[0]));
        var state=bindings.operation(id,actor.key());
        try { access.requireOperation(use,row[1],state); }
        catch (com.ingot.framework.commons.error.BizException denied) { checkAvailability(denied); throw new Problem(404,"ObjectNotFound"); }
        var data=new LinkedHashMap<String,Object>();
        data.put("requestId",id);
        data.put("state",state.state());
        // 创建时的写资格不能证明现在可读新对象，允许只返回状态。
        if (state.id()!=null && state.id().equals(row[1])) data.put("result",Map.of("id",state.id()));
        return ok(data);
    }

    /** 只核对来源的持久水位。调用者无权用该通道登记或解绑。 */
    @com.ingot.framework.security.config.annotation.web.configuration.Permit
    @PostMapping(FileClient.REFERENCES)
    public ResponseEntity<?> references(@RequestBody byte[] payload,@RequestHeader("X-FC-Caller") String caller,
            @RequestHeader("X-FC-Time") long time,@RequestHeader("X-FC-Nonce") String nonce,
            @RequestHeader("X-FC-Signature") String signature) throws IOException {
        if (payload.length>65536 || !verifier.cleanup().verify(new FileClient.Proof(caller,time,nonce,signature),
                FileClient.REFERENCES,payload,"",this::claim)) throw new Problem(403,"ActionDenied");
        var request=json.readTree(payload);
        String file=request.required("fileId").textValue();
        if (!ImageCommand.validId(file)) throw new Problem(400,"InvalidArgument");
        if (request.has("expireUploadId")) {
            String id=request.required("expireUploadId").textValue();
            if (!ImageCommand.validId(id)) throw new Problem(400,"InvalidArgument");
            return ok(Map.of("uploadId",id,"state",bindings.resolve(id,"EXPIRE")));
        }
        return snapshot.execute(status->inspect(file,request));
    }

    private final org.springframework.transaction.support.TransactionTemplate snapshot;
    private ResponseEntity<?> inspect(String file,JsonNode request) {
        var refs=db.query("SELECT * FROM fw_file_reference WHERE file_id=?",(r,n)->Map.of(
                "key",read(r.getString("business_key")),"refId",r.getString("ref_id"),"generation",r.getLong("generation")),file);
        var watermarks=new ArrayList<Object>();
        var pending=new ArrayList<String>();
        boolean unknown=false;
        var operations=new LinkedHashSet<String>();
        var ids=new LinkedHashSet<>(db.queryForList("SELECT upload_id FROM fw_file_binding WHERE file_id=?",String.class,file));
        for (var value:request.required("reservationIds")) ids.add(value.textValue());
        for (String id:ids) {
            var states=db.queryForList("SELECT state FROM fw_file_binding WHERE upload_id=? AND (file_id=? OR file_id IS NULL)",String.class,id,file);
            boolean cancelled=request.hasNonNull("artifact") && access.artifactTerminal(id,request.get("artifact"));
            if (request.hasNonNull("artifact") && !cancelled) unknown=true;
            if (!cancelled && (states.isEmpty() || !Set.of("BOUND","CANCELLED","EXPIRED").contains(states.getFirst())))
                pending.add(id);
            operations.addAll(db.queryForList("""
                SELECT o.request_id FROM fw_file_source_request r JOIN fw_file_operation o
                ON r.actor_hash=o.actor_hash AND r.request_id=o.request_id WHERE r.upload_id=? AND o.state='PENDING'
                """,String.class,id));
        }
        for (var item:request.required("knownRefs")) {
            var key=json.convertValue(item.required("key"),Key.class);
            if (!access.source().equals(key.source())) throw new Problem(403,"ActionDenied");
            String hash;
            // 以来源的规范序列化重建键，忽略外部字段顺序。
            try { hash=FileBindings.hash(json.writeValueAsString(key)); }
            catch (IOException invalid) { throw new Problem(400,"InvalidArgument"); }
            operations.addAll(db.queryForList("SELECT event_id FROM fw_file_outbox WHERE key_hash=? AND acknowledged IS NULL LIMIT 51",String.class,hash));
            var rows=db.queryForList("SELECT generation,confirmed_generation FROM fw_file_reference WHERE key_hash=?",hash);
            if (rows.size()!=1 || !rows.getFirst().get("generation").equals(rows.getFirst().get("confirmed_generation"))) {
                unknown=true;
                continue;
            }
            watermarks.add(Map.of("key",key,"generation",rows.getFirst().get("generation")));
        }
        return ok(Map.of("state",!refs.isEmpty()?"IN_USE":unknown || !pending.isEmpty() || !operations.isEmpty()?"UNKNOWN":"FREE",
                "refs",refs,"watermarks",watermarks,"pendingUploadIds",pending,"pendingOperationIds",operations,
                "checkedAt",Instant.now()));
    }

    @PostMapping({"/inner/file/v1/app/status","/inner/file/v1/uploads/check","/inner/file/v1/uploads/register",
                  "/inner/file/v1/uploads/resolve","/inner/file/v1/access/batch",
                  "/inner/file/v1/management/check","/inner/file/v1/metadata/scope"})
    public ResponseEntity<?> delegate(HttpServletRequest request,@RequestBody byte[] payload,
            @RequestHeader("X-FC-Caller") String caller,@RequestHeader("X-FC-Time") long time,
            @RequestHeader("X-FC-Nonce") String nonce,@RequestHeader("X-FC-Signature") String signature) throws IOException {
        Actor actor=FileActor.current();
        var identity=new RemoteFileSource.Identity(actor,request.getHeader("Authorization"));
        String path=request.getRequestURI().substring(request.getContextPath().length());
        if (payload.length>65536 || !verifier.verify(new FileClient.Proof(caller,time,nonce,signature),
                path,payload,identity.binding(),this::claim)) throw new Problem(403,"ActionDenied");
        // 只有验签、防重放和主体校验已经完成的业务拒绝才能表达为用户无权。
        try {
            return authorized(actor,path,json.readTree(payload));
        } catch (RuntimeException failure) {
            if (FileWork.throttled()) {
                return ResponseEntity.status(429).header("Retry-After", "2").header("Cache-Control", "no-store")
                        .header("X-FC-Error", "FileThrottled").build();
            }
            if (!(failure instanceof Problem denied) || denied.status!=403
                    || !"ActionDenied".equals(denied.getMessage())) throw failure;
            return ResponseEntity.ok().header("Cache-Control","no-store")
                    .body(Map.of("code","ActionDenied","success",false));
        }
    }

    private ResponseEntity<?> authorized(Actor actor,String path,JsonNode body) throws IOException {
        if (path.endsWith("/app/status")) {
            if (!"member".equals(access.source()) || !"APP".equals(actor.domain())
                    || !body.isObject() || !body.isEmpty()) throw new Problem(403,"ActionDenied");
            return ok(Map.of("source",access.source(),"actorKey",actor.key(),"status",access.appStatus().name()));
        }
        if (path.endsWith("/management/check") || path.endsWith("/metadata/scope")) {
            if (!"PLATFORM".equals(actor.domain())) throw new Problem(403,"ActionDenied");
            if (path.endsWith("/management/check")) {
                if (!"iam".equals(access.source())) throw new Problem(403,"ActionDenied");
                return ok(Map.of("items",access.management(json.treeToValue(body,com.ingot.cloud.file.api.FileManagement.Check.class))));
            }
            String action=body.required("action").asText();
            if (!Set.of("LIST","DETAIL","REFERENCES","AUDIT","CONFIGURE","DISABLE","ENABLE","DELETE",
                    "RESTORE","PURGE","PUBLISH","UNPUBLISH").contains(action)) throw new Problem(403,"ActionDenied");
            var resources=body.has("resources")?List.of(json.treeToValue(body.get("resources"),String[].class))
                    :List.of(body.required("resource").asText());
            if (resources.isEmpty() || resources.size()>16) throw new Problem(400,"InvalidArgument");
            var rules=new ArrayList<com.ingot.cloud.file.api.FileProtocol.Scope>();
            Set<String> tenants=body.hasNonNull("tenantIds")?Set.of(json.treeToValue(body.get("tenantIds"),String[].class)):null;
            for (String resource:resources) {
                try { rules.addAll(access.metadata(resource,action,tenants)); }
                catch (com.ingot.framework.commons.error.BizException denied) { checkAvailability(denied); }
            }
            return ok(Map.of("rules",rules));
        }
        if (path.endsWith("/batch")) return ok(Map.of("items",decide(actor,body)));
        String id=body.path("uploadId").asText();
        if (path.endsWith("/resolve")) {
            if (!ImageCommand.validId(id)) throw new Problem(400,"InvalidArgument");
            return ok(Map.of("uploadId",id,"state",bindings.resolve(id,body.required("intent").asText())));
        }
        ImageUse use=ImageUse.of(ImageUploadPurpose.getEnum(body.required("purpose").asText()));
        String target=body.path("targetId").textValue();
        if (!access.source().equals(use.source()) || !actor.domain().equals(use.domain())
                || use.targeted()!=(target!=null)) throw new Problem(403,"ActionDenied");
        java.time.Instant until=null;
        try {
            if (path.endsWith("/register")) access.requireWrite(use,target);
            else until=access.checkUpload(use,target);
        }
        catch (com.ingot.framework.commons.error.BizException denied) { checkAvailability(denied); throw new Problem(403,"ActionDenied"); }
        Grant grant=use.grant(actor,target);
        if (path.endsWith("/register")) {
            var registration=json.treeToValue(body,Registration.class);
            if (!ImageCommand.validId(id) || !actor.key().equals(registration.actorKey())
                    || !grant.ownerKey().equals(registration.ownerKey())
                    || !Objects.equals(grant.resourceTenantId(),registration.resourceTenantId()))
                throw new Problem(403,"ActionDenied");
            return ok(Map.of("uploadId",id,"state",bindings.register(registration)));
        }
        var result=new LinkedHashMap<String,Object>();
        result.put("source",access.source());
        result.put("actorKey",actor.key());
        result.put("ownerKey",grant.ownerKey());
        result.put("resource",grant.resource());
        result.put("field",grant.field());
        result.put("resourceTenantId",grant.resourceTenantId());
        if (until==null || !until.isAfter(java.time.Instant.now())) throw new Problem(503,"AuthorizationUnavailable");
        result.put("expiresAt",until.toString());
        result.put("limits",Map.of("maxBytes",grant.maxBytes()));
        return ok(result);
    }

    private List<Decision> decide(Actor actor,JsonNode body) {
        List<Item> items=List.of(json.convertValue(body.required("items"),Item[].class));
        boolean management="PLATFORM".equals(actor.domain())
                && Set.of("MANAGE_PREVIEW","MANAGE_DOWNLOAD").contains(body.path("action").asText())
                && Set.of("SMALL","MEDIUM","LARGE","ORIGINAL").contains(body.path("variant").asText());
        boolean download="DOWNLOAD".equals(body.path("action").asText()) && "ORIGINAL".equals(body.path("variant").asText())
                && items.size()==1 && Artifact.RESOURCE.equals(items.getFirst().resource());
        if (items.isEmpty() || items.size()>50 || items.stream().map(Item::refId).distinct().count()!=items.size()
                || !management && !download && (!"THUMBNAIL".equals(body.path("action").asText())
                || !Set.of("SMALL","MEDIUM","LARGE").contains(body.path("variant").asText())))
            throw new Problem(400,"InvalidArgument");
        // 防重放写入已经提交。IAM 的引用、实际头像和权限必须来自同一主库快照。
        // Member 还会远程核对 IAM，不能在等待远端时占用本地快照连接。
        try {
            if ("iam".equals(access.source())) {
                return snapshot.execute(status -> decideCurrent(actor,items,management,download));
            }
            return decideCurrent(actor,items,management,download);
        } catch (com.ingot.framework.commons.error.BizException denied) {
            // 在事务退出后映射明确拒绝，避免吞掉参与事务标记的回滚。
            checkAvailability(denied);
            return items.stream().map(item -> new Decision(item.refId(),"DENY",null)).toList();
        }
    }

    private List<Decision> decideCurrent(Actor actor,List<Item> items,boolean management,boolean download) {
        String marks=String.join(",",Collections.nCopies(items.size(),"?"));
        Set<Item> live=new HashSet<>(db.query("SELECT * FROM fw_file_reference WHERE ref_id IN ("+marks+")",(r,n)->{
            Key k=json.convertValue(read(r.getString("business_key")),Key.class);
            return new Item(r.getString("ref_id"),r.getString("file_id"),k.resource(),k.resourceTenantId(),
                    k.targetId(),k.field(),r.getLong("generation"));
        },items.stream().map(Item::refId).toArray()));
        var matches=items.stream().filter(live::contains).toList();
        SourceImages.Read allowed=matches.isEmpty() ? null : access.read(actor,matches,management,download);
        List<Decision> result=new ArrayList<>();
        for (Item i:items) {
            boolean ok=allowed!=null && live.contains(i) && allowed.refs().contains(i.refId());
            result.add(new Decision(i.refId(),ok?"ALLOW":"DENY",ok?allowed.until():null));
        }
        return result;
    }

    private static void checkAvailability(com.ingot.framework.commons.error.BizException failure) {
        if (com.ingot.framework.commons.model.iam.IamReasonCode.AUTHORIZATION_UNAVAILABLE.getCode().equals(failure.getCode()))
            throw new Problem(503,"AuthorizationUnavailable");
    }

    public boolean claim(String key,Long expires) {
        try { return db.update("INSERT INTO fw_file_nonce VALUES(?,?)",key,expires)==1; }
        catch (DuplicateKeyException replay) { return false; }
    }

    private JsonNode read(String value) {
        try { return json.readTree(value); }
        catch (IOException invalid) { throw new IllegalStateException(invalid); }
    }

    @Scheduled(fixedDelayString="${ingot.file.source.interval-ms:1000}")
    public void deliver() {
        long now=System.currentTimeMillis();
        db.update("DELETE FROM fw_file_nonce WHERE expires_at<?",now);
        db.update("UPDATE fw_file_operation SET state='FAILED',lease_version=lease_version+1,changed_at=? "
                +"WHERE state='PENDING' AND lease_until<=?",now,now);
        bindings.deliverByAttempt(this::send);
    }

    /** 长期未确认的事件继续用原号重投。仅输出聚合数，便于区分瞬时失败和积压。 */
    @Scheduled(fixedDelay=60000)
    public void reportBacklog() {
        long pending=db.queryForObject("SELECT COUNT(*) FROM fw_file_outbox WHERE acknowledged IS NULL AND attempts>=5",Long.class);
        if (pending>0) org.slf4j.LoggerFactory.getLogger(SourceFiles.class)
                .warn("文件引用事件连续五次未获确认，待核对数量={}",pending);
    }

    private static final URI FILE_SERVICE = URI.create("https://ingot-file:5500");
    private static final URI FILE_REPLICA = URI.create("https://ingot-file-2:5500");

    static URI eventReplica(URI origin, String configured) {
        if (configured.isEmpty()) return origin.resolve(FileClient.EVENTS);
        URI target = URI.create(configured);
        if (!origin.equals(FILE_SERVICE) || !target.equals(FILE_REPLICA)) {
            throw new IllegalArgumentException("File 事件副本地址无效");
        }
        return target.resolve(FileClient.EVENTS);
    }

    private Receipt send(Event event, int previousAttempts) {
        try {
            byte[] body=json.writeValueAsBytes(event);
            var proof=events.sign(FileClient.EVENTS,body,"");
            URI target = previousAttempts % 2 == 0 ? endpoint : replica;
            var request=HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(2))
                    .headers("Content-Type","application/json","X-FC-Caller",proof.caller(),
                            "X-FC-Time",Long.toString(proof.timestamp()),"X-FC-Nonce",proof.nonce(),
                            "X-FC-Signature",proof.signature()).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofString());
            if (response.statusCode()!=200) return null;
            var reply=read(response.body());
            return "S0200".equals(reply.path("code").asText()) ? json.treeToValue(reply.required("data"),Receipt.class):null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException ex) { return null; }
    }

    private static ResponseEntity<?> ok(Object data) {
        return ResponseEntity.ok().header("Cache-Control","private, no-store")
                .body(Map.of("code","S0200","message","Success","data",data));
    }

    @Override public void close() { http.close(); }
}
