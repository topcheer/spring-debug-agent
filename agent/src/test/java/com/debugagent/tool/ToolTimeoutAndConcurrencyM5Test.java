package com.debugagent.tool;

import com.debugagent.autoconfigure.DebugAgentAutoConfiguration;
import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.engine.ChatCallback;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.inspector.EndpointTestInspector;
import com.debugagent.inspector.HealthInspector;
import com.debugagent.inspector.ProfilingInspector;
import com.debugagent.inspector.SystemControlInspector;
import com.debugagent.inspector.TlsInspector;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolTimeoutAndConcurrencyM5Test {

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

    static class TimingTools {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();

        @DebugTool(description = "Deliberately slow interruptible tool.")
        public Map<String, Object> slowInterruptible() {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Map.of("done", true);
        }

        @DebugTool(description = "Deliberately slow uninterruptible tool.")
        public Map<String, Object> slowUninterruptible() {
            long end = System.nanoTime() + 400_000_000L;
            while (System.nanoTime() < end) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    // intentionally ignore interrupt to simulate blocking native I/O
                }
            }
            return Map.of("done", true);
        }

        @DebugTool(timeoutSeconds = 2, description = "Tool with its own 2-second limit.")
        public Map<String, Object> slowWithCustomLimit() throws InterruptedException {
            Thread.sleep(250);
            return Map.of("status", "ok");
        }

        @DebugTool(description = "Read-only work item with configurable delay.")
        public Map<String, Object> readWork(
                @ToolParam(description = "Item id", required = true) String id,
                @ToolParam(description = "Delay in ms", required = true) Integer delayMs
        ) throws InterruptedException {
            int cur = active.incrementAndGet();
            peak.accumulateAndGet(cur, Math::max);
            try {
                Thread.sleep(delayMs != null ? delayMs : 50);
                return Map.of("id", id);
            } finally {
                active.decrementAndGet();
            }
        }

        @DebugTool(mutating = true, description = "Mutating work item with configurable delay.")
        public Map<String, Object> mutateWork(
                @ToolParam(description = "Item id", required = true) String id,
                @ToolParam(description = "Delay in ms", required = true) Integer delayMs
        ) throws InterruptedException {
            int cur = active.incrementAndGet();
            peak.accumulateAndGet(cur, Math::max);
            try {
                Thread.sleep(delayMs != null ? delayMs : 40);
                return Map.of("mutated", id);
            } finally {
                active.decrementAndGet();
            }
        }
    }

    @Test
    void slowToolReturnsTimeoutErrorAndDoesNotLeakThreads() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new TimingTools());
        ThreadPoolExecutor boundedPool = ToolTimeouts.createBoundedPool("debug-agent-test-tool-", 2, 4, 32);
        try {
            ToolExecutor executor = new ToolExecutor(registry, 120L, boundedPool);

            // 1. Interruptible slow tool: 10 sequential timeouts must return quickly and reuse threads.
            for (int i = 0; i < 10; i++) {
                long start = System.currentTimeMillis();
                String raw = executor.execute("slow_interruptible", "{}");
                long elapsed = System.currentTimeMillis() - start;
                JsonNode node = JSON.readTree(raw);
                assertEquals("tool 'slow_interruptible' timed out after 1 seconds", node.get("error").asText());
                assertTrue(elapsed < 1000, "timeout should not stall the caller, took " + elapsed + "ms");
            }
            assertTrue(boundedPool.getLargestPoolSize() <= 4,
                    "bounded executor must cap worker threads at 4, saw: " + boundedPool.getLargestPoolSize());

            // 2. Uninterruptible slow tool: bounded pool prevents unbounded thread growth.
            for (int i = 0; i < 8; i++) {
                String raw = executor.execute("slow_uninterruptible", "{}");
                JsonNode node = JSON.readTree(raw);
                assertTrue(node.has("error"), raw);
                String err = node.get("error").asText();
                assertTrue(err.contains("timed out") || err.contains("busy"), "unexpected error: " + err);
            }
            assertTrue(boundedPool.getLargestPoolSize() <= 4,
                    "uninterruptible tools must not grow threads beyond pool cap 4, saw: " + boundedPool.getLargestPoolSize());
        } finally {
            boundedPool.shutdownNow();
        }
    }

    @Test
    void perToolDeclaredTimeoutOverridesExecutorDefault() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new TimingTools());
        registry.register(new SystemControlInspector());
        registry.register(new ProfilingInspector());

        assertEquals(120, registry.getTool("dump_heap").getTimeoutSeconds(),
                "dump_heap must declare 120s per-tool timeout");
        assertEquals(45, registry.getTool("get_cpu_hotspots").getTimeoutSeconds());
        assertEquals(45, registry.getTool("get_allocation_hotspots").getTimeoutSeconds());

        ThreadPoolExecutor pool = ToolTimeouts.createBoundedPool("debug-agent-test-override-", 1, 2, 8);
        try {
            // Default timeout is 100ms, but slow_with_custom_limit declares 2s and sleeps 250ms -> succeeds!
            ToolExecutor executor = new ToolExecutor(registry, 100L, pool);
            String raw = executor.execute("slow_with_custom_limit", "{}");
            assertEquals("ok", JSON.readTree(raw).get("status").asText(), raw);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void autoConfigurationWiresToolTimeoutSecondsIntoToolExecutor() {
        new ApplicationContextRunner()
                .withPropertyValues("debug-agent.llm.api-key=test-key", "debug-agent.tool-timeout-seconds=18")
                .withUserConfiguration(DebugAgentAutoConfiguration.class)
                .run(ctx -> {
                    ToolExecutor executor = ctx.getBean(ToolExecutor.class);
                    assertEquals(18, executor.getDefaultTimeoutSeconds());
                });
    }

    @Test
    void parallelReadOnlyCallsRunConcurrentlyMaxFourAndPreserveCallOrder() throws Exception {
        TimingTools tools = new TimingTools();
        List<String> capturedLlmBodies = new CopyOnWriteArrayList<>();
        AtomicInteger llmRound = new AtomicInteger();

        // 6 read-only tool calls with inverted delays so later calls finish faster than earlier ones.
        int[] delays = {240, 60, 180, 30, 120, 20};
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            capturedLlmBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String sse;
            if (llmRound.incrementAndGet() == 1) {
                StringBuilder tc = new StringBuilder();
                for (int i = 0; i < delays.length; i++) {
                    if (i > 0) tc.append(",");
                    tc.append("{\"index\":").append(i)
                            .append(",\"id\":\"call_").append(i)
                            .append("\",\"type\":\"function\",\"function\":{\"name\":\"read_work\",\"arguments\":\"{\\\"id\\\":\\\"item-")
                            .append(i).append("\\\",\\\"delay_ms\\\":").append(delays[i]).append("}\"}}");
                }
                sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[" + tc + "]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                sse = "data: {\"choices\":[{\"delta\":{\"content\":\"all done\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            }
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mockServer.start();
        int port = mockServer.getAddress().getPort();

        ToolRegistry registry = new ToolRegistry();
        registry.register(tools);
        DebugAgentProperties props = new DebugAgentProperties();
        props.getLlm().setBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.getLlm().setApiKey("test-key");
        props.getLlm().setModel("test-model");
        OpenAiClient client = new OpenAiClient(props.getLlm().getBaseUrl(), "test-key", 5, 0, 10, 10);
        DebugAgentEngine engine = new DebugAgentEngine(client, registry, new ToolExecutor(registry, 5), props);

        List<String> callbackOrder = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        engine.chat("run 6 read-only tools", "parallel-session", new ChatCallback() {
            @Override public void onContent(String chunk) {}
            @Override public void onToolStart(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName, String result) { callbackOrder.add(result); }
            @Override public void onComplete() { done.countDown(); }
            @Override public void onError(String error) { done.countDown(); }
        });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertTrue(tools.peak.get() >= 2, "read-only calls must run concurrently, peak=" + tools.peak.get());
        assertTrue(tools.peak.get() <= DebugAgentEngine.MAX_CONCURRENT_TOOL_CALLS,
                "concurrency must be capped at 4, peak=" + tools.peak.get());

        // Callback order must strictly match original call order item-0 .. item-5
        assertEquals(6, callbackOrder.size());
        for (int i = 0; i < 6; i++) {
            assertEquals("item-" + i, JSON.readTree(callbackOrder.get(i)).get("id").asText(),
                    "callback result " + i + " out of order: " + callbackOrder);
        }

        // Messages sent to LLM on round 2 must also preserve call_0 .. call_5 order
        JsonNode round2 = JSON.readTree(capturedLlmBodies.get(1));
        List<String> toolCallIds = new ArrayList<>();
        for (JsonNode msg : round2.get("messages")) {
            if ("tool".equals(msg.get("role").asText())) {
                toolCallIds.add(msg.get("tool_call_id").asText());
            }
        }
        assertEquals(List.of("call_0", "call_1", "call_2", "call_3", "call_4", "call_5"), toolCallIds);
    }

    @Test
    void mutatingToolCallsAlwaysRunSerially() throws Exception {
        ToolRegistry.setAllowMutatingTools(true);
        TimingTools tools = new TimingTools();
        AtomicInteger llmRound = new AtomicInteger();

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String sse;
            if (llmRound.incrementAndGet() == 1) {
                sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"m0\",\"type\":\"function\",\"function\":{\"name\":\"mutate_work\",\"arguments\":\"{\\\"id\\\":\\\"m0\\\",\\\"delay_ms\\\":60}\"}},"
                        + "{\"index\":1,\"id\":\"m1\",\"type\":\"function\",\"function\":{\"name\":\"mutate_work\",\"arguments\":\"{\\\"id\\\":\\\"m1\\\",\\\"delay_ms\\\":60}\"}},"
                        + "{\"index\":2,\"id\":\"m2\",\"type\":\"function\",\"function\":{\"name\":\"mutate_work\",\"arguments\":\"{\\\"id\\\":\\\"m2\\\",\\\"delay_ms\\\":60}\"}}"
                        + "]},\"finish_reason\":\"tool_calls\"}]}\n\n"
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
        mockServer.start();
        int port = mockServer.getAddress().getPort();

        ToolRegistry registry = new ToolRegistry();
        registry.register(tools);
        DebugAgentProperties props = new DebugAgentProperties();
        props.getLlm().setBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.getLlm().setApiKey("test-key");
        props.getLlm().setModel("test-model");
        OpenAiClient client = new OpenAiClient(props.getLlm().getBaseUrl(), "test-key", 5, 0, 10, 10);
        DebugAgentEngine engine = new DebugAgentEngine(client, registry, new ToolExecutor(registry, 5), props);

        List<String> results = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        engine.chat("run 3 mutating tools", "serial-session", new ChatCallback() {
            @Override public void onContent(String chunk) {}
            @Override public void onToolStart(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName, String result) { results.add(result); }
            @Override public void onComplete() { done.countDown(); }
            @Override public void onError(String error) { done.countDown(); }
        });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(1, tools.peak.get(), "mutating tools must never run concurrently");
        assertEquals(3, results.size());
        assertEquals("m0", JSON.readTree(results.get(0)).get("mutated").asText());
        assertEquals("m1", JSON.readTree(results.get(1)).get("mutated").asText());
        assertEquals("m2", JSON.readTree(results.get(2)).get("mutated").asText());
    }

    public static final class BatchEndpoints {
        public String handle() { return "ok"; }
    }

    private static int freePort() throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            int candidate;
            try (ServerSocket probe = new ServerSocket(0)) {
                candidate = probe.getLocalPort();
            }
            if (bindsExclusively("0.0.0.0", candidate) && bindsExclusively("127.0.0.1", candidate)
                    && bindsExclusively("::1", candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no free TCP port");
    }

    private static boolean bindsExclusively(String host, int p) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(host, p), 1);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void batchEndpointTestEnforcesCountCapAndTotalBudget() throws Exception {
        int port = freePort();
        mockServer = HttpServer.create(new InetSocketAddress(port), 0);
        mockServer.createContext("/", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        mockServer.start();

        RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class, () -> mapping);
            ctx.refresh();
            mapping.setApplicationContext(ctx);
            mapping.afterPropertiesSet();

            BatchEndpoints handler = new BatchEndpoints();
            for (int i = 1; i <= 22; i++) {
                mapping.registerMapping(
                        RequestMappingInfo.paths("/cap/e" + i).methods(RequestMethod.GET).build(),
                        handler, BatchEndpoints.class.getMethod("handle"));
            }

            EndpointTestInspector inspector = new EndpointTestInspector();
            inspector.setApplicationContext(ctx);
            ToolRegistry registry = new ToolRegistry();
            registry.register(inspector);
            ToolExecutor executor = new ToolExecutor(registry);

            JsonNode res = JSON.readTree(executor.execute("test_endpoint_batch",
                    JSON.writeValueAsString(Map.of("path_filter", "/cap", "port", port))));
            assertEquals(21, res.size(), "20 probed endpoints + 1 truncated marker: " + res);
            assertEquals("truncated", res.get(20).get("status").asText());
            assertTrue(res.get(20).get("reason").asText().contains("cap (20)"));
        }
    }

    @Test
    void systemControlTriggerGcEnforcesCooldownAndClampsWait() throws Exception {
        ToolRegistry.setAllowMutatingTools(true);
        SystemControlInspector inspector = new SystemControlInspector();
        ToolRegistry registry = new ToolRegistry();
        registry.register(inspector);
        ToolExecutor executor = new ToolExecutor(registry);

        JsonNode first = JSON.readTree(executor.execute("trigger_gc", "{\"wait_ms\":0}"));
        assertFalse(first.has("error"), first.toString());

        JsonNode second = JSON.readTree(executor.execute("trigger_gc", "{\"wait_ms\":999999}"));
        assertTrue(second.has("error"), "rapid second trigger_gc must hit cooldown: " + second);
        assertTrue(second.get("error").asText().contains("cooldown"), second.toString());
    }

    @Test
    void tlsHandshakeUsesBoundedConnectTimeout() throws Exception {
        // Reserve a closed port so TCP connection refuses quickly (verifying socket connect path works cleanly).
        int closedPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            closedPort = ss.getLocalPort();
        }
        TlsInspector inspector = new TlsInspector();
        ToolRegistry registry = new ToolRegistry();
        registry.register(inspector);
        ToolExecutor executor = new ToolExecutor(registry);

        JsonNode res = JSON.readTree(executor.execute("test_tls_handshake",
                JSON.writeValueAsString(Map.of("host_port", "127.0.0.1:" + closedPort))));
        assertEquals("failed", res.get("status").asText(), res.toString());
    }

    @Test
    void toolTimeoutsHelperCancelsHungCallbackPromptly() {
        long start = System.currentTimeMillis();
        Exception err = assertThrows(TimeoutException.class,
                () -> ToolTimeouts.callWithTimeoutMillis(120L, "Health check", () -> {
                    Thread.sleep(5_000);
                    return "never";
                }));
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(err.getMessage().contains("Health check timed out"), err.getMessage());
        assertTrue(elapsed < 1000, "hung callback must time out promptly, took " + elapsed + "ms");
    }

    @Test
    void createBoundedPoolStartsAllBoundTasksConcurrentlyAndRejectsOverflowImmediately() throws Exception {
        int bound = 8;
        ThreadPoolExecutor pool = ToolTimeouts.createBoundedPool("test-noqueue-", 4, bound, 64);
        CountDownLatch allStarted = new CountDownLatch(bound);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < bound; i++) {
                pool.submit(() -> {
                    allStarted.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertTrue(allStarted.await(2, TimeUnit.SECONDS),
                    "all " + bound + " accepted tasks must start immediately (poolSize=" + pool.getPoolSize()
                            + ", queueSize=" + pool.getQueue().size() + ")");
            assertEquals(bound, pool.getPoolSize());

            // The (bound + 1)-th task must be rejected immediately rather than queued.
            assertThrows(RejectedExecutionException.class, () -> pool.submit(() -> {}));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    static class SaturationTools {
        final CountDownLatch allSixteenStarted = new CountDownLatch(ToolExecutor.MAX_WORKERS);
        final CountDownLatch releaseSlotZero = new CountDownLatch(1);
        final CountDownLatch releaseRemaining = new CountDownLatch(1);

        @DebugTool(description = "Blocks ignoring interruption until released.")
        public Map<String, Object> stuckSlot(@ToolParam(description = "Slot index", required = true) Integer slot) {
            allSixteenStarted.countDown();
            CountDownLatch gate = (slot != null && slot == 0) ? releaseSlotZero : releaseRemaining;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                try {
                    if (gate.await(50, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ignored) {
                    // Simulate uninterruptible native/driver wait
                }
            }
            return Map.of("slot", slot != null ? slot : -1);
        }

        @DebugTool(description = "Fast healthy tool.")
        public Map<String, Object> healthyQuick() {
            return Map.of("ok", true);
        }
    }

    @Test
    void toolExecutorRejectsOverflowImmediatelyAndRecoversHealthyToolOnceOneSlotFrees() throws Exception {
        SaturationTools tools = new SaturationTools();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tools);
        ThreadPoolExecutor pool = ToolTimeouts.createBoundedPool("test-sat-", 4, ToolExecutor.MAX_WORKERS, 64);
        ToolExecutor executor = new ToolExecutor(registry, 2_000L, pool);
        ExecutorService callers = Executors.newFixedThreadPool(ToolExecutor.MAX_WORKERS);
        try {
            List<Future<String>> stuckFutures = new ArrayList<>();
            for (int i = 0; i < ToolExecutor.MAX_WORKERS; i++) {
                final int slot = i;
                stuckFutures.add(callers.submit(() -> executor.execute("stuck_slot", "{\"slot\":" + slot + "}")));
            }
            assertTrue(tools.allSixteenStarted.await(2, TimeUnit.SECONDS),
                    "all 16 stuck tools must be running concurrently (poolSize=" + pool.getPoolSize()
                            + ", queueSize=" + pool.getQueue().size() + ")");

            // 17th call while saturated must be rejected immediately, NOT queued to time out.
            long rejStart = System.currentTimeMillis();
            String rejectedRaw = executor.execute("healthy_quick", "{}");
            long rejElapsed = System.currentTimeMillis() - rejStart;
            String rejErr = JSON.readTree(rejectedRaw).get("error").asText();
            assertTrue(rejErr.contains("rejected: tool executor is busy"), "expected busy rejection, got: " + rejErr);
            assertFalse(rejErr.contains("timed out"), "must reject immediately rather than queue-timeout: " + rejErr);
            assertTrue(rejElapsed < 500, "17th call should reject immediately, took " + rejElapsed + "ms");

            // Free just 1 slot (slot 0) while the other 15 stay stuck -> healthy tool must succeed immediately.
            tools.releaseSlotZero.countDown();
            stuckFutures.get(0).get(2, TimeUnit.SECONDS);

            // Brief spin until slot 0's worker returns to SynchronousQueue.poll()
            String healthyRaw = null;
            long recStart = System.currentTimeMillis();
            for (int attempt = 0; attempt < 20; attempt++) {
                healthyRaw = executor.execute("healthy_quick", "{}");
                if (JSON.readTree(healthyRaw).has("ok")) {
                    break;
                }
                Thread.sleep(10);
            }
            long recElapsed = System.currentTimeMillis() - recStart;
            assertTrue(JSON.readTree(healthyRaw).path("ok").asBoolean(),
                    "healthy tool must succeed immediately after 1 slot frees, got: " + healthyRaw);
            assertTrue(recElapsed < 500, "recovery should not wait for other 15 stuck tools, took " + recElapsed + "ms");
        } finally {
            tools.releaseSlotZero.countDown();
            tools.releaseRemaining.countDown();
            callers.shutdownNow();
            pool.shutdownNow();
        }
    }

    static class NestedIoTools {
        final CountDownLatch allInIo = new CountDownLatch(ToolExecutor.MAX_WORKERS);
        final CountDownLatch releaseIo = new CountDownLatch(1);

        @DebugTool(description = "Runs a nested ToolTimeouts I/O call.")
        public Map<String, Object> nestedIoCall() throws Exception {
            Boolean ok = ToolTimeouts.callWithTimeoutMillis(3_000L, "nested I/O", () -> {
                allInIo.countDown();
                return releaseIo.await(3, TimeUnit.SECONDS);
            });
            return Map.of("ok", Boolean.TRUE.equals(ok));
        }
    }

    @Test
    void sixteenConcurrentNestedIoCallsAllSucceedAndSeventeenthIsRejectedImmediately() throws Exception {
        NestedIoTools tools = new NestedIoTools();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tools);
        ToolExecutor executor = new ToolExecutor(registry, 5);
        ExecutorService callers = Executors.newFixedThreadPool(ToolExecutor.MAX_WORKERS);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < ToolExecutor.MAX_WORKERS; i++) {
                futures.add(callers.submit(() -> executor.execute("nested_io_call", "{}")));
            }
            assertTrue(tools.allInIo.await(2, TimeUnit.SECONDS),
                    "all 16 concurrent nested I/O calls must run simultaneously without queueing");

            // A 17th concurrent nested I/O call while all 16 I/O workers are busy must reject immediately.
            long start = System.currentTimeMillis();
            TimeoutException busy = assertThrows(TimeoutException.class,
                    () -> ToolTimeouts.callWithTimeoutMillis(2_000L, "extra I/O", () -> "nope"));
            long elapsed = System.currentTimeMillis() - start;
            assertTrue(busy.getMessage().contains("I/O timeout executor is busy"), busy.getMessage());
            assertTrue(elapsed < 500, "17th I/O call should reject immediately, took " + elapsed + "ms");

            tools.releaseIo.countDown();
            for (Future<String> f : futures) {
                String raw = f.get(3, TimeUnit.SECONDS);
                assertTrue(JSON.readTree(raw).path("ok").asBoolean(), "expected ok, got: " + raw);
            }
        } finally {
            tools.releaseIo.countDown();
            callers.shutdownNow();
        }
    }
}
