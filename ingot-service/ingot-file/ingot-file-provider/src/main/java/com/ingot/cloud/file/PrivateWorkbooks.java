package com.ingot.cloud.file;

import java.io.ByteArrayInputStream;
import java.util.Base64;
import java.util.concurrent.Semaphore;

import com.ingot.framework.file.FileClient;
import com.ingot.framework.file.ImageCommand;
import com.ingot.framework.oss.common.S3Client;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;

import static com.ingot.cloud.file.FileFailure.*;

/**
 * <p>只保管 IAM 加密的临时导入文件。无目录、普通引用及匿名取件入口。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@ConditionalOnProperty(name = {"ingot.file.enabled", "ingot.file.business.enabled"}, havingValue = "true")
class PrivateWorkbooks {
    private static final String PREFIX = "private/workbooks/";
    private static final long DAY_MILLIS = 86_400_000L;
    private static final String TYPE = "application/octet-stream";
    private final FileData data;
    private final FileClient signer;
    private final S3Client storage;
    private final String bucket;
    private final Semaphore slots = new Semaphore(2);

    PrivateWorkbooks(FileData data, S3Client storage, FileConfiguration.Settings settings,
                     @Value("${ingot.file.business.iam.artifact-key}") String secret) {
        this.data = data;
        this.storage = storage;
        this.bucket = settings.bucket();
        this.signer = new FileClient("iam", "file", Base64.getDecoder().decode(secret), data.fileClock).workbooks();
    }

    @Permit
    @PostMapping(FileClient.WORKBOOKS + "{id}/{operation}")
    ResponseEntity<byte[]> transfer(@PathVariable String id, @PathVariable String operation,
                                    HttpServletRequest request) throws Exception {
        input(ImageCommand.validId(id) && request.getQueryString() == null);
        String path = FileClient.WORKBOOKS + id + "/" + operation;
        long length = request.getContentLengthLong();
        input(length >= 0 && length <= FileClient.WORKBOOK_LIMIT);
        String timestamp = request.getHeader("X-FC-Time");
        access(timestamp != null && timestamp.matches("[0-9]{1,18}"));
        var proof = new FileClient.Proof(request.getHeader("X-FC-Caller"),
                Long.parseLong(timestamp), request.getHeader("X-FC-Nonce"),
                request.getHeader("X-FC-Signature"));
        if (!slots.tryAcquire()) throw unavailable();
        try {
            byte[] body = request.getInputStream().readNBytes((int) length);
            access(body.length == length && signer.verify(proof, path, body, "", this::claim));
            long now = data.fileClock.millis();
            if ("put".equals(operation)) {
                input(length > 0);
                // 先记账，断电或业务回滚后仍能回收未确认的对象。
                data.db.update("INSERT INTO file_private_workbook(id,expires_at,ready) VALUES(?,?,FALSE)",
                        id, now + DAY_MILLIS);
                storage.putObject(bucket, PREFIX + id, new ByteArrayInputStream(body), length, TYPE);
                state(data.db.update("UPDATE file_private_workbook SET ready=TRUE WHERE id=?", id) == 1);
            } else if ("read".equals(operation)) {
                input(length == 0);
                found(!data.db.queryForList("SELECT id FROM file_private_workbook WHERE id=? AND ready AND expires_at>?",
                        String.class, id, now).isEmpty());
                try (var in = storage.getObject(bucket, PREFIX + id)) {
                    byte[] bytes = in.readNBytes(FileClient.WORKBOOK_LIMIT + 1);
                    state(bytes.length > 0 && bytes.length <= FileClient.WORKBOOK_LIMIT);
                    return ResponseEntity.ok().header("Cache-Control", "no-store").header("Content-Type", TYPE).body(bytes);
                }
            } else {
                input("remove".equals(operation) && length == 0);
                remove(id);
            }
            return ResponseEntity.noContent().build();
        } finally {
            slots.release();
        }
    }

    private boolean claim(String key, Long expires) {
        try {
            return data.db.update("INSERT INTO file_replay VALUES(?,?)", key, expires) == 1;
        } catch (DuplicateKeyException replay) {
            return false;
        }
    }

    private void remove(String id) throws Exception {
        storage.removeObject(bucket, PREFIX + id);
        data.db.update("DELETE FROM file_private_workbook WHERE id=?", id);
    }

    /** 私件保留期与工作簿一致，不依赖平台回收站永久清理开关。 */
    @Scheduled(fixedDelay = 60000)
    void expire() {
        for (String id : data.db.queryForList("SELECT id FROM file_private_workbook WHERE expires_at<=? "
                + "ORDER BY expires_at LIMIT 100", String.class, data.fileClock.millis())) {
            try {
                remove(id);
            } catch (Exception failure) {
                // 保留原行，下轮继续。拒绝读取过期对象不依赖删除是否成功。
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("私有导入产物回收失败，将重试");
            }
        }
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Void> reject(Exception failure) {
        return ResponseEntity.status(failure instanceof FileFailure f ? f.status : 503).build();
    }
}
