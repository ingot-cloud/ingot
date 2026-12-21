package com.ingot.cloud.file;

import java.time.*;
import java.util.*;

import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.file.api.FileProtocol.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>一次请求一份 IAM 判定。组织范围永远取 cross-tenant 与当前操作范围的交集。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class ManagementGate {
    private final BusinessSources business;
    private final FileData data;

    /** 请求内的普通权限、显式权限和跨组织上限。 */
    record Rights(Actor actor,String resource,Map<String,FileManagement.Result> grants,Set<String> cross,Instant until) {
        boolean permits(String action,String tenant) {
            var result=grants.get(action);
            if (result==null || !result.allowed() || EXPLICIT.contains(action) && !result.explicit()) return false;
            var range=result.scope();
            if (tenant==null) return "GLOBAL".equals(range.kind()) ||
                    "PLATFORM".equals(range.kind()) && !POLICY.equals(resource) && !STORAGE.equals(resource);
            return cross.contains(tenant) && ("GLOBAL".equals(range.kind()) ||
                    "TENANTS".equals(range.kind()) && range.tenantIds().contains(tenant));
        }
        // 读取与所有必要动作必须同时落在同一范围。模板和空间的准入只接受全域授权。
        boolean any(String... actions) {
            if (covers(null,actions)) return true;
            return !POLICY.equals(resource) && !STORAGE.equals(resource) && cross.stream().anyMatch(id->covers(id,actions));
        }
        private boolean covers(String tenant,String[] actions) {
            if (!permits("read",tenant)) return false;
            for (var action:actions) if (!permits(action,tenant)) return false;
            return true;
        }
        void require(String action,String tenant) {
            access(permits("read",tenant) && permits(action,tenant));
        }
        List<String> operations(String tenant) {
            return ACTIONS.get(resource).stream().filter(a->permits(a,tenant)).map(a->code(resource,a)).toList();
        }
    }

    Rights check(Actor actor,String resource) {
        access("PLATFORM".equals(actor.domain()));
        var requested=ACTIONS.get(resource);
        var values=ask(actor,resource,requested);
        var cross=values.get("cross-tenant");
        if (!OBJECT.equals(resource)) cross=ask(actor,OBJECT,List.of("cross-tenant")).get("cross-tenant");
        var ids=cross!=null && cross.allowed() && cross.explicit() && "TENANTS".equals(cross.scope().kind())
                ?Set.copyOf(cross.scope().tenantIds()):Set.<String>of();
        Instant until=data.fileClock.instant().plusSeconds(15);
        for (var grant:values.values()) if (grant.until().isBefore(until)) until=grant.until();
        if (cross!=null && cross.until().isBefore(until)) until=cross.until();
        access(until.isAfter(data.fileClock.instant()));
        var rights=new Rights(actor,resource,values,ids,until);
        access(rights.any());
        return rights;
    }

    private Map<String,Result> ask(Actor actor,String resource,List<String> actions) {
        var request=new Check(UUID.randomUUID().toString(),resource,actions,"GLOBAL",null);
        var replies=FileSources.call(()->business.source("iam").management(actor,request));
        if (replies==null) throw unavailable();
        Map<String,Result> values=new HashMap<>();
        for (var r:replies) {
            if (r==null || r.action()==null) throw unavailable();
            var scope=r.scope();
            if (r.until()==null || !actions.contains(r.action()) || values.put(r.action(),r)!=null || scope==null
                    || scope.kind()==null || !Set.of("NONE","PLATFORM","TENANTS","GLOBAL").contains(scope.kind())
                    || "TENANTS".equals(scope.kind()) && (scope.tenantIds()==null ||
                    scope.tenantIds().stream().anyMatch(t->t==null || !t.matches("[1-9][0-9]{0,18}")))) throw unavailable();
        }
        if (values.size()!=actions.size()) throw unavailable();
        return Map.copyOf(values);
    }
}
