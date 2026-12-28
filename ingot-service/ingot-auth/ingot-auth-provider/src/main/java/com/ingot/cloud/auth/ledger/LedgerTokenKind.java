package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>账本凭据用途，内部BFF状态索引不构成公开授权类型。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum LedgerTokenKind {
    ACCESS("access_token"), REFRESH("refresh_token"), CODE("code"), STATE("state"), ID_TOKEN("id_token"), DEVICE_CODE("device_code"), USER_CODE("user_code"), BFF_STATE("bff_state"), BFF_COOKIE("bff_cookie"), PREAUTH_SESSION("preauth_session");
    /** JSON 与数据库的稳定字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, LedgerTokenKind> BY_VALUE = EnumUtils.index(values(), LedgerTokenKind::getValue);
    /** 在线授权、恢复与清理共用同一归属约束。历史 AT 可已失效，当前状态及期限由调用方判断。 */
    static boolean matchesAccess(LedgerEntry token, String sid, String root, String generation) {
        var fields = token.fields();
        return ACCESS.value.equals(fields.get(LedgerField.TOKEN_TYPE))
                && sid != null && sid.equals(fields.get(LedgerField.SID)) && sid.equals(fields.get(LedgerField.FAMILY_ID))
                && root != null && root.equals(fields.get(LedgerField.ROOT_ID))
                && generation != null && generation.equals(fields.get(LedgerField.GENERATION));
    }

    /** 拒绝未知状态，不能自动降级。 */
    @JsonCreator public static LedgerTokenKind getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
