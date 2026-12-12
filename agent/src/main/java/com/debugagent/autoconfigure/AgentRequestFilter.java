package com.debugagent.autoconfigure;

import com.debugagent.RuntimeSwitch;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Servlet adapter for {@link AgentRequestGuard} (embedded mode).
 *
 * <p>Registered in {@code DebugAgentAutoConfiguration} for every URL, but it only acts on
 * the agent's own paths: the chat UI page ({@code debug-agent.base-path}) and everything
 * beneath it ({@code base-path/**}, which includes {@code base-path/api/*}). All other
 * requests pass through untouched.
 *
 * <p>Order of checks, mirroring the reference implementation:
 * runtime switch (closed: the request is not handled, the host answers its own 404) ->
 * CORS headers -> OPTIONS preflight (204) -> auth (401) -> for POST {@code /api/*}:
 * rate limit on {@code /api/chat} (429) -> body limit (413) -> JSON validity (400)
 * -> the rest of the chain (which performs method routing and runs the engine).
 */
public class AgentRequestFilter extends OncePerRequestFilter {

    private final AgentRequestGuard guard;
    private final String basePath;
    private final String apiPrefix;
    private final String chatPath;
    /** {@code debug-agent.enabled}: a hard-off agent never handles a request, whatever the runtime switch says. */
    private final boolean enabled;

    public AgentRequestFilter(AgentRequestGuard guard, String basePath) {
        this(guard, basePath, true);
    }

    public AgentRequestFilter(AgentRequestGuard guard, String basePath, boolean enabled) {
        this.guard = guard;
        this.enabled = enabled;
        this.basePath = normalizeBasePath(basePath);
        this.apiPrefix = this.basePath + "/api/";
        this.chatPath = this.basePath + "/api/chat";
    }

    /** Base path without a trailing slash (never empty). */
    public static String normalizeBasePath(String basePath) {
        String base = basePath == null ? "" : basePath.trim();
        while (base.length() > 1 && base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) {
            base = "/";
        }
        if (!base.startsWith("/")) {
            base = "/" + base;
        }
        return base;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        String path = requestPath(request);
        if (!isGuarded(path)) {
            chain.doFilter(request, response);
            return;
        }

        // Runtime switch: the very first check, before CORS, auth, rate limiting and body limits. While the
        // agent is switched off the filter leaves the request untouched and the rest of the chain (the host's
        // own filters and its not-found handling) answers; AgentController declines for the same reason.
        // The one exception is OPTIONS: Spring MVC's default /** resource handler answers every OPTIONS with
        // 200, and the host's /error handling rejects a real preflight as a CORS request (403). The filter
        // therefore answers it with a bare 404 - no body, no header, nothing of the agent - which is what a
        // switched-off agent must look like.
        if (!enabled || !RuntimeSwitch.isEnabled()) {
            if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            } else {
                chain.doFilter(request, response);
            }
            return;
        }

        AgentRequestGuard.Decision decision = guard.check(new ServletRequest(request));
        decision.headers().forEach(response::setHeader);
        if (!decision.allowed()) {
            writeJson(response, decision.status(), decision.body());
            return;
        }

        if ("POST".equalsIgnoreCase(request.getMethod()) && path.startsWith(apiPrefix)) {
            String clientIp = guard.resolveClientIp(
                    request.getRemoteAddr(),
                    AgentRequestGuard.joinHeaderValues(request.getHeaders("X-Forwarded-For")));
            if (path.equals(chatPath) && !guard.tryAcquire(clientIp)) {
                writeJson(response, 429, AgentRequestGuard.TOO_MANY_REQUESTS_BODY);
                return;
            }

            String raw;
            try {
                raw = guard.readBody(request.getInputStream(), request.getContentLengthLong());
            } catch (AgentRequestGuard.BodyTooLargeException e) {
                writeJson(response, 413, AgentRequestGuard.BODY_TOO_LARGE_BODY);
                return;
            }
            if (!AgentRequestGuard.isValidJson(raw)) {
                writeJson(response, 400, AgentRequestGuard.INVALID_JSON_BODY);
                return;
            }
            // Hand the already-consumed body to the controller so it need not re-read it.
            chain.doFilter(new CachedBodyRequest(request, raw.getBytes(StandardCharsets.UTF_8)), response);
            return;
        }

        chain.doFilter(request, response);
    }

    /** True for the UI page and everything beneath it. */
    boolean isGuarded(String path) {
        if ("/".equals(basePath)) {
            return true;
        }
        return path.equals(basePath) || path.startsWith(basePath + "/");
    }

    /**
     * Decoded request path without the context path or matrix parameters, so an encoded
     * form of the agent path (e.g. {@code /%61gent/api/health}, which the router decodes
     * before mapping) is guarded exactly like the plain form.
     */
    static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        String path = uri;
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            path = uri.substring(contextPath.length());
        }
        int semicolon = path.indexOf(';');
        if (semicolon >= 0) {
            path = path.substring(0, semicolon);
        }
        int questionMark = path.indexOf('?');
        if (questionMark >= 0) {
            // Containers keep the query string out of getRequestURI(); never rely on it.
            path = path.substring(0, questionMark);
        }
        if (path.isEmpty()) {
            path = "/";
        }
        try {
            return UriUtils.decode(path, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return path;
        }
    }

    private static void writeJson(HttpServletResponse response, int status, String body) throws IOException {
        response.setStatus(status);
        if (body != null) {
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(body);
            response.getWriter().flush();
        }
    }

    /** Transport-neutral view of a servlet request; the query string is parsed without touching the body. */
    private static final class ServletRequest implements AgentRequestGuard.Request {
        private final HttpServletRequest request;
        private final String rawQuery;

        ServletRequest(HttpServletRequest request) {
            this.request = request;
            this.rawQuery = request.getQueryString();
        }

        @Override
        public String method() {
            return request.getMethod();
        }

        @Override
        public String header(String name) {
            return request.getHeader(name);
        }

        @Override
        public String queryParameter(String name) {
            return AgentRequestGuard.queryParameter(rawQuery, name);
        }

        @Override
        public String remoteAddress() {
            return request.getRemoteAddr();
        }
    }

    /**
     * Replays a body that the filter has already read and validated.
     */
    static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream buffer = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return buffer.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return buffer.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return buffer.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // synchronous read - nothing to notify
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
