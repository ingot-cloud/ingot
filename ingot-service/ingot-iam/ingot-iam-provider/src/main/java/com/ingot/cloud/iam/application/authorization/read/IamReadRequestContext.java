package com.ingot.cloud.iam.application.authorization.read;

import com.ingot.cloud.iam.domain.authorization.AuthorizationView;

import java.time.Instant;
import java.util.function.Supplier;

import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.security.core.context.SecurityAuthContext;
import com.ingot.framework.security.core.userdetails.InUser;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * <p>只读 MVC 请求的身份绑定结果；普通缓存与实时求值分开，写事务和其他调用不复用。</p>
 * @author jy
 * @since 1.0.0
 */
public final class IamReadRequestContext {
    private static final String ATTRIBUTE = IamReadRequestContext.class.getName();
    private final Authentication authentication;
    private final AuthorizationContext actor;
    private final boolean tenantPermissionsOnly;
    private final Thread owner = Thread.currentThread();
    private ActiveIdentity identity;
    private Boolean passwordRequired;
    private AuthorizationView ordinary;
    private AuthorizationView fresh;
    private Instant earliest;

    /** 保留此次求值看过的最早边界，后续刷新视图也不能延长已作出的判定。 */
    public static Instant fileUntil(Instant session) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a)
                || !(a.getRequest().getAttribute(ATTRIBUTE) instanceof IamReadRequestContext c)
                || !fileReadActive(c.actor)) throw new SecurityException();
        return c.earliest != null && c.earliest.isBefore(session) ? c.earliest : session;
    }

    private IamReadRequestContext(Authentication authentication, AuthorizationContext actor, boolean tenantPermissionsOnly) {
        this.authentication = authentication;
        this.actor = actor;
        this.tenantPermissionsOnly = tenantPermissionsOnly;
    }

    /** 在可信同步GET的方法鉴权前建立隔离上下文，不执行或代替认证。 */
    public static void begin(HttpServletRequest request) {
        begin(request, false);
    }

    /** 只接受服务端方法声明的读取范围，默认保留完整版本。 */
    public static void begin(HttpServletRequest request, boolean tenantPermissionsOnly) {
        clear(request);
        var authentication = SecurityAuthContext.getAuthentication();
        if (eligible(request) && authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof InUser user && user.getAuthorizationContext() != null) {
            request.setAttribute(ATTRIBUTE, new IamReadRequestContext(authentication, user.getAuthorizationContext(),
                    tenantPermissionsOnly));
        }
    }

    /** 身份、线程或事务不匹配时仍走完整求值，禁止将局部视图带到其他调用。 */
    public static boolean tenantPermissionsOnly(AuthorizationContext actor) {
        var context = current(actor);
        return context != null && context.tenantPermissionsOnly && actor.domain() == AuthorizationDomain.TENANT;
    }

    /** 请求结束、异常或异步移交时丢弃结果，不传播至工作线程。 */
    public static void clear(HttpServletRequest request) {
        request.removeAttribute(ATTRIBUTE);
    }

    /** 返回本请求的有效身份；不匹配当前完整认证上下文时直接重新查询。 */
    public static ActiveIdentity identity(AuthorizationContext actor, Supplier<ActiveIdentity> loader) {
        var context = current(actor);
        if (context == null) return loader.get();
        if (context.identity == null) context.identity = loader.get();
        return context.identity;
    }

    /** 复用本次读取的改密状态；异常不写入结果。 */
    public static boolean passwordRequired(AuthorizationContext actor, Supplier<Boolean> loader) {
        var context = current(actor);
        if (context == null) return loader.get();
        if (context.passwordRequired == null) context.passwordRequired = loader.get();
        return context.passwordRequired;
    }

    /** 同来源复用未到期视图；实时来源永不由普通授权缓存满足。 */
    public static AuthorizationView view(AuthorizationContext actor, boolean fresh, Supplier<AuthorizationView> loader) {
        var context = current(actor);
        if (context == null) return loader.get();
        var view = fresh ? context.fresh : context.ordinary;
        if (view == null || view.expired(Instant.now())) {
            view = loader.get();
            if (fresh) context.fresh = view;
            else context.ordinary = view;
        }
        if (context.earliest == null || view.expiresAt().isBefore(context.earliest))
            context.earliest = view.expiresAt();
        return view;
    }

    /** 仅在来源已验证委托后、同步只读事务内开启。任何异常都销毁该次调用的结果。 */
    public static <T> T fileRead(Supplier<T> action) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes))
            return action.get();
        var request = attributes.getRequest();
        var authentication = SecurityAuthContext.getAuthentication();
        if (!fileScope(request) || authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof InUser user) || user.getAuthorizationContext() == null)
            return action.get();
        request.setAttribute(ATTRIBUTE, new IamReadRequestContext(authentication, user.getAuthorizationContext(), false));
        try {
            return action.get();
        } finally {
            clear(request);
        }
    }

    private static boolean fileScope(HttpServletRequest request) {
        if (!HttpMethod.POST.matches(request.getMethod()) || request.getDispatcherType() != DispatcherType.REQUEST
                || request.isAsyncStarted() || !TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) return false;
        String uri = request.getRequestURI();
        return (request.getContextPath() + "/inner/file/v1/access/batch").equals(uri)
                || (request.getContextPath() + "/inner/file/v1/uploads/check").equals(uri)
                || (request.getContextPath() + "/inner/file/v1/metadata/scope").equals(uri);
    }

    /** 文件来源的普通准入也走实时求值，不读跨请求的普通缓存。 */
    public static boolean fileReadActive(AuthorizationContext actor) {
        return current(actor) != null && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a
                && fileScope(a.getRequest());
    }

    private static IamReadRequestContext current(AuthorizationContext actor) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) return null;
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return null;
        var request = attributes.getRequest();
        if ((!eligible(request) && !fileScope(request)) || request.isAsyncStarted()
                || !(request.getAttribute(ATTRIBUTE) instanceof IamReadRequestContext context) || context.owner != Thread.currentThread()) return null;
        var authentication = SecurityAuthContext.getAuthentication();
        if (authentication != context.authentication || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof InUser user)
                || !context.actor.equals(user.getAuthorizationContext()) || !context.actor.equals(actor)) return null;
        return context;
    }

    private static boolean eligible(HttpServletRequest request) {
        return HttpMethod.GET.matches(request.getMethod()) && request.getDispatcherType() == DispatcherType.REQUEST;
    }
}
