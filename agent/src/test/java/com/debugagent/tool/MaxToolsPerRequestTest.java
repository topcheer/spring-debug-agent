package com.debugagent.tool;

import com.debugagent.tool.annotation.DebugTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10-S2b: {@code debug-agent.llm.max-tools-per-request}. The definitions offered to the model are the
 * alphabetical prefix of the visible tools; a tool outside the limit still runs when called by name and its
 * answer says so; the counts are reported for the start-up log, the health check and get_runtime_info.
 */
class MaxToolsPerRequestTest {

    public static final class SortedTools {
        @DebugTool(description = "alpha")
        public java.util.Map<String, Object> alpha() { return java.util.Map.of("value", "a"); }

        @DebugTool(mutating = true, description = "beta")
        public java.util.Map<String, Object> beta() { return java.util.Map.of("value", "b"); }

        @DebugTool(description = "gamma")
        public java.util.Map<String, Object> gamma() { return java.util.Map.of("value", "c"); }

        @DebugTool(description = "delta")
        public String delta() { return "plain string, not a map"; }
    }

    private final ToolRegistry registry = new ToolRegistry();
    private final ToolExecutor executor = new ToolExecutor(registry);
    private static final ObjectMapper JSON = new ObjectMapper();

    MaxToolsPerRequestTest() {
        registry.register(new SortedTools());
    }

    private static List<String> names(ToolRegistry registry) {
        return registry.getAllToolDefinitions().stream().map(d -> d.getFunction().getName()).toList();
    }

    @AfterEach
    void reset() {
        ToolRegistry.setMaxToolsPerRequest(0);
        ToolRegistry.setAllowMutatingTools(false);
    }

    @Test
    void zeroOffersEveryVisibleToolAndMoreThanRegisteredChangesNothing() {
        ToolRegistry.setMaxToolsPerRequest(0);
        assertEquals(List.of("alpha", "delta", "gamma"), names(registry));
        ToolRegistry.setMaxToolsPerRequest(100);
        assertEquals(List.of("alpha", "delta", "gamma"), names(registry), "a limit above the count is no limit");
        ToolRegistry.setMaxToolsPerRequest(-5);
        assertEquals(3, registry.visibleToolCount(), "a negative value means no limit");
        assertEquals(0, ToolRegistry.getMaxToolsPerRequest());
    }

    @Test
    void theLimitTakesTheAlphabeticalPrefixOfOneSharedOrder() {
        ToolRegistry.setMaxToolsPerRequest(2);
        assertEquals(List.of("alpha", "delta"), names(registry), "read-only tools, alphabetical prefix");
        assertTrue(registry.isOffered("alpha"));
        assertFalse(registry.isOffered("gamma"), "registered and visible, but outside the limit");
        ToolRegistry.Offering offering = ToolRegistry.lastOffering();
        assertEquals(4, offering.registered());
        assertEquals(2, offering.offered());
        assertEquals(1, offering.notOffered(), "gamma only: the mutating tool is hidden by its own gate");
        assertEquals(2, offering.maxToolsPerRequest());

        // The mutating tool sits in the same order once its gate is open; it has no privilege either way.
        ToolRegistry.setAllowMutatingTools(true);
        assertEquals(List.of("alpha", "beta"), names(registry), "the gate's tool is part of the one order");
        assertEquals(2, ToolRegistry.lastOffering().notOffered());
        ToolRegistry.setAllowMutatingTools(false);
        assertEquals(List.of("alpha", "delta"), names(registry), "the cache follows the gate and the limit");
        ToolRegistry.setMaxToolsPerRequest(1);
        assertEquals(List.of("alpha"), names(registry), "the cache follows a new limit");
    }

    @Test
    void aToolOutsideTheLimitStillRunsAndItsAnswerSaysSo() throws Exception {
        ToolRegistry.setMaxToolsPerRequest(1);
        JsonNode offered = JSON.readTree(executor.execute("alpha", "{}"));
        assertNull(offered.get("note"), "an offered tool's answer is unchanged: " + offered);

        JsonNode hidden = JSON.readTree(executor.execute("gamma", "{}"));
        assertEquals("c", hidden.get("value").asText(), "the tool ran");
        assertEquals(ToolRegistry.notOfferedNote(), hidden.get("note").asText());
        assertTrue(hidden.get("note").asText().endsWith("max-tools-per-request=1)"), hidden.toString());

        // A result that is not an object cannot carry a note; it is returned as it is.
        assertEquals("\"plain string, not a map\"", executor.execute("delta", "{}"));

        // The limit is not a permission: the mutating gate still refuses on its own.
        assertEquals("{\"error\":\"beta is " + ToolRegistry.MUTATING_DISABLED + "\"}", executor.execute("beta", "{}"));
    }
}
