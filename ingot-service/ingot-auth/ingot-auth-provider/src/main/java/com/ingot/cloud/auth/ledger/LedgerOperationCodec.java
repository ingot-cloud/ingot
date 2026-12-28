package com.ingot.cloud.auth.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.jackson.InJavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * <p>操作载荷的存储编码，与HTTP mapper及Java类类型推断隔离。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerOperationCodec {
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new InJavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    /** 编码凭据载荷，调用方必须随后AEAD加密。 */
    public String encode(LedgerOperationData value) {
        if (value.getSchemaVersion() != LedgerOperationData.SCHEMA || value.getCompletion() != null) throw invalid();
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException exception) { throw invalid(); }
    }
    /** 未知版本失败，不回退到Redis事务。 */
    public LedgerOperationData decode(String value) {
        try {
            if (LedgerBffPayloads.compact(value)) {
                var result = new LedgerOperationData();
                result.setSchemaVersion(LedgerBffPayloads.VERSION);
                result.setCompletion(LedgerBffPayloads.completion(value));
                return result;
            }
            var result = mapper.readValue(value, LedgerOperationData.class);
            if (result.getSchemaVersion() != LedgerOperationData.SCHEMA) throw invalid();
            return result;
        } catch (JsonProcessingException exception) { throw invalid(); }
    }
    private IllegalStateException invalid() { return new IllegalStateException("Invalid security ledger operation schema"); }
}
