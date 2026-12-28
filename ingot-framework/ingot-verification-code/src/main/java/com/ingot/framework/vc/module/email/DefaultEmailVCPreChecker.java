package com.ingot.framework.vc.module.email;

import java.util.List;

import cn.hutool.core.util.StrUtil;
import com.ingot.framework.vc.VCPreChecker;
import com.ingot.framework.vc.common.InnerCheck;
import com.ingot.framework.vc.common.VCConstants;
import com.ingot.framework.vc.common.VCErrorCode;
import com.ingot.framework.vc.common.VCQuota;
import com.ingot.framework.vc.properties.EmailCodeProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * <p>Description  : DefaultEmailVCSendChecker.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/6/15.</p>
 * <p>Time         : 4:47 PM.</p>
 */
@RequiredArgsConstructor
public class DefaultEmailVCPreChecker implements VCPreChecker {
    private final RedisTemplate<String, Object> redisTemplate;
    private final EmailCodeProperties properties;

    @Override
    public void beforeSend(String receiver, String remoteIP) {
        InnerCheck.check(StrUtil.isNotEmpty(receiver),
                VCErrorCode.Check, "vc.check.email.receiverNotNull");
        VCQuota.send(redisTemplate, List.of(VCConstants.getEmailCheckKey(receiver, remoteIP)),
                List.of("vc.check.email.rate"), properties.getOpsRate());
    }

    @Override
    public void beforeCheck(String remoteIP) {
        VCQuota.check(redisTemplate, VCConstants.getEmailCheckKey("check", remoteIP),
                properties.getOpsLimitCheckPerMinute(), "vc.check.email.rate");
    }
}
