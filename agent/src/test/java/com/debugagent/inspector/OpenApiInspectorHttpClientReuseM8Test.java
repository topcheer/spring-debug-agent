package com.debugagent.inspector;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * M8 old defect 1: {@code OpenApiInspector.fetchOpenApiViaHttp} built a new {@code HttpClient} (and a
 * new {@code ObjectMapper}) on every {@code get_openapi_spec} call, so each call spawned its own
 * SelectorManager thread and executor pool and opened its own TCP connection instead of reusing the
 * keep-alive connection of one shared client.
 */
class OpenApiInspectorHttpClientReuseM8Test {

    private HttpServer app;
    private int port;
    /** TCP ports the requests came from: one shared client keeps one keep-alive connection. */
    private final Set<Integer> remotePorts = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void startApp() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/v3/api-docs", exchange -> {
            remotePorts.add(exchange.getRemoteAddress().getPort());
            byte[] body = ("{\"openapi\":\"3.0.1\",\"info\":{\"title\":\"orders\",\"version\":\"1.0\"},"
                    + "\"paths\":{\"/orders\":{\"get\":{}}},\"components\":{\"schemas\":{\"Order\":{}}}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        app.start();
        port = app.getAddress().getPort();
    }

    @AfterEach
    void stopApp() {
        app.stop(0);
    }

    @Test
    void oldDefect1_getOpenapiSpecReusesOneHttpClientAcrossCalls() {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("server.port", String.valueOf(port))));
            ctx.refresh();
            OpenApiInspector inspector = new OpenApiInspector();
            inspector.setApplicationContext(ctx);

            Map<String, Object> first = inspector.getOpenapiSpec();
            Map<String, Object> second = inspector.getOpenapiSpec();

            assertEquals("/v3/api-docs (HTTP)", first.get("source"), first.toString());
            assertEquals("/v3/api-docs (HTTP)", second.get("source"), second.toString());
            assertEquals(1, first.get("pathCount"));
            assertEquals(1, second.get("pathCount"));
            assertSame(inspector.httpClient(), inspector.httpClient(), "one shared client per inspector");
            assertEquals(1, remotePorts.size(),
                    "two get_openapi_spec calls should reuse one keep-alive connection, saw client ports: " + remotePorts);
        }
    }
}
