package com.debugagent.engine;

import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.llm.model.ChatMessage;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Engine-level cancellation checkpoints (C1.6), paired history on cancellation (C1.7),
 * and backwards-compatibility for library callers that pass no cancel flag (C1.4).
 */
class DebugAgentEngineCancelM7Test {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer mockServer;

    @BeforeEach
    void resetBefore() {
        ToolRegistry.setAllowMutatingTools(false);
    }

    @AfterEach
    void tearDown() {
        ToolRegistry.setAllowMutatingTools(false);
        if (mockServer != null) {
            mockServer.stop(0);
            mockServer = null;
        }
    }

    static class ControlledTools {
        final AtomicInteger readCount = new AtomicInteger();
        final AtomicInteger mutateCount = new AtomicInteger();
        final AtomicBoolean interrupted = new AtomicBoolean(false);
        volatile Runnable onStart;

        @DebugTool(description = "Read-only work item.")
        public Map<String, Object> readItem(@ToolParam(description = "Item id", required = true) String id) {
            readCount.incrementAndGet();
            Runnable hook = onStart;
            if (hook != null) {
                hook.run();
            }
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            }
            return Map.of("id", id);
        }

        @DebugTool(mutating = true, description = "Mutating work item.")
        public Map<String, Object> mutateItem(@ToolParam(description = "Item id", required = true) String id) {
            mutateCount.incrementAndGet();
            Runnable hook = onStart;
            if (hook != null) {
                hook.run();
            }
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            }
            return Map.of("mutated", id);
        }
    }

    private DebugAgentEngine createEngine(int port, ControlledTools tools, int maxToolRounds) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tools);
        DebugAgentProperties props = new DebugAgentProperties();
        props.getLlm().setBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.getLlm().setApiKey("test-key");
        props.getLlm().setModel("test-model");
        props.getLlm().setMaxToolRounds(maxToolRounds);
        OpenAiClient client = new OpenAiClient(props.getLlm().getBaseUrl(), "test-key", 5, 0, 10, 10);
        return new DebugAgentEngine(client, registry, new ToolExecutor(registry, 5), props);
    }

    private static String toolBatchSse(String toolName, int count) {
        StringBuilder sb = new StringBuilder();
        sb.append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"index\":").append(i)
                    .append(",\"id\":\"call_").append(i)
                    .append("\",\"type\":\"function\",\"function\":{\"name\":\"")
                    .append(toolName)
                    .append("\",\"arguments\":\"{\\\"id\\\":\\\"item-").append(i).append("\\\"}\"}}");
        }
        sb.append("]},\"finish_reason\":\"tool_calls\"}]}\n\n");
        sb.append("data: [DONE]\n\n");
        return sb.toString();
    }

    private static String textSse(String text) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + text + "\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    @Test
    void C1_6_cancelledBeforeFirstModelCallMakesNoRequestAndReturnsNormally() throws Exception {
        AtomicInteger llmRequests = new AtomicInteger();
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            llmRequests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = textSse("should not run").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockServer.start();

        DebugAgentEngine engine = createEngine(mockServer.getAddress().getPort(), new ControlledTools(), 5);
        AtomicBoolean hadError = new AtomicBoolean(false);
        AtomicBoolean completed = new AtomicBoolean(false);

        engine.chat("hello", "pre-cancel", new ChatCallback() {
            @Override public void onContent(String chunk) {}
            @Override public void onToolStart(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName, String result) {}
            @Override public void onComplete() { completed.set(true); }
            @Override public void onError(String message) { hadError.set(true); }
        }, () -> true);

        assertEquals(0, llmRequests.get(), "C1.6: cancelled before first model call must make zero LLM requests");
        assertFalse(hadError.get(), "C1.7: cancellation returns normally without onError");
        assertFalse(completed.get(), "C1.7: cancelled turn does not emit onComplete");
    }

    @Test
    void C1_6_C1_7_cancelledDuringReadOnlyBatchFinishesInFlightAndPairsRemainingWithCancelledError() throws Exception {
        ControlledTools tools = new ControlledTools();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        tools.onStart = () -> cancelled.set(true);

        List<String> llmBodies = new CopyOnWriteArrayList<>();
        AtomicInteger llmRequests = new AtomicInteger();
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            llmBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int round = llmRequests.incrementAndGet();
            String sse = round == 1 ? toolBatchSse("read_item", 12) : textSse("follow-up-ok");
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockServer.start();

        DebugAgentEngine engine = createEngine(mockServer.getAddress().getPort(), tools, 5);
        engine.chat("run 12 read tools", "batch-cancel", ChatCallback.NO_OP, cancelled::get);

        assertEquals(1, llmRequests.get(), "C1.6: no second model request after cancellation");
        assertFalse(tools.interrupted.get(), "C1.6: in-flight tools must finish without interruption");
        assertTrue(tools.readCount.get() >= 1 && tools.readCount.get() <= DebugAgentEngine.MAX_CONCURRENT_TOOL_CALLS,
                "C1.6: only in-flight workers (<= 4) may execute, ran " + tools.readCount.get());

        // Follow-up in the same session must send paired history for all 12 tool calls.
        StringBuilder reply = new StringBuilder();
        engine.chat("still there?", "batch-cancel", new ChatCallback() {
            @Override public void onContent(String chunk) { reply.append(chunk); }
            @Override public void onToolStart(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName, String result) {}
            @Override public void onComplete() {}
            @Override public void onError(String message) {}
        });

        assertEquals(2, llmRequests.get());
        assertEquals("follow-up-ok", reply.toString());

        JsonNode followUp = JSON.readTree(llmBodies.get(1));
        List<String> toolIds = new ArrayList<>();
        int cancelledCount = 0;
        for (JsonNode msg : followUp.get("messages")) {
            if ("tool".equals(msg.get("role").asText())) {
                toolIds.add(msg.get("tool_call_id").asText());
                if (DebugAgentEngine.CANCELLED_TOOL_RESULT.equals(msg.get("content").asText())) {
                    cancelledCount++;
                }
            }
        }
        assertEquals(12, toolIds.size(), "C1.7: every tool call must have a paired tool result");
        for (int i = 0; i < 12; i++) {
            assertEquals("call_" + i, toolIds.get(i), "C1.7: tool result order preserved");
        }
        assertEquals(12 - tools.readCount.get(), cancelledCount,
                "C1.7: every unexecuted tool call gets {\"error\": \"cancelled by user\"}");
    }

    @Test
    void C1_6_C1_7_cancelledDuringSerialMutatingToolsStopsAfterCurrentToolAndPairsHistory() throws Exception {
        ToolRegistry.setAllowMutatingTools(true);
        ControlledTools tools = new ControlledTools();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        tools.onStart = () -> cancelled.set(true);

        AtomicInteger llmRequests = new AtomicInteger();
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            llmRequests.incrementAndGet();
            byte[] bytes = toolBatchSse("mutate_item", 3).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockServer.start();

        DebugAgentEngine engine = createEngine(mockServer.getAddress().getPort(), tools, 5);
        engine.chat("run 3 mutating tools", "serial-cancel", ChatCallback.NO_OP, cancelled::get);

        assertEquals(1, llmRequests.get(), "C1.6: no second model request");
        assertEquals(1, tools.mutateCount.get(), "C1.6: only the first mutating tool executes; remaining two skip");
        assertFalse(tools.interrupted.get(), "C1.6: running tool is not interrupted");

        List<ChatMessage> history = engine.getOrCreateSession("serial-cancel").getMessages();
        // user + assistant(3 tool calls) + 3 tool results = 5 messages
        assertEquals(5, history.size());
        assertEquals("tool", history.get(2).getRole());
        assertEquals("call_0", history.get(2).getToolCallId());
        assertTrue(history.get(2).getContent().contains("item-0"));
        assertEquals("tool", history.get(3).getRole());
        assertEquals("call_1", history.get(3).getToolCallId());
        assertEquals(DebugAgentEngine.CANCELLED_TOOL_RESULT, history.get(3).getContent());
        assertEquals("tool", history.get(4).getRole());
        assertEquals("call_2", history.get(4).getToolCallId());
        assertEquals(DebugAgentEngine.CANCELLED_TOOL_RESULT, history.get(4).getContent());
    }

    @Test
    void C1_6_C1_7_cancelledBeforeFinalSummarySkipsFinalSummaryRequest() throws Exception {
        ControlledTools tools = new ControlledTools();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        tools.onStart = () -> cancelled.set(true);

        AtomicInteger llmRequests = new AtomicInteger();
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int round = llmRequests.incrementAndGet();
            String sse = round == 1 ? toolBatchSse("read_item", 1) : textSse("unexpected final summary");
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockServer.start();

        // maxToolRounds = 1: without cancellation, completing round 1 would trigger the final summary call.
        DebugAgentEngine engine = createEngine(mockServer.getAddress().getPort(), tools, 1);
        engine.chat("one round then summary", "summary-cancel", ChatCallback.NO_OP, cancelled::get);

        assertEquals(1, tools.readCount.get(), "in-flight tool completes");
        assertEquals(1, llmRequests.get(), "C1.6/C1.7: no final summary model call when cancelled");
    }

    @Test
    void C1_4_libraryCallerWithoutCancelFlagRunsUnchanged() throws Exception {
        ControlledTools tools = new ControlledTools();
        AtomicInteger llmRequests = new AtomicInteger();
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int round = llmRequests.incrementAndGet();
            String sse = round == 1 ? toolBatchSse("read_item", 1) : textSse("all done");
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockServer.start();

        DebugAgentEngine engine = createEngine(mockServer.getAddress().getPort(), tools, 5);
        StringBuilder out = new StringBuilder();
        AtomicBoolean completed = new AtomicBoolean(false);
        // Existing 3-arg signature used by library callers: no cancel flag passed.
        engine.chat("normal turn", "lib-caller", new ChatCallback() {
            @Override public void onContent(String chunk) { out.append(chunk); }
            @Override public void onToolStart(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName, String result) {}
            @Override public void onComplete() { completed.set(true); }
            @Override public void onError(String message) {}
        });

        assertTrue(completed.get());
        assertEquals("all done", out.toString());
        assertEquals(2, llmRequests.get());
        assertEquals(1, tools.readCount.get());
    }
}
