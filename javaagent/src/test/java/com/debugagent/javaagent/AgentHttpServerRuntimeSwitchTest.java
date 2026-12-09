package com.debugagent.javaagent;

import com.debugagent.RuntimeSwitch;
import com.debugagent.metrics.MetricRecorder;
import com.debugagent.metrics.MetricSample;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runtime switch in the javaagent mode, over a real socket: the agent's own HTTP server answers
 * 404 while the gate is closed - before CORS and auth - and the same gate pauses the flight
 * recorder premain starts. The switch is process-wide, so several servers (or the bootstrap and
 * the launcher) share one gate and one poller; each test resets it first.
 */
class AgentHttpServerRuntimeSwitchTest {

    private static final String NOT_FOUND = "{\"error\":\"not found\"}";

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<AgentHttpServer> servers = new ArrayList<>();
    private final MetricRecorder recorder = MetricRecorder.getInstance();

    @TempDir
    Path dir;

    @BeforeEach
    void resetTheGate() {
        RuntimeSwitch.resetForTest();
    }

    @AfterEach
    void stopServersAndRestoreTheGate() {
        servers.forEach(AgentHttpServer::stop);
        RuntimeSwitch.resetForTest();
        recorder.stop();
        recorder.clear();
        recorder.resetCollector();
    }

    /** Starts an engine-less server from agent args on a vetted port (the switch is left as the test set it). */
    private AgentHttpServer start(String agentArgs) throws IOException {
        AgentConfig config = AgentConfig.parse(agentArgs);
        set(config, "port", TestPorts.freePort());
        AgentHttpServer server = new AgentHttpServer(null, config, 0);
        server.start();
        servers.add(server);
        return server;
    }

    /** AgentConfig has no setters by design (it is parsed from args/props/env); tests inject values reflectively. */
    private static void set(AgentConfig config, String name, Object value) {
        try {
            Field field = AgentConfig.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(config, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static AgentConfig onFreePort(String agentArgs) throws IOException {
        AgentConfig config = AgentConfig.parse(agentArgs);
        set(config, "port", TestPorts.freePort());
        return config;
    }

    private static long pollerCount() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> "debug-agent-runtime-switch".equals(t.getName()) && t.isAlive())
                .count();
    }

    private record Reply(int status, String body, HttpResponse<String> response) {
        String header(String name) { return response.headers().firstValue(name).orElse(null); }
    }

    private Reply send(AgentHttpServer server, String method, String path, String key) throws Exception {
        String url = "http://127.0.0.1:" + server.getBoundPort() + path;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url));
        switch (method) {
            case "POST" -> request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"hi\",\"sessionId\":\"s\"}", StandardCharsets.UTF_8));
            case "OPTIONS" -> request.method("OPTIONS", HttpRequest.BodyPublishers.noBody());
            default -> request.GET();
        }
        if (key != null) {
            request.header("X-API-Key", key);
        }
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(), response.body(), response);
    }

    /** Every agent entry point with the status it answers while open without an API key. */
    private static final Object[][] WHILE_OPEN = {
            {"GET", "/", 200},
            {"GET", "/api/health", 200},
            {"POST", "/api/chat", 200},   // the "LLM not configured" SSE stream, status 200
            {"POST", "/api/clear", 200},
            {"OPTIONS", "/api/chat", 204},
            {"OPTIONS", "/", 204},
    };

    private static void assertAll(Reply[] replies, int status, String body) {
        for (int i = 0; i < replies.length; i++) {
            assertEquals(status, replies[i].status(), "closed: " + WHILE_OPEN[i][0] + " " + WHILE_OPEN[i][1]);
            assertEquals(body, replies[i].body(), WHILE_OPEN[i][1] + ": " + replies[i].body());
        }
    }

    private Reply[] probe(AgentHttpServer server) throws Exception {
        Reply[] replies = new Reply[WHILE_OPEN.length];
        for (int i = 0; i < WHILE_OPEN.length; i++) {
            replies[i] = send(server, (String) WHILE_OPEN[i][0], (String) WHILE_OPEN[i][1], null);
        }
        return replies;
    }

    // ==================== Opt-in / toggle ====================

    @Test
    void withoutTheOptInNothingChanges() throws Exception {
        RuntimeSwitch.configure(true, false, "");
        assertFalse(RuntimeSwitch.isToggleable());
        AgentHttpServer server = start("");
        assertFalse(RuntimeSwitch.setEnabled(false), "setEnabled reported an effect without the opt-in");
        assertTrue(RuntimeSwitch.isEnabled());
        Reply[] open = probe(server);
        for (int i = 0; i < open.length; i++) {
            assertEquals(WHILE_OPEN[i][2], open[i].status(), "open: " + WHILE_OPEN[i][0] + " " + WHILE_OPEN[i][1]);
        }
    }

    @Test
    void togglesEveryEndpointIncludingPreflights() throws Exception {
        RuntimeSwitch.configure(true, true, "");
        AgentHttpServer server = start("");

        Reply[] open = probe(server);
        for (int i = 0; i < open.length; i++) {
            assertEquals(WHILE_OPEN[i][2], open[i].status(), "open: " + WHILE_OPEN[i][0] + " " + WHILE_OPEN[i][1]);
        }
        assertTrue(open[0].body().contains("<!DOCTYPE html>"));
        assertEquals("*", open[0].header("Access-Control-Allow-Origin"), "no key configured: the wildcard CORS policy");
        assertEquals(200, send(server, "GET", "/", null).status());

        assertTrue(RuntimeSwitch.setEnabled(false));
        assertFalse(RuntimeSwitch.isEnabled());
        assertAll(probe(server), 404, NOT_FOUND);
        // Nothing of the agent is visible: no CORS header on the 404.
        Reply closed = send(server, "OPTIONS", "/api/chat", null);
        assertEquals(404, closed.status());
        assertNull(closed.header("Access-Control-Allow-Origin"), "a CORS header leaked while closed");
        assertEquals(404, send(server, "GET", "/api/tools", null).status());

        assertTrue(RuntimeSwitch.setEnabled(true));
        Reply[] reopened = probe(server);
        for (int i = 0; i < reopened.length; i++) {
            assertEquals(WHILE_OPEN[i][2], reopened[i].status(), "reopened: " + WHILE_OPEN[i][0] + " " + WHILE_OPEN[i][1]);
        }
    }

    @Test
    void closedGatePrecedesAuthAndCors() throws Exception {
        RuntimeSwitch.configure(true, true, "");
        AgentHttpServer server = start("agent-api-key=secret,cors-origin=https://ops.example.com");

        Reply unauthorized = send(server, "GET", "/api/health", null);
        assertEquals(401, unauthorized.status());
        assertEquals("https://ops.example.com", unauthorized.header("Access-Control-Allow-Origin"));
        assertEquals(200, send(server, "GET", "/api/health", "secret").status());

        RuntimeSwitch.setEnabled(false);
        for (String key : new String[]{null, "wrong", "secret"}) {
            Reply reply = send(server, "GET", "/api/health", key);
            assertEquals(404, reply.status(), "key " + key);
            assertEquals(NOT_FOUND, reply.body());
            assertNull(reply.header("Access-Control-Allow-Origin"), "a CORS header leaked while closed");
        }

        RuntimeSwitch.setEnabled(true);
        assertEquals(401, send(server, "GET", "/api/health", null).status());
    }

    // ==================== Hard-off ====================

    @Test
    void enabledFalseWithoutTheToggleStillStartsNothingWithItTheServerAnswers404() throws Exception {
        assertTrue(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("enabled=false")),
                "enabled=false without the toggle keeps today's start: nothing is started");
        assertTrue(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("enabled=false,runtime-toggle=maybe")));
        assertFalse(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("")));
        assertFalse(JavaAgentBootstrap.isDisabledByConfiguration(AgentConfig.parse("enabled=false,runtime-toggle=true")));

        // premain's call, with a switch file that says "true": a hard-off agent ignores it.
        Path file = dir.resolve("enabled");
        Files.writeString(file, "true\n");
        JavaAgentBootstrap.configureRuntimeSwitch(
                AgentConfig.parse("enabled=false,runtime-toggle=true,enabled-file=" + file));

        assertFalse(RuntimeSwitch.isEnabled());
        assertFalse(RuntimeSwitch.isToggleable());
        AgentHttpServer server = start("enabled=false,runtime-toggle=true,enabled-file=" + file);
        assertAll(probe(server), 404, NOT_FOUND);
        assertFalse(RuntimeSwitch.setEnabled(true), "a hard-off agent could be switched on from inside the process");
        assertAll(probe(server), 404, NOT_FOUND);
    }

    // ==================== One gate for several instances ====================

    @Test
    void severalServersShareOneGateOnePollerAndOneLogLine() throws Exception {
        Path file = dir.resolve("enabled");
        Files.writeString(file, "false\n");
        List<String> lines = new ArrayList<>();
        RuntimeSwitch.useLogger(lines::add);

        // premain and the launcher each apply the same configuration: the process still gets one poller.
        AgentConfig config = AgentConfig.parse("runtime-toggle=true,enabled-file=" + file);
        JavaAgentBootstrap.configureRuntimeSwitch(config);
        RuntimeSwitch.configure(config.isEnabled(), config.isRuntimeToggle(), config.getEnabledFile());
        assertEquals(1, pollerCount(), "exactly one poller may exist for the process-wide gate");

        AgentHttpServer first = start("runtime-toggle=true,enabled-file=" + file);
        AgentHttpServer second = start("runtime-toggle=true,enabled-file=" + file);
        assertFalse(RuntimeSwitch.isEnabled(), "the file decides the initial state");
        assertAll(probe(first), 404, NOT_FOUND);
        assertAll(probe(second), 404, NOT_FOUND);

        Files.writeString(file, "on");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!RuntimeSwitch.isEnabled() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(RuntimeSwitch.isEnabled(), "the poller did not notice the switch file within 3 s");
        assertEquals(200, send(first, "GET", "/api/health", null).status());
        assertEquals(200, send(second, "GET", "/api/health", null).status());
        assertEquals(List.of("[debug-agent] runtime switch: agent enabled (file " + file + ")"), lines);

        // An unchanged file does not override the programmatic call.
        RuntimeSwitch.setEnabled(false);
        Thread.sleep(1_300); // more than one poll interval
        assertFalse(RuntimeSwitch.isEnabled(), "an unchanged switch file overrode setEnabled(false)");
        assertAll(probe(first), 404, NOT_FOUND);
        assertEquals(2, lines.size(), lines.toString());
    }

    // ==================== Launcher ====================

    @Test
    void launcherStartsItsServerBehindTheGate() throws Exception {
        AgentConfig config = onFreePort("enabled=false,runtime-toggle=true");
        RuntimeSwitch.resetForTest(); // the launcher on its own (no premain): its configuration decides
        int port = config.getPort();

        AgentLauncher.initialize(null, config, null);

        assertFalse(RuntimeSwitch.isEnabled());
        assertFalse(RuntimeSwitch.isToggleable());
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/health")).GET().build();
        HttpResponse<String> reply = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(404, reply.statusCode());
        assertEquals(NOT_FOUND, reply.body());
    }

    // ==================== Flight recorder ====================

    @Test
    void premainRecorderTakesNoSampleWhileTheGateIsClosed() {
        AtomicInteger calls = new AtomicInteger();
        recorder.setCollector(() -> {
            calls.incrementAndGet();
            return new MetricSample(1L);
        });
        JavaAgentBootstrap.configureRuntimeSwitch(AgentConfig.parse("runtime-toggle=true,enabled-file=" + dir.resolve("off")));

        recorder.stop();
        recorder.clear();
        RuntimeSwitch.setEnabled(false);
        JavaAgentBootstrap.startFlightRecorder(3600);
        assertEquals(0, calls.get(), "the recorder's first sample was taken while the agent is switched off");

        RuntimeSwitch.setEnabled(true);
        recorder.sampleOnce();
        assertEquals(1, calls.get(), "sampling did not resume when the gate opened");
        RuntimeSwitch.setEnabled(false);
        recorder.sampleOnce();
        assertEquals(1, calls.get(), "a sample was taken while closed");
        assertEquals(1, recorder.sampleCount(), "the retained history must be kept");
    }
}
