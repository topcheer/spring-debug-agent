package com.debugagent.tool;

import com.debugagent.inspector.CacheInspector;
import com.debugagent.inspector.JvmInspector;
import com.debugagent.inspector.SystemControlInspector;
import com.debugagent.inspector.WatchPointManager;
import com.debugagent.tool.annotation.DebugTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The mutating-tools gate (mirrors the Go reference's mutating_tools_test.go): default off,
 * hidden from the schema list, refused by the executor, opt-in via the static toggle.
 */
class MutatingToolsGateTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** One gated tool and one read-only tool sharing a counter, to prove what actually ran. */
    public static final class GateTools {
        int mutations;

        @DebugTool(mutating = true, description = "changes state")
        public String tweak() {
            mutations++;
            return "done";
        }

        @DebugTool(description = "reads state")
        public String peek() {
            return "peek";
        }
    }

    private final ToolRegistry registry = new ToolRegistry();
    private final GateTools tools = new GateTools();
    private final ToolExecutor executor = new ToolExecutor(registry);

    @BeforeEach
    void gateOffByDefault() {
        ToolRegistry.setAllowMutatingTools(false);
        registry.register(tools);
    }

    @AfterEach
    void resetGate() {
        ToolRegistry.setAllowMutatingTools(false);
    }

    static Set<String> names(ToolRegistry registry) {
        return registry.getAllToolDefinitions().stream()
                .map(def -> def.getFunction().getName())
                .collect(Collectors.toCollection(HashSet::new));
    }

    static String errorOf(String result) throws Exception {
        JsonNode node = JSON.readTree(result);
        return node.has("error") ? node.get("error").asText() : null;
    }

    @Test
    void mutatingFlagDefaultsToFalseOnTheAnnotation() throws Exception {
        Method readOnly = GateTools.class.getMethod("peek");
        Method mutating = GateTools.class.getMethod("tweak");
        assertFalse(readOnly.getAnnotation(DebugTool.class).mutating());
        assertTrue(mutating.getAnnotation(DebugTool.class).mutating());
        assertFalse(registry.getTool("peek").isMutating());
        assertTrue(registry.getTool("tweak").isMutating());
    }

    @Test
    void mutatingToolsAreHiddenAndRefusedByDefault() throws Exception {
        assertFalse(ToolRegistry.isAllowMutatingTools());

        Set<String> offered = names(registry);
        assertFalse(offered.contains("tweak"), "mutating tool is exposed to the LLM while the gate is off: " + offered);
        assertTrue(offered.contains("peek"), "read-only tool disappeared from schemas: " + offered);

        // Hidden, but still refused by name if something asks for it explicitly - and never run.
        assertEquals("tweak is " + ToolRegistry.MUTATING_DISABLED, errorOf(executor.execute("tweak", "{}")));
        assertTrue(errorOf(executor.execute("tweak", "{}" )).contains("disabled"));
        assertEquals(0, tools.mutations, "a refused mutating tool must not have run");

        // Read-only tools are untouched.
        assertEquals("\"peek\"", executor.execute("peek", "{}"));
        assertEquals(List.of("tweak"), registry.getHiddenToolDefinitions().stream()
                .map(def -> def.getFunction().getName()).toList());
    }

    @Test
    void optInExposesAndRunsMutatingTools() throws Exception {
        ToolRegistry.setAllowMutatingTools(true);

        assertTrue(names(registry).contains("tweak"));
        assertTrue(registry.getHiddenToolDefinitions().isEmpty());
        assertEquals(registry.toolCount(), registry.visibleToolCount());

        assertEquals("\"done\"", executor.execute("tweak", "{}"));
        assertEquals(1, tools.mutations);
    }

    @Test
    void realStateChangingToolsAreGatedByDefault() throws Exception {
        ToolRegistry real = new ToolRegistry();
        real.register(new WatchPointManager());
        real.register(new SystemControlInspector());
        real.register(new CacheInspector());
        real.register(new JvmInspector());
        ToolExecutor realExecutor = new ToolExecutor(real);

        // Marked mutating: watch points (bytecode retransformation), GC, heap dump, cache eviction.
        Set<String> marked = real.getMutatingToolNames();
        for (String tool : List.of("add_watch_point", "remove_watch_point", "add_field_watch_point",
                "trigger_gc", "dump_heap", "evict_cache")) {
            assertTrue(marked.contains(tool), tool + " must be marked mutating: " + marked);
        }
        for (String tool : List.of("get_gc_stats", "list_watch_points", "get_watch_results", "get_cache_stats")) {
            assertFalse(marked.contains(tool), tool + " is read-only and must stay available");
        }

        Set<String> offered = names(real);
        assertFalse(offered.contains("add_watch_point"), "watch point exposed while the gate is off: " + offered);
        assertFalse(offered.contains("trigger_gc"), "trigger_gc exposed while the gate is off: " + offered);
        assertTrue(offered.contains("get_gc_stats"));
        assertTrue(offered.contains("list_watch_points"));
        assertEquals(6, real.toolCount() - real.visibleToolCount(), "exactly the six mutating tools are hidden");

        // Refused by name without touching ByteBuddy / the heap / the cache.
        String refusal = errorOf(realExecutor.execute("add_watch_point",
                "{\"className\":\"java.lang.String\",\"methodName\":\"length\"}"));
        assertEquals("add_watch_point is " + ToolRegistry.MUTATING_DISABLED, refusal);
        assertTrue(errorOf(realExecutor.execute("trigger_gc", "{}")).contains("disabled"));
        assertTrue(errorOf(realExecutor.execute("evict_cache", "{\"cacheName\":\"orders\"}")).contains("disabled"));

        ToolRegistry.setAllowMutatingTools(true);
        assertTrue(names(real).containsAll(List.of("add_watch_point", "trigger_gc", "evict_cache")));
    }

    @Test
    void safeHttpMethodClassification() {
        for (String m : new String[]{null, "", "GET", "get", " Head ", "OPTIONS"}) {
            assertTrue(ToolRegistry.isSafeHttpMethod(m), "isSafeHttpMethod(" + m + ") = false, want true");
        }
        for (String m : new String[]{"POST", "put", "PATCH", "DELETE", "TRACE", "CONNECT"}) {
            assertFalse(ToolRegistry.isSafeHttpMethod(m), "isSafeHttpMethod(" + m + ") = true, want false");
        }
    }

    @Test
    void unknownToolIsStillAnUnknownTool() throws Exception {
        assertTrue(errorOf(executor.execute("no_such_tool", "{}")).startsWith("Unknown tool"));
    }
}
