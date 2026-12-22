package com.ingot.cloud.iam.infrastructure.storage;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.file.FileClient;
import com.ingot.framework.file.ImageCommand;
import com.ingot.framework.file.SourceFiles;
import com.ingot.framework.security.data.FieldCrypto;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * <p>导入原件和错误报告由 IAM 绑定租户、任务与产物用途后加密。File 只收密文。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
public class WorkbookFiles {
    /** F1 的 Base64 正文达到此大小必定超限，先按请求元数据拒绝，再校验实际密文。 */
    public static final int PLAIN_LIMIT = FileClient.WORKBOOK_LIMIT / 4 * 3;
    private static final byte[] EMPTY = new byte[0];
    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final SourceFiles files;
    private final FieldCrypto crypto;
    private final FileClient signer;

    /** 使用本实例字段密钥环，停用来源时拒绝导入和取件。 */
    public WorkbookFiles(ObjectProvider<SourceFiles> source, @Value("${INGOT_IAM_FIELD_KEYS}") Path keys,
                         @Value("${ingot.file.source.artifact-key:}") String secret) {
        files = source.getIfAvailable();
        crypto = FieldCrypto.load(keys, "iam");
        signer = files == null ? null : new FileClient("iam", "file", Base64.getDecoder().decode(secret),
                Clock.systemUTC()).workbooks();
    }

    /** 每个私件以不可复用的标识绑定到业务行。 */
    public record Binding(String table, Number tenant, Number task, boolean errors) {
        FieldCrypto.Column column() {
            return new FieldCrypto.Column(table, errors ? "import_errors" : "import_source", tenant);
        }
    }

    /** 写入一次，失败时由服务端到期回收。 */
    public void put(Binding binding, String id, byte[] content) {
        if (content.length >= PLAIN_LIMIT) throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        byte[] body = crypto.encrypt(binding.column(), binding.task(), content).getBytes(StandardCharsets.US_ASCII);
        if (body.length > FileClient.WORKBOOK_LIMIT) throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        call(id, "put", body);
    }

    /** 调用方先校验任务权限，到期或缺失返回空。 */
    public byte[] read(Binding binding, String id) {
        if (id == null) return null;
        byte[] bytes = call(id, "read", EMPTY);
        if (bytes == null) return null;
        return crypto.decrypt(binding.column(), binding.task(), new String(bytes, StandardCharsets.US_ASCII));
    }

    /** 清理回滚或到期的私件。 */
    public void remove(String id) {
        call(id, "remove", EMPTY);
    }

    private byte[] call(String id, String operation, byte[] body) {
        if (files == null || !ImageCommand.validId(id)) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        String path = FileClient.WORKBOOKS + id + "/" + operation;
        var proof = signer.sign(path, body, "");
        var request = HttpRequest.newBuilder(files.origin().resolve(path)).timeout(Duration.ofSeconds(30))
                .headers("X-FC-Caller", proof.caller(), "X-FC-Time", Long.toString(proof.timestamp()),
                        "X-FC-Nonce", proof.nonce(), "X-FC-Signature", proof.signature(),
                        "Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if ("read".equals(operation)) {
                if (response.statusCode() == 404) return null;
                if (response.statusCode() == 200 && response.body().length <= FileClient.WORKBOOK_LIMIT) {
                    return response.body();
                }
            } else if (response.statusCode() == 204) return EMPTY;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException unavailable) {
            // 结果未知时禁止重放写入。
        }
        throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
    }
}
