package com.ingot.framework.file;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.*;
import com.ingot.cloud.file.api.FileAccessProvider;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.commons.constants.HeaderConstants;

/**
 * <p>按注册来源向固定内网地址委托当前身份，禁止重定向及无身份重试。接收端从在线认证重新构造 Actor。</p>
 * @author jy
 * @since 1.0.0
 */
public final class RemoteFileSource implements FileAccessProvider,AutoCloseable {
    private final String source;
    private final URI origin;
    private final FileClient signer;
    private final Supplier<Identity> identity;
    private final ObjectMapper json;
    private final HttpClient http;

    /** 由资源服务的认证上下文提供，不进入命令、事件或日志。 */
    public record Identity(Actor actor,String bearer) {
        public Identity {
            if (actor==null || bearer==null || !bearer.matches("Bearer [^\\s]+")) throw new SecurityException();
        }
        /** 签名同时绑定已认证主体及本次委托凭证。 */
        public String binding() { return actor.key()+"/"+FileBindings.hash(bearer); }
        @Override public String toString() { return "Identity[redacted]"; }
    }

    /** origin 只允许服务端配置，明文仅限本机隔离验收。 */
    public RemoteFileSource(String source,URI origin,FileClient signer,Supplier<Identity> identity,ObjectMapper json) {
        this(source,origin,signer,identity,json,null);
    }

    public RemoteFileSource(String source,URI origin,FileClient signer,Supplier<Identity> identity,ObjectMapper json,
                            javax.net.ssl.SSLContext tls) {
        var builder=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).followRedirects(HttpClient.Redirect.NEVER);
        if (tls!=null) {
            if (!"https".equals(origin.getScheme())) throw new IllegalArgumentException("文件受信来源必须使用 HTTPS");
            builder.sslContext(tls);
        }
        http=builder.build();
        if (origin.getHost()==null || origin.getUserInfo()!=null || !origin.getPath().isEmpty()
                || origin.getRawQuery()!=null || origin.getFragment()!=null ||
                !("https".equals(origin.getScheme()) || "http".equals(origin.getScheme()) && "127.0.0.1".equals(origin.getHost())))
            throw new IllegalArgumentException("来源地址无效");
        this.source=source;
        this.origin=origin;
        this.signer=signer;
        this.identity=identity;
        this.json=json;
    }
    @Override public String source() { return source; }

    /** 来源通信异常不能当作用户被禁用。 */
    public SourceImages.AppStatus appStatus(Actor actor) {
        if (!"member".equals(source) || !"APP".equals(actor.domain())) throw new SecurityException();
        var value=post(actor,"app/status",Map.of());
        if (!source.equals(value.path("source").textValue()) || !actor.key().equals(value.path("actorKey").textValue()))
            throw new SecurityException();
        return SourceImages.AppStatus.valueOf(value.required("status").textValue());
    }

    @Override public Grant check(Actor actor,UploadInput input) {
        JsonNode value=post(actor,"uploads/check",input);
        if (!source.equals(value.path("source").textValue()) || !actor.key().equals(value.path("actorKey").textValue()))
            throw new SecurityException();
        return new Grant(value.required("ownerKey").textValue(),value.required("resource").textValue(),
                value.required("field").textValue(),value.path("resourceTenantId").textValue(),
                value.required("limits").required("maxBytes").asLong(),
                value.hasNonNull("expiresAt")?java.time.Instant.parse(value.get("expiresAt").textValue()):null);
    }

    @Override public String register(Actor actor,Registration value) {
        return status(post(actor,"uploads/register",value),value.uploadId());
    }
    @Override public String resolve(String operation,String id,String intent) {
        return status(post(identity.get().actor(),"uploads/resolve",Map.of(
                "operationId",operation,"uploadId",id,"intent",intent)),id);
    }
    private String status(JsonNode reply,String id) {
        if (!id.equals(reply.required("uploadId").textValue())) throw new SecurityException();
        return Objects.requireNonNull(reply.required("state").textValue());
    }
    @Override public List<Decision> access(Actor actor,String action,String variant,List<Item> items,long remainingMillis) {
        var reply=post(actor,"access/batch",Map.of("requestId",UUID.randomUUID().toString(),
                "action",action,"variant",variant,"items",items),remainingMillis);
        var results=List.of(json.convertValue(reply.required("items"),Decision[].class));
        if (results.stream().anyMatch(d->"ALLOW".equals(d.decision()) && d.until()==null))
            throw new IllegalStateException("缺少来源授权截止");
        return results;
    }
    @Override public List<Scope> metadata(Actor actor,String resource,String action,Set<String> tenants) {
        return scopes(actor,List.of(resource),action,tenants);
    }
    /** 同一来源、动作和组织集合只委托一次。 */
    public List<Scope> scopes(Actor actor,List<String> resources,String action,Set<String> tenants) {
        Map<String,Object> body=new HashMap<>();
        body.put("requestId",UUID.randomUUID().toString());
        body.put("resources",resources);
        body.put("action",action);
        if (tenants!=null) body.put("tenantIds",tenants);
        var reply=post(actor,"metadata/scope",body);
        var rules=List.of(json.convertValue(reply.required("rules"),Scope[].class));
        if (rules.stream().anyMatch(r->r.until()==null)) throw new IllegalStateException("缺少元数据范围截止");
        return rules;
    }

    /** 仅向预置 IAM 地址委托平台身份。 */
    public List<com.ingot.cloud.file.api.FileManagement.Result> management(Actor actor,com.ingot.cloud.file.api.FileManagement.Check check) {
        if (!"iam".equals(source) || !"PLATFORM".equals(actor.domain())) throw new SecurityException();
        var reply=post(actor,"management/check",check);
        var results=List.of(json.convertValue(reply.required("items"),com.ingot.cloud.file.api.FileManagement.Result[].class));
        if (results.stream().anyMatch(r->r.until()==null)) throw new IllegalStateException("缺少平台授权截止");
        return results;
    }

    /** 仅以受限系统身份查引用，不携带最终用户的令牌。 */
    public JsonNode references(Object body) {
        return post(null,"references/check",body,1500);
    }

    private JsonNode post(Actor actor,String endpoint,Object input) {
        return post(actor,endpoint,input,1500);
    }

    private JsonNode post(Actor actor,String endpoint,Object input,long remainingMillis) {
        if (remainingMillis<=0) throw new IllegalStateException("授权超时");
        boolean cleanup=actor==null && "references/check".equals(endpoint);
        var subject=cleanup?null:identity.get();
        if (!cleanup && !actor.equals(subject.actor())) throw new SecurityException();
        String path="/inner/file/v1/"+endpoint;
        try {
            byte[] body=json.writeValueAsBytes(input);
            var proof=cleanup?signer.cleanup().sign(path,body,""):signer.sign(path,body,subject.binding());
            var builder=HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofMillis(Math.min(1500,remainingMillis)))
                    .headers("Content-Type","application/json",
                            "X-FC-Caller",proof.caller(),"X-FC-Time",Long.toString(proof.timestamp()),
                            "X-FC-Nonce",proof.nonce(),"X-FC-Signature",proof.signature());
            // 来源 JWT 校验需要组织头。只取本次已验签、已在线核对且纳入委托摘要的身份。
            if (!cleanup) builder.header("Authorization",subject.bearer());
            if (!cleanup && actor.tenant()!=null && !"PLATFORM".equals(actor.domain()))
                builder.header(HeaderConstants.TENANT,actor.tenant());
            var request=builder.POST(HttpRequest.BodyPublishers.ofByteArray(body));
            var response=com.ingot.framework.commons.model.bff.FileWork.send(http,request,Math.min(1500,remainingMillis));
            if (response.statusCode()==429 && response.headers().firstValue("X-FC-Error").filter("FileThrottled"::equals).isPresent())
                throw new Rejected(429);
            if (response.statusCode()==409) throw new Rejected(409);
            if (response.statusCode()!=200) throw new IllegalStateException("来源身份或调用不可用");
            var reply=json.readTree(response.body());
            if (!cleanup && reply.size()==2 && "ActionDenied".equals(reply.path("code").textValue())
                    && reply.path("success").isBoolean() && !reply.get("success").booleanValue())
                throw new Rejected(403);
            if (!"S0200".equals(reply.required("code").textValue()) || !reply.hasNonNull("data")
                    || reply.has("success") && !Boolean.TRUE.equals(reply.get("success").booleanValue()))
                throw new IllegalStateException("来源响应不完整");
            return reply.get("data");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("来源调用中断");
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("来源调用失败");
        }
    }
    /** 仅传播状态，不泄露对端响应体、令牌或地址。 */
    public static final class Rejected extends RuntimeException {
        private final int status;
        Rejected(int status) { this.status=status; }
        public int status() { return status; }
    }
    @Override public void close() { http.close(); }
}
