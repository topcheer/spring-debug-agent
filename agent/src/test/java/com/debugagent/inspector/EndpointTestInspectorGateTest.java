package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import com.debugagent.tool.ToolRegistry;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Endpoint probing against a real local HTTP server: the read-only method gate, the path guard
 * and the {@code compare_endpoints} SSRF allowlist (mirrors the Go inspector tests).
 */
class EndpointTestInspectorGateTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A stand-in for the application's own endpoints: counts every request it receives. */
    private HttpServer app;
    private int port;
    private final Set<String> received = ConcurrentHashMap.newKeySet();
    private final EndpointTestInspector inspector = new EndpointTestInspector();

    @BeforeEach
    void startApp() throws IOException {
        app = HttpServer.create(new InetSocketAddress(freePort()), 0); // wildcard: localhost may resolve to ::1
        app.createContext("/", exchange -> {
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        app.start();
        port = app.getAddress().getPort();

        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    @AfterEach
    void stopApp() {
        app.stop(0);
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    private static JsonNode json(Object result) throws Exception {
        return JSON.readTree(JSON.writeValueAsString(result));
    }

    /**
     * A port free on the IPv4 wildcard and both loopback addresses. Port 0 alone is not enough:
     * the JDK binds the dual-stack wildcard with SO_REUSEADDR, so another process's {@code 0.0.0.0:P}
     * listener can end up answering {@code 127.0.0.1:P} instead of this server.
     */
    private static int freePort() throws IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            int port;
            try (ServerSocket probe = new ServerSocket(0)) {
                port = probe.getLocalPort();
            }
            if (bindsExclusively("0.0.0.0", port) && bindsExclusively("127.0.0.1", port)
                    && bindsExclusively("::1", port)) {
                return port;
            }
        }
        throw new IOException("no free TCP port");
    }

    private static boolean bindsExclusively(String host, int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(host, port), 1);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ==================== Method gate ====================

    @Test
    void unsafeMethodsAreRefusedByDefault_singleTools() throws Exception {
        for (String method : new String[]{"POST", "PUT", "PATCH", "DELETE"}) {
            String refusal = method + " /api/orders is " + ToolRegistry.MUTATING_DISABLED;

            JsonNode single = json(inspector.testEndpoint(method, "/api/orders", "{\"x\":1}", null, port));
            assertEquals(refusal, single.get("error").asText(), method);

            JsonNode auth = json(inspector.testEndpointAuth(method, "/api/orders", "X-API-Key", "k", null, port));
            assertEquals(refusal, auth.get("error").asText(), "test_endpoint_auth " + method);

            JsonNode compare = json(inspector.compareEndpoints(method, "/api/orders",
                    "http://localhost:" + port, "http://127.0.0.1:" + port));
            assertEquals(refusal, compare.get("error").asText(), "compare_endpoints " + method);
        }
        assertTrue(received.isEmpty(), "a refused request must never reach the app: " + received);
    }

    @Test
    void emptyMethodMeansGetAndGetStillWorksWithTheGateOff() throws Exception {
        JsonNode get = json(inspector.testEndpoint("GET", "/x", null, null, port));
        assertEquals(200, get.get("status").asInt());
        assertFalse(get.has("error"), get.toString());

        JsonNode lower = json(inspector.testEndpoint("get", "/x", null, null, port));
        assertEquals(200, lower.get("status").asInt());

        JsonNode empty = json(inspector.testEndpoint("", "/x", null, null, port));
        assertEquals(200, empty.get("status").asInt());
        assertEquals("GET", empty.get("method").asText());

        JsonNode missing = json(inspector.testEndpoint(null, "/x", null, null, port));
        assertEquals(200, missing.get("status").asInt());

        JsonNode auth = json(inspector.testEndpointAuth("GET", "/x", "X-API-Key", "k", null, port));
        assertEquals(200, auth.get("status").asInt());

        assertEquals(Set.of("GET /x"), received);
    }

    @Test
    void optInUnlocksUnsafeMethods() throws Exception {
        ToolRegistry.setAllowMutatingTools(true);

        JsonNode single = json(inspector.testEndpoint("POST", "/x", "{}", null, port));
        assertEquals(200, single.get("status").asInt());
        assertFalse(single.has("error"), single.toString());

        JsonNode compare = json(inspector.compareEndpoints("DELETE", "/x",
                "http://localhost:" + port, "http://127.0.0.1:" + port));
        assertEquals(200, compare.get("instanceA").get("status").asInt());
        assertEquals(200, compare.get("instanceB").get("status").asInt());

        assertEquals(Set.of("POST /x", "DELETE /x"), received);
    }

    @Test
    void unsafeMethodRefusalHelper() {
        assertNull(EndpointTestInspector.unsafeMethodRefusal("GET", "/x"));
        assertNull(EndpointTestInspector.unsafeMethodRefusal("", "/x"));
        assertNull(EndpointTestInspector.unsafeMethodRefusal("HEAD", "/x"));
        assertNull(EndpointTestInspector.unsafeMethodRefusal("OPTIONS", "/x"));
        String refusal = EndpointTestInspector.unsafeMethodRefusal("post", "/x");
        assertEquals("POST /x is " + ToolRegistry.MUTATING_DISABLED, refusal);
        assertTrue(refusal.contains("disabled"));

        ToolRegistry.setAllowMutatingTools(true);
        assertNull(EndpointTestInspector.unsafeMethodRefusal("DELETE", "/x"));
    }

    // ==================== Batch ====================

    public static final class Endpoints {
        public String a() { return "a"; }
        public String b() { return "b"; }
    }

    @Test
    void batchProbeStaysGetOnlyAndKeepsGoingWithTheGateOff() throws Exception {
        RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class, () -> mapping);
            ctx.refresh();
            mapping.setApplicationContext(ctx);
            mapping.afterPropertiesSet();
            Endpoints handler = new Endpoints();
            mapping.registerMapping(RequestMappingInfo.paths("/ok/a").methods(RequestMethod.GET).build(),
                    handler, Endpoints.class.getMethod("a"));
            mapping.registerMapping(RequestMappingInfo.paths("/ok/b").methods(RequestMethod.POST).build(),
                    handler, Endpoints.class.getMethod("b")); // not GET: skipped by discovery
            inspector.setApplicationContext(ctx);

            JsonNode results = json(inspector.testEndpointBatch("/ok", port));
            assertEquals(1, results.size(), results.toString());
            assertEquals("/ok/a", results.get(0).get("path").asText());
            assertEquals("GET", results.get(0).get("method").asText());
            assertEquals(200, results.get(0).get("status").asInt());
            assertFalse(results.toString().contains("disabled"), results.toString());
        }
        assertEquals(Set.of("GET /ok/a"), received);
    }

    // ==================== Path guard (the localhost port-probe tools) ====================

    @Test
    void pathMustBeAnAbsolutePathOnEveryProbingTool() throws Exception {
        for (String path : new String[]{"@evil.example/x", "http://evil.example/x", "evil", "", null}) {
            String expected = "invalid path: must start with / (the target is always the application's own localhost port)";
            assertEquals(expected, json(inspector.testEndpoint("GET", path, null, null, port)).get("error").asText(), "test_endpoint " + path);
            assertEquals(expected, json(inspector.testEndpointAuth("GET", path, "X-API-Key", "k", null, port)).get("error").asText(), "test_endpoint_auth " + path);
            assertEquals(expected, json(inspector.compareEndpoints("GET", path,
                    "http://localhost:" + port, "http://127.0.0.1:" + port)).get("error").asText(), "compare_endpoints " + path);
        }
        assertTrue(received.isEmpty(), "a rejected path must never leave the JVM: " + received);
    }

    // ==================== SSRF allowlist (compare_endpoints) ====================

    @Test
    void loopbackBaseUrlsAreAccepted() throws Exception {
        JsonNode result = json(inspector.compareEndpoints("GET", "/x",
                "http://127.0.0.1:" + port, "http://LOCALHOST:" + port));
        assertFalse(result.has("error"), result.toString());
        assertEquals(200, result.get("instanceA").get("status").asInt());
        assertEquals(200, result.get("instanceB").get("status").asInt());
        assertTrue(result.get("statusMatch").asBoolean());
        assertEquals(Set.of("GET /x"), received);
    }

    @Test
    void nonLoopbackTargetsAreRejectedBeforeAnythingIsSent() throws Exception {
        String rejected = "endpoint target rejected: only loopback hosts or hosts in DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS are allowed";
        String local = "http://localhost:" + port;
        String[] targets = {
                "http://169.254.169.254/latest/meta-data", // cloud metadata
                "http://10.0.0.5:8080",                   // internal network
                "http://localhost.evil.example:" + port,   // suffix trick
                "http://127.0.0.1.evil.example",
                "http://2130706433",                       // decimal form of 127.0.0.1
                "http://127.0.0.1@evil.example",
                "http://user:pass@evil.example",
                "file:///etc/passwd",
                "ftp://localhost",
                "gopher://127.0.0.1:6379/_",
                "http://" + port,                           // no host
                "localhost:" + port,                        // no scheme
                "http://[::1",                              // malformed
                "",
                null};
        for (String target : targets) {
            JsonNode a = json(inspector.compareEndpoints("GET", "/x", target, local));
            assertEquals(rejected, a.get("error").asText(), "base URL A " + target);
            assertTrue(a.isEmpty() || a.size() == 1, a.toString());

            JsonNode b = json(inspector.compareEndpoints("GET", "/x", local, target));
            assertEquals(rejected, b.get("error").asText(), "base URL B " + target);
        }
        assertTrue(received.isEmpty(), "a rejected target must not be contacted, and the allowed peer must not be contacted either: " + received);
    }

    @Test
    void allowlistedHostsAreAcceptedExactlyAndCaseInsensitively() {
        ToolRegistry.setEndpointAllowedHosts(" Staging.Example.COM, 10.0.0.5,,");

        for (String allowed : new String[]{
                "http://staging.example.com", "https://STAGING.EXAMPLE.COM:8443/base",
                "http://staging.example.com/base?x=1", "http://10.0.0.5:8080"}) {
            assertTrue(ToolRegistry.isEndpointTargetAllowed(allowed), allowed);
        }
        for (String denied : new String[]{
                "http://staging.example.com.evil.example", "http://evil.example/staging.example.com",
                "http://staging.example.com@evil.example", "http://10.0.0.6", "https://staging%2eexample.com"}) {
            assertFalse(ToolRegistry.isEndpointTargetAllowed(denied), denied);
        }

        // Semicolons separate hosts too (-javaagent args are comma-tokenised).
        ToolRegistry.setEndpointAllowedHosts("a.example.com; b.example.com;");
        assertEquals(Set.of("a.example.com", "b.example.com"), ToolRegistry.getEndpointAllowedHosts());
        assertTrue(ToolRegistry.isEndpointTargetAllowed("https://b.example.com:8443/"));
    }

    @Test
    void targetValidatorAcceptsOnlyHttpAndHttpsLoopbackOrAllowlistedHosts() {
        for (String loopback : new String[]{
                "http://localhost", "http://localhost:8080/", "https://LOCALHOST",
                "http://127.0.0.1", "http://127.1.2.3:9/x", "http://[::1]:8080", "http://[0:0:0:0:0:0:0:1]"}) {
            assertTrue(ToolRegistry.isEndpointTargetAllowed(loopback), loopback);
        }
        for (String other : new String[]{
                "http://0.0.0.0:8080", "http://127.0.0.256", "http://1270.0.0.1", "http://localhost.",
                "http://my-localhost", "http://127.0.0.1.evil.example", "http://localhost:8080@evil.example",
                "http://[::1", "http://evil.example", "//localhost", "localhost:8080"}) {
            assertFalse(ToolRegistry.isEndpointTargetAllowed(other), other);
        }

        ToolRegistry.setEndpointAllowedHosts(null);
        assertEquals(Set.of(), ToolRegistry.getEndpointAllowedHosts());
        assertFalse(ToolRegistry.isEndpointTargetAllowed("http://staging.example.com"));
    }
}
