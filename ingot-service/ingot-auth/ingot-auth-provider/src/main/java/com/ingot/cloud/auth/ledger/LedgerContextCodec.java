package com.ingot.cloud.auth.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * <p>上下文交付事实的版本化存储编码，不接受旧Redis载荷替代。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerContextCodec {
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    /** 编码后只可进入账本密文。 */
    public String encode(LedgerContextData value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException exception) { throw invalid(); }
    }
    /** 只解码BFF上下文；普通OAuth上下文不使用该结构。 */
    public LedgerContextData decode(String value) {
        try {
            var result = mapper.readValue(value, LedgerContextData.class);
            if (result.getSchemaVersion() != LedgerContextData.SCHEMA) throw invalid();
            return result;
        } catch (JsonProcessingException exception) { throw invalid(); }
    }
    private IllegalStateException invalid() { return new IllegalStateException("Invalid security ledger context schema"); }
}
