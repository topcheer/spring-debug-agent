package com.debugagent.autoconfigure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * One reusable request guard for both agent modes (embedded Spring MVC filter and
 * the javaagent's standalone HTTP server). It implements the production-hardening
 * rules that are identical in every debug-agent port:
 *
 * <ul>
 *   <li><b>Auth</b> - when an API key is configured, every agent endpoint (UI page and
 *       {@code /api/*}) requires it as {@code Authorization: Bearer <key>},
 *       {@code X-API-Key: <key>} or the {@code api_key} query parameter. The comparison
 *       is constant-time. OPTIONS preflights never need credentials.</li>
 *   <li><b>CORS</b> - {@code Access-Control-Allow-Origin} comes from configuration. With
 *       auth enabled and the wildcard origin, no CORS headers are emitted (same-origin
 *       only); an explicit origin is echoed together with {@code Vary: Origin}.</li>
 *   <li><b>Body limit</b> - POST bodies beyond {@code max-body-bytes} are rejected (413).</li>
 *   <li><b>Rate limit</b> - {@code POST /api/chat} is limited per client IP with a fixed
 *       one-minute window (429). The table is reset if an attacker sprays source addresses.</li>
 * </ul>
 *
 * <p>The guard is transport-neutral: callers adapt their request to {@link Request},
 * apply the returned {@link Decision} headers/status, and use {@link #readBody} and
 * {@link #tryAcquire} in the handler order <em>method -> rate limit -> body limit/parse
 * -> engine</em>.
 */
public final class AgentRequestGuard {

    /** Number of tracked client IPs beyond which the rate-limit table is reset. */
    public static final int MAX_TRACKED_IPS = 10_000;

    /** Fixed window length of the per-IP rate limiter. */
    static final long WINDOW_MILLIS = 60_000L;

    public static final String UNAUTHORIZED_BODY = "{\"error\":\"unauthorized\"}";
    public static final String TOO_MANY_REQUESTS_BODY = "{\"error\":\"rate limit exceeded, retry later\"}";
    public static final String BODY_TOO_LARGE_BODY = "{\"error\":\"request body too large\"}";
    public static final String INVALID_JSON_BODY = "{\"error\":\"invalid JSON body\"}";

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Minimal, transport-neutral view of an incoming request.
     */
    public interface Request {
        String method();

        /** First value of the named header, or null. */
        String header(String name);

        /** Decoded value of the named query parameter, or null. */
        String queryParameter(String name);

        /** Remote address (optionally with a port). */
        String remoteAddress();
    }

    /**
     * Outcome of the pre-check ({@link #check}): CORS headers to apply plus, when the
     * request is blocked, the status and JSON body to answer with.
     */
    public static final class Decision {
        private final boolean allowed;
        private final int status;
        private final String body;
        private final Map<String, String> headers;

        private Decision(boolean allowed, int status, String body, Map<String, String> headers) {
            this.allowed = allowed;
            this.status = status;
            this.body = body;
            this.headers = Map.copyOf(headers);
        }

        static Decision allow(Map<String, String> headers) {
            return new Decision(true, 0, null, headers);
        }

        static Decision block(int status, String body, Map<String, String> headers) {
            return new Decision(false, status, body, headers);
        }

        public boolean allowed() { return allowed; }

        /** HTTP status for a blocked request (401, or 204 for a preflight). */
        public int status() { return status; }

        /** JSON body for a blocked request, or null for the 204 preflight. */
        public String body() { return body; }

        /** CORS headers that must be set on the response in every case. */
        public Map<String, String> headers() { return headers; }
    }

    /**
     * Thrown by {@link #readBody} when the body exceeds the configured limit.
     */
    public static final class BodyTooLargeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BodyTooLargeException(long limit) {
            super("request body exceeds " + limit + " bytes");
        }
    }

    private final String apiKey;
    private final byte[] apiKeyBytes;
    private final String corsOrigin;
    private final int maxBodyBytes;
    private final int rateLimitPerMinute;
    private final LongSupplier clock;

    private final ConcurrentHashMap<String, Window> hits = new ConcurrentHashMap<>();

    /** Mutable fixed-window counter for one client IP; only touched inside {@code compute}. */
    private static final class Window {
        final long start;
        int count;

        Window(long start, int count) {
            this.start = start;
            this.count = count;
        }
    }

    public AgentRequestGuard(String apiKey, String corsOrigin, int maxBodyBytes, int rateLimitPerMinute) {
        this(apiKey, corsOrigin, maxBodyBytes, rateLimitPerMinute, System::currentTimeMillis);
    }

    /** Package-private constructor with an injectable clock (millis) for tests. */
    AgentRequestGuard(String apiKey, String corsOrigin, int maxBodyBytes, int rateLimitPerMinute, LongSupplier clock) {
        String key = apiKey == null ? "" : apiKey;
        this.apiKey = key;
        this.apiKeyBytes = key.getBytes(StandardCharsets.UTF_8);
        this.corsOrigin = (corsOrigin == null || corsOrigin.isBlank()) ? DebugAgentProperties.DEFAULT_CORS_ORIGIN : corsOrigin;
        this.maxBodyBytes = maxBodyBytes;
        this.rateLimitPerMinute = rateLimitPerMinute;
        this.clock = clock;
    }

    /** Build a guard from the resolved agent properties. */
    public static AgentRequestGuard from(DebugAgentProperties properties) {
        return new AgentRequestGuard(
                properties.getApiKey(),
                properties.getCorsOrigin(),
                properties.getMaxBodyBytes(),
                properties.getRateLimitPerMinute());
    }

    public boolean authEnabled() {
        return !apiKey.isEmpty();
    }

    /**
     * CORS headers to set on every agent response. With auth enabled and the wildcard
     * origin the map is empty (same-origin only), because a wildcard origin must never be
     * combined with a bearer-protected endpoint.
     */
    public Map<String, String> corsHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        if (authEnabled() && DebugAgentProperties.DEFAULT_CORS_ORIGIN.equals(corsOrigin)) {
            return headers;
        }
        headers.put("Access-Control-Allow-Origin", corsOrigin);
        headers.put("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.put("Access-Control-Allow-Headers", "Content-Type, Authorization, X-API-Key");
        if (!DebugAgentProperties.DEFAULT_CORS_ORIGIN.equals(corsOrigin)) {
            headers.put("Vary", "Origin");
        }
        return headers;
    }

    /**
     * Pre-check every agent request: CORS headers first, then preflight (never
     * authenticated, answered 204), then authentication (401 on failure).
     */
    public Decision check(Request request) {
        Map<String, String> headers = corsHeaders();
        if ("OPTIONS".equalsIgnoreCase(request.method())) {
            // Preflight never requires auth: browsers send no custom headers here.
            return Decision.block(204, null, headers);
        }
        if (!authorized(request)) {
            return Decision.block(401, UNAUTHORIZED_BODY, headers);
        }
        return Decision.allow(headers);
    }

    /**
     * Reports whether the request carries the configured API key.
     * An empty configured key disables auth entirely.
     */
    private boolean authorized(Request request) {
        if (!authEnabled()) {
            return true;
        }
        String presented = request.header("X-API-Key");
        if (presented == null || presented.isEmpty()) {
            String authorization = request.header("Authorization");
            if (authorization != null && authorization.startsWith("Bearer ")) {
                presented = authorization.substring("Bearer ".length()).trim();
            }
        }
        if (presented == null || presented.isEmpty()) {
            presented = request.queryParameter("api_key");
        }
        if (presented == null || presented.isEmpty()) {
            return false;
        }
        // Constant-time comparison so the key cannot be recovered through timing.
        return MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), apiKeyBytes);
    }

    /**
     * Reads a request body with the configured size limit. The Content-Length header is
     * checked up front and the read itself is bounded, so chunked bodies cannot sneak past.
     *
     * @throws BodyTooLargeException when the body exceeds {@code max-body-bytes}
     */
    public String readBody(InputStream in, long contentLength) throws IOException {
        long limit = maxBodyBytes > 0 ? maxBodyBytes : Long.MAX_VALUE;
        if (contentLength > limit) {
            throw new BodyTooLargeException(limit);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long remaining = limit;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (read > remaining) {
                throw new BodyTooLargeException(limit);
            }
            remaining -= read;
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** True when the raw body is well-formed JSON (an empty body is malformed). */
    public static boolean isValidJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            JSON.readTree(raw);
            return true;
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    /**
     * Fixed-window per-IP limiter. Returns true when the request is allowed.
     * A limit of 0 (or less) disables the limiter.
     */
    public boolean tryAcquire(String clientIp) {
        if (rateLimitPerMinute <= 0) {
            return true;
        }
        String ip = clientIp == null || clientIp.isEmpty() ? "unknown" : clientIp;
        final long now = clock.getAsLong();
        // Bound memory: reset the table if an attacker sprays source addresses.
        if (hits.size() > MAX_TRACKED_IPS) {
            hits.clear();
        }
        boolean[] allowed = {true};
        hits.compute(ip, (key, window) -> {
            if (window == null || now - window.start >= WINDOW_MILLIS) {
                return new Window(now, 1);
            }
            window.count++;
            allowed[0] = window.count <= rateLimitPerMinute;
            return window;
        });
        return allowed[0];
    }

    /** Number of client IPs currently tracked by the rate limiter (for tests/diagnostics). */
    public int trackedIpCount() {
        return hits.size();
    }

    /**
     * Client IP for rate limiting: the first {@code X-Forwarded-For} hop (set by your
     * proxy) when present, otherwise the remote address without its port. Spoofable when
     * not behind a trusted proxy.
     */
    public static String clientIp(String forwardedFor, String remoteAddress) {
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            int comma = forwardedFor.indexOf(',');
            String first = comma >= 0 ? forwardedFor.substring(0, comma) : forwardedFor;
            return first.trim();
        }
        if (remoteAddress == null) {
            return "";
        }
        if (remoteAddress.startsWith("[")) {
            // Bracketed IPv6 literal, optionally followed by a port: [::1]:8080
            int end = remoteAddress.indexOf(']');
            return end > 0 ? remoteAddress.substring(1, end) : remoteAddress;
        }
        // Exactly one colon means host:port; anything else is a bare IPv6 literal.
        int colon = remoteAddress.indexOf(':');
        if (colon >= 0 && remoteAddress.indexOf(':', colon + 1) < 0) {
            return remoteAddress.substring(0, colon);
        }
        return remoteAddress;
    }

    /**
     * Extracts a decoded query parameter from a raw query string. Never touches the
     * request body (unlike the servlet parameter API, which may consume a form POST).
     */
    public static String queryParameter(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (decodeUrl(key).equals(name)) {
                return eq >= 0 ? decodeUrl(pair.substring(eq + 1)) : "";
            }
        }
        return null;
    }

    /** Serialises {@code {"error": "..."}} safely (no hand-rolled escaping). */
    public static String errorJson(String message) {
        try {
            return JSON.writeValueAsString(Map.of("error", message == null ? "" : message));
        } catch (JsonProcessingException e) {
            return "{\"error\":\"\"}";
        }
    }

    private static String decodeUrl(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }
}
