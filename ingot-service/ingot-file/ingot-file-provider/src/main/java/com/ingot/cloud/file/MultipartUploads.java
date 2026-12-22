package com.ingot.cloud.file;

import java.io.*;
import java.security.*;
import java.util.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import lombok.RequiredArgsConstructor;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;

/**
 * <p>分片只在隔离文件库中暂存。每次读取一片，按上传行锁串行提交、取消与完成。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
final class MultipartUploads {
    static final int SIZE=8*1024*1024;
    private final FileData data;

    static boolean multi(UploadInput in) { return "MULTIPART".equals(in.mode()); }

    static int count(UploadInput in) { return Math.toIntExact((in.size()-1)/SIZE+1); }

    static int length(UploadInput in,int no) {
        input(no>=1 && no<=count(in) && no<=10000);
        return (int)Math.min(SIZE,in.size()-(long)(no-1)*SIZE);
    }

    static String policyId(UploadInput in) { return Objects.requireNonNullElse(in.policyId(),ATTACHMENT); }

    void register(Actor actor,String id,long now) {
        data.db.update("INSERT INTO file_multipart VALUES(?,?,?)",id,FileBindings.hash(actor.key()),now);
    }

    private ObjectNode summary(FileData.Row row) {
        var in=row.input();
        return data.json.createObjectNode().put("uploadId",row.id()).put("purpose",in.purpose())
                .put("filename",in.filename()).put("contentType",in.contentType()).put("size",in.size())
                .put("sha256",in.sha256()).put("policyId",policyId(in)).put("receivedBytes",row.received())
                .put("expiresAt",iso(row.expires())).put("state",row.state());
    }

    Map<String,Object> list(Actor actor,Map<String,String> q) {
        input(Set.of("page","pageSize","mode").containsAll(q.keySet()) && "MULTIPART".equals(q.get("mode")));
        var page=new Page(q);
        // 旧页面或在途查询可能晚于开关关闭。保留分页信息，不读取已暂停的会话。
        boolean enabled=data.spaces.multipartEnabled();
        var result=new LinkedHashMap<>(enabled?pending(actor,page):page.result(List.of(),0));
        result.put(MULTIPART_ENABLED,enabled);
        return result;
    }

    private Map<String,Object> pending(Actor actor,Page page) {
        String from="""
                 FROM file_upload u JOIN file_multipart m ON m.upload_id=u.upload_id
                 WHERE m.actor_hash=? AND u.actor_key=? AND u.expires_at>? AND u.state IN ('CREATED','VALIDATING','RECEIVED')
                """;
        Object[] args={FileBindings.hash(actor.key()),actor.key(),data.fileClock.millis()};
        return data.tx.execute(tx->{
            long total=data.db.queryForObject("SELECT COUNT(*)"+from,Long.class,args);
            var items=data.db.query("SELECT u.*"+from+" ORDER BY m.created_at DESC,u.upload_id DESC LIMIT "+page.size()
                    +" OFFSET "+page.start(),(r,n)->summary(data.row(r,n)),args);
            return page.result(items,total);
        });
    }

    private List<ObjectNode> parts(String id) {
        return data.db.query("SELECT part_no,byte_count,digest FROM file_upload_part WHERE upload_id=? ORDER BY part_no",
                (r,n)->part(r.getInt(1),r.getInt(2),r.getString(3)),id);
    }

    private ObjectNode part(int no,int bytes,String digest) {
        return data.json.createObjectNode().put("partNo",no).put("size",bytes).put("sha256",digest);
    }

    ObjectNode detail(FileData.Row row) {
        var out=summary(row).put("mode","MULTIPART").put("maxBytes",row.grant().maxBytes()).put("partSize",SIZE);
        out.remove("filename");
        if ("BOUND".equals(row.state())) out.put("fileId",row.file());
        out.putArray("parts").addAll(parts(row.id()));
        return out;
    }

    void validate(FileData.Row row,ObjectNode body) {
        keys(body,"sha256","parts");
        input(body.path("parts").isArray() && row.input().sha256().equals(text(body,"sha256")));
        var parts=parts(row.id());
        state(parts.size()==count(row.input()) && parts.size()==body.get("parts").size());
        for (int i=0;i<parts.size();i++) {
            var item=parts.get(i);
            state(item.path("partNo").intValue()==i+1 && item.path("size").intValue()==length(row.input(),i+1)
                    && item.equals(body.path("parts").get(i)));
        }
    }

    Object save(FileData.Row row,int no,byte[] bytes,String digest) {
        found(data.spaces.multipartEnabled());
        input(multi(row.input()) && length(row.input(),no)==bytes.length);
        return data.tx.execute(tx->{
            var current=data.db.queryForObject("SELECT * FROM file_upload WHERE upload_id=? FOR UPDATE",data::row,row.id());
            if (current.expires()<=data.fileClock.millis()) throw new FileFailure(410,"UploadExpired");
            state("CREATED".equals(current.state()));
            var hashes=data.db.queryForList("SELECT digest FROM file_upload_part WHERE upload_id=? AND part_no=?",String.class,row.id(),no);
            if (hashes.isEmpty()) {
                data.db.update("INSERT INTO file_upload_part VALUES(?,?,?,?,?)",row.id(),no,digest,bytes.length,bytes);
                data.db.update("UPDATE file_upload SET received=received+? WHERE upload_id=?",bytes.length,row.id());
            } else state(hashes.getFirst().equals(digest));
            return part(no,bytes.length,digest);
        });
    }

    InputStream stream(FileData.Row row,Transfers.Lease lease) {
        // 中止时不能让 SequenceInputStream.close 继续取出后面的所有片。
        return new InputStream() {
            private int no;
            private ByteArrayInputStream current;
            private boolean availablePart() {
                if (current!=null && current.available()>0) return true;
                if (no>=count(row.input())) return false;
                lease.check();
                current=null;
                int index=++no;
                var payload=data.db.queryForObject("SELECT payload FROM file_upload_part WHERE upload_id=? AND part_no=?",
                        byte[].class,row.id(),index);
                state(payload!=null && payload.length==length(row.input(),index));
                current=new ByteArrayInputStream(payload);
                return true;
            }
            @Override public int read() { return availablePart()?current.read():-1; }
            @Override public int read(byte[] b,int off,int len) {
                Objects.checkFromIndexSize(off,len,b.length);
                if (len==0) return 0;
                return availablePart()?current.read(b,off,len):-1;
            }
            @Override public void close() { current=null; no=count(row.input()); }
        };
    }

    static void verify(InputStream raw,FileData.Row row) throws IOException,NoSuchAlgorithmException {
        var digest=MessageDigest.getInstance("SHA-256");
        var in=new DigestInputStream(raw,digest);
        long bytes=0;
        byte[] buffer=new byte[65536];
        byte[] head=new byte[5],tail=new byte[1024];
        for (int n;(n=in.read(buffer))!=-1;) {
            if (bytes<5) System.arraycopy(buffer,0,head,(int)bytes,(int)Math.min(5-bytes,n));
            int keep=Math.min(n,tail.length);
            System.arraycopy(tail,keep,tail,0,tail.length-keep);
            System.arraycopy(buffer,n-keep,tail,tail.length-keep,keep);
            bytes+=n;
            input(bytes<=row.input().size());
        }
        state(bytes==row.input().size() && row.input().sha256().equals(HexFormat.of().formatHex(digest.digest())));
        if (PDF.equals(row.input().contentType())) LocalFiles.pdf(head,tail,bytes);
    }

    static void discard(FileData d,String id) {
        d.db.update("DELETE FROM file_upload_part WHERE upload_id=?",id);
        d.db.update("DELETE FROM file_multipart WHERE upload_id=?",id);
    }
}
