package com.debugagent.autoconfigure;

import com.debugagent.inspector.*;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The embedded auto-configuration applies {@code allow-mutating-tools} and
 * {@code endpoint-allowed-hosts} from its properties before anything reads the registry. No
 * Spring context boot and no LLM call here (the real context is covered by
 * {@link DebugAgentAutoConfigurationContextTest}).
 */
class DebugAgentAutoConfigurationGateTest {

    private Function<String, String> savedEnv;

    @BeforeEach
    void isolate() {
        savedEnv = DebugAgentProperties.envReader;
        DebugAgentProperties.envReader = key -> null;
        ToolRegistry.setAllowMutatingTools(true); // must be overridden by the config under test
        ToolRegistry.resetEndpointAllowedHosts();
    }

    @AfterEach
    void restore() {
        DebugAgentProperties.envReader = savedEnv;
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    private static Set<String> names(ToolRegistry registry) {
        return registry.getAllToolDefinitions().stream()
                .map(def -> def.getFunction().getName())
                .collect(Collectors.toSet());
    }

    private static ToolRegistry registryFor(DebugAgentAutoConfiguration auto, DebugAgentProperties props) {
        return auto.toolRegistry(new StaticApplicationContext(), props,
                new JvmInspector(), new SpringInspector(), new WatchPointManager(),
                new EnvironmentInspector(), new ClassloadingInspector(), new SystemControlInspector(),
                new MBeanInspector(), new CompilationInspector(), new EventInspector(),
                new BeanGraphInspector());
    }

    @Test
    void gateIsAppliedFromProperties_defaultOff() {
        ToolRegistry registry = registryFor(new DebugAgentAutoConfiguration(), new DebugAgentProperties());

        assertFalse(ToolRegistry.isAllowMutatingTools(), "config with allow-mutating-tools unset left the gate open");
        Set<String> offered = names(registry);
        assertFalse(offered.contains("add_watch_point"), "mutating tool exposed: " + offered);
        assertFalse(offered.contains("trigger_gc"), "mutating tool exposed: " + offered);
        assertTrue(offered.contains("get_gc_stats"));
        assertTrue(offered.contains("get_watch_points"), "the merged watch point tool: " + offered);

        String refusal = new ToolExecutor(registry).execute("trigger_gc", "{}");
        assertTrue(refusal.contains("disabled"), refusal);
        assertEquals(Set.of(), ToolRegistry.getEndpointAllowedHosts());
    }

    @Test
    void gateIsAppliedFromProperties_optIn() {
        DebugAgentProperties props = new DebugAgentProperties();
        props.setAllowMutatingTools(true);
        props.setEndpointAllowedHosts("Canary.Example.COM, 10.0.0.5");
        ToolRegistry registry = registryFor(new DebugAgentAutoConfiguration(), props);

        assertTrue(ToolRegistry.isAllowMutatingTools(), "config with allow-mutating-tools=true did not open the gate");
        Set<String> offered = names(registry);
        assertTrue(offered.contains("add_watch_point"), offered.toString());
        assertTrue(offered.contains("trigger_gc"), offered.toString());
        assertEquals(Set.of("canary.example.com", "10.0.0.5"), ToolRegistry.getEndpointAllowedHosts());
    }

    @Test
    void environmentVariableFallbackIsAppliedToo() {
        DebugAgentProperties.envReader = key -> "DEBUG_AGENT_ALLOW_MUTATING_TOOLS".equals(key) ? "true" : null;
        registryFor(new DebugAgentAutoConfiguration(), new DebugAgentProperties());
        assertTrue(ToolRegistry.isAllowMutatingTools());
    }
}
