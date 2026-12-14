package com.debugagent.javaagent;

import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M7 server-side stop (C1.4, C1.6, C1.7) and SSE heartbeat (C1.5) for the standalone javaagent server.
 */
class AgentHttpServerStopAndHeartbeatM7Test {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer mockLlm;
    private AgentHttpServer agentServer;

    @AfterEach
    void tearDown() {
        if (agentServer != null) {
            agentServer.stop();
            agentServer = null;
        }
        if (mockLlm != null) {
            mockLlm.stop(0);
            mockLlm = null;
        }
    }

    public static class SlowTools {
        final AtomicInteger callCount = new AtomicInteger();

        @DebugTool(description = "Slow probe tool for javaagent M7 tests.")
        public Map<String, Object> javaagentSlowTool(@ToolParam(description = "Item id", required = false) String id) {
            callCount.incrementAndGet();
            try {
                Thread.sleep(150L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Map.of("id", id == null ? "" : id);
        }
    }

    @Test
    void C1_5_defaultHeartbeatIntervalIsFifteenSeconds() {
        assertEquals(15_000L, AgentHttpServer.DEFAULT_HEARTBEAT_INTERVAL_MS);
    }

    @Test
    void C1_4_C1_5_C1_6_C1_7_disconnectStopsBatchAndSilentModelSendsPing() throws Exception {
        List<String> recordedRequests = new CopyOnWriteArrayList<>();
        AtomicReference<String> mode = new AtomicReference<>("batch");

        mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            recordedRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String currentMode = mode.getAndSet("text");
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                if ("batch".equals(currentMode)) {
                    StringBuilder sb = new StringBuilder();
                    sb.append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[");
                    for (int i = 0; i < 16; i++) {
                        if (i > 0) sb.append(',');
                        sb.append("{\"index\":").append(i)
                                .append(",\"id\":\"call_").append(i)
                                .append("\",\"type\":\"function\",\"function\":{\"name\":\"javaagent_slow_tool\"")
                                .append(",\"arguments\":\"{\\\"id\\\":\\\"item-").append(i).append("\\\"}\"}}");
                    }
                    sb.append("]},\"finish_reason\":\"tool_calls\"}]}\n\n");
                    os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } else if ("hang".equals(currentMode)) {
                    os.flush();
                    Thread.sleep(650L);
                    os.write("data: {\"choices\":[{\"delta\":{\"content\":\"late javaagent answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } else {
                    os.write("data: {\"choices\":[{\"delta\":{\"content\":\"ok-after-stop\"},\"finish_reason\":\"stop\"}]}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        mockLlm.setExecutor(Executors.newCachedThreadPool());
        mockLlm.start();
        int llmPort = mockLlm.getAddress().getPort();

        int agentPort = TestPorts.freePort();
        AgentConfig config = AgentConfig.parse("port=" + agentPort
                + ",host=127.0.0.1,api-key=test-key,base-url=http://127.0.0.1:" + llmPort + "/v1");
        DebugAgentProperties props = new DebugAgentProperties();
        props.getLlm().setBaseUrl(config.getBaseUrl());
        props.getLlm().setApiKey(config.getApiKey());
        SlowTools tools = new SlowTools();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tools);
        DebugAgentEngine engine = new DebugAgentEngine(
                new OpenAiClient(config.getBaseUrl(), config.getApiKey(), 5, 0, 10, 10),
                registry, new ToolExecutor(registry, 5), props);

        agentServer = new AgentHttpServer(engine, config, 1);
        agentServer.setHeartbeatIntervalMs(200L);
        agentServer.start();

        // 1. Disconnect during a 16-tool batch.
        boolean sawToolStart = false;
        try (Socket socket = openPost(agentPort, "ja-stop", "run batch")) {
            socket.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            skipHeaders(reader);
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("tool_start")) {
                    sawToolStart = true;
                    break;
                }
            }
        }
        assertTrue(sawToolStart, "must observe first tool_start");

        Thread.sleep(700L);
        int ran = tools.callCount.get();
        assertEquals(1, recordedRequests.size(), "C1.6: no second model request after disconnect");
        assertTrue(ran >= 1 && ran < 16, "C1.4/C1.6: remaining tools cancelled, ran=" + ran);

        // Follow-up in same session verifies paired history.
        mode.set("text");
        List<String> followUp = readAll(agentPort, "ja-stop", "next");
        assertTrue(followUp.stream().anyMatch(l -> l.contains("ok-after-stop")));

        JsonNode req2 = JSON.readTree(recordedRequests.get(1));
        Map<String, String> toolResults = new HashMap<>();
        for (JsonNode msg : req2.get("messages")) {
            if ("tool".equals(msg.get("role").asText())) {
                toolResults.put(msg.get("tool_call_id").asText(), msg.get("content").asText());
            }
        }
        assertEquals(16, toolResults.size(), "C1.7: all 16 tool calls must have paired results");
        long cancelled = toolResults.values().stream().filter(v -> v.contains("cancelled by user")).count();
        assertEquals(16 - ran, cancelled);

        // 2. Silent model emits `: ping` within heartbeat interval.
        mode.set("hang");
        List<String> pingLines = readAll(agentPort, "ja-ping", "slow");
        assertTrue(pingLines.contains(": ping"), "C1.5: expected `: ping` comment line: " + pingLines);
        assertTrue(pingLines.stream().anyMatch(l -> l.contains("late javaagent answer")));
    }

    private static Socket openPost(int port, String sessionId, String message) throws Exception {
        byte[] body = JSON.writeValueAsBytes(Map.of("message", message, "sessionId", sessionId));
        Socket socket = new Socket("127.0.0.1", port);
        OutputStream out = socket.getOutputStream();
        String req = "POST /api/chat HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
        return socket;
    }

    private static List<String> readAll(int port, String sessionId, String message) throws Exception {
        List<String> lines = new ArrayList<>();
        try (Socket socket = openPost(port, sessionId, message)) {
            socket.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            skipHeaders(reader);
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

    private static void skipHeaders(BufferedReader reader) throws Exception {
        String status = reader.readLine();
        assertNotNull(status);
        assertTrue(status.contains("200"), "expected HTTP 200, got: " + status);
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            // consume headers
        }
    }
}
