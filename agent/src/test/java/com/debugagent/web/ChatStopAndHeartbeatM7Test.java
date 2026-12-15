package com.debugagent.web;

import com.debugagent.RuntimeSwitch;
import com.debugagent.autoconfigure.DebugAgentAutoConfiguration;
import com.debugagent.tool.ToolRegistry;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end M7 server tests over a real Tomcat socket through {@link AgentController}:
 * C1.4 disconnect detection, C1.5 SSE {@code : ping} heartbeat, C1.6 checkpoints, and C1.7 paired history.
 */
@SpringBootTest(classes = ChatStopAndHeartbeatM7Test.Host.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "debug-agent.llm.api-key=test-key",
                "debug-agent.llm.model=mock-model",
                "debug-agent.llm.max-retries=0",
                "debug-agent.metrics-interval-seconds=0"})
class ChatStopAndHeartbeatM7Test {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static HttpServer mockLlm;
    private static int mockLlmPort;
    private static final List<String> recordedRequests = new CopyOnWriteArrayList<>();
    private static final AtomicReference<MockPlan> nextPlan = new AtomicReference<>(MockPlan.text("default"));

    @Value("${local.server.port}")
    private int serverPort;

    @Autowired
    private AgentController agentController;

    @Autowired
    private ToolRegistry toolRegistry;

    private final MockProbeTools probeTools = new MockProbeTools();

    private record MockPlan(String mode, String toolName, int count, long sleepMs, String text) {
        static MockPlan text(String text) {
            return new MockPlan("text", "", 0, 0, text);
        }

        static MockPlan batch(String toolName, int count) {
            return new MockPlan("batch", toolName, count, 0, "");
        }

        static MockPlan hangText(long sleepMs, String text) {
            return new MockPlan("hang_text", "", 0, sleepMs, text);
        }

        static MockPlan hangBatch(long sleepMs, String toolName, int count) {
            return new MockPlan("hang_batch", toolName, count, sleepMs, "");
        }
    }

    public static class MockProbeTools {
        final AtomicInteger callCount = new AtomicInteger();
        volatile long delayMs = 150L;

        @DebugTool(name = "m7_probe_slow_tool", description = "Slow read-only probe tool for M7 disconnect tests.")
        public Map<String, Object> m7ProbeSlowTool(@ToolParam(description = "Item id", required = false) String id) {
            callCount.incrementAndGet();
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Map.of("id", id == null ? "" : id, "ok", true);
        }
    }

    @BeforeAll
    static void startMockLlm() throws Exception {
        mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            recordedRequests.add(reqBody);
            MockPlan plan = nextPlan.getAndSet(MockPlan.text("default"));

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                if ("hang_text".equals(plan.mode())) {
                    os.flush();
                    Thread.sleep(plan.sleepMs());
                    writeChunk(os, "{\"choices\":[{\"delta\":{\"content\":"
                            + JSON.writeValueAsString(plan.text()) + "},\"finish_reason\":\"stop\"}]}");
                } else if ("hang_batch".equals(plan.mode())) {
                    os.flush();
                    Thread.sleep(plan.sleepMs());
                    writeBatchChunks(os, plan.toolName(), plan.count());
                } else if ("batch".equals(plan.mode())) {
                    writeBatchChunks(os, plan.toolName(), plan.count());
                } else {
                    writeChunk(os, "{\"choices\":[{\"delta\":{\"content\":"
                            + JSON.writeValueAsString(plan.text()) + "},\"finish_reason\":\"stop\"}]}");
                }
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        mockLlm.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        mockLlm.start();
        mockLlmPort = mockLlm.getAddress().getPort();
    }

    private static void writeChunk(OutputStream os, String json) throws java.io.IOException {
        os.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static void writeBatchChunks(OutputStream os, String toolName, int count) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"choices\":[{\"delta\":{\"tool_calls\":[");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"index\":").append(i)
                    .append(",\"id\":\"call_").append(i)
                    .append("\",\"type\":\"function\",\"function\":{\"name\":\"")
                    .append(toolName)
                    .append("\",\"arguments\":\"{\\\"id\\\":\\\"item-").append(i).append("\\\"}\"}}");
        }
        sb.append("]},\"finish_reason\":\"tool_calls\"}]}");
        writeChunk(os, sb.toString());
    }

    @AfterAll
    static void stopMockLlm() {
        if (mockLlm != null) {
            mockLlm.stop(0);
            mockLlm = null;
        }
    }

    @DynamicPropertySource
    static void configureMockLlm(DynamicPropertyRegistry registry) {
        registry.add("debug-agent.llm.base-url", () -> "http://127.0.0.1:" + mockLlmPort + "/v1");
    }

    @BeforeEach
    void setUp() {
        RuntimeSwitch.resetForTest();
        recordedRequests.clear();
        probeTools.callCount.set(0);
        probeTools.delayMs = 150L;
        agentController.setHeartbeatIntervalMs(AgentController.DEFAULT_HEARTBEAT_INTERVAL_MS);
        toolRegistry.register(probeTools);
    }

    @AfterEach
    void tearDown() {
        agentController.setHeartbeatIntervalMs(AgentController.DEFAULT_HEARTBEAT_INTERVAL_MS);
        RuntimeSwitch.resetForTest();
    }

    @Test
    void C1_5_defaultHeartbeatIntervalIsFifteenSeconds() {
        assertEquals(15_000L, AgentController.DEFAULT_HEARTBEAT_INTERVAL_MS);
    }

    @Test
    void C1_4_C1_6_C1_7_clientDisconnectDuringToolBatchStopsFurtherToolsAndModelCallsAndKeepsHistoryPaired() throws Exception {
        String sessionId = "m7-tomcat-disconnect";
        int batchCount = 20;
        nextPlan.set(MockPlan.batch("m7_probe_slow_tool", batchCount));

        // Open a real TCP connection, POST /agent/api/chat, read until the first tool_start, wait until the
        // first tool has actually started executing, then hang up.
        //
        // The wait is what makes the test deterministic: the engine checks the cancel flag right after
        // emitting tool_start and before invoking the tool (DebugAgentEngine.executeSingleToolCall). Hanging
        // up on the event alone raced that checkpoint - on a slow runner the disconnect was noticed before
        // any tool ran, the engine correctly executed nothing, and "at least one tool ran" failed
        // (CI runs 49414074862 and 49463891609, attempt 1 each). The scenario this test is named for is a
        // disconnect in the middle of a running batch, so the batch must be running when we disconnect.
        boolean sawToolStart = false;
        boolean firstToolStarted = false;
        try (Socket socket = openChatPost(sessionId, "run slow batch")) {
            socket.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            skipHttpHeaders(reader);
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("event:tool_start") || line.contains("event: tool_start")) {
                    sawToolStart = true;
                    break;
                }
            }
            assertTrue(sawToolStart, "must receive first tool_start before disconnecting");
            long deadline = System.currentTimeMillis() + 10_000;
            while (probeTools.callCount.get() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            firstToolStarted = probeTools.callCount.get() >= 1;
        } // closing the socket disconnects the client immediately
        assertTrue(firstToolStarted, "the first tool of the batch must be executing when the client disconnects"
                + " (probeTools.callCount was still " + probeTools.callCount.get() + " after 10 s)");

        // Wait for any in-flight tool(s) to finish and the engine to exit at its checkpoint.
        int stableCount = waitForStableToolCount(probeTools.callCount, 2500);
        assertEquals(1, recordedRequests.size(),
                "C1.6: no second model request or final summary after client disconnected");
        assertTrue(stableCount >= 1 && stableCount < batchCount,
                "C1.4/C1.6: remaining tools in the 20-call batch must not execute after disconnect, ran=" + stableCount);

        // Follow-up request in the same session must succeed and carry properly paired tool history.
        nextPlan.set(MockPlan.text("ok-after-stop"));
        List<String> followUpLines = readFullChatStream(sessionId, "still there?");
        assertTrue(followUpLines.stream().anyMatch(l -> l.contains("ok-after-stop")),
                "follow-up request must be answered: " + followUpLines);
        assertEquals(2, recordedRequests.size());

        JsonNode followUpBody = JSON.readTree(recordedRequests.get(1));
        JsonNode messages = followUpBody.get("messages");
        int assistantIdx = -1;
        for (int i = 0; i < messages.size(); i++) {
            JsonNode msg = messages.get(i);
            if ("assistant".equals(msg.get("role").asText())
                    && msg.has("tool_calls") && msg.get("tool_calls").size() == batchCount) {
                assistantIdx = i;
            }
        }
        assertTrue(assistantIdx >= 0, "C1.7: assistant message with tool_calls must stay in history");

        Map<String, List<String>> resultsById = new HashMap<>();
        List<String> trailingRoles = new ArrayList<>();
        for (int i = assistantIdx + 1; i < messages.size(); i++) {
            JsonNode msg = messages.get(i);
            String role = msg.get("role").asText();
            if ("tool".equals(role)) {
                resultsById.computeIfAbsent(msg.get("tool_call_id").asText(), k -> new ArrayList<>())
                        .add(msg.get("content").asText());
            } else {
                trailingRoles.add(role);
            }
        }

        int cancelledResults = 0;
        for (int i = 0; i < batchCount; i++) {
            String id = "call_" + i;
            List<String> list = resultsById.get(id);
            assertNotNull(list, "C1.7: missing tool result for " + id);
            assertEquals(1, list.size(), "C1.7: expected exactly one tool result for " + id);
            if (list.get(0).contains("cancelled by user")) {
                cancelledResults++;
            }
        }
        assertTrue(cancelledResults > 0, "C1.7: at least one unexecuted tool must record cancelled by user");
        assertEquals(batchCount - stableCount, cancelledResults,
                "C1.7: executed + cancelled must equal total batch count");
        assertFalse(trailingRoles.contains("assistant"),
                "C1.7: no final summary assistant message produced after stop: " + trailingRoles);
    }

    @Test
    void C1_5_silentModelYieldsHeartbeatPingWithinInterval() throws Exception {
        agentController.setHeartbeatIntervalMs(200L);
        nextPlan.set(MockPlan.hangText(750L, "late answer"));

        // The clock starts when the response has begun (headers read), not before connecting: the budget
        // is for the heartbeat during the model's silence, and a slow runner's connection set-up is not
        // part of it.
        long startMs;
        long firstPingMs = -1;
        List<String> lines = new ArrayList<>();

        try (Socket socket = openChatPost("m7-tomcat-ping", "take your time")) {
            socket.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            skipHttpHeaders(reader);
            startMs = System.currentTimeMillis();
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
                if (": ping".equals(line) && firstPingMs < 0) {
                    firstPingMs = System.currentTimeMillis() - startMs;
                }
                if (line.startsWith("event:") && line.contains("done")) {
                    break;
                }
            }
        }

        assertTrue(firstPingMs >= 0, "C1.5: expected `: ping` SSE comment during silent model, lines=" + lines);
        assertTrue(firstPingMs < 700, "C1.5: first `: ping` arrived too late (" + firstPingMs + "ms)");
        assertTrue(lines.stream().anyMatch(l -> l.contains("late answer")),
                "C1.5: answer after silent period must still be delivered: " + lines);
    }

    @Test
    void C1_5_C1_4_failedHeartbeatWriteCancelsSilentModelBeforeToolsRun() throws Exception {
        agentController.setHeartbeatIntervalMs(120L);
        nextPlan.set(MockPlan.hangBatch(900L, "m7_probe_slow_tool", 4));

        // Connect, wait for the first `: ping`, then close the socket while the model is still silent.
        boolean sawPing = false;
        try (Socket socket = openChatPost("m7-tomcat-silent-disconnect", "silent then tools")) {
            socket.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            skipHttpHeaders(reader);
            String line;
            while ((line = reader.readLine()) != null) {
                if (": ping".equals(line)) {
                    sawPing = true;
                    break;
                }
            }
        }
        assertTrue(sawPing, "expected initial `: ping` before closing");

        // Wait until the silent mock model has finished returning the 4 tool calls.
        Thread.sleep(1300L);
        assertEquals(0, probeTools.callCount.get(),
                "C1.5/C1.6: failed heartbeat write must cancel before any tool executes");
        assertEquals(1, recordedRequests.size(),
                "C1.6: no second model call after silent disconnect");
    }

    private Socket openChatPost(String sessionId, String message) throws Exception {
        byte[] body = JSON.writeValueAsBytes(Map.of("message", message, "sessionId", sessionId));
        Socket socket = new Socket("127.0.0.1", serverPort);
        OutputStream out = socket.getOutputStream();
        String headers = "POST /agent/api/chat HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + serverPort + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
        return socket;
    }

    private List<String> readFullChatStream(String sessionId, String message) throws Exception {
        List<String> lines = new ArrayList<>();
        try (Socket socket = openChatPost(sessionId, message)) {
            socket.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            skipHttpHeaders(reader);
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
                if (line.startsWith("event:") && line.contains("done")) {
                    break;
                }
            }
        }
        return lines;
    }

    private static void skipHttpHeaders(BufferedReader reader) throws Exception {
        String status = reader.readLine();
        assertNotNull(status, "expected HTTP status line");
        assertTrue(status.contains("200"), "expected HTTP 200, got: " + status);
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            // consume response headers
        }
    }

    private static int waitForStableToolCount(AtomicInteger counter, long maxWaitMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        int prev = -1;
        int stableSteps = 0;
        while (System.currentTimeMillis() < deadline) {
            int cur = counter.get();
            if (cur == prev && cur > 0) {
                stableSteps++;
                if (stableSteps >= 5) {
                    return cur;
                }
            } else {
                prev = cur;
                stableSteps = 0;
            }
            Thread.sleep(100);
        }
        return counter.get();
    }

    @Configuration
    @Import({DebugAgentAutoConfiguration.class,
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class})
    static class Host {
    }
}
