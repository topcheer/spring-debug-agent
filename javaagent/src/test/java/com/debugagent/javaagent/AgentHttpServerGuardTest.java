package com.debugagent.javaagent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Javaagent-mode hardening over a real socket: the same {@code AgentRequestGuard} that the
 * embedded filter uses is applied to the standalone HTTP server. No engine and no LLM is
 * needed - every request here is answered before the engine would be reached.
 */
class AgentHttpServerGuardTest {

    private static final String TOO_LARGE = "{\"error\":\"request body too large\"}";
    private static final String UNAUTHORIZED = "{\"error\":\"unauthorized\"}";
    private static final String RATE_LIMITED = "{\"error\":\"rate limit exceeded, retry later\"}";
    private static final String INVALID_JSON = "{\"error\":\"invalid JSON body\"}";

    private final HttpClient client = HttpClient.newHttpClient();
    private AgentHttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    /** Starts a server on an ephemeral port with the given hardening settings. */
    private AgentHttpServer start(String apiKey, String corsOrigin, int maxBodyBytes, int rateLimit) throws IOException {
        AgentConfig config = new AgentConfig();
        // A vetted port instead of 0: an OS-assigned wildcard port can collide with another
        // process's IPv4 listener, which would then answer the requests (see TestPorts).
        setPort(config, TestPorts.freePort());
        set(config, "agentApiKey", apiKey);
        set(config, "corsOrigin", corsOrigin);
        set(config, "maxBodyBytes", maxBodyBytes);
        set(config, "rateLimitPerMinute", rateLimit);
        server = new AgentHttpServer(null, config, 0);
        server.start();
        return server;
    }

    private static void setPort(AgentConfig config, int port) {
        set(config, "port", port);
    }

    /** AgentConfig has no setters by design (it is parsed from args/props/env); tests inject values reflectively. */
    private static void set(AgentConfig config, String field, Object value) {
        try {
            java.lang.reflect.Field f = AgentConfig.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(config, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Reply(int status, String body, HttpResponse<String> response) {
        Optional<String> header(String name) { return response.headers().firstValue(name); }
    }

    private Reply send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(), response.body(), response);
    }

    private String url(AgentHttpServer server, String path) {
        return "http://127.0.0.1:" + server.getBoundPort() + path;
    }

    private HttpRequest.Builder jsonPost(AgentHttpServer server, String path, String body) {
        return HttpRequest.newBuilder(URI.create(url(server, path)))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    }

    // ==================== Auth ====================

    @Test
    void unauthenticatedRequestsAreRejectedOnEveryRoute() throws Exception {
        AgentHttpServer server = start("secret", "*", 4096, 0);
        Reply ui = send(HttpRequest.newBuilder(URI.create(url(server, "/"))).GET().build());
        assertEquals(401, ui.status());
        assertEquals(UNAUTHORIZED, ui.body());

        Reply health = send(HttpRequest.newBuilder(URI.create(url(server, "/api/health"))).GET().build());
        assertEquals(401, health.status());
        assertEquals(UNAUTHORIZED, health.body());

        Reply clear = send(jsonPost(server, "/api/clear", "{\"sessionId\":\"x\"}").build());
        assertEquals(401, clear.status());
        assertEquals(UNAUTHORIZED, clear.body());

        Reply wrongKey = send(HttpRequest.newBuilder(URI.create(url(server, "/api/health")))
                .header("Authorization", "Bearer wrong").GET().build());
        assertEquals(401, wrongKey.status());
    }

    @Test
    void keyIsAcceptedAsBearerHeaderApiKeyHeaderOrQueryParameter() throws Exception {
        AgentHttpServer server = start("secret", "*", 4096, 0);

        Reply bearer = send(HttpRequest.newBuilder(URI.create(url(server, "/api/health")))
                .header("Authorization", "Bearer secret").GET().build());
        assertEquals(200, bearer.status());
        assertTrue(bearer.body().contains("\"mode\":\"javaagent\""));

        Reply apiKey = send(HttpRequest.newBuilder(URI.create(url(server, "/api/health")))
                .header("X-API-Key", "secret").GET().build());
        assertEquals(200, apiKey.status());

        Reply query = send(HttpRequest.newBuilder(URI.create(url(server, "/api/health?api_key=secret"))).GET().build());
        assertEquals(200, query.status());

        Reply ui = send(HttpRequest.newBuilder(URI.create(url(server, "/?api_key=secret"))).GET().build());
        assertEquals(200, ui.status());
        assertTrue(ui.body().contains("<!DOCTYPE html>"));
    }

    @Test
    void noAuthWhenKeyIsEmpty() throws Exception {
        AgentHttpServer server = start("", "*", 4096, 0);
        assertEquals(200, send(HttpRequest.newBuilder(URI.create(url(server, "/api/health"))).GET().build()).status());
    }

    // ==================== CORS ====================

    @Test
    void corsPolicyMatchesTheEmbeddedMode() throws Exception {
        AgentHttpServer anonymous = start("", "*", 4096, 0);
        Reply legacy = send(HttpRequest.newBuilder(URI.create(url(anonymous, "/api/health"))).GET().build());
        assertEquals("*", legacy.header("Access-Control-Allow-Origin").orElse(null));

        AgentHttpServer sameOrigin = start("secret", "*", 4096, 0);
        Reply dropped = send(HttpRequest.newBuilder(URI.create(url(sameOrigin, "/api/health")))
                .header("X-API-Key", "secret").GET().build());
        assertTrue(dropped.header("Access-Control-Allow-Origin").isEmpty());

        AgentHttpServer explicit = start("secret", "https://ops.example.com", 4096, 0);
        HttpRequest.Builder withKey = HttpRequest.newBuilder(URI.create(url(explicit, "/api/health")))
                .header("X-API-Key", "secret").GET();
        Reply echoed = send(withKey.build());
        assertEquals("https://ops.example.com", echoed.header("Access-Control-Allow-Origin").orElse(null));
        assertTrue(echoed.header("Vary").orElse("").contains("Origin"));
        assertTrue(echoed.header("Access-Control-Allow-Headers").orElse("").contains("X-API-Key"));
    }

    @Test
    void preflightNeedsNoCredentials() throws Exception {
        AgentHttpServer server = start("secret", "https://ops.example.com", 4096, 0);
        Reply preflight = send(HttpRequest.newBuilder(URI.create(url(server, "/api/chat")))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build());
        assertEquals(204, preflight.status());
        assertEquals("", preflight.body());
        assertEquals("https://ops.example.com", preflight.header("Access-Control-Allow-Origin").orElse(null));
    }

    // ==================== Body limit / JSON / method ====================

    @Test
    void oversizedBodyIsRejectedWith413() throws Exception {
        AgentHttpServer server = start("", "*", 64, 0);
        String big = "{\"sessionId\":\"" + "x".repeat(200) + "\"}";
        for (String path : new String[]{"/api/clear", "/api/chat"}) {
            Reply reply = send(jsonPost(server, path, big).build());
            assertEquals(413, reply.status(), path);
            assertEquals(TOO_LARGE, reply.body());
        }
    }

    @Test
    void oversizedChunkedBodyIsRejectedWith413() throws Exception {
        AgentHttpServer server = start("", "*", 64, 0);
        byte[] big = ("{\"sessionId\":\"" + "x".repeat(200) + "\"}").getBytes(StandardCharsets.UTF_8);
        // ofInputStream => chunked transfer encoding, no Content-Length
        HttpRequest chunked = HttpRequest.newBuilder(URI.create(url(server, "/api/clear")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(big)))
                .build();
        Reply reply = send(chunked);
        assertEquals(413, reply.status());
        assertEquals(TOO_LARGE, reply.body());
    }

    @Test
    void malformedBodyIsRejectedWith400() throws Exception {
        AgentHttpServer server = start("", "*", 4096, 0);
        Reply clear = send(jsonPost(server, "/api/clear", "{not json").build());
        assertEquals(400, clear.status());
        assertEquals(INVALID_JSON, clear.body());

        Reply chat = send(jsonPost(server, "/api/chat", "[]").build());
        assertEquals(400, chat.status());
    }

    @Test
    void wrongMethodIs405() throws Exception {
        AgentHttpServer server = start("", "*", 4096, 0);
        assertEquals(405, send(HttpRequest.newBuilder(URI.create(url(server, "/api/chat"))).GET().build()).status());
        assertEquals(405, send(jsonPost(server, "/api/health", "{}").build()).status());
    }

    @Test
    void unknownPathIs404() throws Exception {
        AgentHttpServer server = start("", "*", 4096, 0);
        assertEquals(404, send(HttpRequest.newBuilder(URI.create(url(server, "/nope"))).GET().build()).status());
    }

    // ==================== Rate limit ====================

    @Test
    void chatRateLimitPerClientIp() throws Exception {
        AgentHttpServer server = start("", "*", 64, 2);
        String big = "{\"sessionId\":\"" + "x".repeat(200) + "\"}"; // 413, but still counted
        int[] expected = {413, 413, 429};
        for (int i = 0; i < expected.length; i++) {
            Reply reply = send(jsonPost(server, "/api/chat", big).build());
            assertEquals(expected[i], reply.status(), "request " + (i + 1));
        }
        Reply limited = send(jsonPost(server, "/api/chat", "{\"message\":\"hi\"}").build());
        assertEquals(429, limited.status());
        assertEquals(RATE_LIMITED, limited.body());

        // A different client IP has its own budget.
        Reply other = send(jsonPost(server, "/api/chat", big).header("X-Forwarded-For", "203.0.113.9").build());
        assertEquals(413, other.status(), "other IP must get its own budget");

        // Spoofing different left-hand XFF entries behind the loopback proxy shares 203.0.113.9's quota.
        Reply second = send(jsonPost(server, "/api/chat", big).header("X-Forwarded-For", "1.1.1.1, 203.0.113.9").build());
        assertEquals(413, second.status());
        Reply spoofedThird = send(jsonPost(server, "/api/chat", big).header("X-Forwarded-For", "2.2.2.2, 203.0.113.9").build());
        assertEquals(429, spoofedThird.status(), "spoofed left-hand XFF hop must not grant extra quota");
    }

    @Test
    void onlyChatIsRateLimited() throws Exception {
        AgentHttpServer server = start("", "*", 4096, 1);
        assertEquals(405, send(HttpRequest.newBuilder(URI.create(url(server, "/api/chat"))).GET().build()).status());
        assertEquals(200, send(jsonPost(server, "/api/clear", "{\"sessionId\":\"a\"}").build()).status());
        assertEquals(200, send(jsonPost(server, "/api/clear", "{\"sessionId\":\"b\"}").build()).status());
        // The first POST chat passes the limiter (the engine-less server answers with its
        // "LLM not configured" SSE stream, status 200); the second one is refused.
        assertEquals(200, send(jsonPost(server, "/api/chat", "{\"message\":\"hi\"}").build()).status());
        assertEquals(429, send(jsonPost(server, "/api/chat", "{\"message\":\"again\"}").build()).status());
    }

    @Test
    void boundPortIsReported() throws Exception {
        AgentHttpServer server = start("", "*", 4096, 0);
        assertTrue(server.getBoundPort() > 0);
    }
}
