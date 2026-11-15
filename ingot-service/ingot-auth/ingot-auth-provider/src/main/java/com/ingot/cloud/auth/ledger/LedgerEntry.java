package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * <p>账本内部的版本化加密文档及可索引字段；禁止通过接口或日志输出载荷。</p>
 * @param id 内部主键，可包含 sid，仅限受信任服务内部
 * @param version 递增 CAS 版本，首次插入为零
 * @param expiresAt UTC 硬期限，控制/撤销墓碑等记录可为空
 * @param payload 由对应领域编码器提供的版本化 JSON，入库前必须加密
 * @param fields 白名单索引字段，完整参与 AAD 校验
 * @author jy
 * @since 1.0.0
 */
public record LedgerEntry(String id, long version, Instant expiresAt, String payload, Map<LedgerField, String> fields) {
    /** 防御性复制索引，统一到 MySQL 微秒精度。 */
    public LedgerEntry {
        Objects.requireNonNull(id);
        Objects.requireNonNull(payload);
        if (id.isBlank() || id.length() > 128 || version < 0) throw new IllegalArgumentException("Invalid ledger key/version");
        expiresAt = expiresAt == null ? null : expiresAt.truncatedTo(ChronoUnit.MICROS);
        var copy = new TreeMap<LedgerField, String>();
        for (var entry : fields.entrySet()) {
            String value = Objects.requireNonNull(entry.getValue());
            if (entry.getKey().isInstant()) value = Instant.parse(value).truncatedTo(ChronoUnit.MICROS).toString();
            if (entry.getKey().isNumber()) value = Long.toString(Long.parseLong(value));
            copy.put(entry.getKey(), value);
        }
        fields = Map.copyOf(copy);
    }

    /** 载荷、索引及主键均不进入默认日志。 */
    @Override
    public String toString() { return "LedgerEntry[redacted, version=" + version + "]"; }
}
