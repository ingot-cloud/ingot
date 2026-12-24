package com.ingot.cloud.bff.audit;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.ingot.framework.audit.AuditDocument;

/**
 * <p>仅合并两个服务已经授权的摘要。游标分别记录已消费的末行，未展示的记录留给下一页。</p>
 *
 * @author jy
 * @since 1.0.0
 */
record AuditOverview(int limit, String iam, String file) {
    static AuditOverview parse(int limit, String cursor) {
        if (cursor == null) return new AuditOverview(limit, "", "");
        if (!cursor.matches("[A-Za-z0-9_-]{0,64}~(?:[0-9]{1,16}_[0-9a-f-]{36})?")) {
            throw new IllegalArgumentException("分页游标无效");
        }
        String[] parts = cursor.split("~", -1);
        return new AuditOverview(limit, parts[0], parts[1]);
    }

    Map<String,String> query(String position) {
        var q = new HashMap<String,String>();
        q.put("limit", Integer.toString(limit));
        if (!position.isEmpty()) q.put("cursor", position);
        return q;
    }

    Map<String,Object> merge(JsonNode governance, JsonNode files) {
        JsonNode left = governance.required("items");
        JsonNode right = files.required("items");
        int i = 0, f = 0;
        String nextIam = iam, nextFile = file;
        List<Map<String,String>> rows = new ArrayList<>();
        while (rows.size() < limit && (i < left.size() || f < right.size())) {
            JsonNode a = i < left.size() ? left.get(i).required("record") : null;
            JsonNode b = right.get(f);
            if (a != null && (b == null || !instant(a, "timestamp").isBefore(instant(b, "occurredAt")))) {
                i++;
                String id = a.required("id").asText();
                var actor = a.required("actor");
                var target = a.required("target");
                var reference = governance.path("references").path("member:" + actor.required("memberId").asText());
                var summary = new HashMap<>(Map.of("source", "IAM", "id", id, "occurredAt", a.required("timestamp").asText(),
                        "actor", memberLabel(reference),
                        "action", a.required("changeType").asText(), "result", "COMMITTED",
                        "target", target.path("resource").asText() + " · " + target.path("id").asText()));
                if (visible(reference)) summary.put("actorId", actor.required("memberId").asText());
                rows.add(summary);
                String raw = AuditDocument.timestamp(instant(a, "timestamp")) + "." + id;
                nextIam = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
            } else {
                f++;
                String id = b.required("id").asText();
                var summary = new HashMap<>(Map.of("source", "FILE", "id", id, "occurredAt", b.required("occurredAt").asText(),
                        "actor", b.path("actorLabel").asText(), "action", b.required("action").asText(),
                        "result", b.required("result").asText(), "target",
                        b.path("fileId").asText(b.path("targetId").asText("—"))));
                if (b.hasNonNull("actorId")) summary.put("actorId", b.required("actorId").asText());
                rows.add(summary);
                nextFile = instant(b, "occurredAt").toEpochMilli() + "_" + id;
            }
        }
        if (i < left.size() || f < right.size() || governance.path("hasMore").asBoolean() || files.hasNonNull("nextCursor")) {
            return Map.of("items", rows, "nextCursor", nextIam + "~" + nextFile);
        }
        return Map.of("items", rows);
    }

    static boolean visible(JsonNode reference) {
        return "VISIBLE".equals(reference.path("state").asText());
    }

    static String memberLabel(JsonNode reference) {
        if (visible(reference)) return reference.path("name").asText("未命名成员");
        if ("DELETED".equals(reference.path("state").asText())) return "已删除的成员";
        return "无权查看的成员";
    }

    private static Instant instant(JsonNode item, String field) {
        return Instant.parse(item.required(field).asText());
    }
}
