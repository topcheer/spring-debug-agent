package com.debugagent.javaagent;

import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.BindException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    @Test
    void bannerReportsThePortActuallyBoundWhenConfiguredWithPortZero() throws Exception {
        String banner = captureStderr(() -> AgentLauncher.initialize(null,
                AgentConfig.parse("port=0,api-key=llm-test-key"), null));

        Matcher matcher = Pattern.compile("Ready! Chat UI: http://localhost:(\\d+)").matcher(banner);
        assertTrue(matcher.find(), "banner must carry the bound port: " + banner);
        int boundPort = Integer.parseInt(matcher.group(1));
        assertTrue(boundPort > 0, "port=0 used to be printed as 0: " + banner);
        assertTrue(banner.contains("Health: http://localhost:" + boundPort + "/api/health"), banner);
        assertEquals(200, get(boundPort, "/api/health", null).statusCode(), "the banner points at a live server");
    }

    @Test
    void portAlreadyInUseIsSwallowedAndTheBannerSaysHowToChangeIt() throws Exception {
        int port = TestPorts.freePort();
        try (ServerSocket blocker = new ServerSocket(port, 1)) {
            String err = captureStderr(() -> AgentLauncher.initialize(null,
                    AgentConfig.parse("port=" + port + ",api-key=llm-test-key"), null));

            assertTrue(err.contains("port " + port + " is already in use (set port=<free port> via agent args, "
                    + "-Ddebug-agent.port or DEBUG_AGENT_PORT)"), err);
            assertFalse(err.contains("Ready!"), "no banner for a server that never started: " + err);
        }
        // The host application is unaffected: the next bootstrap on a free port works.
        int free = TestPorts.freePort();
        AgentLauncher.initialize(null, AgentConfig.parse("port=" + free + ",api-key=llm-test-key"), null);
        assertEquals(200, get(free, "/api/health", null).statusCode());
    }

    @Test
    void onlyBindFailuresGetTheActionableTextOthersKeepTheirMessage() {
        AgentConfig config = AgentConfig.parse("port=9900");
        assertEquals("port 9900 is already in use (set port=<free port> via agent args, -Ddebug-agent.port or "
                        + "DEBUG_AGENT_PORT)",
                AgentLauncher.failureMessage(new IOException(new BindException("Address already in use")), config));
        assertEquals("boom", AgentLauncher.failureMessage(new IllegalStateException("boom"), config));
        assertEquals("java.lang.IllegalStateException", AgentLauncher.failureMessage(new IllegalStateException(), config));
    }

    /** Runs {@code action} with System.err captured and returns what was written to it. */
    private static String captureStderr(Runnable action) {
        PrintStream original = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setErr(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(original);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
