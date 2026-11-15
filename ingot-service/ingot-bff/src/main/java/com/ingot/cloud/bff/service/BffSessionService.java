package com.ingot.cloud.bff.service;

import java.time.Instant;
import java.util.Objects;
import com.ingot.cloud.bff.config.BffAppRegistry;
import com.ingot.cloud.bff.config.BffProperties;
import com.ingot.cloud.bff.error.BffAuthException;
import com.ingot.framework.commons.constants.HeaderConstants;
import com.ingot.framework.commons.model.bff.BffAppRegistration;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.commons.model.bff.BffFingerprintMode;
import com.ingot.framework.commons.model.bff.BffSession;
import com.ingot.framework.commons.utils.BffCookiePolicy;
import com.ingot.framework.commons.utils.FingerprintUtil;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

/**
 * <p>
 * 当前应用正式 Cookie 的校验、投递确认及同源恢复，不跨应用读取。
 * </p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class BffSessionService {

    private final BffProperties properties;

    private final BffAppRegistry registry;

    private final LoginTransactionService store;


    /** 校验实际请求 Cookie 和权威 sid；确认交付不会延长会话寿命。 */
    public BffSession getSession(HttpServletRequest request, boolean confirmDelivery) {
        BffAppRegistration app = registry.requireFromRequest(request);
        BffSession session = store.readSession(app.getAppId(), sessionId(request, app));
        if (session == null || !verifyFingerprint(session, request))
            return null;
        if (confirmDelivery && !store.confirm(session))
            return null;
        return session;
    }

    /** 再读实际Cookie所对应的当前账本身份，不以sid缓存证明在线。 */
    public boolean validSid(BffSession session, BffAppRegistration app) {
        var actual = store.readSession(app.getAppId(), session.getSessionId());
        return actual != null && Objects.equals(actual.getSid(), session.getSid())
                && Objects.equals(actual.getUserId(), session.getUserId());
    }

    /** 候选验证不提前激活，身份和期限采用Auth持久登记的结果。 */
    public void bindIdentity(BffSession session, BffAppRegistration app) {
        var actual = store.inspectCandidate(session);
        if (actual == null || actual.getUserId() == null || !app.getAppId().equals(actual.getAppId())
                || !app.getDomain().getValue().equals(actual.getDomain()) || !app.getOauthClientId().equals(actual.getClientId()))
            throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE);
        org.springframework.beans.BeanUtils.copyProperties(actual, session);
    }

    /** 新会话指纹；设备模式要求实际设备头，关闭时不保存。 */
    public String fingerprint(HttpServletRequest request) {
        if (!properties.getSecurity().isFingerprintEnabled())
            return null;
        return resolveFingerprint(properties.getSecurity().getFingerprintMode(), request);
    }

    /** 恢复/会话读取使用创建时的来源，不允许用IP回退冒充设备。 */
    public boolean verifyFingerprint(BffSession session, HttpServletRequest request) {
        if (session.getFingerprint() == null)
            return true;
        try {
            return session.getFingerprint().equals(resolveFingerprint(session.getFingerprintMode(), request));
        }
        catch (BffAuthException ignored) {
            return false;
        }
    }

    /** 只读取可信 app 的正式 Cookie，不从其他名称回退。 */
    public String sessionId(HttpServletRequest request, BffAppRegistration app) {
        return cookie(request, BffCookiePolicy.sessionCookieName(properties.isRequireHttps(), app.getAppId()));
    }

    /** 只读取可信 app 的绑定 Cookie。 */
    public String bindingId(HttpServletRequest request, BffAppRegistration app) {
        return cookie(request, BffCookiePolicy.bindingCookieName(properties.isRequireHttps(), app.getAppId()));
    }

    /** 仅清理当前Host实际携带的已知v1 Cookie，退役Host由固定入口引导清理。 */
    public void clearLegacy(HttpServletRequest request, HttpServletResponse response) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null)
            for (Cookie value : cookies)
                if (BffCookiePolicy.LEGACY_COOKIES.contains(value.getName()))
                    write(value.getName(), "", 0, response);
    }

    /** 生成或延长当前绑定的Cookie，仅显式POST准备/提交路径可调用。 */
    public void writeBinding(String appId, String id, long ttl, HttpServletResponse response) {
        write(BffCookiePolicy.bindingCookieName(properties.isRequireHttps(), appId), id, ttl, response);
    }

    /** 提交或恢复同一个正式会话的 Cookie，固定原绝对截止，不因回包或恢复延长。 */
    public void writeSession(BffSession session, HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, BffCookiePolicy.setCookieHeaderUntil(
                BffCookiePolicy.sessionCookieName(properties.isRequireHttps(), session.getAppId()),
                session.getSessionId(), Instant.ofEpochSecond(session.getExpiresAt()), properties.isRequireHttps()));
    }

    /** 退出只清当前应用的两个HttpOnly Cookie。 */
    public void clear(BffAppRegistration app, HttpServletResponse response) {
        write(BffCookiePolicy.sessionCookieName(properties.isRequireHttps(), app.getAppId()), "", 0, response);
        write(BffCookiePolicy.bindingCookieName(properties.isRequireHttps(), app.getAppId()), "", 0, response);
    }

    private String cookie(HttpServletRequest request, String name) {
        Cookie[] values = request.getCookies();
        if (values != null)
            for (Cookie value : values)
                if (name.equals(value.getName()) && LoginTransactionService.validId(value.getValue()))
                    return value.getValue();
        return null;
    }

    private String resolveFingerprint(BffFingerprintMode mode, HttpServletRequest request) {
        if (mode == BffFingerprintMode.DEVICE) {
            String device = request.getHeader(HeaderConstants.BFF_DEVICE_FINGERPRINT_HEADER);
            if (device == null || device.isBlank())
                throw new BffAuthException(BffErrorCode.INVALID_REQUEST);
            return device;
        }
        if (mode != BffFingerprintMode.IPUA)
            throw new BffAuthException(BffErrorCode.INVALID_REQUEST);
        return FingerprintUtil.compute(request.getHeader(HeaderConstants.INNER_CLIENT_REAL_IP),
                request.getHeader(HttpHeaders.USER_AGENT));
    }

    private void write(String name, String value, long ttl, HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE,
                BffCookiePolicy.setCookieHeader(name, value, ttl, properties.isRequireHttps()));
    }

}
