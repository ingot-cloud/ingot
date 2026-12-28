package com.ingot.cloud.auth.ledger;

import com.ingot.cloud.auth.api.model.dto.TenantSwitchIssueRequest;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import lombok.Data;
import lombok.ToString;

/**
 * <p>同一操作的BFF编排和Auth签发载荷，分别推进子版本但共同受外层账本CAS保护。</p>
 * @author jy
 * @since 1.0.0
 */
@Data
@ToString(onlyExplicitlyIncluded = true)
public class LedgerOperationData {
    /** 当前内部JSON结构版本。 */
    public static final int SCHEMA = 1;
    /** 存储结构版本，不支持时拒绝读取。 */
    private int schemaVersion = SCHEMA;
    /** BFF事务的独立版本化JSON；Auth更新签发结果不能覆盖它。 */
    private String transactionJson;
    /** 正式结果Cookie及凭据的内部JSON，只允许进入密文。 */
    private String sessionJson;
    /** 固定来源上下文，登录事务可为空。 */
    private String sourceRootId;
    /** 创建时来源组织代次。 */
    private long sourceGeneration;
    /** 创建时浏览器绑定代次。 */
    private long sourceBindingEpoch;
    /** 来源/目标的签发请求；AT不参与不可变业务摘要。 */
    private TenantSwitchIssueRequest switchRequest;
    /** 已原子登记的唯一签发结果，未提交不得向浏览器公开。 */
    private IssuedOrganizationSession issued;
    /** BFF首次登录配置期限，授权码兑换时固定为绝对截止。 */
    private long sessionTtlSeconds;
    /** 只为已选中新格式的新操作固定意图。旧操作缺省值始终按 v1。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean compactOnCommit;
    /** 仅供统一读取，完成态由专用白名单编码，禁止嵌套 v1 快照。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private LedgerBffPayloads.Completion completion;
}
