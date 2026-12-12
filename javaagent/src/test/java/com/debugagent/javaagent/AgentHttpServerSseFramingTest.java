package com.debugagent.javaagent;

import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentHttpServerSseFramingTest {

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

    private record SseFrame(String event, String data) {}

    /**
     * Strict SSE frame parser per WHATWG EventSource framing:
     * frames are separated by blank lines; every line inside a frame must be a valid field line
     * (e.g. "event: ..." or "data: ..."), and multiple data lines are joined by "\n".
     */
    private static List<SseFrame> parseStrictSse(String body) {
        List<SseFrame> frames = new ArrayList<>();
        String[] rawFrames = body.split("\n\n");
        for (String raw : rawFrames) {
            if (raw.isEmpty()) {
                continue;
            }
            String event = null;
            List<String> dataLines = new ArrayList<>();
            for (String line : raw.split("\n", -1)) {
                if (line.startsWith("event:")) {
                    event = line.substring("event:".length()).stripLeading();
                } else if (line.startsWith("data:")) {
                    String val = line.substring("data:".length());
                    dataLines.add(val.startsWith(" ") ? val.substring(1) : val);
                } else {
                    throw new AssertionError("Malformed non-SSE line inside frame: [" + line + "] in body:\n" + body);
                }
            }
            frames.add(new SseFrame(event, String.join("\n", dataLines)));
        }
        return frames;
    }

    @Test
    void multilineEventDataIsSplitIntoPerLineDataFieldsWithoutBreakingSseFrames() throws Exception {
        // Return a 400 error whose body contains blank lines, fake SSE lines, CRLF, and bare CR.
        String maliciousMultilineError = "first line\n\nevent: fake\ndata: injected\r\nthird line\rfourth line";
        mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = maliciousMultilineError.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockLlm.start();
        int llmPort = mockLlm.getAddress().getPort();

        int agentPort = TestPorts.freePort();
        AgentConfig config = AgentConfig.parse("port=" + agentPort
                + ",host=127.0.0.1,api-key=test-key,base-url=http://127.0.0.1:" + llmPort + "/v1");

        DebugAgentProperties props = new DebugAgentProperties();
        props.getLlm().setBaseUrl(config.getBaseUrl());
        props.getLlm().setApiKey(config.getApiKey());
        ToolRegistry registry = new ToolRegistry();
        DebugAgentEngine engine = new DebugAgentEngine(
                new OpenAiClient(config.getBaseUrl(), config.getApiKey(), 5, 0, 10, 10),
                registry, new ToolExecutor(registry), props);

        agentServer = new AgentHttpServer(engine, config, 0);
        agentServer.start();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + agentPort + "/api/chat"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"hello\",\"sessionId\":\"sse-test\"}"))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, resp.statusCode());

        List<SseFrame> frames = parseStrictSse(resp.body());
        assertEquals(2, frames.size(), "expected exactly [error, done] frames, got: " + frames);
        assertEquals("error", frames.get(0).event());
        assertTrue(frames.get(0).data().contains("first line\n\nevent: fake\ndata: injected\nthird line\nfourth line"),
                "reconstructed multiline data did not preserve payload: " + frames.get(0).data());
        assertEquals("done", frames.get(1).event());
    }
}
