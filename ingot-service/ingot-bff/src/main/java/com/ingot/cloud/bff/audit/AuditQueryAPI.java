package com.ingot.cloud.bff.audit;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.AuditQuery;
import com.ingot.framework.audit.AuditUnavailable;
import com.ingot.framework.commons.model.support.R;
import feign.FeignException;
import feign.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * <p>统一浏览器审计读入口。依赖故障时不返回空页，不混合两种存储。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequestMapping("/bff/v1/audits")
class AuditQueryAPI {
    private static final Set<String> IAM_FILTERS = Set.of("limit","cursor","actorMemberId","targetType","targetId","changeType","from","until");
    private static final Set<String> FILE_FILTERS = Set.of("limit","cursor","actorId","tenantId","fileId","requestId","action","from","to");
    private static final String IAM = "IAM", FILE = "FILE", ALL = "ALL";
    private final AuditMode mode;
    private final IamAuditReader iam;
    private final FileAuditReader file;
    private final ObjectMapper json;

    AuditQueryAPI(@Value("${ingot.audit.mode:LOCAL}") AuditMode mode, IamAuditReader iam, FileAuditReader file, ObjectMapper json) {
        this.mode = mode;
        this.iam = iam;
        this.file = file;
        this.json = json;
    }

    @GetMapping("/capabilities")
    ResponseEntity<?> capabilities(@RequestParam(name="domain", defaultValue="PLATFORM") String domain) {
        String path = domainPath(domain);
        List<String> sources = new ArrayList<>();
        if (mode != AuditMode.OFF) {
            if (allowed(() -> iam.capability(path))) sources.add(IAM);
            if (path.equals("platform") && allowed(file::capability)) sources.add(FILE);
        }
        return ok(Map.of("mode", mode.name(), "enabled", mode != AuditMode.OFF, "sources", sources,
                "supportsAllSources", mode == AuditMode.CENTRAL && sources.size() == 2));
    }

    @GetMapping
    ResponseEntity<?> page(@RequestParam Map<String,String> parameters) {
        var query = new HashMap<>(parameters);
        String path = domainPath(query.getOrDefault("domain", "PLATFORM"));
        query.remove("domain");
        String source = query.remove("source");
        if (!IAM.equals(source) && !FILE.equals(source) && !ALL.equals(source)) return invalid();
        if (!IAM.equals(source) && !path.equals("platform")) return denied();
        if (mode == AuditMode.OFF) return ok(Map.of("items", List.of(), "references", Map.of(), "hasMore", false));
        int limit;
        try {
            limit = Integer.parseInt(query.getOrDefault("limit", Integer.toString(AuditQuery.DEFAULT_LIMIT)));
        } catch (NumberFormatException ex) {
            return invalid();
        }
        if (limit < 1 || limit > AuditQuery.MAX_LIMIT) return invalid();
        if (IAM.equals(source)) {
            if (!IAM_FILTERS.containsAll(query.keySet())) return invalid();
            return ok(read(() -> iam.page(path, query)));
        }
        if (FILE.equals(source)) {
            if (!FILE_FILTERS.containsAll(query.keySet())) return invalid();
            return ok(filePage(query));
        }
        if (mode != AuditMode.CENTRAL || !Set.of("limit","cursor").containsAll(query.keySet())) return invalid();
        var paging = AuditOverview.parse(limit, query.get("cursor"));
        JsonNode governance = read(() -> iam.page(path, paging.query(paging.iam())));
        JsonNode files = filePage(paging.query(paging.file()));
        return ok(paging.merge(governance, files));
    }

    // File 的原始 actorLabel 是事件主体标识，不能将浏览器传入的过滤值当作待查成员。
    private JsonNode filePage(Map<String, String> filters) {
        var page = read(() -> file.page(filters));
        var items = page.path("items");
        if (!items.isArray() || items.size() > AuditQuery.MAX_LIMIT) throw new AuditUnavailable();
        var ids = new LinkedHashSet<String>();
        for (var item : items) {
            if (!item.isObject()) throw new AuditUnavailable();
            String id = item.path("actorLabel").asText("");
            if (id.matches("[1-9][0-9]{0,19}")) ids.add(id);
        }
        var references = ids.isEmpty() ? json.createObjectNode()
                : read(() -> iam.fileActors(String.join(",", ids)), false);
        for (var item : items) {
            var row = (ObjectNode) item;
            row.remove("actorId");
            String id = row.path("actorLabel").asText("");
            String label = switch (id) {
                case "anonymous" -> "匿名用户";
                case "file-cleanup" -> "系统自动清理";
                default -> {
                    if (!ids.contains(id)) yield "未知操作者";
                    var ref = references.path("member:" + id);
                    if (AuditOverview.visible(ref)) row.put("actorId", id);
                    yield AuditOverview.memberLabel(ref);
                }
            };
            row.put("actorLabel", label);
        }
        return page;
    }

    private static String domainPath(String domain) {
        return switch (domain) {
            case "PLATFORM" -> "platform";
            case "TENANT" -> "tenant";
            default -> throw new IllegalArgumentException("管理域无效");
        };
    }

    private boolean allowed(Supplier<Response> call) {
        try {
            if (!mode.name().equals(read(call, false).asText())) throw new AuditUnavailable();
            return true;
        } catch (Rejected rejected) {
            if (rejected.status == 403 || rejected.status == 404) return false;
            throw rejected;
        }
    }

    private JsonNode read(Supplier<Response> call) {
        return read(call, true);
    }

    private JsonNode read(Supplier<Response> call, boolean checkMode) {
        try (var response = call.get()) {
            if (response.status() == 400 || response.status() == 401 || response.status() == 403 || response.status() == 404) {
                throw new Rejected(response.status());
            }
            if (response.status() != 200 || response.body() == null) throw new AuditUnavailable();
            if (checkMode && !response.headers().getOrDefault(AuditMode.RESPONSE_HEADER, List.of()).contains(mode.name())) {
                throw new AuditUnavailable();
            }
            var envelope = json.readTree(response.body().asInputStream());
            if (!"S0200".equals(envelope.path("code").asText()) || !envelope.hasNonNull("data")) throw new AuditUnavailable();
            return envelope.get("data");
        } catch (IOException | FeignException ex) {
            throw new AuditUnavailable();
        }
    }

    private static ResponseEntity<?> ok(Object data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(R.ok(data));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalid() {
        return error(400, "InvalidArgument", "审计查询条件无效");
    }

    private ResponseEntity<?> denied() {
        return error(403, "ActionDenied", "无权查看该审计来源");
    }

    @ExceptionHandler(Rejected.class)
    ResponseEntity<?> rejected(Rejected rejection) {
        return switch (rejection.status) {
            case 400 -> invalid();
            case 401 -> error(401, "Unauthorized", "请重新登录");
            case 403 -> denied();
            default -> unavailable();
        };
    }

    @ExceptionHandler(AuditUnavailable.class)
    ResponseEntity<?> unavailable() {
        return error(503, "AuditUnavailable", "审计服务暂时不可用");
    }

    private static ResponseEntity<?> error(int status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(R.error(code, message));
    }

    /**
     * <p>来源返回的访问拒绝，避免向浏览器披露内部响应。</p>
     * @author jy
     * @since 1.0.0
     */
    private static final class Rejected extends RuntimeException {
        final int status;
        Rejected(int status) { this.status = status; }
    }
}
