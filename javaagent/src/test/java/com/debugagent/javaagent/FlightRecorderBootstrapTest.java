package com.debugagent.javaagent;

import com.debugagent.metrics.MetricRecorder;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The attached mode starts the flight recorder the way {@code JavaAgentBootstrap.premain} does
 * (the same reflective call, here in the test JVM), and the registry the launcher builds reads
 * that very recorder: the class lives in the un-relocated {@code com.debugagent.metrics}
 * package, so it is shared between the system class loader of premain and the agent's
 * child-first class loader instead of being duplicated per loader.
 */
class FlightRecorderBootstrapTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final MetricRecorder recorder = MetricRecorder.getInstance();

    @AfterEach
    void leaveStartedStateBehind() {
        recorder.stop();
        recorder.clear();
        recorder.resetCollector();
        recorder.resetClock();
    }

    private static String call(ToolRegistry registry, String tool, String args) throws Exception {
        return new ToolExecutor(registry).execute(tool, args);
    }

    @Test
    void theRecorderClassIsTheOneTheSystemClassLoaderLoads() throws ClassNotFoundException {
        // premain can only reach the recorder through the system class loader (the agent JAR is on its class path).
        Class<?> fromSystem = Class.forName("com.debugagent.metrics.MetricRecorder", true, ClassLoader.getSystemClassLoader());
        assertSame(MetricRecorder.class, fromSystem, "the recorder must have one identity across the agent's loaders");
    }

    @Test
    void premainStartIsImmediateIdempotentAndReadByTheLauncherTools() throws Exception {
        recorder.stop();
        recorder.clear();
        recorder.resetCollector();

        JavaAgentBootstrap.startFlightRecorder(3600);
        JavaAgentBootstrap.startFlightRecorder(1); // ignored: the first start wins

        assertTrue(recorder.isStarted());
        assertTrue(recorder.isSampling(), "a sampler loop is alive from premain on");
        assertEquals(3600, recorder.intervalSeconds());
        assertEquals(1, recorder.sampleCount(), "the first sample is taken at premain, before any tool ran");
        assertNotNull(recorder.snapshot().samples().get(0).heapUsedBytes);

        // The launcher's own start (safety net for callers without the bootstrap) changes nothing.
        new StandaloneInspectorFactory(null, null).buildEngine(AgentConfig.parse("metrics-interval-seconds=1"));
        assertEquals(3600, recorder.intervalSeconds(), "first start wins over the launcher's start");
        assertEquals(1, recorder.sampleCount(), "no restart, no second loop");

        ToolRegistry registry = new StandaloneInspectorFactory(null, null).buildRegistry(AgentConfig.parse(""));
        JsonNode trends = JSON.readTree(call(registry, "get_metrics", "{\"view\":\"trends\"}"));
        assertFalse(trends.has("error"), trends.toString());
        assertEquals("trends", trends.get("view").asText(), "M10: the trends are a view of get_metrics: " + trends);
        assertEquals(1, trends.get("total_samples").asInt(), "the tools read the premain buffer: " + trends);
        assertEquals(3600, trends.get("sampling_interval_seconds").asInt());
        JsonNode history = JSON.readTree(call(registry, "get_metrics",
                "{\"view\":\"history\",\"metric\":\"heap_used_bytes\"}"));
        assertEquals("history", history.get("view").asText(), "M10: the history is a view of get_metrics: " + history);
        assertTrue(history.get("available").asBoolean(), history.toString());
        assertEquals(1, history.get("points").size(), history.toString());
        // The launcher does not wrap the host's filter chain: request metrics are unavailable, never a flat zero.
        StringBuilder unavailable = new StringBuilder();
        trends.get("unavailable_metrics").forEach(n -> unavailable.append(n.asText()).append(' '));
        for (String name : new String[]{"active_requests", "request_rate", "request_latency_ms", "response_5xx_rate"}) {
            assertTrue(unavailable.toString().contains(name), "unavailable_metrics = " + unavailable + ", want " + name);
        }
    }

    @Test
    void premainStartWithZeroDisablesTheRecorderAndBothToolsSaySo() throws Exception {
        recorder.stop();
        recorder.clear();

        String stderr = captureStderr(() -> JavaAgentBootstrap.startFlightRecorder(0));

        assertTrue(recorder.isStarted(), "disabled is a decision, not 'not started': tools must not start it lazily");
        assertFalse(recorder.isSampling());
        assertEquals(0, recorder.intervalSeconds());
        assertTrue(stderr.contains("Flight recorder started (disabled"), stderr);

        ToolRegistry registry = new StandaloneInspectorFactory(null, null).buildRegistry(AgentConfig.parse(""));
        for (String view : new String[]{"trends", "history"}) {
            JsonNode res = JSON.readTree(call(registry, "get_metrics", "history".equals(view)
                    ? "{\"view\":\"history\",\"metric\":\"heap_used_bytes\"}" : "{\"view\":\"trends\"}"));
            assertEquals("metric history is disabled: DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0",
                    res.get("error").asText(), view);
        }
    }

    @Test
    void agentConfigResolvesTheIntervalFromArgsAndPropertiesWithTheDefaultOfTen() {
        try {
            assertEquals(10, AgentConfig.parse("").getMetricsIntervalSeconds(), "default 10 s");
            assertEquals(5, AgentConfig.parse("metrics-interval-seconds=5").getMetricsIntervalSeconds());
            assertEquals(0, AgentConfig.parse("metrics-interval-seconds=0").getMetricsIntervalSeconds());
            assertEquals(10, AgentConfig.parse("metrics-interval-seconds=soon").getMetricsIntervalSeconds(),
                    "an unparsable arg keeps the default");
            // -Ddebug-agent.metrics-interval-seconds follows the same resolution as max-sessions and the other settings.
            System.setProperty("debug-agent.metrics-interval-seconds", "30");
            assertEquals(30, AgentConfig.parse("").getMetricsIntervalSeconds(), "-D form");
        } finally {
            System.clearProperty("debug-agent.metrics-interval-seconds");
        }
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
