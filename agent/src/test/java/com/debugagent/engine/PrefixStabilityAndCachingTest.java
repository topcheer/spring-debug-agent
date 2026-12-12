package com.debugagent.engine;

import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.inspector.EndpointTestInspector;
import com.debugagent.inspector.EnvironmentInspector;
import com.debugagent.inspector.JvmInspector;
import com.debugagent.inspector.RedisInspector;
import com.debugagent.inspector.SpringInspector;
import com.debugagent.inspector.SystemControlInspector;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.llm.model.ToolDefinition;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.debugagent.tool.annotation.DebugTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrefixStabilityAndCachingTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer mockLlm;

    @BeforeEach
    void resetGateBefore() {
        ToolRegistry.setAllowMutatingTools(false);
    }

    @AfterEach
    void tearDown() {
        ToolRegistry.setAllowMutatingTools(false);
        if (mockLlm != null) {
            mockLlm.stop(0);
            mockLlm = null;
        }
    }

    static class ZebraTools {
        @DebugTool(description = "Zebra diagnostic check.")
        public Map<String, Object> zebraCheck() { return Map.of("ok", true); }

        @DebugTool(mutating = true, description = "Zebra mutating op.")
        public Map<String, Object> zebraReset() { return Map.of("ok", true); }
    }

    static class AlphaTools {
        @DebugTool(description = "Alpha metric check.")
        public Map<String, Object> metricAlpha() { return Map.of("ok", true); }

        @DebugTool(description = "Cache alpha check.")
        public Map<String, Object> cacheAlpha() { return Map.of("ok", true); }
    }

    static class MiddleTools {
        @DebugTool(description = "Middle kafka check.")
        public Map<String, Object> kafkaStatus() { return Map.of("ok", true); }

        @DebugTool(mutating = true, description = "Middle mutating op.")
        public Map<String, Object> alphaMutate() { return Map.of("ok", true); }
    }

    static class LateRegisteredRedisTool {
        @DebugTool(description = "Late registered redis probe.")
        public Map<String, Object> redisLateProbe() { return Map.of("ok", true); }
    }

    private static List<String> namesOf(List<ToolDefinition> defs) {
        return defs.stream().map(d -> d.getFunction().getName()).toList();
    }

    @Test
    void toolDefinitionsAreAlwaysSortedByNameRegardlessOfRegistrationOrder() throws Exception {
        ToolRegistry regA = new ToolRegistry();
        regA.register(new ZebraTools());
        regA.register(new MiddleTools());
        regA.register(new AlphaTools());
        regA.register(new JvmInspector());
        regA.register(new SpringInspector());

        ToolRegistry regB = new ToolRegistry();
        regB.register(new SpringInspector());
        regB.register(new AlphaTools());
        regB.register(new JvmInspector());
        regB.register(new ZebraTools());
        regB.register(new MiddleTools());

        List<String> namesA = namesOf(regA.getAllToolDefinitions());
        List<String> expectedSorted = new ArrayList<>(namesA);
        Collections.sort(expectedSorted);
        assertEquals(expectedSorted, namesA, "tool definitions must be sorted alphabetically by name");

        byte[] jsonA = JSON.writeValueAsBytes(regA.getAllToolDefinitions());
        byte[] jsonB = JSON.writeValueAsBytes(regB.getAllToolDefinitions());
        assertArrayEquals(jsonA, jsonB, "serialized tool definitions must be identical regardless of registration order");

        // Hidden mutating tools are sorted too.
        List<String> hidden = namesOf(regA.getHiddenToolDefinitions());
        List<String> sortedHidden = new ArrayList<>(hidden);
        Collections.sort(sortedHidden);
        assertEquals(sortedHidden, hidden, "hidden tool definitions must be sorted alphabetically");

        // System prompts built from either registration order are byte-for-byte identical.
        byte[] promptA = new SystemPromptBuilder(regA).build().getBytes(StandardCharsets.UTF_8);
        byte[] promptB = new SystemPromptBuilder(regB).build().getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(promptA, promptB, "system prompt must be identical regardless of registration order");
    }

    @Test
    void systemPromptContainsNoToolNamesAndListsSortedCategories() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new JvmInspector());
        registry.register(new SpringInspector());
        registry.register(new EnvironmentInspector());
        registry.register(new RedisInspector());
        registry.register(new EndpointTestInspector());
        registry.register(new SystemControlInspector());
        registry.register(new ZebraTools());
        registry.register(new AlphaTools());
        registry.register(new MiddleTools());

        String prompt = new SystemPromptBuilder(registry).build();

        for (String toolName : registry.getAllToolNames()) {
            assertFalse(prompt.contains(toolName),
                    "system prompt must not enumerate tool name '" + toolName + "':\n" + prompt);
        }

        // Must contain sorted category names (no tool descriptions/names).
        int idxCache = prompt.indexOf("Cache");
        int idxKafka = prompt.indexOf("Kafka");
        int idxMemory = prompt.indexOf("Memory & GC");
        int idxThread = prompt.indexOf("Thread & CPU");
        assertTrue(idxCache >= 0, "expected category 'Cache' in prompt: " + prompt);
        assertTrue(idxKafka >= 0, "expected category 'Kafka' in prompt: " + prompt);
        assertTrue(idxMemory >= 0, "expected category 'Memory & GC' in prompt: " + prompt);
        assertTrue(idxThread >= 0, "expected category 'Thread & CPU' in prompt: " + prompt);
        assertTrue(idxCache < idxKafka && idxKafka < idxMemory && idxMemory < idxThread,
                "categories must appear in alphabetical order: " + prompt);
    }

    @Test
    void registryCachesDefinitionsAndInvalidatesOnRegisterAndMutatingToggle() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new AlphaTools());
        registry.register(new ZebraTools());
        SystemPromptBuilder promptBuilder = new SystemPromptBuilder(registry);

        List<ToolDefinition> first = registry.getAllToolDefinitions();
        List<ToolDefinition> second = registry.getAllToolDefinitions();
        assertSame(first, second, "unchanged registry must return the cached tool definitions list");

        String promptFirst = promptBuilder.build();
        String promptSecond = promptBuilder.build();
        assertSame(promptFirst, promptSecond, "unchanged registry must reuse the cached system prompt");

        // Register a new tool -> cache must invalidate.
        registry.register(new LateRegisteredRedisTool());
        List<ToolDefinition> afterRegister = registry.getAllToolDefinitions();
        assertNotSame(first, afterRegister, "registering a new tool must invalidate the cached list");
        List<String> afterNames = namesOf(afterRegister);
        assertTrue(afterNames.contains("redis_late_probe"));
        List<String> sortedAfter = new ArrayList<>(afterNames);
        Collections.sort(sortedAfter);
        assertEquals(sortedAfter, afterNames);

        String promptAfterRegister = promptBuilder.build();
        assertTrue(promptAfterRegister.contains("Redis"), "new category must appear after cache invalidation");
        assertFalse(promptAfterRegister.contains("redis_late_probe"), "new tool name must not appear in prompt");

        // Toggling mutating tools -> cache must invalidate.
        ToolRegistry.setAllowMutatingTools(true);
        List<ToolDefinition> withMutating = registry.getAllToolDefinitions();
        assertNotSame(afterRegister, withMutating, "toggling allowMutatingTools must invalidate the cached list");
        assertTrue(namesOf(withMutating).contains("zebra_reset"));
        assertSame(withMutating, registry.getAllToolDefinitions(), "re-cached after toggle");

        ToolRegistry.setAllowMutatingTools(false);
        List<ToolDefinition> withoutMutating = registry.getAllToolDefinitions();
        assertNotSame(withMutating, withoutMutating);
        assertFalse(namesOf(withoutMutating).contains("zebra_reset"));
    }

    @Test
    void consecutiveRequestsSendByteIdenticalToolDefinitionsAndSystemPrompt() throws Exception {
        List<String> capturedBodies = new CopyOnWriteArrayList<>();
        AtomicInteger callCount = new AtomicInteger();

        mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBodies.add(body);
            int n = callCount.incrementAndGet();
            String sse;
            if (n == 1) {
                // Round 1 of first request: trigger a tool call so the engine executes a second round in the loop.
                sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"zebra_check\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                sse = "data: {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            }
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockLlm.start();
        int port = mockLlm.getAddress().getPort();

        ToolRegistry registry = new ToolRegistry();
        registry.register(new ZebraTools());
        registry.register(new AlphaTools());
        registry.register(new MiddleTools());
        registry.register(new JvmInspector());

        DebugAgentProperties props = new DebugAgentProperties();
        props.getLlm().setBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.getLlm().setApiKey("test-key");
        props.getLlm().setModel("test-model");

        OpenAiClient client = new OpenAiClient(props.getLlm().getBaseUrl(), "test-key", 5, 0, 10, 10);
        DebugAgentEngine engine = new DebugAgentEngine(client, registry, new ToolExecutor(registry), props);

        for (int reqIdx = 0; reqIdx < 2; reqIdx++) {
            CountDownLatch done = new CountDownLatch(1);
            engine.chat("check status " + reqIdx, "session-" + reqIdx, new ChatCallback() {
                @Override public void onContent(String chunk) {}
                @Override public void onToolStart(String toolName, String arguments) {}
                @Override public void onToolResult(String toolName, String result) {}
                @Override public void onComplete() { done.countDown(); }
                @Override public void onError(String error) { done.countDown(); }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS), "chat call " + reqIdx + " did not finish");
        }

        // 2 rounds for request 0 + 1 round for request 1 = 3 LLM requests total.
        assertEquals(3, capturedBodies.size(), "expected 3 LLM requests");

        byte[] firstToolsBytes = null;
        byte[] firstSystemBytes = null;
        for (int i = 0; i < capturedBodies.size(); i++) {
            JsonNode root = JSON.readTree(capturedBodies.get(i));
            byte[] toolsBytes = JSON.writeValueAsBytes(root.get("tools"));
            byte[] systemBytes = root.get("messages").get(0).get("content").asText().getBytes(StandardCharsets.UTF_8);

            // Every request's tools array must be sorted by function.name
            List<String> sentNames = new ArrayList<>();
            for (JsonNode t : root.get("tools")) {
                sentNames.add(t.get("function").get("name").asText());
            }
            List<String> sorted = new ArrayList<>(sentNames);
            Collections.sort(sorted);
            assertEquals(sorted, sentNames, "request " + i + " tools were not sorted");

            if (i == 0) {
                firstToolsBytes = toolsBytes;
                firstSystemBytes = systemBytes;
            } else {
                assertArrayEquals(firstToolsBytes, toolsBytes,
                        "request " + i + " tool definitions bytes drifted from request 0");
                assertArrayEquals(firstSystemBytes, systemBytes,
                        "request " + i + " system prompt bytes drifted from request 0");
            }
        }
    }
}
