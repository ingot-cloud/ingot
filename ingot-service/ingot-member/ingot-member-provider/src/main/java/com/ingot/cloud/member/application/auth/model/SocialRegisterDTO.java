package com.ingot.cloud.member.application.auth.model;

import java.io.Serializable;

import com.ingot.framework.commons.model.enums.SocialTypeEnum;
import lombok.Data;

/**
 * <p>Description  : SocialRegisterDTO.</p>
 * <p>Author       : jy.</p>
 * <p>Date         : 2024/1/17.</p>
 * <p>Time         : 13:45.</p>
 */
@Data
public class SocialRegisterDTO implements Serializable {
    /**
     * 社交类型
     */
    private SocialTypeEnum type;
    /**
     * 社交码，社交唯一标识
     */
    @lombok.ToString.Exclude
    private String code;
    /**
     * 手机号
     */
    @lombok.ToString.Exclude
    private String phone;
    /**
     * 头像
     */
    private String avatar;
    /**
     * 昵称
     */
    @lombok.ToString.Exclude
    private String nickname;
}
