package com.ingot.framework.commons.model.bff;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>BFF内部账本命令，与浏览器接口及OAuth grant隔离。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum BffLedgerAction {
    FIND_BINDING("FIND_BINDING"), CREATE_BINDING("CREATE_BINDING"), BINDING_TTL("BINDING_TTL"), DELETE_BINDING("DELETE_BINDING"), CREATE_TRANSACTION("CREATE_TRANSACTION"), READ_TRANSACTION("READ_TRANSACTION"), TRANSITION("TRANSITION"), REGISTER_ISSUANCE("REGISTER_ISSUANCE"), COMMIT("COMMIT"), READ_SESSION("READ_SESSION"), RECOVER_SESSION("RECOVER_SESSION"), INSPECT_CANDIDATE("INSPECT_CANDIDATE"), CONFIRM("CONFIRM"), INVALIDATE("INVALIDATE"), ENQUEUE_REVOKE("ENQUEUE_REVOKE"), LOGOUT("LOGOUT");
    /** 内部传输稳定字面量。 */
    @JsonValue @EnumValue private final String value;
    private static final Map<String, BffLedgerAction> BY_VALUE = EnumUtils.index(values(), BffLedgerAction::getValue);
    /** 未知命令拒绝执行。 */
    @JsonCreator public static BffLedgerAction getEnum(String value) { return EnumUtils.require(BY_VALUE, value); }
}
