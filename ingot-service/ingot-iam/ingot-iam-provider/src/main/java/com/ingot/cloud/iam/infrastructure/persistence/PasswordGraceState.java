package com.ingot.cloud.iam.infrastructure.persistence;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * <p>严格限制单个密码周期的状态大小，绝不把未知数据解释为全额可用。</p>
 * @author jy
 * @since 1.0.0
 */
@lombok.extern.slf4j.Slf4j
record PasswordGraceState(int v, int priorUsed, List<Use> uses) {
    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Use(String digest, String state, String operation, String deadline) {}

    static PasswordGraceState parse(String raw) {
        if (raw == null) return new PasswordGraceState(1, 0, new ArrayList<>());
        try {
            if (raw.length() > 16384) throw new IllegalArgumentException();
            var tree = JSON.readTree(raw);
            if (!tree.has("priorUsed") || !tree.has("uses") || !tree.has("v")) throw new IllegalArgumentException();
            var state = JSON.treeToValue(tree, PasswordGraceState.class);
            if (state.v != 1 || state.priorUsed < 0 || state.priorUsed + (long) state.uses.size() > 32)
                throw new IllegalArgumentException();
            var seen = new HashSet<String>();
            int index = 0;
            for (var use : state.uses) {
                if (tree.get("uses").get(index++).size() != ("USED".equals(use.state) ? 2 : 4))
                    throw new IllegalArgumentException();
                if (!use.digest.matches("[0-9a-f]{64}") || !seen.add(use.digest)) throw new IllegalArgumentException();
                if ("RESERVED".equals(use.state)) {
                    if (!use.operation.matches("[0-9a-f]{64}") || !seen.add("op:" + use.operation)
                            || !Instant.parse(use.deadline).toString().equals(use.deadline)) throw new IllegalArgumentException();
                } else if (!"USED".equals(use.state) || use.operation != null || use.deadline != null)
                    throw new IllegalArgumentException();
            }
            return state;
        } catch (Exception invalid) {
            log.error("Invalid account password grace state, admission blocked");
            throw new DataAccessResourceFailureException("Invalid account password grace state");
        }
    }

    int remaining(int limit) { return Math.max(0, limit - priorUsed - uses.size()); }
    String encode() {
        if (uses.isEmpty() && priorUsed == 0) return null;
        try { return JSON.writeValueAsString(this); }
        catch (Exception invalid) { throw new DataAccessResourceFailureException("Cannot persist grace state"); }
    }
}
