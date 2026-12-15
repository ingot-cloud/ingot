package com.ingot.cloud.member.service.biz.impl;

import cn.binarywang.wx.miniapp.api.WxMaService;
import cn.binarywang.wx.miniapp.api.WxMaUserService;
import cn.binarywang.wx.miniapp.bean.WxMaPhoneNumberInfo;
import com.ingot.cloud.member.api.model.dto.user.MemberUserCreateByPhoneDTO;
import com.ingot.cloud.member.application.auth.model.MiniProgramRegisterDTO;
import com.ingot.cloud.member.service.biz.BizUserService;
import com.ingot.framework.core.utils.validation.AssertionChecker;
import com.ingot.framework.security.core.identity.social.UserSocialService;
import com.ingot.framework.social.wechat.core.WxMaServiceHelper;
import com.ingot.framework.social.wechat.properties.SocialWechatProperties;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <p>微信授权手机号只用于建立身份，不能自动写入可模糊搜索的昵称。</p>
 * @author jy
 * @since 1.0.0
 */
class LoginServiceImplTest {
    private static final String PHONE = "13900000123";

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {" ", PHONE, " 13900000123 ", "云杉"})
    void registrationKeepsCustomNicknameAndAvoidsPhoneCopies(String nickname) throws Exception {
        var accounts = mock(BizUserService.class);
        var wechat = mock(WxMaService.class);
        var users = mock(WxMaUserService.class);
        var properties = new SocialWechatProperties();
        properties.setMiniProgramAppId("app");
        when(wechat.switchoverTo("app")).thenReturn(wechat);
        when(wechat.getUserService()).thenReturn(users);
        var info = mock(WxMaPhoneNumberInfo.class);
        when(info.getPhoneNumber()).thenReturn(PHONE);
        when(users.getPhoneNoInfo("phone-code")).thenReturn(info);
        var login = new LoginServiceImpl(accounts, mock(UserSocialService.class),
                new WxMaServiceHelper(wechat, properties), mock(AssertionChecker.class));
        var request = new MiniProgramRegisterDTO();
        request.setCode("code");
        request.setPhoneCode("phone-code");
        request.setNickname(nickname);
        login.miniProgramRegister(request);
        var created = ArgumentCaptor.forClass(MemberUserCreateByPhoneDTO.class);
        verify(accounts).createIfPhoneNotUsed(created.capture());
        assertEquals(PHONE, created.getValue().getPhone());
        if ("云杉".equals(nickname)) {
            assertEquals(nickname, created.getValue().getNickname());
        } else {
            assertTrue(created.getValue().getNickname().matches("用户[0-9a-f]{8}"));
        }
    }
}
