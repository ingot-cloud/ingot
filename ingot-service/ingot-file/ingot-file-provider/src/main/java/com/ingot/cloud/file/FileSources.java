package com.ingot.cloud.file;

import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;

import com.ingot.cloud.file.api.FileAccessProvider;
import com.ingot.framework.file.FileBindings;
import com.ingot.framework.authorization.AuthorizationClient;
import com.ingot.framework.commons.model.iam.extension.AuthorizationRequest;
import com.ingot.framework.commons.model.iam.extension.ResourceKey;
import com.ingot.cloud.file.api.FileProtocol.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * <p>显式应用来源注册。P1 没有业务接入时拒绝所有未登记的目的。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@ConditionalOnProperty(name="ingot.file.enabled", havingValue="true")
final class FileSources {
    /** 每次请求重新求值。业务来源仍须对真实对象范围与字段逐项判定。 */
    interface Gate {
        java.time.Instant check(Actor actor);
    }

    /** 资源和精确动作由注册方提供，拒绝失效、缺字段或身份不匹配的授权快照。 */
    record Fresh(AuthorizationClient client,ResourceKey key,String action,Clock clock) implements Gate {
        public java.time.Instant check(Actor actor) {
            FileFailure.access(key.domain().name().equals(actor.domain()));
            var result=call(()->client.evaluate(new AuthorizationRequest(key,List.of(action),true)));
            if (result==null || !key.equals(result.resource()) || result.context()==null
                    || !result.actions().containsKey(action)
                    || result.expiresAt()!=null && !result.expiresAt().isAfter(clock.instant())) throw FileFailure.unavailable();
            var subject=result.context();
            var grant=result.actions().get(action);
            FileFailure.access(subject.domain()==key.domain() && Objects.equals(subject.tenantId(),actor.tenant())
                    && subject.memberId().equals(actor.member()) && subject.accountId().equals(actor.account())
                    && grant.allowed() && grant.fields()!=null && !grant.scope().isEmpty());
            return result.expiresAt();
        }
    }

    /** 写用途只决定上传和绑定限制。 */
    record Route(String purpose,String domain,boolean targeted,String resource,String field,
                 FileAccessProvider provider,Gate gate,FileBindings.Conversion conversion) {
        FileBindings.BindingRule bindingRule() {
            return new FileBindings.BindingRule(provider.source(),resource,field,targeted,conversion);
        }
    }

    /** 当前读者的场景显式注册，创建、修改、重新加入不拆分同一批。 */
    record Read(String domain,String resource,String field,String action,FileAccessProvider provider,Gate gate) {}
    private record Scene(String source,String domain,String resource,String field,String action) {}
    private final Map<Scene,Read> readers=new HashMap<>();
    private final Map<String,Route> routes = new HashMap<>();
    private final Clock clock;
    FileSources(List<Route> entries,List<Read> scenes,Clock fileClock) {
        clock = fileClock;
        scenes.forEach(this::register);
        entries.forEach(this::register);
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void business(BusinessSources sources) { sources.register(this); }

    void register(Read scene) {
        var key=new Scene(scene.provider().source(),scene.domain(),scene.resource(),scene.field(),scene.action());
        if (readers.putIfAbsent(key,scene)!=null) throw new IllegalArgumentException("重复的文件读取场景");
    }
    void register(Route entry) {
        if (routes.putIfAbsent(entry.purpose(),entry)!=null) throw new IllegalArgumentException("上传用途重复");
    }
    static boolean inDomain(Actor actor,Item item) {
        return !"TENANT".equals(actor.domain()) || Objects.equals(item.resourceTenantId(),actor.tenant())
                || item.resourceTenantId()==null && com.ingot.framework.file.ImageUse.APPLICATION.equals(item.resource());
    }
    Read reader(Actor actor,String source,Item item,String action) {
        return readers.get(new Scene(source,actor.domain(),item.resource(),item.field(),action));
    }
    Collection<Route> directory() { return List.copyOf(routes.values()); }

    Route route(String purpose) {
        Route route=routes.get(purpose);
        FileFailure.access(route!=null);
        return route;
    }
    Grant check(Actor actor, UploadInput input) {
        var r=route(input.purpose());
        FileFailure.access(r.domain().equals(actor.domain()));
        FileFailure.input(r.targeted()==(input.targetId()!=null) &&
                (!r.targeted() || input.targetId().matches("[a-zA-Z0-9_-]{1,100}")));
        var gateUntil=r.gate().check(actor);
        Grant grant=call(()->r.provider().check(actor,input));
        FileFailure.access(grant!=null && grant.ownerKey()!=null && r.resource().equals(grant.resource())
                && r.field().equals(grant.field())
                && (!"TENANT".equals(actor.domain()) || Objects.equals(actor.tenant(),grant.resourceTenantId())));
        var until=grant.expiresAt();
        if (until==null) throw FileFailure.unavailable();
        if (gateUntil!=null && gateUntil.isBefore(until)) until=gateUntil;
        FileFailure.access(until.isAfter(clock.instant()));
        return new Grant(grant.ownerKey(),grant.resource(),grant.field(),grant.resourceTenantId(),grant.maxBytes(),until);
    }

    Map<String,Decision> authorize(Actor actor, Read route, String action, String variant, List<Item> items,long deadline) {
        if (!route.domain().equals(actor.domain()) || !route.action().equals(action)) return Map.of();
        FileFailure.input(!items.isEmpty() && items.size()<=50);
        for (var item:items) {
            FileFailure.access(route.resource().equals(item.resource()) && route.field().equals(item.field()));
            if (!inDomain(actor,item)) return Map.of();
        }
        var until=route.gate().check(actor);
        long remaining=deadline-clock.millis();
        if (remaining<=0) throw FileFailure.unavailable();
        var results=call(()->route.provider().access(actor,action,variant,items,remaining));
        var expected=new HashSet<String>();
        items.forEach(i->expected.add(i.refId()));
        var decisions=new HashMap<String,Decision>();
        if (results==null) throw FileFailure.unavailable();
        for (Decision d:results) {
            if (d==null || !expected.remove(d.refId()) || !("ALLOW".equals(d.decision()) || "DENY".equals(d.decision())))
                throw FileFailure.unavailable();
            if ("ALLOW".equals(d.decision()) && d.until()==null) throw FileFailure.unavailable();
            if ("ALLOW".equals(d.decision()) && d.until().isAfter(clock.instant()))
                decisions.put(d.refId(),until!=null && until.isBefore(d.until())
                        ?new Decision(d.refId(),"ALLOW",until):d);
        }
        if (!expected.isEmpty()) throw FileFailure.unavailable();
        return decisions;
    }

    /** 先按组织和资源裁剪，再允许来源声明的可见字段参与目录查询。 */
    List<Scope> metadata(Actor actor,List<Route> routes,String action,Set<String> tenants) {
        FileFailure.access("PLATFORM".equals(actor.domain()));
        var provider=routes.getFirst().provider();
        var resources=routes.stream().map(Route::resource).distinct().toList();
        var rules=call(()->resources.size()>1 && provider instanceof com.ingot.framework.file.RemoteFileSource remote
                ?remote.scopes(actor,resources,action,tenants)
                :resources.stream().flatMap(r->provider.metadata(actor,r,action,tenants).stream()).toList());
        if (rules==null) throw FileFailure.unavailable();
        List<Scope> allowed=new ArrayList<>();
        var visible=Set.of("filename","ownerLabel","uploaderLabel","targetLabel");
        for (var rule:rules) {
            if (rule==null || rule.until()==null || !resources.contains(rule.resource()) || rule.fields()==null ||
                    rule.searchableFields()==null || !visible.containsAll(rule.fields()) ||
                    !rule.fields().containsAll(rule.searchableFields())) throw FileFailure.unavailable();
            if (Scope.requiresWrite(action) && !rule.writable()) continue;
            if (!rule.until().isAfter(clock.instant())) continue;
            if (rule.tenantIds()==null) {
                if (tenants==null) allowed.add(rule);
            } else if (tenants!=null) {
                var ids=new HashSet<>(rule.tenantIds());
                ids.retainAll(tenants);
                if (!ids.isEmpty()) allowed.add(new Scope(rule.resource(),Set.copyOf(ids),
                        Set.copyOf(rule.fields()),Set.copyOf(rule.searchableFields()),rule.until(),rule.writable()));
            }
        }
        return List.copyOf(allowed);
    }

    static <T> T call(Supplier<T> operation) {
        try { return operation.get(); }
        catch (FileFailure e) { throw e; }
        catch (com.ingot.framework.file.RemoteFileSource.Rejected rejected) {
            throw switch (rejected.status()) {
                case 403 -> new FileFailure(403,"ActionDenied");
                case 429 -> new FileFailure(429,"FileThrottled");
                case 409 -> new FileFailure(409,"FileStateConflict");
                default -> FileFailure.unavailable();
            };
        }
        catch (RuntimeException e) { throw FileFailure.unavailable(); }
    }
}
