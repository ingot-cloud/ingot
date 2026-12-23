package com.ingot.cloud.file;

import java.util.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.audit.AuditQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>作业状态和按授权范围翻页的审计。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class GovernanceQueries {
    private final ManagementGate gate;
    private final FileData data;
    private final FileDirectory directory;
    private final FileAuditRetention retention;
    Object job(Actor actor,String job) {
        if (job.startsWith("m-")) {
            return FileMigrations.status(data,job,directory,gate.check(actor,STORAGE));
        }
        var auth=gate.check(actor,OBJECT);
        // 先校验查单所需操作，避免撤权后从响应差异判断作业是否存在。命中后仍按文件和来源复核。
        access(auth.any("trash","purge"));
        var jobs=data.db.queryForList("SELECT * FROM file_cleanup WHERE job_id=? AND job_kind='PURGE'",job);
        found(!jobs.isEmpty());
        var item=jobs.getFirst();
        var row=directory.get(directory.scoped(auth,"PURGE","purge",null),(String)item.get("file_id"),false);
        // 具备其他组织的查单资格不代表能看见本作业。与回收站详情保持相同的不可见响应。
        found(auth.permits("trash",row.tenant()));
        auth.require("purge",row.tenant());
        String state=(String)item.get("job_state");
        var result=new LinkedHashMap<String,Object>();
        result.put("jobId",job);
        result.put("state",state);
        result.put("kind","PURGE");
        if ("FAILED".equals(state) && !"CleanupBlocked".equals(item.get("error_code")))
            result.put("retryAt",iso(((Number)item.get("next_run")).longValue()));
        result.put("processed",state.equals("SUCCEEDED")?1:0);
        result.put("total",1);
        if (item.get("error_code")!=null) result.put("errorCode",item.get("error_code"));
        return result;
    }

    Object audit(Actor actor,Map<String,String> q) {
        var auth=gate.check(actor,AUDIT);
        input(Set.of("tenantId","action","fileId","requestId","actorId","from","to","limit","cursor").containsAll(q.keySet()));
        int limit=positive(q.getOrDefault("limit",String.valueOf(AuditQuery.DEFAULT_LIMIT)),AuditQuery.MAX_LIMIT);
        var scope=directory.scoped(auth,"AUDIT","read",q.get("tenantId"));
        var args=scope.args();
        var sql=new StringBuilder("""
            SELECT a.* FROM file_audit a LEFT JOIN file_catalog c ON c.file_id=a.file_id
             LEFT JOIN file_upload u ON u.file_id=c.file_id
             LEFT JOIN file_storage_audit sa ON sa.audit_id=a.audit_id WHERE (
            """).append(scope.where());
        if (!q.containsKey("tenantId") && auth.permits("read",null)) sql.append(" OR (a.file_id IS NULL AND sa.tenant_id IS NULL)");
        var allowed=auth.cross().stream().filter(id->auth.permits("read",id)
                && (!q.containsKey("tenantId") || id.equals(q.get("tenantId")))).toList();
        if (!allowed.isEmpty()) {
            args.put("auditTenants",allowed);
            sql.append(" OR sa.tenant_id IN (:auditTenants)");
        }
        sql.append(")");
        Map.of("fileId","file_id","requestId","request_id","actorId","actor_id","action","action_code").forEach((k,col)->{
            if (q.containsKey(k)) {
                sql.append(" AND a.").append(col).append("=:").append(k);
                args.put(k,q.get(k));
            }
        });
        FileDirectory.window(q,sql,args,"a.occurred_at");
        if (q.containsKey("cursor")) {
            String cursor=q.get("cursor");
            input(cursor.matches("[0-9]{1,16}_[0-9a-f-]{36}"));
            args.put("stamp",Long.valueOf(cursor.split("_")[0]));
            args.put("cursor",cursor.split("_")[1]);
            sql.append(" AND (a.occurred_at<:stamp OR (a.occurred_at=:stamp AND a.audit_id<:cursor))");
        }
        if (scope.empty() && allowed.isEmpty()) return Map.of("retention",retention,"items",List.of());
        sql.append(" ORDER BY a.occurred_at DESC,a.audit_id DESC LIMIT ");
        AuditQuery<Map<String,Object>> records=size->new NamedParameterJdbcTemplate(data.db).query(sql.toString()+size,args,(r,n)->{
            var v=new LinkedHashMap<String,Object>();
            v.put("id",r.getString("audit_id"));
            v.put("occurredAt",iso(r.getLong("occurred_at")));
            v.put("requestId",r.getString("request_id"));
            v.put("action",r.getString("action_code"));
            v.put("result",r.getString("outcome"));
            if (r.getString("file_id")!=null) v.put("fileId",r.getString("file_id"));
            v.put("actorLabel",r.getString("actor_id"));
            if (r.getString("reason_text")!=null && actor.member().equals(r.getString("actor_id"))) v.put("reason",r.getString("reason_text"));
            return v;
        });
        var page=records.page(limit,last->time((String)last.get("occurredAt"))+"_"+last.get("id"));
        enrich(actor,page.items(),POLICY);
        enrich(actor,page.items(),STORAGE);
        scope.check(data.fileClock);
        if (!page.hasMore()) return Map.of("retention",retention,"items",page.items());
        return Map.of("retention",retention,"items",page.items(),"nextCursor",page.nextCursor());
    }

    /** 明细沿用所属资源的全局读取权限。每类至多一次鉴权，仅补充本页已授权的记录。 */
    private void enrich(Actor actor,List<Map<String,Object>> page,String resource) {
        boolean policy=POLICY.equals(resource);
        var targets=new HashMap<String,Map<String,Object>>();
        for (var row:page) {
            String action=(String)row.get("action");
            if (policy ? FileAuditWriter.UPDATE_POLICY.equals(action) : action.startsWith(FileAuditWriter.STORAGE_PREFIX)) {
                targets.put((String)row.get("id"),row);
            }
        }
        if (targets.isEmpty()) return;
        ManagementGate.Rights rights;
        try {
            rights=gate.check(actor,resource);
        } catch (FileFailure failure) {
            if (failure.status==403) return;
            throw failure;
        }
        if (!rights.permits("read",null)) return;
        var sql=policy ? "SELECT audit_id,policy_id,changes_json FROM file_policy_audit WHERE audit_id IN (:ids)"
                : "SELECT audit_id,storage_id FROM file_storage_audit WHERE audit_id IN (:ids)";
        new NamedParameterJdbcTemplate(data.db).query(sql,Map.of("ids",targets.keySet()),
                (org.springframework.jdbc.core.RowCallbackHandler)r->{
                    var target=targets.get(r.getString(1));
                    target.put("targetId",r.getString(2));
                    if (policy) target.put("changes",FileAuditWriter.readChanges(data,r.getString(3)));
                });
        access(rights.until().isAfter(data.fileClock.instant()));
    }
}
