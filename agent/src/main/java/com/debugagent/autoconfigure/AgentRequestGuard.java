package com.debugagent.autoconfigure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
     * Default networks always trusted as direct peers or intermediate proxies:
     * IPv4 loopback (127.0.0.0/8), RFC 1918 private (10/8, 172.16/12, 192.168/16),
     * IPv6 loopback (::1/128), IPv6 ULA (fc00::/7), and IPv6 link-local (fe80::/10).
     */
    private static final List<CidrRange> DEFAULT_TRUSTED_NETWORKS = List.of(
            CidrRange.mustParse("127.0.0.0/8"),
            CidrRange.mustParse("10.0.0.0/8"),
            CidrRange.mustParse("172.16.0.0/12"),
            CidrRange.mustParse("192.168.0.0/16"),
            CidrRange.mustParse("::1/128"),
            CidrRange.mustParse("fc00::/7"),
            CidrRange.mustParse("fe80::/10")
    );

    /** Process-wide extra trusted proxies configured via debug-agent.trusted-proxies / DEBUG_AGENT_TRUSTED_PROXIES. */
    private static volatile List<CidrRange> configuredTrustedProxies = List.of();

    /**
     * Configures the process-wide extra trusted proxy IPs/CIDRs used by static callers
     * ({@link #clientIp(String, String)}, request capture, and guards without an explicit list).
     * Accepts comma- or semicolon-separated IPv4/IPv6 addresses or CIDR blocks; blank or invalid entries are ignored.
     */
    public static void setTrustedProxies(String spec) {
        configuredTrustedProxies = parseTrustedProxies(spec);
    }

    /** Tests only: clears the process-wide extra trusted proxy list. */
    public static void resetTrustedProxies() {
        configuredTrustedProxies = List.of();
    }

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
    private final List<CidrRange> trustedProxies;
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
        this(apiKey, corsOrigin, maxBodyBytes, rateLimitPerMinute, null, System::currentTimeMillis);
    }

    public AgentRequestGuard(String apiKey, String corsOrigin, int maxBodyBytes, int rateLimitPerMinute,
                             String trustedProxies) {
        this(apiKey, corsOrigin, maxBodyBytes, rateLimitPerMinute, parseTrustedProxies(trustedProxies),
                System::currentTimeMillis);
    }

    /** Package-private constructor with an injectable clock (millis) for tests. */
    AgentRequestGuard(String apiKey, String corsOrigin, int maxBodyBytes, int rateLimitPerMinute, LongSupplier clock) {
        this(apiKey, corsOrigin, maxBodyBytes, rateLimitPerMinute, null, clock);
    }

    private AgentRequestGuard(String apiKey, String corsOrigin, int maxBodyBytes, int rateLimitPerMinute,
                              List<CidrRange> trustedProxies, LongSupplier clock) {
        String key = apiKey == null ? "" : apiKey;
        this.apiKey = key;
        this.apiKeyBytes = key.getBytes(StandardCharsets.UTF_8);
        this.corsOrigin = (corsOrigin == null || corsOrigin.isBlank()) ? DebugAgentProperties.DEFAULT_CORS_ORIGIN : corsOrigin;
        this.maxBodyBytes = maxBodyBytes;
        this.rateLimitPerMinute = rateLimitPerMinute;
        this.trustedProxies = trustedProxies;
        this.clock = clock;
    }

    /** Build a guard from the resolved agent properties. */
    public static AgentRequestGuard from(DebugAgentProperties properties) {
        return new AgentRequestGuard(
                properties.getApiKey(),
                properties.getCorsOrigin(),
                properties.getMaxBodyBytes(),
                properties.getRateLimitPerMinute(),
                properties.getTrustedProxies());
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
     * Resolves the client IP using this guard's configured trusted proxy list (or the
     * process-wide list when constructed without an explicit list).
     */
    public String resolveClientIp(String remoteAddress, String forwardedFor) {
        List<CidrRange> proxies = this.trustedProxies != null ? this.trustedProxies : configuredTrustedProxies;
        return resolveClientIpInternal(remoteAddress, forwardedFor, proxies);
    }

    /**
     * Resolves the client IP from a direct peer address and {@code X-Forwarded-For} header
     * using the process-wide trusted proxy list ({@link #setTrustedProxies(String)}).
     *
     * <p>Rules (shared across all six debug-agent ports):
     * <ol>
     *   <li>Trusted proxies = loopback ({@code 127.0.0.0/8}, {@code ::1}), private/link-local ranges
     *       ({@code 10.0.0.0/8}, {@code 172.16.0.0/12}, {@code 192.168.0.0/16}, {@code fc00::/7},
     *       {@code fe80::/10}), plus any IP/CIDR configured via {@code debug-agent.trusted-proxies} /
     *       {@code DEBUG_AGENT_TRUSTED_PROXIES}.</li>
     *   <li>If the direct peer is NOT trusted, all forwarding headers are ignored and the normalized
     *       peer IP is returned.</li>
     *   <li>If the direct peer IS trusted, only {@code X-Forwarded-For} is inspected, walking from
     *       right to left and skipping trusted proxy hops; the first untrusted hop is the client.
     *       Walking stops on any invalid entry and returns the last valid IP seen.</li>
     *   <li>IPv6 brackets, ports, and zone IDs (e.g. {@code [::1]:1234}, {@code [fe80::1%eth0]:8080})
     *       are stripped and canonicalized without performing DNS lookups.</li>
     * </ol>
     */
    public static String clientIp(String forwardedFor, String remoteAddress) {
        return resolveClientIpInternal(remoteAddress, forwardedFor, configuredTrustedProxies);
    }

    /**
     * Resolves the client IP from a direct peer address, request headers map, and an explicit
     * comma/semicolon-separated trusted proxy list (IPs and/or CIDRs).
     *
     * <p>Only {@code X-Forwarded-For} (matched case-insensitively) is ever consulted;
     * {@code X-Real-IP}, {@code CF-Connecting-IP}, {@code Forwarded}, and all other headers
     * are ignored.
     *
     * @param remoteAddress  direct TCP peer address (may include brackets, port, or IPv6 zone ID)
     * @param headers        request headers map (may be null)
     * @param trustedProxies comma- or semicolon-separated extra trusted proxy IPs/CIDRs (may be null/empty)
     * @return canonical client IP string, or {@code ""} when {@code remoteAddress} is null/blank
     */
    public static String resolveClientIp(String remoteAddress, Map<String, String> headers, String trustedProxies) {
        String xff = null;
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && "x-forwarded-for".equalsIgnoreCase(entry.getKey())) {
                    String val = entry.getValue();
                    if (val != null && !val.isBlank()) {
                        xff = (xff == null) ? val : (xff + ", " + val);
                    }
                }
            }
        }
        return resolveClientIp(remoteAddress, xff, trustedProxies);
    }

    /**
     * Resolves the client IP from a direct peer address, {@code X-Forwarded-For} header value,
     * and an explicit comma/semicolon-separated trusted proxy list (IPs and/or CIDRs).
     *
     * @param remoteAddress  direct TCP peer address (may include brackets, port, or IPv6 zone ID)
     * @param forwardedFor   {@code X-Forwarded-For} header value (may be null/blank)
     * @param trustedProxies comma- or semicolon-separated extra trusted proxy IPs/CIDRs (may be null/empty)
     * @return canonical client IP string, or {@code ""} when {@code remoteAddress} is null/blank
     */
    public static String resolveClientIp(String remoteAddress, String forwardedFor, String trustedProxies) {
        return resolveClientIpInternal(remoteAddress, forwardedFor, parseTrustedProxies(trustedProxies));
    }

    /** Joins multi-valued HTTP headers (such as multiple {@code X-Forwarded-For} lines) per RFC 7230. */
    public static String joinHeaderValues(Enumeration<String> values) {
        if (values == null || !values.hasMoreElements()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        while (values.hasMoreElements()) {
            String v = values.nextElement();
            if (v != null && !v.isBlank()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(v);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** Joins multi-valued HTTP headers (such as multiple {@code X-Forwarded-For} lines) per RFC 7230. */
    public static String joinHeaderValues(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(v);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String resolveClientIpInternal(String remoteAddress, String forwardedFor,
                                                  List<CidrRange> extraTrusted) {
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return "";
        }
        ParsedIp peer = ParsedIp.parse(remoteAddress);
        if (peer == null) {
            // Unparsable peer address: never trust forwarding headers; return stripped host.
            return stripAddressDecorations(remoteAddress);
        }
        if (!isTrustedProxy(peer, extraTrusted)) {
            return peer.canonical;
        }
        if (forwardedFor == null || forwardedFor.isBlank()) {
            return peer.canonical;
        }

        String[] parts = forwardedFor.split(",");
        String lastValid = peer.canonical;
        for (int i = parts.length - 1; i >= 0; i--) {
            ParsedIp hop = ParsedIp.parse(parts[i]);
            if (hop == null) {
                // Invalid entry: stop walking and return the last valid address.
                return lastValid;
            }
            if (!isTrustedProxy(hop, extraTrusted)) {
                return hop.canonical;
            }
            lastValid = hop.canonical;
        }
        return lastValid;
    }

    private static boolean isTrustedProxy(ParsedIp ip, List<CidrRange> extraTrusted) {
        for (CidrRange range : DEFAULT_TRUSTED_NETWORKS) {
            if (range.contains(ip)) {
                return true;
            }
        }
        if (extraTrusted != null) {
            for (CidrRange range : extraTrusted) {
                if (range.contains(ip)) {
                    return true;
                }
            }
        }
        return false;
    }

    static List<CidrRange> parseTrustedProxies(String spec) {
        if (spec == null || spec.isBlank()) {
            return List.of();
        }
        List<CidrRange> parsed = new ArrayList<>();
        for (String raw : spec.split("[,;]")) {
            CidrRange range = CidrRange.parse(raw);
            if (range != null) {
                parsed.add(range);
            }
        }
        return List.copyOf(parsed);
    }

    private static String stripAddressDecorations(String raw) {
        String s = raw.trim();
        if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end > 0) {
                s = s.substring(1, end);
            }
        } else {
            int colon = s.indexOf(':');
            if (colon >= 0 && s.indexOf(':', colon + 1) < 0) {
                s = s.substring(0, colon);
            }
        }
        int pct = s.indexOf('%');
        if (pct >= 0) {
            s = s.substring(0, pct);
        }
        return s.trim();
    }

    /**
     * Pure numeric IPv4/IPv6 address representation (no DNS lookups).
     * IPv4-mapped IPv6 addresses ({@code ::ffff:a.b.c.d}) are normalized to 4-byte IPv4.
     */
    static final class ParsedIp {
        final byte[] bytes; // length 4 (IPv4) or 16 (IPv6)
        final String canonical;

        private ParsedIp(byte[] bytes, String canonical) {
            this.bytes = bytes;
            this.canonical = canonical;
        }

        static ParsedIp parse(String raw) {
            if (raw == null) {
                return null;
            }
            String s = raw.trim();
            if (s.isEmpty()) {
                return null;
            }
            if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
                s = s.substring(1, s.length() - 1).trim();
                if (s.isEmpty()) {
                    return null;
                }
            }
            if (s.startsWith("[")) {
                int close = s.indexOf(']');
                if (close <= 1) {
                    return null;
                }
                String rest = s.substring(close + 1);
                if (!rest.isEmpty()) {
                    if (!rest.startsWith(":") || !isValidPort(rest.substring(1))) {
                        return null;
                    }
                }
                s = s.substring(1, close);
            } else {
                int firstColon = s.indexOf(':');
                if (firstColon >= 0 && s.indexOf(':', firstColon + 1) < 0) {
                    // Single colon -> IPv4:port
                    if (!isValidPort(s.substring(firstColon + 1))) {
                        return null;
                    }
                    s = s.substring(0, firstColon);
                }
            }

            // Strip IPv6 zone ID (e.g. fe80::1%eth0 or fe80::1%25eth0)
            int zone = s.indexOf('%');
            if (zone >= 0) {
                if (zone == 0 || zone == s.length() - 1) {
                    return null;
                }
                s = s.substring(0, zone);
            }

            byte[] v4 = parseIpv4(s);
            if (v4 != null) {
                return new ParsedIp(v4, formatIpv4(v4));
            }
            byte[] v6 = parseIpv6(s);
            if (v6 != null) {
                if (isIpv4Mapped(v6)) {
                    byte[] mapped = new byte[]{v6[12], v6[13], v6[14], v6[15]};
                    return new ParsedIp(mapped, formatIpv4(mapped));
                }
                return new ParsedIp(v6, formatIpv6(v6));
            }
            return null;
        }

        private static boolean isValidPort(String port) {
            if (port.isEmpty() || port.length() > 5) {
                return false;
            }
            int val = 0;
            for (int i = 0; i < port.length(); i++) {
                char c = port.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
                val = val * 10 + (c - '0');
            }
            return val >= 0 && val <= 65535;
        }

        private static byte[] parseIpv4(String s) {
            int len = s.length();
            if (len < 7 || len > 15) {
                return null;
            }
            byte[] out = new byte[4];
            int part = 0;
            int val = 0;
            int digits = 0;
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c == '.') {
                    if (digits == 0 || part >= 3) {
                        return null;
                    }
                    out[part++] = (byte) val;
                    val = 0;
                    digits = 0;
                } else if (c >= '0' && c <= '9') {
                    val = val * 10 + (c - '0');
                    digits++;
                    if (digits > 3 || val > 255) {
                        return null;
                    }
                } else {
                    return null;
                }
            }
            if (digits == 0 || part != 3) {
                return null;
            }
            out[3] = (byte) val;
            return out;
        }

        private static byte[] parseIpv6(String s) {
            if (s.indexOf(':') < 0) {
                return null;
            }
            int doubleColon = s.indexOf("::");
            if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) {
                return null; // at most one "::"
            }
            String leftPart = doubleColon >= 0 ? s.substring(0, doubleColon) : s;
            String rightPart = doubleColon >= 0 ? s.substring(doubleColon + 2) : null;

            List<Integer> leftGroups = parseIpv6Groups(leftPart, rightPart == null);
            if (leftGroups == null) {
                return null;
            }
            List<Integer> rightGroups = rightPart != null ? parseIpv6Groups(rightPart, true) : List.of();
            if (rightGroups == null) {
                return null;
            }

            int total = leftGroups.size() + rightGroups.size();
            if (doubleColon >= 0) {
                if (total >= 8) {
                    return null; // "::" must compress at least one group
                }
            } else if (total != 8) {
                return null;
            }

            byte[] out = new byte[16];
            int idx = 0;
            for (int g : leftGroups) {
                out[idx++] = (byte) ((g >>> 8) & 0xff);
                out[idx++] = (byte) (g & 0xff);
            }
            int zeros = 8 - total;
            idx += zeros * 2;
            for (int g : rightGroups) {
                out[idx++] = (byte) ((g >>> 8) & 0xff);
                out[idx++] = (byte) (g & 0xff);
            }
            return out;
        }

        private static List<Integer> parseIpv6Groups(String segment, boolean allowTrailingIpv4) {
            List<Integer> groups = new ArrayList<>();
            if (segment.isEmpty()) {
                return groups;
            }
            String[] tokens = segment.split(":", -1);
            for (int i = 0; i < tokens.length; i++) {
                String tok = tokens[i];
                if (tok.isEmpty()) {
                    return null;
                }
                if (allowTrailingIpv4 && i == tokens.length - 1 && tok.indexOf('.') >= 0) {
                    byte[] v4 = parseIpv4(tok);
                    if (v4 == null) {
                        return null;
                    }
                    groups.add(((v4[0] & 0xff) << 8) | (v4[1] & 0xff));
                    groups.add(((v4[2] & 0xff) << 8) | (v4[3] & 0xff));
                    continue;
                }
                if (tok.length() > 4) {
                    return null;
                }
                int val = 0;
                for (int j = 0; j < tok.length(); j++) {
                    int hex = Character.digit(tok.charAt(j), 16);
                    if (hex < 0) {
                        return null;
                    }
                    val = (val << 4) | hex;
                }
                groups.add(val);
            }
            return groups;
        }

        private static boolean isIpv4Mapped(byte[] v6) {
            for (int i = 0; i < 10; i++) {
                if (v6[i] != 0) return false;
            }
            return (v6[10] & 0xff) == 0xff && (v6[11] & 0xff) == 0xff;
        }

        private static String formatIpv4(byte[] b) {
            return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + "." + (b[3] & 0xff);
        }

        /** RFC 5952 canonical lowercase IPv6 formatting (compresses longest run of >= 2 zero groups). */
        private static String formatIpv6(byte[] b) {
            int[] groups = new int[8];
            for (int i = 0; i < 8; i++) {
                groups[i] = ((b[i * 2] & 0xff) << 8) | (b[i * 2 + 1] & 0xff);
            }
            int bestStart = -1;
            int bestLen = 1;
            int curStart = -1;
            int curLen = 0;
            for (int i = 0; i < 8; i++) {
                if (groups[i] == 0) {
                    if (curStart < 0) {
                        curStart = i;
                        curLen = 1;
                    } else {
                        curLen++;
                    }
                    if (curLen > bestLen) {
                        bestStart = curStart;
                        bestLen = curLen;
                    }
                } else {
                    curStart = -1;
                    curLen = 0;
                }
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                if (i == bestStart) {
                    sb.append("::");
                    i += bestLen - 1;
                    continue;
                }
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ':') {
                    sb.append(':');
                }
                sb.append(Integer.toHexString(groups[i]).toLowerCase(Locale.ROOT));
            }
            return sb.toString();
        }
    }

    /** IPv4 or IPv6 CIDR matcher (single IPs are represented as /32 or /128). */
    static final class CidrRange {
        final byte[] network;
        final int prefixLength;

        private CidrRange(byte[] network, int prefixLength) {
            this.network = network;
            this.prefixLength = prefixLength;
        }

        static CidrRange mustParse(String cidr) {
            CidrRange r = parse(cidr);
            if (r == null) {
                throw new IllegalArgumentException("Invalid built-in CIDR: " + cidr);
            }
            return r;
        }

        static CidrRange parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String trimmed = raw.trim();
            int slash = trimmed.indexOf('/');
            String ipPart = slash >= 0 ? trimmed.substring(0, slash) : trimmed;
            ParsedIp ip = ParsedIp.parse(ipPart);
            if (ip == null) {
                return null;
            }
            int maxBits = ip.bytes.length * 8;
            int prefix = maxBits;
            if (slash >= 0) {
                String bitsStr = trimmed.substring(slash + 1).trim();
                try {
                    prefix = Integer.parseInt(bitsStr);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (prefix < 0 || prefix > maxBits) {
                    return null;
                }
            }
            return new CidrRange(ip.bytes, prefix);
        }

        boolean contains(ParsedIp ip) {
            if (ip == null || ip.bytes.length != network.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (ip.bytes[i] != network[i]) {
                    return false;
                }
            }
            int remBits = prefixLength % 8;
            if (remBits > 0) {
                int mask = (0xff << (8 - remBits)) & 0xff;
                return (ip.bytes[fullBytes] & mask) == (network[fullBytes] & mask);
            }
            return true;
        }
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
