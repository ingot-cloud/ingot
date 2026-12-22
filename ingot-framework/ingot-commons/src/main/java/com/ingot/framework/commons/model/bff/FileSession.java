package com.ingot.framework.commons.model.bff;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.utils.BffOriginPolicy;

/** File 与 Auth 共用的封闭协议。请求不能表达写入、交付、任意 sid 或命令。 */
public final class FileSession {
    private FileSession() {}
    public static final String PATH = "/inner/session-authority/file-session";
    public static final String CALLER = "file-entry";
    public static final String NONCE = "In-Authority-Nonce";
    private static final String ID = "[a-zA-Z0-9_-]{1,128}";
    private static final Pattern READ = route("uploads(/@)?|shares/@|operations/@|references/@/(preview|download)|platform/"
            + "(files(/(statistics|@(/(references|preview|download))?))?|trash|policies(/@)?|audits|storages|shares|quotas|jobs/@)");
    private static final Pattern POST = route("uploads(/@/complete)?|references/@/shares|thumbnails/batch|platform/(files/(batch|@/actions)|policies/@/preview|storages(/@/migrations)?)");
    private static final Pattern PATCH = route("platform/(files|policies|storages)/@");
    private static Pattern route(String path) {
        return Pattern.compile("/api/file/v1/(?:" + path.replace("@", ID) + ")");
    }

    public static boolean allowed(String method, String path) {
        if (path == null || method == null) return false;
        return switch (method) {
            case "GET" -> READ.matcher(path).matches();
            case "HEAD" -> READ.matcher(path).matches() && (path.endsWith("/preview") || path.endsWith("/download"));
            case "POST" -> POST.matcher(path).matches();
            case "PATCH" -> PATCH.matcher(path).matches();
            case "DELETE" -> path.matches("/api/file/v1/(uploads|shares)/" + ID);
            case "PUT" -> path.matches("/api/file/v1/platform/storages/" + ID + "/quota")
                    || path.matches("/files/v1/uploads/[a-f0-9-]{36}(/parts/[1-9][0-9]{0,4})?");
            default -> false;
        };
    }

    public record Request(String requestId, String appId, String site, String originalMethod, String originalPath,
                          String origin, String sessionId, String contextVersion, String clientIp,
                          String userAgent, String deviceFingerprint) {
        public BffAppRegistration application(List<BffAppRegistration> apps) {
            if (requestId == null || !requestId.matches("[a-f0-9-]{36}") || !allowed(originalMethod, originalPath)
                    || !opaque(sessionId) || clientIp == null || clientIp.isBlank() || userAgent == null || userAgent.isBlank()
                    || site == null || !site.startsWith("https://")) throw new IllegalArgumentException();
            var app = BffOriginPolicy.match(site.substring(8), apps);
            if (app == null || !site.equals(app.getOrigin()) || !app.getAppId().equals(appId)
                    || (!site.equals(origin) && (origin != null || !List.of("GET","HEAD").contains(originalMethod)))
                    || (BffConstants.APP_TENANT.equals(appId) ? !opaque(contextVersion) : contextVersion != null)
                    || BffConstants.APP_TENANT.equals(appId) && (originalPath.startsWith("/api/file/v1/platform/")
                    || originalPath.contains("/parts/") || originalPath.startsWith("/api/file/v1/shares/")
                    || originalPath.endsWith("/shares") && "POST".equals(originalMethod)
                    || originalPath.equals("/api/file/v1/uploads") && "GET".equals(originalMethod)))
                throw new IllegalArgumentException();
            return app;
        }
        @Override public String toString() { return "FileSessionRequest[redacted]"; }
    }

    public static boolean opaque(String id) { return id != null && id.matches(BffConstants.OPAQUE_ID_REGEX); }

    public record Result(String requestId, String appId, String domain, String clientId, String sid, String userId,
                         String userType, String tenantId, String contextVersion, String sessionGeneration,
                         String accessToken, String until) {
        public Instant deadline() {
            if (until == null || !until.endsWith("Z")) throw new IllegalArgumentException();
            return Instant.parse(until);
        }
        @Override public String toString() { return "FileSessionResult[redacted]"; }
    }

    public record Binding(String appId, String sessionGeneration, String contextVersion) {
        @Override public String toString() { return "FileSessionBinding[redacted]"; }
    }

    /** 直接覆盖实际传输的全部字节，包括缺省与显式空值的差异。 */
    public static Map<String, Object> proof(String nonce, byte[] body) {
        return Map.of("audience", "in-service-auth", "nonce", nonce, "body", body);
    }

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .withCoercionConfig(LogicalType.Textual, c -> {
                for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean))
                    c.setCoercion(shape, CoercionAction.Fail);
            }).build();

    public static byte[] encode(Object value) throws java.io.IOException { return JSON.writeValueAsBytes(value); }
    public static <T> T decode(byte[] bytes, Class<T> type) throws java.io.IOException {
        return JSON.readValue(bytes, type);
    }
}
