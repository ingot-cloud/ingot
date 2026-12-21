package com.ingot.cloud.iam.application.asset;

import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import com.ingot.framework.file.ImageWriteAdvice;
import org.springframework.stereotype.Component;

/**
 * <p>来源服务使用锁定的实际目标与请求原始键完成绑定。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
public class IamImageBinding {
    /** 只有显式上传、清空或 Iconify 替换才允许写图片列。 */
    public boolean supplied() {
        return ImageWriteAdvice.supplied();
    }

    public String bind(AuthorizationContext actor, ImageUploadPurpose purpose, String target,
                       String submitted, String existing) {
        return ImageWriteAdvice.bind(purpose,target,existing);
    }
}
