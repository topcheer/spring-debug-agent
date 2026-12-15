package com.debugagent.embedded;

import com.debugagent.RuntimeSwitch;
import com.debugagent.autoconfigure.DebugAgentAutoConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The embedded runtime switch end to end over a real socket: a real servlet container, the real
 * Spring MVC chain and the host's own error handling. While the agent is switched off its filter
 * steps aside and the controller mappings decline, so the host answers exactly what it answers for
 * any unknown path - its own 404 - and nothing of the agent (no CORS header, no auth challenge)
 * is visible; the host's own routes are untouched in both states.
 */
@SpringBootTest(classes = RuntimeSwitchEmbeddedServerTest.Host.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "debug-agent.runtime-toggle=true",
                "debug-agent.api-key=secret",
                "debug-agent.cors-origin=https://ops.example.com"})
class RuntimeSwitchEmbeddedServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** The health body starts with these two keys (M10 adds the tool counts after them). */
    private static final String HEALTH = "{\"status\":\"ok\",\"agent\":\"spring-debug-agent\",";

    private final HttpClient client = HttpClient.newHttpClient();

    @Value("${local.server.port}")
    private int port;

    @BeforeEach
    void openTheGate() {
        RuntimeSwitch.resetForTest();
        // The cached context configured the switch when it started; configure it again now that the
        // gate was reset (the first configuration of this reset wins).
        RuntimeSwitch.configure(true, true, "");
    }

    @AfterEach
    void leaveTheGateOpen() {
        RuntimeSwitch.resetForTest();
    }

    /**
     * While switched off the body is not even looked at: a malformed body, an empty body or a missing
     * content type all answer the host's 404. (Spring binds a request-body parameter before the
     * controller method runs, which used to answer 400 here and revealed an agent endpoint.)
     */
    @Test
    void switchedOffAgentAnswers404WhateverTheRequestCarries() throws Exception {
        // Open: the agent itself refuses a malformed or empty body.
        assertEquals(400, post("/agent/api/chat", "{\"message\":", "application/json").statusCode());
        assertEquals(400, post("/agent/api/chat", "", "application/json").statusCode());

        assertTrue(RuntimeSwitch.setEnabled(false));
        for (String path : new String[]{"/agent/api/chat", "/agent/api/clear"}) {
            for (String body : new String[]{"{\"message\":", "", "{\"message\":\"hi\"}"}) {
                for (String contentType : new String[]{"application/json", null}) {
                    assertEquals(404, post(path, body, contentType).statusCode(),
                            "closed: " + path + " body=<" + body + "> content type=" + contentType);
                }
            }
        }
        // Back on: malformed bodies are refused again, a valid one is served.
        assertTrue(RuntimeSwitch.setEnabled(true));
        assertEquals(400, post("/agent/api/chat", "{\"message\":", "application/json").statusCode());
        assertEquals(200, post("/agent/api/chat", "{\"message\":\"hi\"}", "application/json").statusCode());
    }

    private HttpResponse<String> post(String path, String body, String contentType) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-API-Key", "secret")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Configuration
    @Import({DebugAgentAutoConfiguration.class,
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class})
    static class Host {
        /** A route of the host application, to prove it is never touched. */
        @Bean
        HostController hostController() {
            return new HostController();
        }
    }

    @RestController
    static class HostController {
        @GetMapping("/host/ping")
        String ping() {
            return "pong";
        }
    }

    private HttpResponse<String> send(String method, String path, String key) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if ("POST".equals(method)) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"hi\"}"));
        } else if ("OPTIONS".equals(method)) {
            request.method("OPTIONS", HttpRequest.BodyPublishers.noBody());
        } else {
            request.GET();
        }
        if (key != null) {
            request.header("X-API-Key", key);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Every agent entry point: (method, path, key or null) with the status it answers while open. */
    private static final Object[][] WHILE_OPEN = {
            {"GET", "/agent", "secret", 200},
            {"GET", "/agent/", "secret", 200},
            {"GET", "/agent/api/health", "secret", 200},
            {"POST", "/agent/api/chat", "secret", 200},
            {"POST", "/agent/api/clear", "secret", 200},
            {"OPTIONS", "/agent/api/chat", null, 204},
            {"GET", "/agent/api/health", null, 401},
            {"POST", "/agent/api/chat", null, 401},
    };

    @Test
    void switchedOffAgentVanishesBehindTheHostsOwnNotFound() throws Exception {
        assertEquals("pong", send("GET", "/host/ping", null).body());

        // Open: the endpoints answer as before.
        for (Object[] c : WHILE_OPEN) {
            HttpResponse<String> reply = send((String) c[0], (String) c[1], (String) c[2]);
            assertEquals(c[3], reply.statusCode(), "open: " + c[0] + " " + c[1]);
        }
        String health = send("GET", "/agent/api/health", "secret").body();
        assertTrue(health.startsWith(HEALTH), health);
        assertTrue(health.contains("\"offeredToolCount\""), health);
        assertEquals("https://ops.example.com",
                send("OPTIONS", "/agent/api/chat", null).headers().firstValue("Access-Control-Allow-Origin").orElse(null));

        // Closed: the host answers its own 404 on every agent path, with or without the key.
        assertTrue(RuntimeSwitch.setEnabled(false));
        assertFalse(RuntimeSwitch.isEnabled());
        assertEquals("pong", send("GET", "/host/ping", null).body(), "a route of the host was affected");
        for (Object[] c : WHILE_OPEN) {
            for (String key : new String[]{null, "secret", "wrong"}) {
                HttpResponse<String> reply = send((String) c[0], (String) c[1], key);
                assertEquals(404, reply.statusCode(), "closed: " + c[0] + " " + c[1] + " (key " + key + ")");
                assertNull(reply.headers().firstValue("Access-Control-Allow-Origin").orElse(null),
                        "a CORS header of the agent is visible while switched off");
                assertNull(reply.headers().firstValue("WWW-Authenticate").orElse(null));
                assertFalse(reply.body().contains("spring-debug-agent"), "the agent's body leaked: " + reply.body());
                if ("OPTIONS".equals(c[0])) {
                    // A bare 404: Spring MVC would otherwise answer every OPTIONS with 200.
                    assertEquals("", reply.body(), "the 404 of a preflight carries a body: " + reply.body());
                    continue;
                }
                JsonNode error = JSON.readTree(reply.body());
                assertEquals(404, error.get("status").asInt(), "not the host's error body: " + reply.body());
                assertEquals(c[1], error.get("path").asText(), reply.body());
                assertNull(reply.headers().firstValue("Access-Control-Allow-Origin").orElse(null),
                        "a CORS header of the agent is visible while switched off");
                assertNull(reply.headers().firstValue("WWW-Authenticate").orElse(null));
                assertFalse(reply.body().contains("spring-debug-agent"), "the agent's body leaked: " + reply.body());
            }
        }
        // What the host answers for a path that never existed: the same kind of answer, nothing of the agent.
        JsonNode unknown = JSON.readTree(send("GET", "/no/such/path", "secret").body());
        JsonNode agent = JSON.readTree(send("GET", "/agent/api/health", "secret").body());
        assertEquals(unknown.get("error").asText(), agent.get("error").asText());
        assertEquals("Not Found", agent.get("error").asText());

        // A real CORS preflight (the browser's form) vanishes the same way.
        HttpRequest preflight = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/agent/api/chat"))
                .header("Origin", "https://ops.example.com")
                .header("Access-Control-Request-Method", "POST")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> preflightReply = client.send(preflight, HttpResponse.BodyHandlers.ofString());
        assertEquals(404, preflightReply.statusCode(), "a preflight still found the switched-off agent");
        assertNull(preflightReply.headers().firstValue("Access-Control-Allow-Origin").orElse(null));

        // Reopened: back to the previous statuses.
        assertTrue(RuntimeSwitch.setEnabled(true));
        for (Object[] c : WHILE_OPEN) {
            assertEquals(c[3], send((String) c[0], (String) c[1], (String) c[2]).statusCode(), "reopened: " + c[0] + " " + c[1]);
        }
    }
}
