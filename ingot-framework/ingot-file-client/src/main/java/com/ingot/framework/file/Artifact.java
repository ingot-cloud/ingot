package com.ingot.framework.file;

import java.time.Instant;
import java.util.Set;
import com.ingot.cloud.file.api.FileProtocol.*;

/**
 * <p>仅允许受信来源提交导出任务，禁止工作簿一次性材料进入此通道。</p>
 * @author jy
 * @since 1.0.0
 */
public record Artifact(String operationId,String source,String taskId,String ownerKey,String purpose,
                       String filename,long size,String sha256,Instant expiresAt) {
    public static final String RESOURCE="TENANT:iam-tenant:download";
    public static final String PURPOSE="iam-workbook-export";
    public static final long LIMIT=256L*1024*1024;
    public static final String TYPE="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    public Artifact {
        if (!ImageCommand.validId(operationId) || !Set.of("iam.member-workbook","iam.department-workbook").contains(source)
                || !taskId.matches("[1-9][0-9]{0,18}") || !ownerKey.matches("TENANT/[1-9][0-9]{0,18}/[1-9][0-9]{0,18}")
                || !PURPOSE.equals(purpose) || filename.length()>255 || filename.isBlank()
                || filename.chars().anyMatch(c->c<32 || c==127 || c==47 || c==92)
                || size<=0 || size>LIMIT || !sha256.matches("[0-9a-f]{64}") || expiresAt==null)
            throw new IllegalArgumentException("导出产物声明无效");
    }

    public static Actor actor(String owner) {
        String[] parts=owner.split("/");
        return new Actor("TENANT",parts[1],"iam-export",parts[2],"SERVICE","iam");
    }

    public static Key key(String owner,String task) {
        return new Key("iam",RESOURCE,actor(owner).tenant(),task,"artifact");
    }

    public static final String RESOLVE="/inner/file/v1/artifacts/resolve";

    public record Probe(String operationId,String taskId,String uploadId,String intent) {
        public Probe {
            if (!ImageCommand.validId(operationId) || !ImageCommand.validId(uploadId) || !taskId.matches("[1-9][0-9]{0,18}")
                    || !Set.of("QUERY","CANCEL","EXPIRE").contains(intent)) throw new IllegalArgumentException();
        }
    }
    public record Resolution(String state,Long taskVersion,String refId,Long generation) {
        public static Resolution unknown() { return new Resolution("UNKNOWN",null,null,null); }
    }

    public record Reservation(String fileId,String uploadId) {}
}
