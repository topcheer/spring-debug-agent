package com.debugagent.javaagent;

import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real javaagent bootstrap over a real socket: {@link AgentLauncher#initialize} (the method
 * {@code JavaAgentBootstrap} calls via reflection, here in JVM-only mode) builds the engine with
 * the gate from the config and starts the HTTP server. No LLM call is made.
 */
class AgentLauncherBootTest {

    @AfterEach
    void resetToggles() {
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    private static int freePort() throws IOException {
        return TestPorts.freePort();
    }

    private static HttpResponse<String> get(int port, String path, String apiKey) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (apiKey != null) {
            request.header("X-API-Key", apiKey);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void bootstrapStartsTheServerWithAuthAndTheGateFromTheConfig() throws Exception {
        int port = freePort();
        ToolRegistry.setAllowMutatingTools(true); // a stale JVM-wide opt-in must not survive the bootstrap

        // api-key= is the LLM key; agent-api-key= protects the agent's own endpoints.
        AgentConfig config = AgentConfig.parse(
                "port=" + port + ",api-key=llm-test-key,agent-api-key=secret,endpoint-allowed-hosts=canary.example.com");
        AgentLauncher.initialize(null, config, null);

        HttpResponse<String> anonymous = get(port, "/api/health", null);
        assertEquals(401, anonymous.statusCode(), "the agent API key must protect the server");

        HttpResponse<String> health = get(port, "/api/health", "secret");
        assertEquals(200, health.statusCode(), health.body());
        assertTrue(health.body().contains("\"mode\":\"javaagent\""), health.body());
        assertTrue(health.body().matches(".*\"toolCount\":\\d+.*"), health.body());

        // The server is up for the engine's registry: JVM-only tools, gated by the config.
        assertFalse(ToolRegistry.isAllowMutatingTools(), "the config (no opt-in) must close the gate");
        assertEquals(java.util.Set.of("canary.example.com"), ToolRegistry.getEndpointAllowedHosts());
    }

    @Test
    void bootstrapWithOptInKeepsTheGateOpen() throws Exception {
        int port = freePort();
        AgentLauncher.initialize(null, AgentConfig.parse(
                "port=" + port + ",api-key=llm-test-key,allow-mutating-tools=true"), null);

        assertEquals(200, get(port, "/api/health", null).statusCode(), "no agent API key configured = no auth");
        assertTrue(ToolRegistry.isAllowMutatingTools());
    }
}
