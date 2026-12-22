package com.ingot.cloud.file;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.framework.file.Artifact;
import com.ingot.framework.file.ImageUse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.ManagementGate.Rights;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>先编译可见范围和可搜索字段，再由同一个 SQL 谓词完成总数、统计、分页和写入前复核。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class FileDirectory {
    private final FileData data;
    private final FileSources sources;
    private static final Set<String> STATES=Set.of("STAGED","ACTIVE","DISABLED","ORPHAN","TRASHED","PURGING","PURGED");
    private static final String FROM="""
             FROM file_catalog c JOIN file_object o ON o.file_id=c.file_id
             JOIN file_upload u ON u.file_id=c.file_id JOIN file_policy p ON p.policy_id=c.policy_id
            """;
    private static final String COLUMNS="""
            SELECT c.*,o.state,o.created_at,o.expires_at AS deadline,o.reservation,u.source_id,
            p.revision AS template_version,p.settings,p.purpose,
            (SELECT COUNT(*) FROM file_reference f WHERE f.file_id=c.file_id) AS links
            """;

    /** 同一行的文件、生命周期、用途策略与引用状态快照。 */
    record Row(String id,String storageId,String tenant,String resource,String source,String state,long version,String filename,
               String uploader,String type,long bytes,FilePolicies.Template policy,String override,Long start,Long end,Long deadline,
               long created,long updated,Long orphan,Long trashed,Long due,Long retain,String publicId,long publication,
               boolean published,int links,boolean reserved,String cleanup,boolean sourceWritable,java.time.Instant scopeUntil) {
        boolean local() { return LOCAL.equals(source) && RESOURCE.equals(resource) && tenant==null; }
        boolean active(long now) {
            return "ACTIVE".equals(state) && (start==null || start<=now) && (until()==null || now<until());
        }
        Long until() { return end==null?deadline:deadline==null?end:Long.valueOf(Math.min(deadline,end)); }
        String accessMode(long now) {
            if (!local() || !active(now) || "PRIVATE".equals(override)) return "PRIVATE";
            String limit=policy.settings().path("access").asText();
            if (published && "PUBLIC".equals(limit) && override==null && links==1) return "PUBLIC";
            return "SHARED".equals(override) && "SHARED".equals(limit) && policy.settings().path("allowShare").asBoolean() ? "SHARED":"PRIVATE";
        }
        String path() { return "/files/v1/public/"+publicId+"/"+publication; }
        boolean usable(String op,Rights auth,long now) {
            if (!local() && MUTATIONS.contains(op) && !sourceWritable) return false;
            if (!auth.permits(op,tenant) || cleanup!=null) return false;
            boolean detail=auth.permits("detail",tenant);
            boolean standalone=local() && links==1;
            return switch(op) {
                case "read","detail" -> true;
                case "references" -> detail;
                case "preview","download" -> detail && auth.permits("references",tenant) && active(now) && links>0
                        && (!"preview".equals(op) || type.startsWith("image/"))
                        && !ImageUse.TENANT_MEMBER.equals(resource) && !Artifact.RESOURCE.equals(resource);
                case "disable" -> state.equals("ACTIVE");
                case "enable" -> state.equals("DISABLED") && links>0;
                case "configure" -> Set.of("ACTIVE","DISABLED","ORPHAN").contains(state);
                case "delete" -> !reserved && (links==0 || standalone) && Set.of("ACTIVE","DISABLED","ORPHAN").contains(state);
                case "restore" -> state.equals("TRASHED") && auth.permits("trash",tenant);
                case "purge" -> state.equals("TRASHED") && auth.permits("trash",tenant) && due!=null && now>=due
                        && (retain==null || now>=retain) && (links==0 || standalone) && !reserved;
                case "publish" -> standalone && !published && PUBLIC.equals(policy.purpose()) && override==null &&
                        "PUBLIC".equals(policy.settings().path("access").asText()) && usable("download",auth,now);
                case "unpublish" -> detail && published && standalone;
                default -> false;
            };
        }
        List<String> operations(Rights auth,long now) {
            return ACTIONS.get(OBJECT).stream().filter(a->usable(a,auth,now)).map(a->code(OBJECT,a)).toList();
        }
        Map<String,Object> view(Rights auth,long now) {
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("fileId",id);
            result.put("version",String.valueOf(version));
            if (local()) {
                result.put("filename",filename);
                if (uploader!=null) result.put("uploaderLabel",uploader);
            }
            if (tenant!=null) result.put("tenantId",tenant);
            result.put("contentType",type);
            result.put("size",Math.toIntExact(bytes));
            result.put("storageId",storageId);
            result.put("purpose",policy.purpose());
            result.put("status",state);
            result.put("policyId",policy.id());
            result.put("policyVersion",Long.toString(policy.version()));
            var overrides=new LinkedHashMap<String,Object>();
            if (override!=null) overrides.put("access",override);
            date(overrides,"accessibleFrom",start);
            date(overrides,"accessibleUntil",end);
            result.put("overrides",overrides);
            result.put("effectiveAccess",accessMode(now));
            date(result,"effectiveAccessibleFrom",start);
            date(result,"effectiveAccessibleUntil",until());
            date(result,"retainUntil",retain);
            date(result,"createdAt",created);
            date(result,"trashedAt",trashed);
            date(result,"purgeAfter",due);
            var reasons=new ArrayList<String>();
            if (!local()) reasons.add("SOURCE_LIMIT");
            if ("PRIVATE".equals(policy.settings().path("access").asText())) reasons.add("POLICY_LIMIT");
            if (!"ACTIVE".equals(state)) reasons.add("FILE_STATE");
            else if (!active(now)) reasons.add("TIME_WINDOW");
            if (!local() && links>0 && auth.permits("references",tenant) && auth.permits("detail",tenant)) reasons.add("IN_USE");
            result.put("restrictionReasons",reasons);
            result.put("operations",operations(auth,now));
            return result;
        }
    }

    private Row row(ResultSet r,Filter filter) throws SQLException {
        return new Row(r.getString("file_id"),r.getString("storage_id"),r.getString("tenant_id"),r.getString("resource_code"),r.getString("source_id"),
                r.getString("state"),r.getLong("revision"),r.getString("filename"),r.getString("uploader_id"),r.getString("media"),r.getLong("byte_count"),
                new FilePolicies.Template(r.getString("policy_id"),r.getString("purpose"),r.getLong("template_version"),
                        data.decode(r.getString("settings"),ObjectNode.class)),r.getString("access_mode"),
                r.getObject("starts_at",Long.class),r.getObject("ends_at",Long.class),r.getObject("deadline",Long.class),
                r.getLong("created_at"),r.getLong("updated_at"),r.getObject("orphan_at",Long.class),r.getObject("trashed_at",Long.class),r.getObject("purge_after",Long.class),
                r.getObject("retain_until",Long.class),r.getString("public_id"),r.getLong("publication"),
                r.getBoolean("published"),r.getInt("links"),r.getString("reservation")!=null,r.getString("cleanup_id"),
                filter.writes.contains(new Target(r.getString("source_id"),r.getString("resource_code"),r.getString("tenant_id"))),
                filter.until());
    }

    /** 由已核定来源和组织生成的 SQL 谓词及参数。 */
    record Target(String source,String resource,String tenant) {}
    record Filter(String where,Map<String,Object> args,Set<Target> writes,java.time.Instant until,boolean empty) {
        void check(java.time.Clock clock) { access(until==null || until.isAfter(clock.instant())); }
        Filter limitedTo(java.time.Instant end) {
            return until==null || end.isBefore(until)?new Filter(where,args,writes,end,empty):this;
        }
        Filter(String where,Map<String,Object> args) { this(where,args,Set.of(),null,false); }
    }
    Filter scoped(Rights auth,String action,String operation,String selected) {
        var until=auth.until();
        var clauses=new ArrayList<String>();
        var writes=new HashSet<Target>();
        Map<String,Object> args=new HashMap<>();
        boolean platform=selected==null && auth.permits("read",null) && auth.permits(operation,null);
        if (platform) clauses.add("(u.source_id='file' AND c.resource_code='PLATFORM:iam-platform:file-object' AND c.tenant_id IS NULL)");
        var tenants=new HashSet<>(auth.cross());
        tenants.removeIf(id->!auth.permits("read",id) || !auth.permits(operation,id) || selected!=null && !selected.equals(id));
        record Group(String source,boolean org) {}
        var groups=new LinkedHashMap<Group,List<FileSources.Route>>();
        for (var route:sources.directory()) {
            var resource=route.resource();
            boolean org=Set.of(ImageUse.TENANT_MEMBER,ImageUse.TENANT,Artifact.RESOURCE).contains(resource);
            if (LOCAL.equals(route.provider().source()) || (org?tenants.isEmpty():!platform)) continue;
            groups.computeIfAbsent(new Group(route.provider().source(),org),ignored->new ArrayList<>()).add(route);
        }
        for (var group:groups.entrySet()) {
            boolean org=group.getKey().org();
            var rules=sources.metadata(auth.actor(),group.getValue(),action,org?tenants:null);
            for (var rule:rules) {
                if (rule.until()!=null && rule.until().isBefore(until)) until=rule.until();
                if (rule.writable()) {
                    if (org) for (String tenant:rule.tenantIds()) writes.add(new Target(group.getKey().source(),rule.resource(),tenant));
                    else writes.add(new Target(group.getKey().source(),rule.resource(),null));
                }
                String index="s"+clauses.size();
                args.put(index,rule.resource());
                args.put(index+"source",group.getKey().source());
                if (org) args.put(index+"ids",rule.tenantIds());
                clauses.add("(c.resource_code=:"+index+" AND u.source_id=:"+index+"source AND c.tenant_id "+
                        (org?"IN (:"+index+"ids)":"IS NULL")+")");
            }
        }
        access(until.isAfter(data.fileClock.instant()));
        // 空交集不查库，避免把权限收窄误报为 SQL 防护故障。保留拒绝谓词作为兜底。
        String where=clauses.isEmpty()?" (1=0) ":" ("+String.join(" OR ",clauses)+") ";
        return new Filter(where,args,writes,until,clauses.isEmpty());
    }
    private static final String ACCESS_SQL="""
            CASE WHEN u.source_id='file' AND o.state='ACTIVE' AND (o.expires_at IS NULL OR o.expires_at>:now) AND (c.starts_at IS NULL OR c.starts_at<=:now)
             AND (c.ends_at IS NULL OR c.ends_at>:now) AND c.access_mode IS NULL AND c.published=true
             AND p.purpose='PUBLIC_RESOURCE' AND p.access_limit='PUBLIC'
             AND (SELECT COUNT(*) FROM file_reference f WHERE f.file_id=c.file_id)=1 THEN 'PUBLIC'
             WHEN u.source_id='file' AND o.state='ACTIVE' AND (o.expires_at IS NULL OR o.expires_at>:now) AND (c.starts_at IS NULL OR c.starts_at<=:now)
             AND (c.ends_at IS NULL OR c.ends_at>:now) AND c.access_mode='SHARED'
             AND p.access_limit='SHARED' THEN 'SHARED'
             ELSE 'PRIVATE' END
            """;
    Object list(Rights auth,Map<String,String> q,boolean trash,boolean totals) {
        input(Set.of("page","pageSize","keyword","tenantId","purpose","contentType","status","access","storageId","from","to")
                .containsAll(q.keySet()) && (!totals || !q.containsKey("page") && !q.containsKey("pageSize")));
        input(!q.containsKey("purpose") || FilePolicies.PURPOSES.contains(q.get("purpose")));
        input(!q.containsKey("status") || STATES.contains(q.get("status")));
        input(!q.containsKey("access") || Set.of("PRIVATE","SHARED","PUBLIC").contains(q.get("access")));
        if (trash) access(auth.any("trash"));
        var scope=scoped(auth,"LIST",trash?"trash":"read",q.get("tenantId"));
        var args=scope.args;
        long now=data.fileClock.millis();
        args.put("now",now);
        var where=new StringBuilder(FROM+" WHERE "+scope.where+(trash?
                " AND o.state IN ('TRASHED','PURGING')":" AND o.state NOT IN ('TRASHED','PURGING','PURGED')"));
        var columns=Map.of("purpose","p.purpose","contentType","c.media","status","o.state","access","("+ACCESS_SQL+")","storageId","c.storage_id");
        columns.forEach((name,column)->{
            if (q.containsKey(name)) {
                where.append(" AND ").append(column).append("=:").append(name);
                args.put(name,q.get(name));
            }
        });
        if (q.containsKey("keyword")) {
            where.append(" AND u.source_id='file' AND LOCATE(:keyword,c.filename)>0");
            args.put("keyword",q.get("keyword"));
        }
        String date=trash?"c.trashed_at":"o.created_at";
        window(q,where,args,date);
        var db=new NamedParameterJdbcTemplate(data.db);
        if (totals) {
            if (scope.empty()) return Map.of("count","0","bytes","0","uploadedToday","0","pendingCleanup","0","asOf",iso(now));
            args.put("today",Math.floorDiv(now,DAY)*DAY);
            var result=db.queryForObject("""
                SELECT COUNT(*),COALESCE(SUM(c.byte_count),0),COUNT(CASE WHEN o.created_at>=:today THEN 1 END),
                COUNT(CASE WHEN o.state='ORPHAN' THEN 1 END)
                """+where,args,(r,n)->Map.of("count",r.getString(1),"bytes",r.getString(2),"uploadedToday",r.getString(3),
                    "pendingCleanup",r.getString(4),"asOf",iso(now)));
            scope.check(data.fileClock);
            return result;
        }
        var page=new Page(q);
        long count=scope.empty()?0L:db.queryForObject("SELECT COUNT(*) "+where,args,Long.class);
        List<Row> rows=scope.empty()?List.of():db.query(COLUMNS+where+" ORDER BY "+date+" DESC,c.file_id DESC LIMIT "+page.size()+" OFFSET "+page.start(),args,(rs,n)->row(rs,scope));
        // 只对本页已授权的回收站对象批量附加作业号，刷新页面后仍能跟踪失败与重试。
        var jobs=new HashMap<String,String>();
        if (trash) {
            var ids=rows.stream().filter(r->auth.permits("purge",r.tenant()) && (r.local() || r.sourceWritable()))
                    .map(Row::id).toList();
            if (!ids.isEmpty()) db.query("""
                    SELECT f.file_id,f.job_id FROM file_cleanup f JOIN file_catalog c ON c.file_id=f.file_id
                    WHERE f.file_id IN (:ids) AND f.revision=c.revision AND f.job_kind='PURGE'
                      AND (f.job_id=c.cleanup_id OR f.error_code='CleanupBlocked')
                    """,Map.of("ids",ids),(org.springframework.jdbc.core.RowCallbackHandler)
                    r->jobs.put(r.getString(1),r.getString(2)));
        }
        var result=new LinkedHashMap<>(page.result(rows.stream().map(r->{
            var view=r.view(auth,now);
            if (jobs.containsKey(r.id())) view.put("cleanupJobId",jobs.get(r.id()));
            return view;
        }).toList(),count));
        boolean canUpload=!trash && auth.permits("read",null) && auth.permits("upload",null);
        result.put("operations",canUpload?List.of(code(OBJECT,"upload")):List.of());
        if (!trash) result.put(MULTIPART_ENABLED,canUpload && data.spaces.multipartEnabled());
        scope.check(data.fileClock);
        return result;
    }

    static void window(Map<String,String> q,StringBuilder sql,Map<String,Object> args,String date) {
        Long from=time(q.get("from")),to=time(q.get("to"));
        input(from==null || to==null || from<to);
        if (from!=null) { sql.append(" AND ").append(date).append(">=:startAt"); args.put("startAt",from); }
        if (to!=null) { sql.append(" AND ").append(date).append("<:endAt"); args.put("endAt",to); }
    }

    Row get(Filter scope,String id,boolean lock) {
        if (scope.empty()) {
            scope.check(data.fileClock);
            throw new FileFailure(404,"ObjectNotFound");
        }
        var args=new HashMap<>(scope.args);
        args.put("id",id);
        var rows=new NamedParameterJdbcTemplate(data.db).query(COLUMNS+FROM+" WHERE c.file_id=:id AND "+scope.where+
                (lock?" FOR UPDATE":""),args,(rs,n)->row(rs,scope));
        scope.check(data.fileClock);
        found(rows.size()==1);
        return rows.getFirst();
    }

    Row detail(Rights auth,String id,String operation) {
        access(auth.any(operation));
        var r=get(scoped(auth,"DETAIL",operation,null),id,false);
        found(!"PURGED".equals(r.state) && (r.trashed==null || auth.permits("trash",r.tenant)));
        return r;
    }
}
