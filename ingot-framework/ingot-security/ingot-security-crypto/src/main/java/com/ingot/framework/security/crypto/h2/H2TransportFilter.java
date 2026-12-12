package com.ingot.framework.security.crypto.h2;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Enumeration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.crypto.InCryptoProperties;
import com.ingot.framework.security.crypto.annotation.InCryptoHybridContext;
import com.ingot.framework.security.crypto.model.CryptoErrorCode;
import com.ingot.framework.security.crypto.utils.CryptoUtils;
import com.ingot.framework.security.replay.ReplayGuard;
import com.ingot.framework.security.replay.ReplayProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpMethod;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;

/**
 * 标记接口在进入控制器前完成 h2 认证，离开时加密整个响应。
 */
public class H2TransportFilter extends OncePerRequestFilter implements Ordered {

    public static final String AUTHENTICATED = "ingot.h2.authenticated";

    private static final String CRYPTO_PREFIX = "In-Crypto-";
    private static final int GET_TAG_BYTES = 28;
    private static final int GET_TAG_CHARS = 38;

    private final InCryptoProperties properties;
    private final H2RequestAuthenticator authenticator;
    private final H2KeyMaterial keys;
    private final ReplayGuard replayGuard;
    private final java.util.function.Function<HttpServletRequest, HandlerMethod> handlers;

    public H2TransportFilter(InCryptoProperties properties,
                              H2KeyMaterial keys,
                              ReplayGuard replayGuard,
                              ReplayProperties replayProperties,
                              java.util.function.Function<HttpServletRequest, HandlerMethod> handlers) {
        this.properties = properties;
        this.keys = keys;
        this.replayGuard = replayGuard;
        this.handlers = handlers;
        Duration skew = replayProperties == null ? Duration.ofMinutes(5) : replayProperties.getClockSkew();
        this.authenticator = new H2RequestAuthenticator(keys, skew, properties.getHybrid().getMaxBodyBytes());
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 50;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        HandlerMethod handler = handler(request);
        boolean marked = handler != null && isMarked(handler);
        if (!marked && !hasCryptoHeader(request)) {
            chain.doFilter(request, response);
            return;
        }
        final H2RequestAuthenticator.Opened opened;
        try {
            if (!marked) {
                CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
            }
            if (replayGuard == null) {
                CryptoUtils.throwError(CryptoErrorCode.CRYPTO_UNAVAILABLE);
            }
            String contentType = request.getContentType();
            if (contentType != null) {
                int separator = contentType.indexOf(';');
                if (separator >= 0) {
                    contentType = contentType.substring(0, separator).trim();
                }
            }
            byte[] body = requestWire(request, contentType);
            opened = authenticator.open(
                    request.getMethod(),
                    gatewayPath(request),
                    request.getQueryString(),
                    request.getHeader("In-Bff-Context-Version"),
                    request.getHeader(H2RequestAuthenticator.HEADER_MODE),
                    request.getHeader(H2RequestAuthenticator.HEADER_KID),
                    request.getHeader(H2RequestAuthenticator.HEADER_WRAPPED),
                    request.getHeader(H2RequestAuthenticator.HEADER_NONCE),
                    request.getHeader(H2RequestAuthenticator.HEADER_TIMESTAMP),
                    request.getHeader(H2RequestAuthenticator.HEADER_ALG),
                    request.getHeader(H2RequestAuthenticator.HEADER_ENC),
                    body,
                    System.currentTimeMillis());
            replayGuard.acquire(properties.getHybrid().getReplayNamespace(),
                    request.getHeader(H2RequestAuthenticator.HEADER_NONCE),
                    authenticator.nonceTtl());
        } catch (BizException ex) {
            writePlain(response, ex);
            return;
        }
        request.setAttribute(AUTHENTICATED, Boolean.TRUE);
        BufferedResponse buffered = new BufferedResponse(response);
        Exception failure = null;
        try {
            chain.doFilter(new PlainBodyRequest(request, opened.plaintext()), buffered);
        } catch (Exception ex) {
            failure = ex;
        }
        if (!response.isCommitted()) {
            writeEncrypted(response, opened, buffered);
        }
        if (failure instanceof ServletException servletException) {
            throw servletException;
        }
        if (failure instanceof IOException ioException) {
            throw ioException;
        }
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure != null) {
            throw new ServletException(failure);
        }
    }

    private static boolean hasCryptoHeader(HttpServletRequest request) {
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            if (names.nextElement().regionMatches(true, 0, CRYPTO_PREFIX, 0, CRYPTO_PREFIX.length())) {
                return true;
            }
        }
        return false;
    }

    private byte[] requestWire(HttpServletRequest request, String contentType) throws IOException {
        boolean get = HttpMethod.GET.matches(request.getMethod());
        if ((!get || contentType != null) && !RequestContext.CONTENT_TYPE.equalsIgnoreCase(contentType)) {
            throw new BizException(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        Enumeration<String> tags = request.getHeaders(H2RequestAuthenticator.HEADER_TAG);
        if (!get) {
            if (tags.hasMoreElements()) {
                throw new BizException(CryptoErrorCode.CRYPTO_MALFORMED);
            }
            return request.getInputStream().readNBytes(authenticator.maxBodyBytes() + 1);
        }
        if (!tags.hasMoreElements()) {
            throw new BizException(CryptoErrorCode.CRYPTO_HEADER_MISSING);
        }
        String tag = tags.nextElement();
        if (tags.hasMoreElements() || tag.length() != GET_TAG_CHARS || request.getInputStream().read() != -1) {
            throw new BizException(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        try {
            byte[] wire = Base64Url.decode(tag);
            if (wire.length != GET_TAG_BYTES) {
                throw new BizException(CryptoErrorCode.CRYPTO_MALFORMED);
            }
            return wire;
        } catch (H2Exception ex) {
            throw new BizException(CryptoErrorCode.CRYPTO_MALFORMED);
        }
    }

    private void writePlain(HttpServletResponse response, BizException ex) throws IOException {
        response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        response.setContentType("application/json");
        new ObjectMapper().writeValue(response.getOutputStream(), R.error(ex.getCode(), ex.getLocalizedMessage()));
    }

    private void writeEncrypted(HttpServletResponse response, H2RequestAuthenticator.Opened opened, BufferedResponse buffered)
            throws IOException {
        String next = hint(opened.kid());
        byte[] responseAad = RequestContext.responseAad(opened.suite(), opened.requestContext(), buffered.status(),
                opened.kid(), next);
        byte[] iv = new byte[12];
        new java.security.SecureRandom().nextBytes(iv);
        byte[] wire;
        try {
            wire = ContentCrypto.sealResponse(opened.suite(), opened.cek(), opened.kid(), opened.nonce(),
                    responseAad, iv, buffered.body());
        } catch (H2Exception ex) {
            throw new BizException(CryptoErrorCode.CRYPTO_INTEGRITY_ERROR);
        }
        response.setStatus(buffered.status());
        response.setContentType(RequestContext.CONTENT_TYPE);
        response.setHeader(H2RequestAuthenticator.HEADER_MODE, "h2");
        response.setHeader(H2RequestAuthenticator.HEADER_KID, opened.kid());
        if (!next.isEmpty()) {
            response.setHeader(H2RequestAuthenticator.HEADER_NEXT, next);
        }
        response.setContentLength(wire.length);
        response.getOutputStream().write(wire);
    }

    private String hint(String requestKid) {
        String active = keys.activeKid();
        if (active == null || active.equals(requestKid)) {
            return "";
        }
        return active;
    }

    private String gatewayPath(HttpServletRequest request) {
        String prefix = properties.getHybrid().getGatewayPrefix();
        if (prefix == null) {
            prefix = "";
        }
        return prefix + request.getRequestURI();
    }

    private HandlerMethod handler(HttpServletRequest request) {
        if (handlers == null) {
            return null;
        }
        try {
            return handlers.apply(request);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static boolean isMarked(HandlerMethod handler) {
        return AnnotatedElementUtils.hasAnnotation(handler.getMethod(), InCryptoHybridContext.class)
                || AnnotatedElementUtils.hasAnnotation(handler.getBeanType(), InCryptoHybridContext.class);
    }

    private static final class PlainBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private PlainBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body == null ? new byte[0] : body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                }

                @Override
                public int read() {
                    return input.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public String getContentType() {
            return "application/json";
        }

        @Override
        public String getHeader(String name) {
            if ("Content-Type".equalsIgnoreCase(name)) {
                return "application/json";
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if ("Content-Type".equalsIgnoreCase(name)) {
                return Collections.enumeration(java.util.List.of("application/json"));
            }
            return super.getHeaders(name);
        }
    }

    private static final class BufferedResponse extends HttpServletResponseWrapper {
        private final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        private int status = 200;
        private boolean streamUsed;
        private boolean writerUsed;
        private PrintWriter writer;

        private BufferedResponse(HttpServletResponse response) {
            super(response);
        }

        @Override
        public void setStatus(int sc) {
            this.status = sc;
            super.setStatus(sc);
        }

        @Override
        public void sendError(int sc) {
            this.status = sc;
        }

        @Override
        public void sendError(int sc, String msg) {
            this.status = sc;
        }

        @Override
        public ServletOutputStream getOutputStream() {
            if (writerUsed) {
                throw new IllegalStateException("响应已经使用了 writer");
            }
            streamUsed = true;
            return new ServletOutputStream() {
                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(WriteListener writeListener) {
                }

                @Override
                public void write(int b) {
                    buffer.write(b);
                }
            };
        }

        @Override
        public PrintWriter getWriter() {
            if (streamUsed) {
                throw new IllegalStateException("响应已经使用了 output stream");
            }
            writerUsed = true;
            if (writer == null) {
                writer = new PrintWriter(new OutputStreamWriter(buffer, StandardCharsets.UTF_8), false);
            }
            return writer;
        }

        @Override
        public void flushBuffer() {
            if (writer != null) {
                writer.flush();
            }
        }

        private int status() {
            return status;
        }

        private byte[] body() {
            if (writer != null) {
                writer.flush();
            }
            return buffer.toByteArray();
        }
    }
}
