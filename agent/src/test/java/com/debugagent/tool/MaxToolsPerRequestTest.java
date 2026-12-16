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

    public static final class HugeTools {
        @DebugTool(description = "huge")
        public java.util.List<java.util.Map<String, Object>> huge() {
            java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
            for (int i = 0; i < 600; i++) {
                out.add(java.util.Map.of("name", "thread-" + i, "stack", "x".repeat(400)));
            }
            return out;
        }

        @DebugTool(description = "huge with message")
        public java.util.Map<String, Object> hugeWithMessage() {
            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("message", "the window had no samples");
            for (int i = 0; i < 600; i++) {
                out.put("thread" + i, "x".repeat(400));
            }
            return out;
        }
    }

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
    void aTrimmedResultKeepsTheNoteAndTheTopLevelMessage() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new HugeTools());
        ToolRegistry.setMaxToolsPerRequest(1);          // huge_with_message is outside the limit
        int budget = 4000;
        ToolExecutor executor = new ToolExecutor(registry, 30, budget);

        String trimmed = executor.execute("huge_with_message", "{}");
        JsonNode node = JSON.readTree(trimmed);
        assertEquals("result too large", node.get("error").asText(), trimmed);
        assertEquals(ToolRegistry.notOfferedNote(), node.get("note").asText(), "the note survives the trimming: " + trimmed);
        assertEquals("the window had no samples", node.get("message").asText(), trimmed);
        assertTrue(trimmed.length() <= budget, "still within the budget: " + trimmed.length());
        assertTrue(node.get("preview").asText().length() < 4000, "the content itself is only in the preview head");
    }

    @Test
    void aMergedToolBeyondTheLimitKeepsTheNoteOnItsViewsAnswer() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new HugeTools());
        registry.register(new SortedTools());           // alpha is the first name: get_huge is beyond the limit
        java.util.LinkedHashMap<String, String> views = new java.util.LinkedHashMap<>();
        views.put("map", "huge_with_message");
        views.put("array", "huge");
        registry.applyMerges(List.of(new MergedTools.Group("get_huge", "huge things.", views)));

        ToolRegistry.setMaxToolsPerRequest(1);          // offered: the first name only (get_huge is after huge)
        registry.getAllToolDefinitions();
        assertTrue(!registry.isOffered("get_huge"), "get_huge must be beyond the limit for this test");
        String trimmed = new ToolExecutor(registry, 30, 4000).execute("get_huge", "{}");
        JsonNode node = JSON.readTree(trimmed);
        assertEquals("map", node.get("view").asText(), trimmed);
        assertEquals("result too large", node.get("error").asText(), trimmed);
        assertEquals(ToolRegistry.notOfferedNote(), node.get("note").asText(), trimmed);
        assertEquals("the window had no samples", node.get("message").asText(), trimmed);

        // a view that answers with an array cannot carry the note on the array; the trimmed object has it
        ToolRegistry arrays = new ToolRegistry();
        arrays.register(new HugeTools());
        arrays.register(new SortedTools());
        arrays.applyMerges(List.of(new MergedTools.Group("get_zz_huge", "huge arrays.",
                new java.util.LinkedHashMap<>(java.util.Map.of("array", "huge")))));
        arrays.getAllToolDefinitions();
        assertTrue(!arrays.isOffered("get_zz_huge"), "beyond the limit");
        String arrayTrimmed = new ToolExecutor(arrays, 30, 4000).execute("get_zz_huge", "{}");
        JsonNode arrayNode = JSON.readTree(arrayTrimmed);
        assertEquals("array", arrayNode.get("view").asText(), arrayTrimmed);
        assertEquals(ToolRegistry.notOfferedNote(), arrayNode.get("note").asText(), arrayTrimmed);
        assertTrue(arrayNode.has("result"), "the array sits under result: " + arrayTrimmed.substring(0, 120));
        assertTrue(arrayNode.has("truncated") || arrayNode.has("items_truncated")
                        || "result too large".equals(arrayNode.path("error").asText()),
                "trimmed, one way or the other; keys: " + arrayNode.fieldNames() + " " + arrayTrimmed.substring(0, 120));
        assertTrue(arrayTrimmed.length() <= 4000, "within the budget: " + arrayTrimmed.length());
    }

    @Test
    void theStartUpLineCountsTheVisibleToolsAndSaysWhatTheGateHid() {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ToolRegistry.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender = new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            registry.getAllToolDefinitions();   // 4 registered, 3 visible, 1 mutating tool hidden by its gate
            ToolRegistry.setMaxToolsPerRequest(2);
            registry.getAllToolDefinitions();
            ToolRegistry.logOffering();
            ToolRegistry.logOffering();
            assertEquals(2, appender.list.size());
            String line = appender.list.get(0).getFormattedMessage();
            assertEquals("Tool definitions per request: 2 of 3 visible (debug-agent.llm.max-tools-per-request=2, "
                    + "alphabetical prefix of the tool names); 1 not offered by the limit; 1 hidden by the mutating-tool gate", line);
            ToolRegistry.setMaxToolsPerRequest(0);
            registry.getAllToolDefinitions();   // production logs right after the definitions are built
            ToolRegistry.logOffering();
            assertEquals(2, appender.list.size(), "no line without a limit");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void offeredToolsKeepTheirAnswerShapeAndCarryNoNote() throws Exception {
        ToolRegistry.setMaxToolsPerRequest(0);
        assertEquals("\"plain string, not a map\"", executor.execute("delta", "{}"), "a scalar stays a scalar");
        JsonNode object = JSON.readTree(executor.execute("alpha", "{}"));
        assertEquals("a", object.get("value").asText());
        assertFalse(object.has("note"), object.toString());
        // and with a limit, a tool inside the limit is unchanged too
        ToolRegistry.setMaxToolsPerRequest(3);
        assertEquals("\"plain string, not a map\"", executor.execute("delta", "{}"));
    }

    /**
     * The leader's reproduction on a real application, tool by tool: every non-mutating slice of the real
     * inspectors (nothing constructed) - inside the limit its answer carries no not-offered sentence;
     * beyond the limit every answer carries it: on an object under "note" (after a note of the tool's own,
     * like get_http_sessions' tracking hint), on a list or scalar as {"note": ..., "result": ...}, on an
     * error answer next to "error".
     */
    @Test
    void everyRealSliceBeyondTheLimitCarriesTheNoteAndInsideTheLimitKeepsItsShape() throws Exception {
        try (org.springframework.context.support.GenericApplicationContext ctx = new org.springframework.context.support.GenericApplicationContext()) {
            ctx.refresh();
            ToolRegistry real = new ToolRegistry();
            for (Class<?> c : OfferedToolsSmokeTest.inspectorClasses()) {
                real.register(OfferedToolsSmokeTest.newInspector(c, ctx));
            }
            String sentence = "not offered to the model";
            int lists = 0;
            int maps = 0;
            int ownNotes = 0;
            int wider = 0;
            for (String name : new java.util.TreeSet<>(real.getAllToolNames())) {
                ToolMethodInfo info = real.getTool(name);
                Class<?> type = info.getMethod().getReturnType();
                boolean isList = java.util.List.class.isAssignableFrom(type);
                boolean isMap = java.util.Map.class.isAssignableFrom(type);
                boolean isString = type == String.class;
                if (!(isList || isMap || isString) || info.isMutating()) {
                    continue;
                }
                // The budget of this executor is a floor: a slice whose whole answer is longer than 4,000
                // characters (get_metric_trends is 4,011 on GitHub's runner, under 4,000 on a laptop) would
                // be replaced by the generic "result too large" before the note could be checked. The test
                // is about the note, so such a slice is checked with a budget that holds its answer.
                ToolRegistry.setMaxToolsPerRequest(0);
                real.getAllToolDefinitions();
                int size = new ToolExecutor(real, 30, Integer.MAX_VALUE).execute(name, "{}").length();
                int budget = Math.max(4000, size + 400);
                if (budget > 4000) {
                    wider++;
                }
                ToolExecutor executor = new ToolExecutor(real, 30, budget);
                String offered = executor.execute(name, "{}");
                assertFalse(offered.contains(sentence), name + " inside the limit carries no note: " + offered);
                JsonNode offeredNode = JSON.readTree(offered);

                ToolRegistry.setMaxToolsPerRequest(1);
                real.getAllToolDefinitions();
                if (real.isOffered(name)) {
                    continue;   // the one alphabetically first tool is inside the limit of 1
                }
                String beyond = executor.execute(name, "{}");
                JsonNode node = JSON.readTree(beyond);
                assertTrue(node.isObject() && node.has("note") && node.get("note").asText().contains(sentence),
                        name + " beyond the limit: " + beyond);
                assertTrue(beyond.length() <= budget, name + " within the budget: " + beyond.length());
                if (isMap) {
                    maps++;
                    if (offeredNode.isObject() && offeredNode.hasNonNull("note")) {
                        ownNotes++;
                        assertTrue(node.get("note").asText().startsWith(offeredNode.get("note").asText()),
                                name + ": the tool's own note stays first: " + node.get("note"));
                        // and the rest of the object is the slice's answer
                        offeredNode.fieldNames().forEachRemaining(k -> assertTrue(node.has(k) || "note".equals(k),
                                name + ": key " + k + " missing beyond the limit: " + beyond));
                    }
                } else if (isList) {
                    lists++;
                    assertTrue(node.has("result") || node.has("error"), name + ": " + beyond);
                }
            }
            ToolRegistry.setMaxToolsPerRequest(0);
            System.out.println("REAL_SLICES lists=" + lists + " maps=" + maps + " mapsWithOwnNote=" + ownNotes
                    + " widerThan4000=" + wider);
            assertTrue(lists >= 20, "list slices checked: " + lists);
            assertTrue(ownNotes >= 1, "an object with a note of its own was checked: " + ownNotes);
        }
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

        // An answer that is not an object cannot carry a key: it comes wrapped, whatever its shape.
        JsonNode scalar = JSON.readTree(executor.execute("delta", "{}"));
        assertEquals(ToolRegistry.notOfferedNote(), scalar.get("note").asText(), scalar.toString());
        assertEquals("plain string, not a map", scalar.get("result").asText(), scalar.toString());
        JsonNode smallArray = JSON.readTree(executor.execute("gamma", "{}"));
        assertEquals(ToolRegistry.notOfferedNote(), smallArray.get("note").asText(), smallArray.toString());
        assertEquals("c", smallArray.path("result").path("value").asText("c"), smallArray.toString());

        // The limit is not a permission: the mutating gate still refuses on its own.
        assertEquals("{\"error\":\"beta is " + ToolRegistry.MUTATING_DISABLED + "\"}", executor.execute("beta", "{}"));
    }
}
