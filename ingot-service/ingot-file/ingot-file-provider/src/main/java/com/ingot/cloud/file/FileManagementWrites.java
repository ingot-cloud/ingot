package com.ingot.cloud.file;

import java.time.*;
import java.util.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.ManagementGate.Rights;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>管理写入与结果、版本、审计使用同一事务。批量失败项回滚到本项开始之前。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class FileManagementWrites {
    private final FileData data;
    private final FileDirectory directory;
    private final ManagementGate gate;
    private final FilePolicies policies;
    private final FileStorages spaces;

    Object preview(Actor actor,String id,ObjectNode body) {
        var rights=gate.check(actor,POLICY);
        return data.tx.execute(tx->policies.apply(rights,id,body,null));
    }
    Object change(Actor actor,String path,String id,String request,ObjectNode body) {
        var resource=switch(path) {
            case "policy" -> POLICY;
            case "storageCreate","storageUpdate","quota","migrate" -> STORAGE;
            default -> OBJECT;
        };
        if (STORAGE.equals(resource)) found(data.spaces.enabled());
        var auth=gate.check(actor,resource);
        String action=switch(path) {
            case "policy","storageUpdate" -> "update";
            case "storageCreate" -> "create";
            case "quota","migrate" -> path;
            case "patch" -> "configure";
            case "batch" -> switch(text(body,"action")) {
                case "DELETE" -> "delete";
                case "SET_POLICY" -> "configure";
                default -> throw new FileFailure(400,"InvalidArgument");
            };
            case "actions" -> {
                String a=text(body,"action");
                input(Set.of("PUBLISH","UNPUBLISH","DISABLE","ENABLE","DELETE","RESTORE","PURGE").contains(a));
                yield a.toLowerCase(Locale.ROOT);
            }
            default -> throw new FileFailure(400,"InvalidArgument");
        };
        access(MUTATIONS.contains(action) && auth.any(action));
        var targets=new ArrayList<String>();
        if (path.equals("batch")) {
            keys(body,"action","items","policyId","targetPolicyVersion","reason");
            var items=body.path("items");
            input(items.isArray() && !items.isEmpty() && items.size()<=50);
            if (action.equals("configure")) {
                text(body,"policyId"); text(body,"targetPolicyVersion");
            } else input(!body.has("policyId") && !body.has("targetPolicyVersion"));
            for (var item:items) {
                keys(item,"fileId","expectedVersion","expectedPolicyVersion");
                String target=text(item,"fileId");
                input(!targets.contains(target));
                text(item,"expectedVersion");
                if (action.equals("configure")) text(item,"expectedPolicyVersion");
                targets.add(target);
            }
        } else targets.add(id);
        if ("quota".equals(action)) {
            var tenant=FileStorages.tenant(body);
            auth.require(action,tenant);
            if (tenant!=null) targets.add(tenant);
        }
        String reason=reason(body);
        var scope=switch(resource) {
            case OBJECT -> directory.scoped(auth,action.toUpperCase(Locale.ROOT),action,null);
            case STORAGE -> directory.scoped(auth,"LIST","read",null);
            default -> null;
        };
        Object outcome=data.tx.execute(tx->{
            String key=FileData.storageKey(actor,request);
            String intent="manage:"+path+":"+id+":"+canonical(data,body);
            // 重复写只允许按当前权限查状态，禁止回放旧详情、旧地址。
            // 在任何普通快照读之前取得模板锁，串行化保存与新文件入库。
            if (POLICY.equals(resource)) FilePolicies.find(data,id,true);
            try {
                data.db.update("INSERT INTO file_governance_request VALUES(?,?,?,?)",key,resource,action,data.encode(targets));
            } catch (org.springframework.dao.DuplicateKeyException duplicate) {
                String prior=data.db.queryForObject("SELECT intent_digest FROM file_operation WHERE request_id=? FOR UPDATE",String.class,key);
                throw new FileFailure(409,FileBindings.hash(actor.key()+":"+intent).equals(prior)
                        ?"FileStateConflict":"IdempotencyConflict");
            }
            return data.write(request,actor,request,intent,work->{
                var start=tx.createSavepoint();
                try {
                    var result=execute(auth,scope,id,path,body,request,action,reason,tx);
                    if (scope!=null) scope.check(data.fileClock);
                    access(auth.until().isAfter(data.fileClock.instant()));
                    return result;
                } catch (FileFailure rejected) {
                    if (rejected.status>=500 || rejected.status==429) throw rejected;
                    tx.rollbackToSavepoint(start);
                    return rejected;
                } finally { tx.releaseSavepoint(start); }
            });
        });
        if (outcome instanceof FileFailure rejected) throw rejected;
        return outcome;
    }

    private Object execute(Rights auth,FileDirectory.Filter scope,String id,String path,ObjectNode body,
                           String request,String action,String reason,org.springframework.transaction.TransactionStatus tx) {
        if (STORAGE.equals(auth.resource())) return spaces.apply(auth,scope,id,body,request,action,reason);
        if (path.equals("policy")) return policies.apply(auth,id,body,request);
        if (!path.equals("batch")) return one(auth,scope,id,body,action,reason,request);
        List<Object> results=new ArrayList<>();
        for (var item:body.path("items")) {
            String file=text(item,"fileId");
            var patch=(ObjectNode)item.deepCopy();
            patch.remove("fileId");
            if (action.equals("configure")) {
                patch.set("policyId",body.get("policyId"));
                patch.set("targetPolicyVersion",body.get("targetPolicyVersion"));
            } else patch.put("action","DELETE");
            var point=tx.createSavepoint();
            try {
                var result=one(auth,scope,file,patch,action,reason,request);
                results.add(Map.of("ok",true,"fileId",file,"status",result.get("status")));
            } catch (FileFailure failure) {
                tx.rollbackToSavepoint(point);
                if (failure.status>=500) throw failure;
                results.add(Map.of("ok",false,"fileId",file,"errorCode",failure.code));
            } finally { tx.releaseSavepoint(point); }
        }
        return Map.of("items",results);
    }

    private Map<String,Object> one(Rights auth,FileDirectory.Filter scope,String id,ObjectNode body,
                                   String action,String reason,String request) {
        boolean configure="configure".equals(action);
        if (configure) keys(body,"expectedVersion","expectedPolicyVersion","reason","policyId","targetPolicyVersion",
                "access","accessibleFrom","accessibleUntil");
        else keys(body,"action","expectedVersion","reason","confirmation","expectedPolicyVersion");
        var row=directory.get(scope,id,true);
        long now=data.fileClock.millis();
        access(auth.until().isAfter(data.fileClock.instant()));
        auth.require(action,row.tenant());
        if (Set.of("publish","unpublish").contains(action)) auth.require("detail",row.tenant());
        if ("publish".equals(action)) {
            auth.require("references",row.tenant()); auth.require("download",row.tenant());
        }
        if (Set.of("purge","restore").contains(action)) auth.require("trash",row.tenant());
        found(!"PURGED".equals(row.state()) && (row.trashed()==null || auth.permits("trash",row.tenant())));
        revision(text(body,"expectedVersion").equals(Long.toString(row.version())));
        if (configure || Set.of("publish","unpublish").contains(action) || body.has("expectedPolicyVersion"))
            revision(text(body,"expectedPolicyVersion").equals(Long.toString(row.policy().version())));
        if (Set.of("delete","purge").contains(action) && (row.reserved() || row.links()>(row.local()?1:0)))
            throw new FileFailure(409,"FileInUse");
        state(row.usable(action,auth,now));
        String job=null;
        if (configure) configure(row,body,now);
        else {
            switch(action) {
                case "publish" -> data.db.update("UPDATE file_catalog SET public_id=?,publication=publication+1,published=true WHERE file_id=?",
                        UUID.randomUUID().toString(),id);
                case "purge" -> {
                    input("永久删除".equals(body.path("confirmation").textValue()));
                    job=FileCleanup.schedule(data,row,auth.actor().member(),request,"PURGE");
                }
                default -> {
                    String next=switch(action) {
                        case "disable","restore" -> "DISABLED";
                        case "enable" -> "ACTIVE";
                        case "delete" -> "TRASHED";
                        case "unpublish" -> row.state();
                        default -> throw new FileFailure(400,"InvalidArgument");
                    };
                    boolean trash="delete".equals(action);
                    long retention=row.policy().settings().get("trashDays").asLong()*DAY;
                    data.db.update("UPDATE file_object SET state=? WHERE file_id=?",next,id);
                    data.db.update("""
                            UPDATE file_catalog SET published=false,publication=publication+1,trashed_at=?,purge_after=?,
                            orphan_at=? WHERE file_id=?
                            """,trash?now:null,trash?now+retention:null,"restore".equals(action) && row.links()==0?now:null,id);
                }
            }
            if (job==null) data.db.update("UPDATE file_catalog SET revision=revision+1,updated_at=? WHERE file_id=?",now,id);
        }
        FileShares.revokeFile(data,id);
        audit(data,request,auth.actor().member(),id,action.toUpperCase(Locale.ROOT),"COMMITTED",reason);
        var fresh=directory.get(scope,id,false);
        if (configure) return fresh.view(auth,now);
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("fileId",id); result.put("version",Long.toString(fresh.version())); result.put("status",fresh.state());
        if (job!=null) result.put("jobId",job);
        if ("publish".equals(action)) result.put("publicPath",fresh.path());
        return result;
    }

    private void configure(FileDirectory.Row row,ObjectNode body,long now) {
        input(body.has("access") || body.has("accessibleFrom") || body.has("accessibleUntil") || body.has("policyId"));
        input(body.has("policyId")==body.has("targetPolicyVersion"));
        var target=row.policy();
        if (body.has("policyId")) {
            target=FilePolicies.find(data,text(body,"policyId"),true);
            input(target.purpose().equals(row.policy().purpose()) && target.accepts(row.type(),row.bytes()));
            revision(text(body,"targetPolicyVersion").equals(Long.toString(target.version())));
        }
        String mode=update(body,"access",row.override());
        if (mode!=null) input("PRIVATE".equals(mode) || "SHARED".equals(mode) && row.local()
                && "SHARED".equals(target.settings().path("access").asText()) && target.settings().path("allowShare").asBoolean());
        Long start=timeValue(body,"accessibleFrom",row.start()),end=timeValue(body,"accessibleUntil",row.end());
        input((start==null || end==null || start<end) && (end==null || row.deadline()==null || end<=row.deadline()));
        boolean invalidate=row.published() && (!row.active(now) || mode!=null || !"PUBLIC".equals(target.settings().path("access").asText())
                || start!=null && (row.start()==null || start>row.start())
                || end!=null && (row.end()==null || end<row.end()));
        Long retain=row.retain();
        if (target.settings().has("retentionDays")) {
            retain=Math.max(retain==null?0:retain,row.created()+target.settings().get("retentionDays").longValue()*DAY);
        }
        data.db.update("""
            UPDATE file_catalog SET revision=revision+1,updated_at=?,retain_until=?,policy_id=?,access_mode=?,starts_at=?,ends_at=?,
             published=?,publication=publication+? WHERE file_id=?
            """,now,retain,target.id(),mode,start,end,row.published() && !invalidate,invalidate?1:0,row.id());
    }
    private static String update(ObjectNode body,String key,String before) {
        return body.has(key)?body.get(key).isNull()?null:text(body,key):before;
    }
    private static Long timeValue(ObjectNode body,String key,Long before) {
        return body.has(key)?time(update(body,key,null)):before;
    }

    /** 查单复核原操作。仅回放状态和已授权的作业编号。 */
    Object lookup(Actor actor,String request) {
        String key=FileData.storageKey(actor,request);
        var rows=data.db.queryForList("SELECT * FROM file_governance_request WHERE request_key=?",key);
        if (rows.isEmpty()) return null;
        var item=rows.getFirst();
        String resource=(String)item.get("resource_code"),operation=(String)item.get("action_code");
        var auth=gate.check(actor,resource);
        access(auth.any(operation));
        if (STORAGE.equals(resource) && "quota".equals(operation)) {
            var targets=data.decode((String)item.get("targets"),String[].class);
            auth.require(operation,targets.length==2?targets[1]:null);
        }
        var result=data.operation(request,actor);
        Object receipt=result.remove("result");
        var visible=new HashSet<String>();
        boolean batch=receipt instanceof Map<?,?> map && map.get("items") instanceof List<?>;
        if (OBJECT.equals(resource)) {
            var scope=directory.scoped(auth,operation.toUpperCase(Locale.ROOT),operation,null);
            for (var id:data.decode((String)item.get("targets"),String[].class)) {
                FileDirectory.Row row;
                try { row=directory.get(scope,id,false); }
                catch (FileFailure hidden) {
                    if (batch && hidden.status==404) continue;
                    throw hidden;
                }
                visible.add(id);
                if (Set.of("publish","unpublish").contains(operation)) auth.require("detail",row.tenant());
                if ("publish".equals(operation)) {
                    auth.require("references",row.tenant());
                    auth.require("download",row.tenant());
                }
                if (Set.of("purge","restore").contains(operation)) auth.require("trash",row.tenant());
            }
        }
        access(auth.until().isAfter(data.fileClock.instant()));
        if (receipt instanceof Map<?,?> original) {
            if (original.get("shareId") instanceof String shareId && SHARE.equals(resource))
                result.put("result",Map.of("shareId",shareId));
            if (original.get("jobId") instanceof String job) {
                if (STORAGE.equals(resource) && "migrate".equals(operation))
                    FileMigrations.visibleJob(data,job,directory,auth);
                result.put("result",Map.of("jobId",job));
            }
            if (original.get("items") instanceof List<?> items) {
                var permitted=items.stream().filter(x->x instanceof Map<?,?> entry && visible.contains(entry.get("fileId"))).toList();
                int success=(int)permitted.stream().filter(x->Boolean.TRUE.equals(((Map<?,?>)x).get("ok"))).count();
                result.put("result",Map.of("items",permitted,"total",permitted.size(),"success",success,"failed",permitted.size()-success));
            }
        }
        return result;
    }
}
