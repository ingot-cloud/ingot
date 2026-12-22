package com.ingot.cloud.file;

import java.time.*;
import java.util.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.ManagementGate.Rights;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>引用按本次请求的文件、来源、字段和代次授权，管理入口不借用普通缩略图票据。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class ManagedContent {
    private final FileDirectory directory;
    private final FileData data;
    private final BusinessSources sources;
    private final Transfers transfers;
    private final ManagementGate gate;

    /** 业务来源、绑定代次和被授权的引用。 */
    private record Link(Item item,String source,long bound) {}
    private List<Link> links(FileDirectory.Row row,Page page,String ref) {
        // 绑定时已按来源、组织、规范资源校验。仅装载当前页并再次核对业务键。
        var args=new ArrayList<Object>(List.of(row.id(),row.source(),row.resource(),Objects.toString(row.tenant(),"")));
        if (ref!=null) args.add(ref);
        return data.db.query("""
                SELECT r.*,h.bound_at FROM file_reference r JOIN file_link_history h
                ON h.file_id=r.file_id AND h.key_hash=r.key_hash
                WHERE r.file_id=? AND r.source_id=? AND h.resource_code=? AND COALESCE(h.tenant_id,'')=?
                """+(ref==null?"":" AND r.ref_id=?")+" ORDER BY h.bound_at DESC,r.ref_id DESC LIMIT "+page.size()+" OFFSET "+page.start(),(r,n)->{
            var key=data.decode(r.getString("business_key"),Key.class);
            return new Link(new Item(r.getString("ref_id"),row.id(),key.resource(),key.resourceTenantId(),
                    key.targetId(),key.field(),r.getLong("generation")),key.source(),r.getLong("bound_at"));
        },args.toArray()).stream().filter(l->l.source.equals(row.source()) && l.item.resource().equals(row.resource())
                && Objects.equals(l.item.resourceTenantId(),row.tenant())).toList();
    }

    private int count(FileDirectory.Row row) {
        return data.db.queryForObject("""
                SELECT COUNT(*) FROM file_reference r JOIN file_link_history h
                  ON h.file_id=r.file_id AND h.key_hash=r.key_hash WHERE r.file_id=? AND r.source_id=? AND h.resource_code=? AND COALESCE(h.tenant_id,'')=?
                """,Integer.class,row.id(),row.source(),row.resource(),Objects.toString(row.tenant(),""));
    }

    Object detail(Actor actor,String id) {
        var auth=gate.check(actor,OBJECT);
        var row=directory.detail(auth,id,"detail");
        var until=row.scopeUntil();
        long now=data.fileClock.millis();
        var result=row.view(auth,now);
        date(result,"updatedAt",row.updated());
        if (row.usable("references",auth,now)) {
            var scope=directory.scoped(auth,"REFERENCES","references",row.tenant()).limitedTo(until);
            directory.get(scope,id,false);
            until=scope.until();
            result.put("referenceCount",Integer.toString(count(row)));
        }
        result.put("variants",data.db.query("SELECT variant,bytes FROM file_variant WHERE file_id=? AND bytes>0",
                (r,n)->Map.of("size",r.getString(1),"bytes",r.getInt(2)),id).stream().filter(v->
                FilePolicies.contains(row.policy().settings().path("sizes"),(String)v.get("size"))).toList());
        if ("PUBLIC".equals(row.accessMode(now)) && (auth.permits("publish",null) || row.usable("download",auth,now)))
            result.put("publicPath",row.path());
        access(until.isAfter(data.fileClock.instant()));
        return result;
    }

    private FileDirectory.Row references(Rights auth,String id) {
        var row=directory.detail(auth,id,"detail");
        auth.require("references",row.tenant());
        // 取件不能越过详情和引用两次来源判定中更早的截止时间。
        var scope=directory.scoped(auth,"REFERENCES","references",row.tenant()).limitedTo(row.scopeUntil());
        return directory.get(scope,id,false);
    }
    private Map<String,Long> allowed(FileDirectory.Row row,Rights auth,List<Link> links,String op,Size size) {
        long now=data.fileClock.millis();
        var result=new HashMap<String,Long>();
        if (!row.usable(op,auth,now) || links.isEmpty() ||
                size!=null && !FilePolicies.contains(row.policy().settings().path("sizes"),size.name())) return result;
        long end=Math.min(row.scopeUntil().toEpochMilli(),row.until()==null?Long.MAX_VALUE:row.until());
        if (row.local()) {
            for (var link:links) if (row.id().equals(link.item.targetId())) result.put(link.item.refId(),end);
            return result;
        }
        for (int i=0;i<links.size();i+=50) {
            var items=links.subList(i,Math.min(links.size(),i+50)).stream().map(Link::item).toList();
            var pending=new HashSet<>(items.stream().map(Item::refId).toList());
            var decisions=FileSources.call(()->sources.source(row.source()).access(auth.actor(),
                    "MANAGE_"+op.toUpperCase(Locale.ROOT),size==null?"ORIGINAL":size.name(),items,1500));
            if (decisions==null) throw unavailable();
            for (var decision:decisions) {
                if (decision==null || decision.decision()==null || !pending.remove(decision.refId())
                        || !Set.of("ALLOW","DENY").contains(decision.decision())) throw unavailable();
                if ("ALLOW".equals(decision.decision())) {
                    if (decision.until()==null) throw unavailable();
                    long until=Math.min(end,decision.until().toEpochMilli());
                    if (until>data.fileClock.millis()) result.put(decision.refId(),until);
                }
            }
            if (!pending.isEmpty()) throw unavailable();
        }
        return result;
    }

    Object list(Actor actor,String id,Map<String,String> q) {
        input(Set.of("page","pageSize").containsAll(q.keySet()));
        var auth=gate.check(actor,OBJECT);
        var row=references(auth,id);
        var page=new Page(q);
        var selected=links(row,page,null);
        var preview=allowed(row,auth,selected,"preview",null);
        var download=allowed(row,auth,selected,"download",null);
        boolean share=false;
        if (data.spaces.sharingEnabled() && row.local() && "SHARED".equals(row.accessMode(data.fileClock.millis()))
                && !download.isEmpty()) {
            try { share=gate.check(actor,SHARE).any("create"); }
            catch (FileFailure denied) { if (denied.status!=403) throw denied; }
        }
        boolean canShare=share;
        int total=count(row);
        long now=data.fileClock.millis();
        access(row.scopeUntil().toEpochMilli()>now);
        return page.result(selected.stream().map(l->{
            String ref=l.item.refId();
            var out=new LinkedHashMap<String,Object>();
            out.put("refId",ref);
            out.put("source",l.source);
            out.put("resource",row.resource());
            out.put("field",l.item.field());
            out.put("effectiveAccess",row.accessMode(now));
            date(out,"effectiveAccessibleFrom",row.start());
            date(out,"effectiveAccessibleUntil",row.until());
            date(out,"boundAt",l.bound);
            var actions=new ArrayList<String>();
            if (preview.getOrDefault(ref,0L)>now) actions.add(code(OBJECT,"preview"));
            if (download.getOrDefault(ref,0L)>now) actions.add(code(OBJECT,"download"));
            if (canShare && download.getOrDefault(ref,0L)>now) actions.add(code(SHARE,"create"));
            out.put("operations",actions);
            out.put("restrictionReasons",actions.isEmpty()?List.of("SOURCE_LIMIT"):List.of());
            return out;
        }).toList(),total);
    }

    String issue(Actor actor,HttpServletRequest req,String id,String op,String ref,Size size) {
        input(size==null || op.equals("preview"));
        var auth=gate.check(actor,OBJECT);
        var row=references(auth,id);
        auth.require(op,row.tenant());
        var link=links(row,new Page(1,1),ref).stream().filter(l->l.item.refId().equals(ref)).findFirst()
                .orElseThrow(()->new FileFailure(404,"ObjectNotFound"));
        var until=allowed(row,auth,List.of(link),op,size).get(ref);
        found(until!=null);
        return data.tx.execute(tx->{
            var path=ticket(req,FileBindings.hash(actor.key()),op,link.item,size,row.local()?null:"MASKED",until);
            String request=req.getHeader("X-FC-Request");
            audit(data,request.matches("[0-9a-f]{32}")?request:UUID.randomUUID().toString(),
                    actor.member(),id,op.toUpperCase(Locale.ROOT),"AUTHORIZED",null);
            return path;
        });
    }

    private String ticket(HttpServletRequest req,String principal,String op,Item item,Size size,String marker,long end) {
        var command=new Transfers.Command(req.getMethod(),req.getHeader("X-FC-Site"),principal,req.getHeader("Range"),
                size,List.of(item.refId()),List.of(item),marker,0,op.toUpperCase(Locale.ROOT),end);
        String prefix="public".equals(principal) && "preview".equals(op)?"/_ingot_file/image-read/":"/_ingot_file/read/";
        return prefix+transfers.issue(req,command,end);
    }

    String published(HttpServletRequest req,String publicId,String version) {
        transfers.verify(req);
        var args=Map.<String,Object>of("publicId",publicId,"version",version);
        var ids=data.db.queryForList("SELECT file_id FROM file_catalog WHERE public_id=?",String.class,publicId);
        found(ids.size()==1);
        var row=directory.get(new FileDirectory.Filter(" c.public_id=:publicId AND c.published=true ",args),ids.getFirst(),false);
        long now=data.fileClock.millis();
        found(Long.toString(row.publication()).equals(version) && "PUBLIC".equals(row.accessMode(now))
                && PUBLIC.equals(row.policy().purpose()));
        var refs=links(row,new Page(1,2),null);
        found(refs.size()==1);
        return ticket(req,"public",row.type().startsWith("image/")?"preview":"download",refs.getFirst().item,null,
                "PUBLIC:"+version,Math.min(now+15000,row.until()==null?Long.MAX_VALUE:row.until()));
    }
}
