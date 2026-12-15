package com.debugagent.javaagent;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The javaagent bootstrap applies the read-only gate from its config: whatever the previous
 * state of the JVM-wide toggles, the registry it hands to the engine and the HTTP server
 * honours the config. No HTTP server and no LLM is needed - the registry is the object both use.
 */
class StandaloneInspectorFactoryGateTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final StandaloneInspectorFactory factory = new StandaloneInspectorFactory(null, null);

    @BeforeEach
    @AfterEach
    void resetToggles() {
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    private static Set<String> names(ToolRegistry registry) {
        return registry.getAllToolDefinitions().stream()
                .map(def -> def.getFunction().getName())
                .collect(Collectors.toSet());
    }

    private static String errorOf(String result) throws Exception {
        JsonNode node = JSON.readTree(result);
        return node.has("error") ? node.get("error").asText() : null;
    }

    @Test
    void maxToolsPerRequestIsAppliedToTheRegistryTheFactoryBuilds() {
        ToolRegistry.setMaxToolsPerRequest(0);
        try {
            int all = factory.buildRegistry(AgentConfig.parse("")).visibleToolCount();
            ToolRegistry registry = factory.buildRegistry(AgentConfig.parse("max-tools-per-request=10"));
            assertEquals(10, registry.visibleToolCount(), "the first ten names of the one order");
            List<String> names = registry.getAllToolDefinitions().stream()
                    .map(def -> def.getFunction().getName()).toList();
            assertEquals(names.stream().sorted().toList(), names, "alphabetical");
            assertTrue(all > 10, "the unlimited registry has more: " + all);
            assertEquals(ToolRegistry.getMaxToolsPerRequest(), 10);
        } finally {
            ToolRegistry.setMaxToolsPerRequest(0);
        }
    }

    @Test
    void defaultConfigClosesTheGateHidesAndRefusesMutatingTools() throws Exception {
        ToolRegistry.setAllowMutatingTools(true); // e.g. an earlier opt-in: the config must win

        ToolRegistry registry = factory.buildRegistry(AgentConfig.parse(""));
        ToolExecutor executor = new ToolExecutor(registry);

        assertFalse(ToolRegistry.isAllowMutatingTools());
        Set<String> offered = names(registry);
        // JVM-only inspectors are always registered, so these exist in every mode.
        assertFalse(offered.contains("add_watch_point"), "watch point exposed: " + offered);
        assertFalse(offered.contains("remove_watch_point"), "watch point exposed: " + offered);
        assertFalse(offered.contains("trigger_gc"), "GC trigger exposed: " + offered);
        assertTrue(offered.contains("get_gc_stats"), "read-only tools must stay: " + offered);
        assertTrue(offered.contains("get_watch_points"), "read-only tools must stay (M10: the merged name): " + offered);
        assertEquals(Set.of("add_watch_point", "remove_watch_point", "add_field_watch_point",
                "trigger_gc", "dump_heap", "invoke_mbean_operation"), registry.getMutatingToolNames());
        assertEquals(6, registry.toolCount() - registry.visibleToolCount(), "exactly the mutating tools are hidden");

        assertEquals("add_watch_point is " + ToolRegistry.MUTATING_DISABLED,
                errorOf(executor.execute("add_watch_point",
                        "{\"className\":\"java.lang.String\",\"methodName\":\"length\"}")));
        assertTrue(errorOf(executor.execute("trigger_gc", "{}")).contains("disabled"));
        assertTrue(errorOf(executor.execute("dump_heap", "{}")).contains("disabled"),
                "a heap dump must not be written while the gate is off");
        assertTrue(errorOf(executor.execute("invoke_mbean_operation", "{}")).contains("disabled"),
                "an MBean operation must not run while the gate is off");
    }

    @Test
    void optInConfigOpensTheGate() throws Exception {
        ToolRegistry registry = factory.buildRegistry(AgentConfig.parse("allow-mutating-tools=true"));

        assertTrue(ToolRegistry.isAllowMutatingTools());
        Set<String> offered = names(registry);
        assertTrue(offered.contains("add_watch_point"), offered.toString());
        assertTrue(offered.contains("trigger_gc"), offered.toString());
        assertTrue(registry.getHiddenToolDefinitions().isEmpty());
        assertEquals(registry.toolCount(), registry.visibleToolCount());
        // No longer refused: the tool itself runs and reports on this JVM.
        String result = new ToolExecutor(registry).execute("trigger_gc", "{}");
        assertFalse(result.contains("disabled"), result);
        assertTrue(result.contains("freedMB"), result);
    }

    @Test
    void allowlistFromTheConfigIsAppliedAndAClearedOneStaysEmpty() {
        // Agent args are comma-tokenised: a host list uses ';' there, normalised to one entry per host.
        factory.buildRegistry(AgentConfig.parse("endpoint-allowed-hosts=Staging.Example.COM; 10.0.0.5"));
        assertEquals(Set.of("staging.example.com", "10.0.0.5"), ToolRegistry.getEndpointAllowedHosts());
        assertTrue(ToolRegistry.isEndpointTargetAllowed("http://staging.example.com"));
        assertTrue(ToolRegistry.isEndpointTargetAllowed("http://10.0.0.5"));
        assertFalse(ToolRegistry.isEndpointTargetAllowed("http://staging.example.com.evil.example"));
        assertFalse(ToolRegistry.isEndpointTargetAllowed("http://10.0.0.6"));

        // A config without an allowlist resets a previously applied one (loopback only).
        factory.buildRegistry(AgentConfig.parse(""));
        assertEquals(Set.of(), ToolRegistry.getEndpointAllowedHosts());
        assertFalse(ToolRegistry.isEndpointTargetAllowed("http://staging.example.com"));
        assertTrue(ToolRegistry.isEndpointTargetAllowed("http://127.0.0.1:8080"));
        assertFalse(ToolRegistry.isEndpointTargetAllowed("http://example.com"));
    }

    @Test
    void bootstrapWithoutSpringMvcRegistersNoEndpointToolsAndStillWorks() {
        // This module's test classpath has no Spring MVC, exactly like a non-web host app.
        ToolRegistry registry = factory.buildRegistry(AgentConfig.parse("allow-mutating-tools=true"));
        assertFalse(names(registry).contains("test_endpoint"), "endpoint tools need Spring MVC");
        assertTrue(registry.toolCount() > 0);
    }
}
