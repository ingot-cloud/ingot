package com.ingot.cloud.file;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.zip.*;

import com.ingot.cloud.file.api.FileAccessProvider;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>平台独立文件的来源。仅登记自有引用，普通业务读取没有该来源的场景。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled","ingot.file.management-enabled"},havingValue="true")
class LocalFiles implements FileAccessProvider {
    private final ManagementGate gate;
    private final FileData data;

    @Bean FileSources.Route localUpload() {
        return new FileSources.Route(UPLOAD,"PLATFORM",false,RESOURCE,"content",this,actor->null,null);
    }
    /** 平台自有资源的受信来源。 */
    @Override public String source() { return LOCAL; }
    /** 先核对平台上传操作，再按所选用途给出上传上限。 */
    @Override public Grant check(Actor actor,UploadInput input) {
        var rights=gate.check(actor,OBJECT);
        rights.require("upload",null);
        var policy=FilePolicies.find(data,Objects.requireNonNullElse(input.policyId(),ATTACHMENT),false);
        FileFailure.access(policy.local());
        input(input.targetId()==null && MEDIA.contains(input.contentType()));
        return new Grant(actor.key(),RESOURCE,"content",null,policy.maximum(),rights.until());
    }
    /** 原件校验完成后，同一事务创建自有引用并登记审计。 */
    @Override public String register(Actor actor,Registration upload) {
        String id=upload.uploadId();
        var rights=gate.check(actor,OBJECT);
        rights.require("upload",null);
        return data.tx.execute(status->{
            var row=data.db.queryForObject("SELECT * FROM file_upload WHERE upload_id=? FOR UPDATE",data::row,id);
            FileFailure.access(row.actor().equals(actor.key()) && LOCAL.equals(row.source()) && row.file().equals(upload.fileId()));
            if (!"VALIDATING".equals(row.state())) return row.state();
            long now=data.fileClock.millis();
            state(row.expires()>now);
            var policy=FilePolicies.find(data,policy(row.input(),row.grant()),true);
            state(policy.local() && policy.accepts(row.input().contentType(),row.received()));
            String file=row.file(),ref=UUID.randomUUID().toString();
            var key=new Key(LOCAL,RESOURCE,null,file,"content");
            String json=data.encode(key),hash=FileBindings.hash(json);
            state(data.db.update("UPDATE file_object SET reservation=NULL,state='ACTIVE' WHERE file_id=? AND state='STAGED' AND reservation=?",file,id)==1);
            data.db.update("INSERT INTO file_reference VALUES(?,?,1,?,?,?)",hash,json,ref,file,LOCAL);
            data.db.update("INSERT INTO file_link_history VALUES(?,?,?,?,?)",file,hash,now,RESOURCE,null);
            data.db.update("UPDATE file_upload SET state='BOUND' WHERE upload_id=?",id);
            data.db.update("UPDATE file_catalog SET revision=revision+1,updated_at=?,uploader_id=? WHERE file_id=?",now,actor.member(),file);
            audit(data,id,actor.member(),file,"UPLOAD","COMMITTED",null);
            return "BOUND";
        });
    }
    /** 只允许终结未绑定的本地上传，已绑定状态保持不变。 */
    @Override public String resolve(String operation,String id,String intent) {
        return data.tx.execute(status->{
            String state=data.db.queryForObject("SELECT state FROM file_upload WHERE upload_id=? AND source_id='file' FOR UPDATE",String.class,id);
            if (Set.of("CANCELLED","EXPIRED","BOUND").contains(state)) return state;
            if ("QUERY".equals(intent)) return "UNKNOWN";
            String terminal="CANCEL".equals(intent)?"CANCELLED":"EXPIRED";
            data.db.update("UPDATE file_upload SET state=? WHERE upload_id=?",terminal,id);
            return terminal;
        });
    }
    /** 自有引用禁止经普通业务内容入口访问。 */
    @Override public List<Decision> access(Actor actor,String action,String variant,List<Item> items,long remainingMillis) {
        return List.of();
    }

    /** 仅下载文档，拒绝扩展名冒充、宏工作簿和失控解压。 */
    static void document(byte[] bytes,String type) {
        if (PDF.equals(type)) {
            input(bytes.length>12 && new String(bytes,0,5,java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-")
                    && new String(bytes,Math.max(0,bytes.length-1024),Math.min(1024,bytes.length),
                        java.nio.charset.StandardCharsets.US_ASCII).stripTrailing().endsWith("%%EOF"));
            return;
        }
        input(XLSX.equals(type));
        try (var zip=new ZipInputStream(new ByteArrayInputStream(bytes))) {
            Set<String> entries=new HashSet<>();
            byte[] buffer=new byte[8192];
            long total=0;
            boolean workbook=false;
            for (ZipEntry e;(e=zip.getNextEntry())!=null;) {
                String name=e.getName();
                input(entries.size()<4096 && entries.add(name) && !name.contains("..") && !name.startsWith("/")
                        && !name.toLowerCase(Locale.ROOT).endsWith(".bin"));
                ByteArrayOutputStream manifest=name.equals("[Content_Types].xml")?new ByteArrayOutputStream():null;
                for (int n;(n=zip.read(buffer))!=-1;) {
                    total+=n;
                    input(total<=256L*1048576);
                    if (manifest!=null) { input(manifest.size()+n<1048576); manifest.write(buffer,0,n); }
                }
                if (manifest!=null) workbook=manifest.toString(java.nio.charset.StandardCharsets.UTF_8)
                        .contains("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml");
            }
            input(workbook && entries.contains("xl/workbook.xml") && entries.contains("_rels/.rels"));
        } catch (IOException|IllegalArgumentException invalid) { throw new FileFailure(415,"FileTypeRejected"); }
    }
}
