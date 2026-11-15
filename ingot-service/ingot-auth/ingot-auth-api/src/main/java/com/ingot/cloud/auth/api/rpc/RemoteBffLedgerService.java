package com.ingot.cloud.auth.api.rpc;

import com.ingot.cloud.auth.api.config.BffLedgerFeignConfiguration;
import com.ingot.framework.commons.constants.ServiceNameConstants;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.model.bff.BffLedgerCommand;
import com.ingot.framework.commons.model.bff.BffLedgerResult;
import com.ingot.framework.commons.model.support.R;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * <p>BFF对Auth权威账本的命令端口，服务签名与用户凭据分别校验。</p>
 * @author jy
 * @since 1.0.0
 */
@FeignClient(contextId = "bffSessionLedger", value = ServiceNameConstants.AUTH_SERVICE, configuration = BffLedgerFeignConfiguration.class)
public interface RemoteBffLedgerService {
    /** 同一命令的重试不得改变来源代次；接口及载荷不对浏览器开放。 */
    @PostMapping(SessionAuthorityConstants.BFF_COMMAND)
    R<BffLedgerResult> execute(@RequestBody BffLedgerCommand command);
}
