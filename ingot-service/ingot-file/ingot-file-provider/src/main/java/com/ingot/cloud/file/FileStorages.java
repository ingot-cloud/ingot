package com.ingot.cloud.file;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.ManagementGate.Rights;
import com.ingot.cloud.file.api.FileProtocol.Actor;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>受管空间只登记部署别名。显示容量按来源裁剪，写入在同一空间锁下核对版本和实际占用。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class FileStorages {
    private final FileData data;
    private final FileDirectory directory;
    private final ManagementGate gate;
    private final FileConfiguration.Settings settings;
    private static final Set<String> STATES=Set.of("ACTIVE","DRAINING","DISABLED");
    private static final Set<String> SPACE_KEYS=Set.of("page","pageSize","status");
    private static final Set<String> QUOTA_KEYS=Set.of("page","pageSize","storageId","tenantId");
    private static final String TENANT="[1-9][0-9]{0,18}";

    /** 只有已开放能力和直接授予的动作可以下发，迁移另行开放。 */
    private List<String> operations(Rights auth) {
        if (!data.spaces.enabled()) return List.of();
        var actions=new ArrayList<>(List.of("read","create","update","quota"));
        if (data.spaces.migrationEnabled()) actions.add("migrate");
        return actions.stream().filter(a->auth.permits(a,null)).map(a->code(STORAGE,a)).toList();
    }

    private Map<String,Object> storage(Rights auth,ResultSet r) throws SQLException {
        var out=new LinkedHashMap<String,Object>();
        out.put("id",r.getString("storage_id"));
        out.put("name",r.getString("display_name"));
        out.put("version",r.getString("revision"));
        out.put("driver",Objects.requireNonNullElse(r.getString("driver"),settings.driver()));
        out.put("configRef",r.getString("config_ref"));
        out.put("status",r.getString("status"));
        out.put("usedBytes",LongNode.valueOf(r.getLong("visible_used")));
        if (r.getObject("quota_bytes")!=null) out.put("quotaBytes",LongNode.valueOf(r.getLong("quota_bytes")));
        out.put("operations",operations(auth));
        return out;
    }

    private Map<String,Object> quota(ResultSet r) throws SQLException {
        var out=new LinkedHashMap<String,Object>();
        out.put("id",r.getString("quota_id"));
        out.put("storageId",r.getString("storage_id"));
        if (!r.getString("tenant_key").isEmpty()) out.put("tenantId",r.getString("tenant_key"));
        out.put("version",r.getString("revision"));
        out.put("limitBytes",LongNode.valueOf(r.getObject("limit_bytes")==null
                ?data.spaces.siteLimitBytes():r.getLong("limit_bytes")));
        out.put("usedBytes",LongNode.valueOf(r.getLong("visible_used")));
        out.put("reservedBytes",LongNode.valueOf(r.getLong("visible_reserved")));
        return out;
    }

    Object list(Actor actor,Map<String,String> q,boolean quotas) {
        if (quotas) found(data.spaces.enabled());
        var auth=gate.check(actor,STORAGE);
        auth.require("read",null);
        input((quotas?QUOTA_KEYS:SPACE_KEYS).containsAll(q.keySet()));
        var page=new Page(q);
        if (q.containsKey("status")) input(STATES.contains(q.get("status")));
        if (q.containsKey("tenantId")) {
            input(q.get("tenantId").matches(TENANT));
            auth.require("read",q.get("tenantId"));
        }
        if (q.containsKey("storageId")) input(q.get("storageId").matches("[a-zA-Z0-9_-]{1,36}"));
        var scope=directory.scoped(auth,"LIST","read",null);
        var args=new HashMap<>(scope.args());
        args.putAll(q);
        String from;
        if (quotas) {
            var tenants=auth.cross().stream().filter(t->auth.permits("read",t)).toList();
            from=" FROM file_quota s WHERE (s.tenant_key=''";
            if (!tenants.isEmpty()) {
                args.put("tenants",tenants);
                from+=" OR s.tenant_key IN (:tenants)";
            }
            from+=")";
            if (q.containsKey("tenantId")) from+=" AND s.tenant_key=:tenantId";
            if (q.containsKey("storageId")) from+=" AND s.storage_id=:storageId";
            // 尚未设置限额的归属随可见文件出现，不能从空行或总数推测隐藏业务是否上传过。
            from+=" AND (s.revision>0 OR EXISTS (SELECT 1 FROM "+BALANCES+" c JOIN file_upload u ON u.file_id=c.file_id "+
                    "WHERE c.storage_id=s.storage_id AND COALESCE(c.tenant_id,'')=s.tenant_key AND "+scope.where()+"))";
        } else from=" FROM file_storage s"+(q.containsKey("status")?" WHERE s.status=:status":"");
        return page(auth,scope,quotas,page,from,args);
    }

    private Object page(Rights auth,FileDirectory.Filter scope,boolean quotas,Page page,String from,Map<String,Object> args) {
        var db=new NamedParameterJdbcTemplate(data.db);
        // 平台自用配额固定排在组织之前，第一页即可判断是否首次设置。
        String order=quotas?"CASE WHEN s.tenant_key='' THEN 0 ELSE 1 END,s.created_at DESC,s.quota_id"
                :"s.created_at DESC,s.storage_id";
        String query="SELECT s.*,"+usage(scope,quotas)+from+" ORDER BY "+order+
                " DESC LIMIT "+page.size()+" OFFSET "+page.start();
        return data.tx.execute(tx->{
            long count=db.queryForObject("SELECT COUNT(*)"+from,args,Long.class);
            var rows=db.query(query,args,(r,n)->quotas?quota(r):storage(auth,r));
            scope.check(data.fileClock);
            return page.result(rows,count);
        });
    }

    // 复用当前目录的来源范围，不能凭借旧副本查看已收窄的归属。
    private static final String BALANCES="""
            (SELECT file_id,resource_code,storage_id,tenant_id,used_bytes,reserved_bytes FROM file_catalog
             UNION ALL SELECT r.file_id,f.resource_code,r.storage_id,r.tenant_id,r.used_bytes,r.reserved_bytes
             FROM file_replica r JOIN file_catalog f ON r.file_id=f.file_id)
            """;
    private String usage(FileDirectory.Filter scope,boolean owner) {
        String filter=" FROM "+BALANCES+" c JOIN file_upload u ON u.file_id=c.file_id WHERE c.storage_id=s.storage_id"+
                (owner?" AND COALESCE(c.tenant_id,'')=s.tenant_key":"")+" AND "+scope.where()+")";
        return "(SELECT COALESCE(SUM(c.used_bytes),0)"+filter+" AS visible_used"+
                (owner?",(SELECT COALESCE(SUM(c.reserved_bytes),0)"+filter+" AS visible_reserved":"");
    }

    static String tenant(ObjectNode body) {
        if (!body.has("tenantId")) return null;
        var value=text(body,"tenantId");
        input(value.matches(TENANT));
        return value;
    }

    private Long limit(ObjectNode body,String key,boolean clearable) {
        var node=body.path(key);
        if (node.isNull() && clearable) return null;
        input(node.isIntegralNumber() && node.canConvertToLong() && node.longValue()>=0);
        if (node.longValue()>data.spaces.siteLimitBytes()) throw new FileFailure(413,"FileLimitExceeded");
        return node.longValue();
    }

    private static void fits(long used,long reserved,long limit) {
        if (used+reserved>limit) throw new FileFailure(413,"FileLimitExceeded");
    }

    private String create(ObjectNode body) {
        keys(body,"name","configRef","driver","quotaBytes","reason");
        String alias=text(body,"configRef");
        var driver=data.spaces.aliases().get(alias);
        input(driver!=null && driver.name().equals(text(body,"driver")));
        Long quota=body.has("quotaBytes")?limit(body,"quotaBytes",false):null;
        var id=UUID.randomUUID().toString();
        try {
            data.db.update("INSERT INTO file_storage VALUES(?,1,?,?,?,'ACTIVE',?,0,0,?)",
                    id,text(body,"name"),driver.name(),alias,quota,data.fileClock.millis());
        } catch (DuplicateKeyException duplicate) {
            throw new FileFailure(409,"FileStateConflict");
        }
        return id;
    }

    private void update(String id,ObjectNode body,Map<String,Object> row) {
        keys(body,"expectedVersion","name","status","quotaBytes","reason");
        input(body.has("name") || body.has("status") || body.has("quotaBytes"));
        revision(text(body,"expectedVersion").equals(row.get("revision").toString()));
        String name=body.has("name")?text(body,"name"):(String)row.get("display_name");
        String status=body.has("status")?text(body,"status"):(String)row.get("status");
        input(STATES.contains(status));
        if (body.has("status") && FileMigrations.busy(data,id)) throw new FileFailure(409,"FileInUse");
        if ("DISABLED".equals(status)) {
            if (!data.db.queryForList("SELECT file_id FROM file_replica WHERE storage_id=? LIMIT 1",id).isEmpty())
                throw new FileFailure(409,"FileInUse");
            if (!data.db.queryForList("""
                    SELECT c.file_id FROM file_catalog c JOIN file_object o ON o.file_id=c.file_id
                    WHERE c.storage_id=? AND o.state<>'PURGED' LIMIT 1
                    """,id).isEmpty()) throw new FileFailure(409,"FileInUse");
        }
        Long quota=body.has("quotaBytes")?limit(body,"quotaBytes",true):(Long)row.get("quota_bytes");
        if (body.has("quotaBytes")) fits((long)row.get("used_bytes"),(long)row.get("reserved_bytes"),
                quota==null?data.spaces.siteLimitBytes():quota);
        state(data.db.update("UPDATE file_storage SET display_name=?,status=?,quota_bytes=?,revision=revision+1 WHERE storage_id=?",
                name,status,quota,id)==1);
    }

    private void setQuota(String id,String owner,ObjectNode body) {
        keys(body,"tenantId","expectedVersion","limitBytes","reason");
        long limit=limit(body,"limitBytes",false);
        FileCapacity.ensureOwner(data,id,owner);
        var row=data.db.queryForMap("SELECT * FROM file_quota WHERE storage_id=? AND tenant_key=? FOR UPDATE",id,owner);
        revision(text(body,"expectedVersion").equals(row.get("revision").toString()));
        fits((long)row.get("used_bytes"),(long)row.get("reserved_bytes"),limit);
        state(data.db.update("UPDATE file_quota SET limit_bytes=?,revision=revision+1 WHERE storage_id=? AND tenant_key=?",
                limit,id,owner)==1);
    }

    /** 涉及实际用量的写入先检查可见范围，禁止用反复调低上限探测隐藏文件大小。 */
    private void checkUsageScope(FileDirectory.Filter scope,String id,String owner) {
        var args=new HashMap<>(scope.args());
        args.put("storage",id);
        args.put("owner",owner);
        String sql="""
                SELECT c.file_id FROM %s c LEFT JOIN file_upload u ON u.file_id=c.file_id
                WHERE c.storage_id=:storage AND (c.used_bytes>0 OR c.reserved_bytes>0)
                """.formatted(BALANCES)+(owner==null?"":" AND COALESCE(c.tenant_id,'')=:owner")+
                " AND CASE WHEN "+scope.where()+" THEN 0 ELSE 1 END=1 LIMIT 1";
        access(new NamedParameterJdbcTemplate(data.db).queryForList(sql,args).isEmpty());
    }

    Object apply(Rights auth,FileDirectory.Filter scope,String target,ObjectNode body,String request,String action,String reason) {
        boolean quota="quota".equals(action);
        String tenant=quota?tenant(body):null;
        auth.require(action,tenant);
        String id=target;
        if ("migrate".equals(action)) {
            found(data.spaces.migrationEnabled());
            checkUsageScope(scope,id,null);
            checkUsageScope(scope,text(body,"targetStorageId"),null);
            return FileMigrations.plan(data,settings,auth,id,body,request,reason);
        }
        if ("create".equals(action)) id=create(body);
        else {
            var rows=data.db.queryForList("SELECT * FROM file_storage WHERE storage_id=? FOR UPDATE",id);
            found(!rows.isEmpty());
            if (quota) {
                String owner=Objects.toString(tenant,"");
                checkUsageScope(scope,id,owner);
                setQuota(id,owner,body);
            } else {
                if (body.has("quotaBytes") || "DISABLED".equals(body.path("status").asText()))
                    checkUsageScope(scope,id,null);
                update(id,body,rows.getFirst());
            }
        }
        String auditId=audit(data,request,auth.actor().member(),null,"STORAGE_"+action.toUpperCase(Locale.ROOT),"COMMITTED",reason);
        data.db.update("INSERT INTO file_storage_audit VALUES(?,?,?)",auditId,id,tenant);
        var args=new HashMap<>(scope.args());
        args.put("space",id);
        args.put("owner",Objects.toString(tenant,""));
        String sql="SELECT s.*,"+usage(scope,quota)+(quota?" FROM file_quota s WHERE s.tenant_key=:owner AND":" FROM file_storage s WHERE")
                +" s.storage_id=:space";
        return new NamedParameterJdbcTemplate(data.db).queryForObject(sql,args,(r,n)->quota?quota(r):storage(auth,r));
    }
}
