package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EndpointTestInspectorHttpClientReuseTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer app;
    private int port;
    private final Set<Integer> remotePorts = ConcurrentHashMap.newKeySet();
    private final AtomicInteger requestCount = new AtomicInteger();

    public static final class SampleEndpoints {
        public String e1() { return "1"; }
        public String e2() { return "2"; }
        public String e3() { return "3"; }
        public String e4() { return "4"; }
    }

    @BeforeEach
    void startServer() throws IOException {
        // Wildcard bind on an exclusively free port (0.0.0.0, 127.0.0.1, ::1):
        // port 0 alone can collide with another process's dual-stack wildcard socket.
        app = HttpServer.create(new InetSocketAddress(freePort()), 0);
        app.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            remotePorts.add(exchange.getRemoteAddress().getPort());
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        app.start();
        port = app.getAddress().getPort();
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    private static int freePort() throws IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            int candidate;
            try (ServerSocket probe = new ServerSocket(0)) {
                candidate = probe.getLocalPort();
            }
            if (bindsExclusively("0.0.0.0", candidate) && bindsExclusively("127.0.0.1", candidate)
                    && bindsExclusively("::1", candidate)) {
                return candidate;
            }
        }
        throw new IOException("no free TCP port");
    }

    private static boolean bindsExclusively(String host, int p) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(host, p), 1);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @AfterEach
    void stopServer() {
        app.stop(0);
    }

    @Test
    void batchLoopAndRepeatedProbesReuseSharedHttpClientConnectionPool() throws Exception {
        RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class, () -> mapping);
            ctx.refresh();
            mapping.setApplicationContext(ctx);
            mapping.afterPropertiesSet();

            SampleEndpoints handler = new SampleEndpoints();
            for (int i = 1; i <= 4; i++) {
                mapping.registerMapping(
                        RequestMappingInfo.paths("/reuse/e" + i).methods(RequestMethod.GET).build(),
                        handler, SampleEndpoints.class.getMethod("e" + i));
            }

            EndpointTestInspector inspector = new EndpointTestInspector();
            inspector.setApplicationContext(ctx);
            ToolRegistry registry = new ToolRegistry();
            registry.register(inspector);
            ToolExecutor executor = new ToolExecutor(registry);

            // 1. Batch loop over 4 endpoints: a shared HttpClient reuses the HTTP/1.1 keep-alive
            //    socket instead of opening 4 separate TCP connections (4 separate HttpClients).
            remotePorts.clear();
            requestCount.set(0);
            JsonNode batch = JSON.readTree(executor.execute("test_endpoint_batch",
                    JSON.writeValueAsString(Map.of("path_filter", "/reuse", "port", port))));
            assertEquals(4, batch.size(), batch.toString());
            assertEquals(4, requestCount.get());
            assertEquals(1, remotePorts.size(),
                    "test_endpoint_batch should reuse a single HttpClient keep-alive connection across all 4 endpoints, saw ports: "
                            + remotePorts);

            // 2. Repeated single/auth/compare probes reuse the shared HttpClient connection pool.
            remotePorts.clear();
            requestCount.set(0);
            String baseUrl = "http://localhost:" + port;
            for (int i = 0; i < 2; i++) {
                JsonNode single = JSON.readTree(executor.execute("test_endpoint",
                        JSON.writeValueAsString(Map.of("method", "GET", "path", "/reuse/e1", "port", port))));
                assertEquals(200, single.get("status").asInt(), single.toString());
            }
            JsonNode auth = JSON.readTree(executor.execute("test_endpoint_auth",
                    JSON.writeValueAsString(Map.of("method", "GET", "path", "/reuse/e1",
                            "auth_header", "X-Test", "auth_value", "v", "port", port))));
            assertEquals(200, auth.get("status").asInt(), auth.toString());

            JsonNode cmp = JSON.readTree(executor.execute("compare_endpoints",
                    JSON.writeValueAsString(Map.of("method", "GET", "path", "/reuse/e1",
                            "base_url_a", baseUrl, "base_url_b", baseUrl))));
            assertTrue(cmp.get("statusMatch").asBoolean(), cmp.toString());

            assertEquals(5, requestCount.get());
            assertEquals(1, remotePorts.size(),
                    "test_endpoint/test_endpoint_auth/compare_endpoints should share one HttpClient connection pool, saw ports: "
                            + remotePorts);
        }
    }
}
