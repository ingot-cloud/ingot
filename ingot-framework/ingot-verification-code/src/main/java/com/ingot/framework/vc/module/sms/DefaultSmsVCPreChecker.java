package com.ingot.framework.vc.module.sms;

import java.util.List;

import cn.hutool.core.util.StrUtil;
import com.ingot.framework.vc.VCPreChecker;
import com.ingot.framework.vc.common.InnerCheck;
import com.ingot.framework.vc.common.VCConstants;
import com.ingot.framework.vc.common.VCErrorCode;
import com.ingot.framework.vc.common.VCQuota;
import com.ingot.framework.vc.properties.SMSCodeProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * <p>Description  : 默认短信发送校验.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/5/28.</p>
 * <p>Time         : 1:38 PM.</p>
 */
@RequiredArgsConstructor
public class DefaultSmsVCPreChecker implements VCPreChecker {
    private final RedisTemplate<String, Object> redisTemplate;
    private final SMSCodeProperties properties;

    @Override
    public void beforeSend(String receiver, String remoteIP) {
        InnerCheck.check(StrUtil.isNotEmpty(receiver),
                VCErrorCode.Check, "vc.check.sms.receiverNotNull");
        VCQuota.send(redisTemplate, List.of(
                        VCConstants.getSmsCheckKey(receiver, remoteIP, "rate"),
                        VCConstants.getSmsCheckKey(receiver, remoteIP, "ipPhoneCount"),
                        VCConstants.getSmsCheckKey(receiver, receiver, "phoneCount"),
                        VCConstants.getSmsCheckKey(remoteIP, remoteIP, "ipCount"),
                        VCConstants.getSmsCheckKey("total", "total", "count")),
                List.of("vc.check.sms.rate", "vc.check.sms.ipPhone", "vc.check.sms.phone",
                        "vc.check.sms.ip", "vc.check.sms.total"),
                properties.getOpsRate(), properties.getIpPhoneLimitCountOfDay(), properties.getPhoneLimitCountOfDay(),
                properties.getIpLimitCountOfDay(), properties.getLimitCountOfDay());
    }

    @Override
    public void beforeCheck(String remoteIP) {
        VCQuota.check(redisTemplate, VCConstants.getSmsCheckKey("check", remoteIP, "check"),
                properties.getOpsLimitCheckPerMinute(), "vc.check.sms.rate");
    }
}
