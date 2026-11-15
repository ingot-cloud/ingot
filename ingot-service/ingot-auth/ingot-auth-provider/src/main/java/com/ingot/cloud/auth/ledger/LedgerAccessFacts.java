package com.ingot.cloud.auth.ledger;

/**
 * <p>同一SQL读取且逐行验证密文的凭据、会话与root，缺失关联保持无效而非补造身份。</p>
 * @param credential 实际AT摘要定位的凭据
 * @param session 凭据关联的会话，可为空
 * @param context 会话关联的root，可为空
 * @author jy
 * @since 1.0.0
 */
record LedgerAccessFacts(LedgerEntry credential, LedgerEntry session, LedgerEntry context) {
    /** 不输出凭据、内部主键或载荷。 */
    @Override public String toString() { return "LedgerAccessFacts[redacted]"; }
}
