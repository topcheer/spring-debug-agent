package com.debugagent.autoconfigure;

import com.debugagent.inspector.RequestCaptureFilter;
import com.debugagent.metrics.MetricRecorder;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real embedded path: a Spring context boots {@link DebugAgentAutoConfiguration}, binds
 * {@code debug-agent.*} (property and env forms) and the registry the LLM request is built from
 * reflects the read-only gate. No LLM call is made.
 */
class DebugAgentAutoConfigurationContextTest {

    private Function<String, String> savedEnv;

    @BeforeEach
    void isolate() {
        savedEnv = DebugAgentProperties.envReader;
        DebugAgentProperties.envReader = key -> null;
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    @AfterEach
    void restore() {
        DebugAgentProperties.envReader = savedEnv;
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    private static ApplicationContextRunner runner(String... properties) {
        return new ApplicationContextRunner()
                .withPropertyValues(properties)
                .withUserConfiguration(DebugAgentAutoConfiguration.class);
    }

    /** The host app's part of the embedded contract: the capture filter registered as a bean. */
    @Configuration
    static class HostFilterConfiguration {
        @Bean
        RequestCaptureFilter requestCaptureFilter() {
            return new RequestCaptureFilter();
        }
    }

    private static ApplicationContextRunner runnerWithCaptureFilter(String... properties) {
        return new ApplicationContextRunner()
                .withPropertyValues(properties)
                .withUserConfiguration(DebugAgentAutoConfiguration.class, HostFilterConfiguration.class);
    }

    /** Adds the variable where Spring Boot puts the real one: below application properties. */
    private static ApplicationContextRunner withEnvironmentVariable(String name, String value) {
        return new ApplicationContextRunner().withInitializer(context -> {
            SystemEnvironmentPropertySource source = new SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(name, value));
            context.getEnvironment().getPropertySources().addLast(source);
        }).withUserConfiguration(DebugAgentAutoConfiguration.class);
    }

    private static Set<String> names(ToolRegistry registry) {
        return registry.getAllToolDefinitions().stream()
                .map(def -> def.getFunction().getName())
                .collect(Collectors.toSet());
    }

    @Test
    void realContextOffersOnlyReadOnlyToolsByDefault() {
        runner("debug-agent.llm.api-key=llm-test-key").run(context -> {
            assertNull(context.getStartupFailure());

            ToolRegistry registry = context.getBean(ToolRegistry.class);
            assertFalse(ToolRegistry.isAllowMutatingTools());

            Set<String> offered = names(registry);
            for (String gated : new String[]{"add_watch_point", "remove_watch_point", "trigger_gc",
                    "dump_heap", "evict_cache", "invoke_bean_method", "invoke_mbean_operation", "invalidate_session"}) {
                assertFalse(offered.contains(gated), gated + " offered to the LLM by default: " + offered);
            }
            for (String readOnly : new String[]{"test_endpoint", "get_gc_stats", "get_watch_points",
                    "get_cache", "get_web"}) {
                assertTrue(offered.contains(readOnly), "read-only tool missing: " + offered);
            }
            // 3 watch points + GC + heap dump + cache eviction + bean invoke + MBean invoke + session invalidate
            // (test_cassandra_query needs the Cassandra driver, which is not on this classpath).
            assertEquals(10, registry.toolCount() - registry.visibleToolCount(),
                    "exactly the ten mutating tools of this classpath are hidden (set_log_level since M10)");

            // Asked for by name anyway: refused, and the refusal names the tool.
            String refusal = context.getBean(ToolExecutor.class)
                    .execute("add_watch_point", "{\"className\":\"java.lang.String\",\"methodName\":\"length\"}");
            assertTrue(refusal.contains("add_watch_point is disabled"), refusal);
            assertEquals(Set.of(), ToolRegistry.getEndpointAllowedHosts());
        });
    }

    @Test
    void realContextExposesTheIncidentTriageTools() {
        runner("debug-agent.llm.api-key=llm-test-key").run(context -> {
            assertNull(context.getStartupFailure());

            ToolRegistry registry = context.getBean(ToolRegistry.class);
            Set<String> offered = names(registry);
            for (String tool : new String[]{"get_resource_limits", "get_web", "get_requests"}) {
                assertTrue(offered.contains(tool), tool + " missing from the embedded registry: " + offered);
            }

            // Callable through the executor the engine uses: results, not {"error": ...}.
            ToolExecutor executor = context.getBean(ToolExecutor.class);
            String limits = executor.execute("get_resource_limits", "{}");
            assertFalse(limits.contains("\"error\""), limits);
            assertTrue(limits.contains("\"platform\"") && limits.contains("\"cpu\"") && limits.contains("\"memory\""), limits);
            String tcp = executor.execute("get_resource_limits", "{\"view\":\"tcp_states\",\"limit\":2}");
            assertFalse(tcp.contains("\"error\""), tcp);
            assertTrue(tcp.contains("\"by_state\"") && tcp.contains("\"top_remote_endpoints\""), tcp);
            String active = executor.execute("get_requests", "{\"view\":\"active\"}");
            assertFalse(active.contains("\"error\""), active);
            assertTrue(active.contains("\"total\"") && active.contains("\"tracking_hint\""), active);
        });
    }

    @Test
    void realContextTracksAnInFlightRequestThroughTheExecutorUntilItEnds() {
        runnerWithCaptureFilter("debug-agent.llm.api-key=llm-test-key").run(context -> {
            assertNull(context.getStartupFailure());
            // The host registered the filter; the inspector's in-flight table is the filter's own.
            assertTrue(context.containsBean("requestCaptureFilter"), "host filter bean missing from the context");

            ToolExecutor executor = context.getBean(ToolExecutor.class);
            ObjectMapper json = new ObjectMapper();

            RequestCaptureFilter.RequestEnd end = RequestCaptureFilter.beginRequest("GET", "/ctx-inflight", "test-client");
            try {
                JsonNode inFlight = json.readTree(executor.execute("get_requests", "{\"view\":\"active\"}"));
                assertFalse(inFlight.has("error"), inFlight.toString());
                assertEquals(1, inFlight.get("total").asInt(), inFlight.toString());
                JsonNode request = inFlight.get("requests").get(0);
                assertEquals("GET", request.get("method").asText(), request.toString());
                assertEquals("/ctx-inflight", request.get("path").asText(), request.toString());
                assertEquals("test-client", request.get("client").asText(), request.toString());
                assertTrue(request.get("age_ms").asDouble() >= 0 && request.has("started_at"), request.toString());
            } finally {
                end.end(200);
            }

            JsonNode finished = json.readTree(executor.execute("get_requests", "{\"view\":\"active\"}"));
            assertEquals(0, finished.get("total").asInt(), "ended request still in flight: " + finished);
            assertEquals(0, finished.get("requests").size(), finished.toString());
        });
    }

    // ==================== Flight recorder lifecycle (embedded mode) ====================

    private static void detachRecorder() {
        MetricRecorder recorder = MetricRecorder.getInstance();
        recorder.stop(); // started = false: the next context decides, whatever an earlier test left behind
        recorder.clear();
        recorder.resetClock();
        recorder.resetCollector();
    }

    @Test
    void realContextStartsTheFlightRecorderAndStopsItOnClose() throws Exception {
        detachRecorder();
        MetricRecorder recorder = MetricRecorder.getInstance();
        runner("debug-agent.llm.api-key=llm-test-key", "debug-agent.metrics-interval-seconds=3600").run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.containsBean("metricSamplerLifecycle"), "the lifecycle bean is part of the auto-configuration");
            assertTrue(recorder.isStarted(), "the context must start the recorder");
            assertEquals(3600, recorder.intervalSeconds(), "the bound property reaches the recorder");
            assertTrue(recorder.sampleCount() >= 1, "the first sample is taken when the context starts");

            assertTrue(names(context.getBean(ToolRegistry.class)).contains("get_metrics"));
            assertFalse(names(context.getBean(ToolRegistry.class)).contains("get_metric_history"), "a slice of get_metrics now");
            assertFalse(names(context.getBean(ToolRegistry.class)).contains("get_metric_trends"), "a slice of get_metrics now");
            ToolExecutor executor = context.getBean(ToolExecutor.class);
            ObjectMapper json = new ObjectMapper();
            JsonNode trends = json.readTree(executor.execute("get_metrics", "{\"view\":\"trends\"}"));
            assertEquals("trends", trends.get("view").asText(), trends.toString());
            assertFalse(trends.has("error"), trends.toString());
            assertTrue(trends.get("total_samples").asInt() >= 1, trends.toString());
            assertTrue(trends.get("trends").size() >= 3, "heap, threads and classes are always measurable: " + trends);
            JsonNode history = json.readTree(executor.execute("get_metrics",
                    "{\"view\":\"history\",\"metric\":\"heap_used_bytes\"}"));
            assertEquals("history", history.get("view").asText(), history.toString());
            assertFalse(history.has("error"), history.toString());
            assertTrue(history.get("available").asBoolean(), history.toString());
            assertTrue(history.get("points").size() >= 1, history.toString());
        });
        assertFalse(recorder.isStarted(), "closing the context must stop the recorder");
    }

    @Test
    void metricsIntervalBindsFromTheEnvironmentVariableAndZeroDisablesTheTools() {
        detachRecorder();
        MetricRecorder recorder = MetricRecorder.getInstance();
        withEnvironmentVariable("DEBUG_AGENT_METRICS_INTERVAL_SECONDS", "0").run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(recorder.isStarted(), "a disabled recorder is still started (explicitly)");
            assertFalse(recorder.isSampling(), "no sampler loop while disabled");
            assertEquals(0, recorder.intervalSeconds(), "DEBUG_AGENT_METRICS_INTERVAL_SECONDS binds like the other settings");

            String history = context.getBean(ToolExecutor.class)
                    .execute("get_metrics", "{\"view\":\"history\",\"metric\":\"heap_used_bytes\"}");
            assertTrue(history.contains("metric history is disabled: DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0"), history);
            String trends = context.getBean(ToolExecutor.class).execute("get_metrics", "{\"view\":\"trends\"}");
            assertTrue(trends.contains("metric history is disabled: DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0"), trends);
        });
        assertFalse(recorder.isStarted());
    }

    @Test
    void propertyOptInReachesTheRegistryThroughSpringBinding() {
        runner("debug-agent.allow-mutating-tools=true",
                "debug-agent.endpoint-allowed-hosts=a.example.com, b.example.com").run(context -> {
            assertNull(context.getStartupFailure());

            assertTrue(ToolRegistry.isAllowMutatingTools());
            Set<String> offered = names(context.getBean(ToolRegistry.class));
            assertTrue(offered.contains("add_watch_point"), offered.toString());
            assertTrue(offered.contains("trigger_gc"), offered.toString());
            assertEquals(Set.of("a.example.com", "b.example.com"), ToolRegistry.getEndpointAllowedHosts());
        });
    }

    @Test
    void environmentVariableOptInReachesTheRegistry() {
        withEnvironmentVariable("DEBUG_AGENT_ALLOW_MUTATING_TOOLS", "true").run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(ToolRegistry.isAllowMutatingTools(),
                    "DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true must open the gate in a real context");
            assertTrue(names(context.getBean(ToolRegistry.class)).contains("add_watch_point"));
        });
    }

    @Test
    void explicitPropertyBeatsTheEnvironmentVariable() {
        withEnvironmentVariable("DEBUG_AGENT_ALLOW_MUTATING_TOOLS", "true").run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(ToolRegistry.isAllowMutatingTools());
        });

        withEnvironmentVariable("DEBUG_AGENT_ALLOW_MUTATING_TOOLS", "true")
                .withPropertyValues("debug-agent.allow-mutating-tools=false")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertFalse(ToolRegistry.isAllowMutatingTools(),
                            "debug-agent.allow-mutating-tools=false must win over the env var");
                });
    }
}
