package com.ingot.cloud.file;

import java.util.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>只读空间、作业状态和按授权范围翻页的审计。</p>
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
    private final FileConfiguration.Settings settings;

    Object storage(Actor actor,Map<String,String> q) {
        var auth=gate.check(actor,STORAGE);
        auth.require("read",null);
        input(Set.of("page","pageSize","status").containsAll(q.keySet()));
        var status=q.getOrDefault("status","ACTIVE");
        input(Set.of("ACTIVE","DRAINING","DISABLED").contains(status));
        // 实际占用只对具备全域资格的空间管理者按获授范围统计。
        var scope=directory.scoped(auth,"LIST","read",null);
        var sql="""
                SELECT COALESCE(SUM(u.received+COALESCE((SELECT SUM(v.bytes) FROM file_variant v WHERE v.file_id=c.file_id),0)),0)
                 FROM file_catalog c JOIN file_object o ON c.file_id=o.file_id JOIN file_upload u ON c.file_id=u.file_id
                 WHERE o.state<>'PURGED' AND
                """;
        String bytes=new NamedParameterJdbcTemplate(data.db).queryForObject(sql+scope.where(),scope.args(),String.class);
        scope.check(data.fileClock);
        var result=Map.of("id","default","version","1","name","默认私有空间","driver",settings.driver(),
                "configRef","primary","status","ACTIVE","usedBytes",bytes,"operations",auth.operations(null));
        return new Page(q).slice(status.equals("ACTIVE")?List.of(result):List.of());
    }

    Object job(Actor actor,String job) {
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
        int limit=positive(q.getOrDefault("limit","20"),100);
        var scope=directory.scoped(auth,"AUDIT","read",q.get("tenantId"));
        var args=scope.args();
        var sql=new StringBuilder("""
            SELECT a.* FROM file_audit a LEFT JOIN file_catalog c ON c.file_id=a.file_id
             LEFT JOIN file_upload u ON u.file_id=c.file_id WHERE (
            """).append(scope.where());
        if (!q.containsKey("tenantId") && auth.permits("read",null)) sql.append(" OR a.file_id IS NULL");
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
        if (scope.empty()) return Map.of("items",List.of());
        sql.append(" ORDER BY a.occurred_at DESC,a.audit_id DESC LIMIT ").append(limit+1);
        var rows=new NamedParameterJdbcTemplate(data.db).query(sql.toString(),args,(r,n)->{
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
        scope.check(data.fileClock);
        if (rows.size()<=limit) return Map.of("items",rows);
        var last=rows.get(limit-1);
        return Map.of("items",rows.subList(0,limit),"nextCursor",time((String)last.get("occurredAt"))+"_"+last.get("id"));
    }
}
