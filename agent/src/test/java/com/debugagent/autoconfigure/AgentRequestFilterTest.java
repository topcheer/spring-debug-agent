package com.debugagent.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Embedded-mode hardening tests, mirroring the reference middleware tests.
 * No Spring context is started: the filter is driven directly with mock requests and a
 * chain whose terminal servlet simply echoes what reached it.
 */
class AgentRequestFilterTest {

    private static final String TOO_LARGE = "{\"error\":\"request body too large\"}";
    private static final String UNAUTHORIZED = "{\"error\":\"unauthorized\"}";
    private static final String RATE_LIMITED = "{\"error\":\"rate limit exceeded, retry later\"}";
    private static final String INVALID_JSON = "{\"error\":\"invalid JSON body\"}";

    /** Terminal servlet: records that the chain was reached and replays the body it saw. */
    private static final class EchoServlet extends HttpServlet {
        final AtomicInteger hits = new AtomicInteger();

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
            hits.incrementAndGet();
            String body = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            response.setStatus(200);
            response.setContentType("application/json");
            response.getWriter().write(new ObjectMapper().writeValueAsString(Map.of("chain", "hit", "body", body)));
        }
    }

    /** Deterministic guard config with tiny limits (same shape as the reference tests). */
    private static AgentRequestFilter filter(String apiKey, String corsOrigin, int maxBodyBytes, int rateLimit) {
        return new AgentRequestFilter(
                new AgentRequestGuard(apiKey, corsOrigin, maxBodyBytes, rateLimit), "/agent");
    }

    private static MockHttpServletRequest request(String method, String pathWithQuery, String body) {
        // Split like a real container: requestURI excludes the query string.
        int questionMark = pathWithQuery.indexOf('?');
        String path = questionMark >= 0 ? pathWithQuery.substring(0, questionMark) : pathWithQuery;
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        if (questionMark >= 0) {
            request.setQueryString(pathWithQuery.substring(questionMark + 1));
        }
        request.setServletPath(path);
        if (body != null) {
            request.setContent(body.getBytes(StandardCharsets.UTF_8));
        }
        return request;
    }

    private record Result(MockHttpServletResponse response, EchoServlet servlet) {
        int status() { return response.getStatus(); }
        String body() { return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8); }
        boolean reachedChain() { return servlet.hits.get() == 1; }
    }

    private static Result run(AgentRequestFilter filter, MockHttpServletRequest request) throws Exception {
        EchoServlet servlet = new EchoServlet();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain(servlet));
        return new Result(response, servlet);
    }

    // ==================== Auth ====================

    @Test
    void authRequiredOnUiAndAllApiRoutesWhenKeyConfigured() throws Exception {
        AgentRequestFilter filter = filter("secret", "*", 64, 0);
        String[][] cases = {
                {"GET", "/agent", null},
                {"GET", "/agent/", null},
                {"GET", "/agent/api/health", null},
                {"GET", "/agent/api/tools", null},
                {"POST", "/agent/api/clear", "{\"sessionId\":\"x\"}"},
                {"POST", "/agent/api/chat", "{\"message\":\"hi\"}"},
        };
        for (String[] c : cases) {
            Result result = run(filter, request(c[0], c[1], c[2]));
            assertEquals(401, result.status(), c[0] + " " + c[1]);
            assertEquals(UNAUTHORIZED, result.body());
            assertFalse(result.reachedChain(), "blocked request must not reach the controller");
        }

        MockHttpServletRequest withBearer = request("GET", "/agent/api/health", null);
        withBearer.addHeader("Authorization", "Bearer wrong");
        assertEquals(401, run(filter, withBearer).status());
        MockHttpServletRequest withHeader = request("GET", "/agent/api/health", null);
        withHeader.addHeader("X-API-Key", "wrong");
        Result wrongKey = run(filter, withHeader);
        assertEquals(401, wrongKey.status());
        assertFalse(wrongKey.reachedChain());
    }

    @Test
    void authAcceptsBearerHeaderApiKeyHeaderAndQueryParameter() throws Exception {
        AgentRequestFilter filter = filter("secret", "*", 64, 0);

        MockHttpServletRequest bearer = request("GET", "/agent/api/health", null);
        bearer.addHeader("Authorization", "Bearer secret");
        assertTrue(run(filter, bearer).reachedChain());

        MockHttpServletRequest apiKey = request("GET", "/agent/api/health", null);
        apiKey.addHeader("X-API-Key", "secret");
        assertTrue(run(filter, apiKey).reachedChain());

        assertTrue(run(filter, request("GET", "/agent/api/health?api_key=secret", null)).reachedChain());
        assertTrue(run(filter, request("GET", "/agent?api_key=secret", null)).reachedChain());
    }

    @Test
    void queryKeyIsDecodedAndOtherParametersIgnored() throws Exception {
        AgentRequestFilter filter = filter("s e cret", "*", 64, 0);
        assertTrue(run(filter, request("GET", "/agent/api/health?x=1&api_key=s+e%20cret&y=2", null)).reachedChain());
        assertFalse(run(filter, request("GET", "/agent/api/health?apikey=secret", null)).reachedChain());
    }

    @Test
    void noAuthWhenKeyEmpty() throws Exception {
        AgentRequestFilter filter = filter("", "*", 64, 0);
        Result result = run(filter, request("GET", "/agent/api/health", null));
        assertEquals(200, result.status());
        assertTrue(result.reachedChain());
    }

    @Test
    void encodedPathCannotBypassAuth() throws Exception {
        AgentRequestFilter filter = filter("secret", "*", 64, 0);
        Result encoded = run(filter, request("GET", "/%61gent/api/health", null));
        assertEquals(401, encoded.status());
        assertFalse(encoded.reachedChain());
    }

    @Test
    void contextPathAndMatrixParametersAreRespected() throws Exception {
        AgentRequestFilter filter = filter("secret", "*", 64, 0);
        MockHttpServletRequest ctx = request("GET", "/app/agent/api/health", null);
        ctx.setContextPath("/app");
        assertEquals(401, run(filter, ctx).status());

        MockHttpServletRequest matrix = request("GET", "/agent/api/health;a=b", null);
        assertEquals(401, run(filter, matrix).status());
    }

    @Test
    void pathsOutsideBasePathAreNotGuarded() throws Exception {
        AgentRequestFilter filter = filter("secret", "*", 64, 0);
        for (String path : new String[]{"/actuator/health", "/orders", "/agents", "/agent-other/api/health"}) {
            Result result = run(filter, request("GET", path, null));
            assertEquals(200, result.status(), path);
            assertTrue(result.reachedChain(), path);
            assertNull(result.response().getHeader("Access-Control-Allow-Origin"), path);
        }
    }

    @Test
    void basePathWithTrailingSlashIsNormalised() throws Exception {
        AgentRequestFilter trailing = new AgentRequestFilter(new AgentRequestGuard("secret", "*", 64, 0), "/agent/");
        assertEquals(401, run(trailing, request("GET", "/agent/api/health", null)).status());
        assertEquals(401, run(trailing, request("GET", "/agent", null)).status());
        assertEquals("/ops/debug", AgentRequestFilter.normalizeBasePath("/ops/debug/"));
        assertEquals("/", AgentRequestFilter.normalizeBasePath(""));
    }

    // ==================== CORS ====================

    @Test
    void wildcardWithoutAuthKeepsLegacyBehaviour() throws Exception {
        Result result = run(filter("", "*", 64, 0), request("GET", "/agent/api/health", null));
        assertEquals("*", result.response().getHeader("Access-Control-Allow-Origin"));
        assertEquals("GET, POST, OPTIONS", result.response().getHeader("Access-Control-Allow-Methods"));
        assertNull(result.response().getHeader("Vary"));
    }

    @Test
    void wildcardIsDroppedOnceAuthIsEnabled() throws Exception {
        AgentRequestFilter filter = filter("secret", "*", 64, 0);
        MockHttpServletRequest withKey = request("GET", "/agent/api/health", null);
        withKey.addHeader("X-API-Key", "secret");
        for (Result result : new Result[]{
                run(filter, request("GET", "/agent/api/health", null)), run(filter, withKey)}) {
            assertNull(result.response().getHeader("Access-Control-Allow-Origin"));
            assertNull(result.response().getHeader("Access-Control-Allow-Headers"));
        }
    }

    @Test
    void explicitOriginIsEchoedWithVaryAndApiKeyAllowed() throws Exception {
        AgentRequestFilter filter = filter("secret", "https://ops.example.com", 64, 0);
        MockHttpServletRequest withKey = request("GET", "/agent/api/health", null);
        withKey.addHeader("X-API-Key", "secret");
        Result result = run(filter, withKey);
        assertEquals("https://ops.example.com", result.response().getHeader("Access-Control-Allow-Origin"));
        assertTrue(String.valueOf(result.response().getHeader("Vary")).contains("Origin"));
        assertTrue(String.valueOf(result.response().getHeader("Access-Control-Allow-Headers")).contains("X-API-Key"));

        // CORS headers are also present on the 401 answer of an unauthenticated request.
        Result unauthorized = run(filter, request("GET", "/agent/api/health", null));
        assertEquals(401, unauthorized.status());
        assertEquals("https://ops.example.com", unauthorized.response().getHeader("Access-Control-Allow-Origin"));
    }

    @Test
    void preflightNeedsNoCredentialsAndAnswers204() throws Exception {
        AgentRequestFilter explicit = filter("secret", "https://ops.example.com", 64, 0);
        Result preflight = run(explicit, request("OPTIONS", "/agent/api/chat", null));
        assertEquals(204, preflight.status());
        assertEquals("", preflight.body());
        assertFalse(preflight.reachedChain());
        assertEquals("https://ops.example.com", preflight.response().getHeader("Access-Control-Allow-Origin"));

        Result sameOrigin = run(filter("secret", "*", 64, 0), request("OPTIONS", "/agent", null));
        assertEquals(204, sameOrigin.status());
        assertNull(sameOrigin.response().getHeader("Access-Control-Allow-Origin"));
    }

    // ==================== Body limit / JSON ====================

    @Test
    void oversizedBodyIsRejectedWith413() throws Exception {
        AgentRequestFilter filter = filter("", "*", 64, 0);
        String big = "{\"sessionId\":\"" + "x".repeat(200) + "\"}";
        for (String path : new String[]{"/agent/api/clear", "/agent/api/chat"}) {
            Result result = run(filter, request("POST", path, big));
            assertEquals(413, result.status(), path);
            assertEquals(TOO_LARGE, result.body());
            assertFalse(result.reachedChain());
        }
    }

    @Test
    void oversizedChunkedBodyWithoutContentLengthIsStillRejected() throws Exception {
        AgentRequestFilter filter = filter("", "*", 64, 0);
        MockHttpServletRequest chunked = request("POST", "/agent/api/clear",
                "{\"sessionId\":\"" + "x".repeat(500) + "\"}");
        // Chunked transfer encoding: the container reports no Content-Length, so only the bounded read protects.
        HttpServletRequest noLength = new jakarta.servlet.http.HttpServletRequestWrapper(chunked) {
            @Override
            public long getContentLengthLong() { return -1; }

            @Override
            public int getContentLength() { return -1; }
        };
        EchoServlet servlet = new EchoServlet();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(noLength, response, new MockFilterChain(servlet));

        assertEquals(413, response.getStatus());
        assertEquals(TOO_LARGE, new String(response.getContentAsByteArray(), StandardCharsets.UTF_8));
        assertEquals(0, servlet.hits.get());
    }

    @Test
    void malformedBodyIsRejectedWith400() throws Exception {
        AgentRequestFilter filter = filter("", "*", 64, 0);
        for (String body : new String[]{"{not json", "", "   "}) {
            Result result = run(filter, request("POST", "/agent/api/clear", body));
            assertEquals(400, result.status());
            assertEquals(INVALID_JSON, result.body());
            assertFalse(result.reachedChain());
        }
    }

    @Test
    void validBodyIsReplayedToTheController() throws Exception {
        AgentRequestFilter filter = filter("", "*", 64, 0);
        String json = "{\"sessionId\":\"s-1\",\"nested\":{\"a\":[1,2]}}";
        Result result = run(filter, request("POST", "/agent/api/clear", json));
        assertEquals(200, result.status());
        assertTrue(result.reachedChain());
        assertTrue(result.body().contains("\"body\":" + new ObjectMapper().writeValueAsString(json)),
                "controller must see the exact body the filter validated: " + result.body());
    }

    @Test
    void bodyLimitDisabledWhenZero() throws Exception {
        AgentRequestFilter filter = filter("", "*", 0, 0);
        Result result = run(filter, request("POST", "/agent/api/clear", "{\"sessionId\":\"" + "x".repeat(200_000) + "\"}"));
        assertEquals(200, result.status());
        assertTrue(result.reachedChain());
    }

    // ==================== Rate limit ====================

    @Test
    void chatRateLimitPerClientIp() throws Exception {
        AgentRequestFilter filter = filter("", "*", 64, 2);
        String big = "{\"sessionId\":\"" + "x".repeat(200) + "\"}"; // 413, but still counted
        int[] expected = {413, 413, 429};
        for (int i = 0; i < expected.length; i++) {
            Result result = run(filter, request("POST", "/agent/api/chat", big));
            assertEquals(expected[i], result.status(), "request " + (i + 1));
        }
        Result limited = run(filter, request("POST", "/agent/api/chat", "{\"message\":\"hi\"}"));
        assertEquals(429, limited.status());
        assertEquals(RATE_LIMITED, limited.body());

        // A different client IP has its own budget.
        MockHttpServletRequest otherIp = request("POST", "/agent/api/chat", big);
        otherIp.addHeader("X-Forwarded-For", "203.0.113.9");
        Result other = run(filter, otherIp);
        assertEquals(413, other.status(), "other IP must not be rate limited");
    }

    @Test
    void onlyPostChatIsRateLimited() throws Exception {
        AgentRequestFilter filter = filter("", "*", 4096, 1);
        assertTrue(run(filter, request("POST", "/agent/api/chat", "{\"message\":\"one\"}")).reachedChain());

        // /api/clear is not rate limited
        assertTrue(run(filter, request("POST", "/agent/api/clear", "{\"sessionId\":\"a\"}")).reachedChain());
        assertTrue(run(filter, request("POST", "/agent/api/clear", "{\"sessionId\":\"b\"}")).reachedChain());
        // Non-POST chat requests are not counted either (method routing is the controller's job)
        assertTrue(run(filter, request("GET", "/agent/api/chat", null)).reachedChain());
        // The next POST chat is refused: method -> rate limit ordering keeps 405s free
        assertEquals(429, run(filter, request("POST", "/agent/api/chat", "{\"message\":\"two\"}")).status());
    }

    @Test
    void rateLimitDisabledWhenZero() throws Exception {
        AgentRequestFilter filter = filter("", "*", 4096, 0);
        for (int i = 0; i < 5; i++) {
            assertTrue(run(filter, request("POST", "/agent/api/chat", "{\"message\":\"m" + i + "\"}")).reachedChain());
        }
    }

    @Test
    void clientIpIgnoresPortAndHonoursForwardedFor() {
        assertEquals("198.51.100.7", AgentRequestGuard.clientIp(null, "198.51.100.7:4444"));
        assertEquals("203.0.113.5", AgentRequestGuard.clientIp("203.0.113.5, 10.0.0.1", "10.0.0.1:1"));
        assertEquals("203.0.113.5", AgentRequestGuard.clientIp("203.0.113.5", "10.0.0.1:1"));
        assertEquals("::1", AgentRequestGuard.clientIp(null, "[::1]:8080"));
        assertEquals("fe80::1", AgentRequestGuard.clientIp(null, "fe80::1"));
        assertEquals("", AgentRequestGuard.clientIp("  ", null));
    }
}
