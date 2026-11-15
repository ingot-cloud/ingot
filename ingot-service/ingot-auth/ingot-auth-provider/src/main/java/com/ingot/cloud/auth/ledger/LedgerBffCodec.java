package com.ingot.cloud.auth.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * <p>BFF内部载荷编码；外层已有账本版本和AEAD保护，不启用任意Java类型反序列化。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerBffCodec {
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    /** 编码结果只能送入内部账本。 */
    public String encode(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException exception) { throw invalid(); }
    }
    /** 只读取调用方指定的已知协议类型，不使用载荷中的类名。 */
    public <T> T decode(String value, Class<T> type) {
        try { return mapper.readValue(value, type); }
        catch (JsonProcessingException exception) { throw invalid(); }
    }
    private IllegalStateException invalid() { return new IllegalStateException("Invalid BFF ledger payload"); }
}
