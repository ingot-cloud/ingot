package com.ingot.framework.vc.module.captcha;

import com.ingot.framework.vc.VCPreChecker;
import com.ingot.framework.vc.common.VCConstants;
import com.ingot.framework.vc.common.VCQuota;
import com.ingot.framework.vc.properties.ImageCodeProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * <p>Description  : DefaultCaptchaVCSendChecker.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/6/25.</p>
 * <p>Time         : 3:07 PM.</p>
 */
@RequiredArgsConstructor
public class DefaultCaptchaVCPreChecker implements VCPreChecker {
    private final RedisTemplate<String, Object> redisTemplate;
    private final ImageCodeProperties properties;

    @Override
    public void beforeSend(String receiver, String remoteIP) {
        VCQuota.check(redisTemplate, VCConstants.getCaptchaCheckKey("get", remoteIP),
                properties.getOpsLimitGetPerMinute(), "vc.check.sms.rate");
    }

    @Override
    public void beforeCheck(String remoteIP) {
        VCQuota.check(redisTemplate, VCConstants.getCaptchaCheckKey("check", remoteIP),
                properties.getOpsLimitCheckPerMinute(), "vc.check.sms.rate");
    }
}
