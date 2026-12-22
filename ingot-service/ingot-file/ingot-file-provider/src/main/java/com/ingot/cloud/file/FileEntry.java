package com.ingot.cloud.file;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.Semaphore;

import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.utils.BffOriginPolicy;
import com.ingot.framework.commons.utils.BffCookiePolicy;
import com.ingot.framework.security.file.FileChannels;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.web.filter.OncePerRequestFilter;

/** 在 Spring Security 之前完成可信路由与 Cookie 中继。实际 AT 仍由资源服务器逐请求验证。 */
final class FileEntry extends OncePerRequestFilter {
    static final String CHECK = "/inner/file/v1/transfer-checks";
    static final String CONTEXT = FileEntry.class.getName();
    static final String UNTIL = CONTEXT + ".until";
    private static final String DATA = "/inner/file/v1/transfers/";
    static final String SHARED="/inner/file/v1/shared";
    private static final String PUBLIC = "/inner/file/v1/public/";
    private static final Set<String> CRITICAL = Set.of("host","origin","tenant","authorization","user-agent",
            "in-bff-context-version","in-ca-sig","in-file-sha256","in-vc-pass-token","in-vc-scope",
            "content-length","content-type","range","x-real-ip","x-fc-request","x-fc-site","x-fc-method","x-fc-edge",
            "x-fc-share","idempotency-key","if-match","x-fc-part","x-fc-upload","x-fc-length","x-fc-type","x-fc-started");
    private final Semaphore batches = new Semaphore(8), controls = new Semaphore(128), puts = new Semaphore(32);
    private final FileChannels channels;
    private final FileChannels.Sites sites;
    private final FileSessionClient authority;
    private final Transfers transfers;

    FileEntry(FileChannels channels, FileChannels.Sites sites, FileSessionClient authority, Transfers transfers) {
        this.channels = channels;
        this.sites = sites;
        this.authority = authority;
        this.transfers = transfers;
    }

    record Context(String path, String method, String ip, FileSession.Result session, boolean published) {
        @Override public String toString() { return "FileEntry[redacted]"; }
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        // 路径参数、URL 解码或容器规范化都不能让业务端口绕过专用监听。
        if (!uri.equals(request.getServletPath()) || uri.contains(";") || uri.contains("//")) {
            response.setStatus(400);
            return;
        }
        boolean data = uri.startsWith(DATA);
        boolean shared=SHARED.equals(uri);
        boolean published = uri.startsWith(PUBLIC) || shared;
        boolean check = CHECK.equals(uri);
        boolean control = uri.startsWith("/v1/");
        int port = request.getLocalPort();
        if (!data && !published && !check && !control) {
            if (port == channels.controlPort() || port == channels.dataPort()) response.setStatus(404);
            else chain.doFilter(request, response);
            return;
        }
        var pool = check || uri.startsWith("/v1/uploads") ? puts : "/v1/thumbnails/batch".equals(uri) ? batches : controls;
        boolean acquired = false;
        try {
            FileFailure.access(channels.trusted(request, data ? channels.dataPort() : channels.controlPort()));
            transfers.verify(request);
            for (var name : CRITICAL) {
                var values = request.getHeaders(name);
                if (values.hasMoreElements()) { values.nextElement(); FileFailure.input(!values.hasMoreElements()); }
            }
            var host = request.getHeader("X-FC-Site");
            var app = BffOriginPolicy.match(host, sites.apps());
            FileFailure.access(app != null && host.equals(request.getHeader("Host"))
                    && app.getOrigin().equals("https://" + host) && request.getHeader("X-FC-Request").matches("[0-9a-f]{32}"));
            String method = request.getHeader("X-FC-Method");
            FileFailure.input(method != null && (check ? "PUT".equals(method) && "POST".equals(request.getMethod())
                    : data && "POST".equals(method) ? "GET".equals(request.getMethod())
                    : method.equals(request.getMethod())));
            if (data || published) {
                FileFailure.access(request.getHeader("Cookie") == null && request.getHeader("Authorization") == null);
                FileFailure.input(data ? uri.matches(DATA + "[a-f0-9-]{36}") && Set.of("PUT","GET","HEAD","POST").contains(method)
                        : shared ? "GET".equals(method) && request.getQueryString()==null && request.getHeader("X-FC-Share")!=null
                        : uri.matches(PUBLIC + "[a-f0-9-]{36}/[1-9][0-9]{0,18}") && Set.of("GET","HEAD").contains(method));
                if (data) request.setAttribute(DATA, Boolean.TRUE);
                if (published) request.setAttribute(CONTEXT, new Context(uri.replace("/inner/file/", "/files/"), method, clientIp(request), null, true));
                chain.doFilter(request, response);
                return;
            }
            String part=request.getHeader("X-FC-Part");
            var path = check ? "/files/v1/uploads/" + request.getHeader("X-FC-Upload")
                    +(part==null?"":"/parts/"+part) : "/api/file" + uri;
            FileFailure.input(FileSession.allowed(method, path) && (!check || request.getContentLengthLong() <= 0));
            if (request.getContentLengthLong() > 65536 || request.getHeader("Transfer-Encoding") != null)
                throw new FileFailure(413,"FileLimitExceeded");
            if (!(acquired = pool.tryAcquire())) throw new FileFailure(429,"FileThrottled");
            long now = System.currentTimeMillis();
            long duration = pool == batches ? 2000 : 15000;
            String stamp = request.getHeader("X-FC-Started");
            if (stamp != null && !stamp.matches("[0-9]{10}[.][0-9]{3}")) throw FileFailure.unavailable();
            long started = stamp == null ? now : new java.math.BigDecimal(stamp).movePointRight(3).longValueExact();
            long end = Math.min(now, started) + duration;
            if (end <= now) throw FileFailure.unavailable();
            try (var work = new FileWork(end)) {
                var wrapped = authenticate(request, app, method, path, clientIp(request));
                request.setAttribute(FileSession.class.getName(), Boolean.TRUE);
                chain.doFilter(wrapped, response);
            }
        } catch (FileFailure failure) {
            if (!response.isCommitted()) reject(response, failure);
        } finally {
            if (acquired) pool.release();
            request.removeAttribute(FileSession.class.getName());
            request.removeAttribute(CONTEXT);
            request.removeAttribute(UNTIL);
            request.removeAttribute(DATA);
        }
    }

    static boolean isDataRequest(HttpServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(DATA));
    }

    static void reject(HttpServletResponse response, FileFailure failure) throws IOException {
        response.setStatus(failure.status);
        response.setContentType("application/json");
        response.setHeader("Cache-Control","private, no-store");
        response.setHeader("X-FC-Error", failure.code);
        if (failure.status == 429) response.setHeader("Retry-After","2");
        response.getOutputStream().write(FileSession.encode(Map.of("code", failure.code, "message", "文件请求未完成")));
    }

    private String clientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Real-IP");
        FileFailure.access(ip != null && ip.matches("[a-fA-F0-9.:]{2,45}"));
        return ip;
    }

    private HttpServletRequest authenticate(HttpServletRequest req, BffAppRegistration app, String method, String path, String ip) {
        String bearer = req.getHeader("Authorization");
        String cookie = null;
        if (req.getCookies() != null) {
            String name = BffCookiePolicy.sessionCookieName(true, app.getAppId());
            for (var entry : req.getCookies()) if (name.equals(entry.getName())) {
                if (cookie != null) throw invalid();
                cookie = entry.getValue();
            }
        }
        String tenant = req.getHeader(HeaderConstants.TENANT);
        String origin = req.getHeader("Origin");
        String version = req.getHeader(HeaderConstants.BFF_CONTEXT_VERSION);
        if (origin != null && !app.getOrigin().equals(origin)) throw new FileFailure(403,"ActionDenied");
        FileSession.Result result = null;
        if (bearer != null) {
            if (cookie != null || Arrays.stream(Optional.ofNullable(req.getCookies()).orElse(new Cookie[0]))
                    .anyMatch(c -> sites.apps().stream().anyMatch(a ->
                            BffCookiePolicy.sessionCookieName(true,a.getAppId()).equals(c.getName())))
                    || !bearer.matches("Bearer [A-Za-z0-9_.-]+") || version != null) throw invalid();
            FileFailure.access(tenant != null && tenant.matches("[1-9][0-9]{0,18}") && !path.startsWith("/api/file/v1/platform/"));
        } else {
            if (!FileSession.opaque(cookie)) throw invalid();
            boolean org = BffConstants.APP_TENANT.equals(app.getAppId());
            if (org && !FileSession.opaque(version)) throw new FileFailure(409, "BFF_CONTEXT_CHANGED");
            var input = new FileSession.Request(UUID.randomUUID().toString(), app.getAppId(), app.getOrigin(),
                    method, path, origin, cookie, version, ip, req.getHeader("User-Agent"),
                    req.getHeader(HeaderConstants.BFF_DEVICE_FINGERPRINT_HEADER));
            try { input.application(sites.apps()); }
            catch (IllegalArgumentException denied) { throw new FileFailure(403,"ActionDenied"); }
            result = authority.resolve(input, app);
            FileFailure.access(tenant == null || tenant.equals(result.tenantId()));
            tenant = result.tenantId();
            bearer = "Bearer " + result.accessToken();
        }
        req.setAttribute(CONTEXT, new Context(path, method, ip, result, false));
        return new VerifiedRequest(req, bearer, tenant, ip);
    }

    private static FileFailure invalid() { return new FileFailure(401,"IdentityInvalid"); }

    private static final class VerifiedRequest extends HttpServletRequestWrapper {
        private final Map<String,String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        VerifiedRequest(HttpServletRequest request, String authorization, String tenant, String ip) {
            super(request);
            for (var name : HeaderConstants.GATEWAY_INTERNAL_HEADERS) headers.put(name, null);
            headers.put("Cookie", null);
            headers.put("Authorization", authorization);
            headers.put(HeaderConstants.TENANT, tenant);
            headers.put(HeaderConstants.INNER_CLIENT_REAL_IP, ip);
        }
        @Override public Cookie[] getCookies() { return null; }
        @Override public String getHeader(String name) {
            return headers.containsKey(name) ? headers.get(name) : super.getHeader(name);
        }
        @Override public Enumeration<String> getHeaders(String name) {
            if (!headers.containsKey(name)) return super.getHeaders(name);
            return getHeader(name) == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(getHeader(name)));
        }
        @Override public Enumeration<String> getHeaderNames() {
            var names = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
            names.addAll(Collections.list(super.getHeaderNames()));
            headers.forEach((key,value) -> { if (value == null) names.remove(key); else names.add(key); });
            return Collections.enumeration(names);
        }
    }
}
