package com.debugagent.tool;

import com.debugagent.engine.ChatCallback;
import com.debugagent.engine.DebugAgentEngine;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.tool.annotation.DebugTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 tool result formatting through the real {@link ToolExecutor}: results within the budget are
 * returned untouched, results over the budget are trimmed by shape (arrays, strings, depth, rounds)
 * into valid JSON, and the fallback object never exceeds the budget.
 */
class ToolResultFormattingM6Test {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SUFFIX_MARK = "[truncated, total ";
    private static final String DEPTH_MARK = "[object, depth limit]";

    private HttpServer mockLlm;

    @AfterEach
    void tearDown() {
        if (mockLlm != null) {
            mockLlm.stop(0);
            mockLlm = null;
        }
    }

    /** A tool whose result is set per test: whatever the test returns is what the engine writes. */
    static class ProbeTool {
        Object value;

        @DebugTool(description = "Returns the configured value (M6 formatting probe).")
        public Object probe() {
            return value;
        }
    }

    static class HugeTools {
        @DebugTool(description = "Returns a huge result.")
        public Object hugeA() {
            return Map.of("rows", rows(2000, 100));
        }

        @DebugTool(description = "Returns another huge result.")
        public Object hugeB() {
            return Map.of("pad", "p".repeat(80_000), "rows", rows(300, 300));
        }
    }

    static List<Map<String, Object>> rows(int count, int payload) {
        return rows(count, payload, null);
    }

    static List<Map<String, Object>> rows(int count, int payload, String extraKey) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", i);
            item.put("p", "x".repeat(payload));
            if (extraKey != null) {
                item.put(extraKey, "y".repeat(700));
            }
            out.add(item);
        }
        return out;
    }

    private static ToolExecutor executor(Object result) {
        return executor(result, ToolExecutor.DEFAULT_MAX_RESULT_CHARS);
    }

    private static ToolExecutor executor(Object result, int maxResultChars) {
        ProbeTool probe = new ProbeTool();
        probe.value = result;
        ToolRegistry registry = new ToolRegistry();
        registry.register(probe);
        return new ToolExecutor(registry, 5, maxResultChars);
    }

    private static String run(Object result) throws Exception {
        return executor(result).execute("probe", "{}");
    }

    private static String repeat(String s, int times) {
        return String.join("", java.util.Collections.nCopies(times, s));
    }

    /** True when every UTF-16 surrogate in the text is part of a well-formed pair. */
    private static boolean hasLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    // ==================== Within budget: untouched ====================

    @Test
    void withinBudgetReturnedUntouchedIncludingMultibyteAndSixtyItems() throws Exception {
        Map<String, Object> small = new LinkedHashMap<>();
        small.put("status", "ok");
        small.put("items", java.util.stream.IntStream.range(0, 30).boxed().toList());
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("a", 1);
        nested.put("b", java.util.Arrays.asList(true, null, "x"));
        nested.put("c", Map.of("d", "汉字😀"));
        small.put("nested", nested);
        String out = run(small);
        assertEquals(JSON.writeValueAsString(small), out, "within budget must be the plain serialization");
        assertFalse(out.contains("truncated"));

        // 60 short items (~700 chars): complete, not cut to 20
        List<String> sixty = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            sixty.add(String.format("item-%03d", i));
        }
        out = run(Map.of("items", sixty));
        assertEquals(60, JSON.readTree(out).get("items").size());
        assertEquals(JSON.writeValueAsString(Map.of("items", sixty)), out);

        // Top-level list within budget stays a list
        List<Map<String, Object>> ten = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ten.add(Map.of("n", i));
        }
        out = run(ten);
        assertTrue(out.startsWith("["), out);
        assertEquals(JSON.writeValueAsString(ten), out);

        // 3 x 3000-char strings (~9000 chars): within the 12000 default, untouched
        List<String> three = List.of("s".repeat(3000), "s".repeat(3000), "s".repeat(3000));
        out = run(three);
        assertEquals(JSON.writeValueAsString(three), out);

        // The tool's own "truncated" key is kept when nothing is trimmed
        Map<String, Object> flagged = new LinkedHashMap<>();
        flagged.put("truncated", true);
        flagged.put("rows", rows(10, 20));
        out = run(flagged);
        assertEquals(JSON.writeValueAsString(flagged), out);
        assertTrue(JSON.readTree(out).get("truncated").asBoolean());
    }

    @Test
    void defaultBudgetIs12000NotTheOld8000() throws Exception {
        // 11000 chars: over the old 8000 cut, under the 12000 budget -> untouched
        String out = run(Map.of("pad", "p".repeat(11000)));
        assertEquals(JSON.writeValueAsString(Map.of("pad", "p".repeat(11000))), out);
        assertFalse(out.contains(SUFFIX_MARK));

        // 15000 chars: over the 12000 budget -> the pad is trimmed to 2000 plus the suffix
        out = run(Map.of("pad", "p".repeat(15000)));
        JsonNode node = JSON.readTree(out);
        assertEquals("p".repeat(2000) + "\u2026 [truncated, total 15000 chars]", node.get("pad").asText());
        assertTrue(node.get("truncated").asBoolean());
        assertTrue(out.length() <= 12000);
    }

    // ==================== Shape trimming ====================

    @Test
    void arrayOf100KeepsFirst20WithSiblingCountAndTopLevelFlag() throws Exception {
        Map<String, Object> result = Map.of("rows", rows(100, 200), "meta", "m");
        String out = run(result);
        JsonNode node = JSON.readTree(out);
        assertEquals(20, node.get("rows").size());
        assertEquals(80, node.get("rows_truncated").asInt());
        assertTrue(node.get("truncated").asBoolean());
        assertEquals("m", node.get("meta").asText());
        assertEquals(200, node.get("rows").get(19).get("p").asText().length(), "kept items are whole");
        assertTrue(out.length() <= 12000);
    }

    @Test
    void nestedArraysAndLongStringsAreTrimmedRecursively() throws Exception {
        List<Map<String, Object>> inner = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            inner.add(Map.of("c", "z".repeat(50)));
        }
        Map<String, Object> result = Map.of("a", Map.of("b", inner), "pad", "p".repeat(13000));
        JsonNode node = JSON.readTree(run(result));
        assertEquals(20, node.get("a").get("b").size());
        assertEquals(40, node.get("a").get("b_truncated").asInt());
        assertEquals("p".repeat(2000) + "\u2026 [truncated, total 13000 chars]", node.get("pad").asText());
        assertTrue(node.get("truncated").asBoolean());

        Map<String, Object> strings = Map.of("t1", "a".repeat(5000), "t2", "b".repeat(5000), "t3", "c".repeat(5000));
        node = JSON.readTree(run(strings));
        assertEquals("a".repeat(2000) + "\u2026 [truncated, total 5000 chars]", node.get("t1").asText());
        assertEquals("b".repeat(2000) + "\u2026 [truncated, total 5000 chars]", node.get("t2").asText());
        assertEquals("c".repeat(2000) + "\u2026 [truncated, total 5000 chars]", node.get("t3").asText());
        assertTrue(node.get("truncated").asBoolean());
    }

    @Test
    void arrayInsideArrayIsWrappedWithItemsAndItemsTruncated() throws Exception {
        List<Object> outer = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            List<Map<String, Object>> inner = new ArrayList<>();
            for (int i = 0; i < 70; i++) {
                inner.add(Map.of("n", i, "p", "y".repeat(100)));
            }
            outer.add(inner);
        }
        JsonNode node = JSON.readTree(run(Map.of("outer", outer, "meta", "m")));
        for (int k = 0; k < 2; k++) {
            JsonNode wrapper = node.get("outer").get(k);
            assertTrue(wrapper.isObject(), "array inside an array is wrapped: " + wrapper);
            assertEquals(20, wrapper.get("items").size());
            assertEquals(50, wrapper.get("items_truncated").asInt());
        }
        assertEquals("m", node.get("meta").asText());
        assertTrue(node.get("truncated").asBoolean());
    }

    @Test
    void depthSevenIsReplacedAndDepthSixKept() throws Exception {
        Map<String, Object> level6 = new LinkedHashMap<>();
        level6.put("l7", Map.of("deep", true));
        level6.put("keep6", "yes");
        Map<String, Object> result = Map.of(
                "l1", Map.of("l2", Map.of("l3", Map.of("l4", Map.of("l5", Map.of("l6", level6))))),
                "pad", "p".repeat(15000));
        JsonNode node = JSON.readTree(run(result));
        JsonNode level5 = node.get("l1").get("l2").get("l3").get("l4").get("l5");
        assertTrue(level5.isObject(), "level 6 is kept: " + level5);
        assertEquals(DEPTH_MARK, level5.get("l6").asText(), "level 7 is replaced");
        assertTrue(node.get("truncated").asBoolean());

        // A level-6 object holding a level-7 object: the level-7 object is replaced, level 6 kept
        Map<String, Object> level6Object = Map.of("deep", Map.of("x", 1), "keep", "yes");
        result = Map.of("l1", Map.of("l2", Map.of("l3", Map.of("l4", Map.of("l5", level6Object)))), "pad", "p".repeat(13000));
        JsonNode kept = JSON.readTree(run(result)).get("l1").get("l2").get("l3").get("l4").get("l5");
        assertTrue(kept.isObject(), "level 6 is kept: " + kept);
        assertEquals(DEPTH_MARK, kept.get("deep").asText());
        assertEquals("yes", kept.get("keep").asText());
    }

    @Test
    void roundsGo20Then10Then5Then2EachFromTheOriginal() throws Exception {
        // ~1030 chars per item: 20 do not fit, 10 do
        JsonNode node = JSON.readTree(run(Map.of("rows", rows(100, 1000))));
        assertEquals(10, node.get("rows").size());
        assertEquals(90, node.get("rows_truncated").asInt());
        assertEquals(1000, node.get("rows").get(9).get("p").asText().length(), "rounds start from the original");

        // ~2030 chars per item: 10 do not fit, 5 do
        node = JSON.readTree(run(Map.of("rows", rows(100, 2000))));
        assertEquals(5, node.get("rows").size());
        assertEquals(95, node.get("rows_truncated").asInt());
        assertEquals(2000, node.get("rows").get(4).get("p").asText().length());

        // ~2740 chars per item: 5 do not fit (about 13700), 2 do
        node = JSON.readTree(run(Map.of("rows", rows(100, 2000, "b"))));
        assertEquals(2, node.get("rows").size());
        assertEquals(98, node.get("rows_truncated").asInt());
        assertEquals(2000, node.get("rows").get(1).get("p").asText().length());
        assertEquals(700, node.get("rows").get(1).get("b").asText().length());
        assertTrue(node.get("truncated").asBoolean());
    }

    @Test
    void topLevelArrayAndStringAreWrapped() throws Exception {
        JsonNode node = JSON.readTree(run(rows(100, 200)));
        assertTrue(node.isObject(), "a trimmed top-level array becomes an object: " + node);
        assertEquals(20, node.get("items").size());
        assertEquals(80, node.get("items_truncated").asInt());
        assertTrue(node.get("truncated").asBoolean());
        assertEquals(3, node.size());

        // 5 items only, but the strings inside are trimmed: items + truncated, no items_truncated
        node = JSON.readTree(run(List.of("s".repeat(3000), "s".repeat(3000), "s".repeat(3000),
                "s".repeat(3000), "s".repeat(3000))));
        assertTrue(node.isObject());
        assertEquals(5, node.get("items").size());
        assertEquals("s".repeat(2000) + "\u2026 [truncated, total 3000 chars]", node.get("items").get(0).asText());
        assertFalse(node.has("items_truncated"));
        assertTrue(node.get("truncated").asBoolean());
        assertEquals(2, node.size());

        node = JSON.readTree(run("x".repeat(50000)));
        assertEquals("x".repeat(2000) + "\u2026 [truncated, total 50000 chars]", node.get("result").asText());
        assertTrue(node.get("truncated").asBoolean());
        assertEquals(2, node.size());
    }

    @Test
    void formatterKeysWinOverTheToolsOwnKeysAfterTrimming() throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows(100, 200));
        result.put("rows_truncated", "stale");
        result.put("truncated", false);
        JsonNode node = JSON.readTree(run(result));
        assertTrue(node.get("truncated").asBoolean(), "the formatter's truncated flag wins whatever the key order");
        assertEquals(80, node.get("rows_truncated").asInt(), "the formatter's count wins even when the tool's key comes after rows");
        assertEquals(20, node.get("rows").size());

        // The tool's own key before the array: same result
        Map<String, Object> reversed = new LinkedHashMap<>();
        reversed.put("rows_truncated", "stale");
        reversed.put("truncated", false);
        reversed.put("rows", rows(100, 200));
        node = JSON.readTree(run(reversed));
        assertTrue(node.get("truncated").asBoolean());
        assertEquals(80, node.get("rows_truncated").asInt());
        assertEquals(20, node.get("rows").size());
    }

    // ==================== Fallback ====================

    static Map<String, Object> wide() {
        Map<String, Object> wide = new LinkedHashMap<>();
        for (int i = 0; i < 4000; i++) {
            wide.put(String.format("k%04d", i), "v".repeat(10));
        }
        return wide;
    }

    @Test
    void fallbackIsAValidObjectWithinBudgetWithTheRightPreview() throws Exception {
        Map<String, Object> wide = wide();
        ToolExecutor executor = executor(wide);
        String plain = executor.unformattedJson(wide);
        String out = executor.execute("probe", "{}");
        JsonNode node = JSON.readTree(out);
        assertEquals("result too large", node.get("error").asText());
        assertEquals(plain.length(), node.get("chars").asInt());
        String preview = node.get("preview").asText();
        assertEquals(2001, preview.length());
        assertTrue(preview.endsWith("\u2026"));
        assertEquals(plain.substring(0, 2000), preview.substring(0, 2000));
        assertEquals(3, node.size());
        assertTrue(out.length() <= 12000, "fallback must fit the budget: " + out.length());
    }

    // ==================== Multibyte ====================

    @Test
    void cjkAndEmojiAreCutByCharacterNeverSplit() throws Exception {
        Map<String, Object> cjk = Map.of("日志", repeat("汉字", 3000), "配置", repeat("中文", 3000), "说明", repeat("文本", 3000));
        String out = run(cjk);
        JsonNode node = JSON.readTree(out);
        assertEquals(repeat("汉字", 1000) + "\u2026 [truncated, total 6000 chars]", node.get("日志").asText());
        assertEquals(repeat("中文", 1000) + "\u2026 [truncated, total 6000 chars]", node.get("配置").asText());
        assertTrue(out.length() <= 12000);
        assertFalse(hasLoneSurrogate(out));

        // The 2000th UTF-16 unit is the low surrogate of an emoji: cut one unit earlier
        Map<String, Object> emoji = Map.of("a", "x".repeat(1999) + "😀" + "y".repeat(3000), "b", "z".repeat(9000));
        out = run(emoji);
        node = JSON.readTree(out);
        assertEquals("x".repeat(1999) + "\u2026 [truncated, total 5001 chars]", node.get("a").asText());
        assertFalse(hasLoneSurrogate(out), "the emoji must not be cut in half");
        assertFalse(out.contains("\uFFFD"));
    }

    @Test
    void fallbackWithBudget1000UsesBudgetMinus400ForThePreview() throws Exception {
        ToolExecutor executor = executor(wide(), 1000);
        String out = executor.execute("probe", "{}");
        JsonNode node = JSON.readTree(out);
        assertEquals("result too large", node.get("error").asText());
        assertEquals(601, node.get("preview").asText().length(), "budget 1000 -> 600 characters plus the ellipsis");
        assertTrue(node.get("preview").asText().endsWith("\u2026"));
        assertEquals(3, node.size());
        assertTrue(out.length() <= 1000, "the fallback object must fit the budget: " + out.length());
    }

    @Test
    void fallbackStaysWithinBudgetWhenThePreviewNeedsEscaping() throws Exception {
        // 4000 short keys whose values are single backslashes: no array and no long string to trim,
        // and a preview in which two of every three characters are quotes or backslashes that
        // double when the preview is re-serialized.
        Map<String, Object> backslashes = new LinkedHashMap<>();
        for (int i = 0; i < 4000; i++) {
            backslashes.put(String.valueOf(i), "\\");
        }
        ToolExecutor executor = executor(backslashes, 1000);
        String plain = executor.unformattedJson(backslashes);
        String out = executor.execute("probe", "{}");
        JsonNode node = JSON.readTree(out);
        assertEquals("result too large", node.get("error").asText());
        assertEquals(plain.length(), node.get("chars").asInt());
        assertTrue(node.get("preview").asText().endsWith("\u2026"));
        assertTrue(out.length() <= 1000, "fallback with an escaped preview must fit the budget: " + out.length());
        // 600 characters escaped to more than the budget, so the preview was halved once: 300 + the ellipsis
        assertEquals(301, node.get("preview").asText().length());
        assertEquals(plain.substring(0, 300), node.get("preview").asText().substring(0, 300),
                "the halved preview is still the head of the original");
    }

    // ==================== Budget setting ====================

    @Test
    void budgetTextIsParsedAndClamped() {
        assertEquals(12000, ToolResultFormatter.parseBudget(null));
        assertEquals(12000, ToolResultFormatter.parseBudget(""));
        assertEquals(12000, ToolResultFormatter.parseBudget("   "));
        assertEquals(12000, ToolResultFormatter.parseBudget("abc"));
        assertEquals(12000, ToolResultFormatter.parseBudget("1500.7"), "a float is not an integer");
        assertEquals(12000, ToolResultFormatter.parseBudget("1.0"), "even an integral float is not an integer");
        assertEquals(12000, ToolResultFormatter.parseBudget("1e3"), "exponent notation is not an integer");
        assertEquals(12000, ToolResultFormatter.parseBudget("1_000"), "digit separators are not integers");
        assertEquals(12000, ToolResultFormatter.parseBudget(" 500 "), "the value is not trimmed");
        assertEquals(12000, ToolResultFormatter.parseBudget("１２３"), "full-width digits are not ASCII digits");
        assertEquals(12000, ToolResultFormatter.parseBudget("١٢٣"), "Arabic-Indic digits are not ASCII digits");
        assertEquals(12000, ToolResultFormatter.parseBudget("12abc"));
        assertEquals(1000, ToolResultFormatter.parseBudget("100"));
        assertEquals(1000, ToolResultFormatter.parseBudget("0"));
        assertEquals(1000, ToolResultFormatter.parseBudget("-5"));
        assertEquals(1000, ToolResultFormatter.parseBudget("1000"));
        assertEquals(12000, ToolResultFormatter.parseBudget("12000"));
        assertEquals(1000, ToolResultFormatter.parseBudget("+500"), "a leading plus is an integer (clamped)");
        assertEquals(1000, ToolResultFormatter.parseBudget("0500"), "leading zeros are the integer 500 (clamped)");
        assertEquals(1500, ToolResultFormatter.parseBudget("+1500"));
        assertEquals(100000, ToolResultFormatter.parseBudget("100000"));
        assertEquals(100000, ToolResultFormatter.parseBudget("999999"));
        assertEquals(100000, ToolResultFormatter.parseBudget("99999999999"), "an oversized integer clamps rather than failing");
    }

    @Test
    void budgetSettingFlowsThroughTheExecutor() throws Exception {
        // "abc" -> 12000: 11000 characters untouched, 15000 characters trimmed
        ToolExecutor invalid = executor(Map.of("pad", "p".repeat(11000)), ToolResultFormatter.parseBudget("abc"));
        assertEquals(12000, invalid.getMaxResultChars());
        ProbeTool probe = new ProbeTool();
        probe.value = Map.of("pad", "p".repeat(11000));
        assertEquals(invalid.unformattedJson(probe.value), invalid.execute("probe", "{}"));

        // "1500.7" -> 12000 as well
        assertEquals(12000, ToolResultFormatter.parseBudget("1500.7"));

        // "999999" -> 100000: 50000 characters untouched
        ToolExecutor high = executor(Map.of("pad", "p".repeat(50000)), ToolResultFormatter.parseBudget("999999"));
        assertEquals(100000, high.getMaxResultChars());
        probe.value = Map.of("pad", "p".repeat(50000));
        assertEquals(high.unformattedJson(probe.value), high.execute("probe", "{}"));

        // "100" and "0" -> 1000: 100 rows of ~140 characters keep 5 to fit
        for (String raw : new String[]{"100", "0"}) {
            ToolExecutor low = executor(Map.of("rows", rows(100, 120)), ToolResultFormatter.parseBudget(raw));
            assertEquals(1000, low.getMaxResultChars(), raw);
            String out = low.execute("probe", "{}");
            JsonNode node = JSON.readTree(out);
            assertEquals(5, node.get("rows").size(), raw);
            assertEquals(95, node.get("rows_truncated").asInt(), raw);
            assertTrue(out.length() <= 1000, raw + ": " + out.length());
        }

        // The public constructor applies the setting's rule to an already numeric value
        assertEquals(12000, new ToolExecutor(new ToolRegistry()).getMaxResultChars());
        assertEquals(1000, new ToolExecutor(new ToolRegistry(), 5, 0).getMaxResultChars(), "0 is clamped up to 1000");
        assertEquals(100000, new ToolExecutor(new ToolRegistry(), 5, 999999).getMaxResultChars());
    }

    @Test
    void springBootWiresTheResultBudgetPropertyIntoTheToolExecutor() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withPropertyValues("debug-agent.llm.api-key=test-key", "debug-agent.tool-result-max-chars=2000")
                .withUserConfiguration(com.debugagent.autoconfigure.DebugAgentAutoConfiguration.class)
                .run(ctx -> {
                    ToolExecutor executor = ctx.getBean(ToolExecutor.class);
                    assertEquals(2000, executor.getMaxResultChars());
                    ProbeTool probe = new ProbeTool();
                    probe.value = Map.of("rows", rows(100, 800));
                    ToolRegistry registry = new ToolRegistry();
                    registry.register(probe);
                    ToolExecutor sized = new ToolExecutor(registry, 5, executor.getMaxResultChars());
                    String out = sized.execute("probe", "{}");
                    assertTrue(out.length() <= 2000, "budget from the context is applied: " + out.length());
                    assertEquals(2, JSON.readTree(out).get("rows").size());
                    assertEquals(98, JSON.readTree(out).get("rows_truncated").asInt());
                });
    }

    // ==================== Numbers and the tool's own object ====================

    @Test
    void numbersKeepExactDigitsAndTheResultObjectIsNotMutated() throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("big", 9007199254740993L);
        result.put("dec", new java.math.BigDecimal("1.00"));
        result.put("sci", new java.math.BigDecimal("1E+5"));
        result.put("d", 0.1);
        result.put("f", 1.5f);
        result.put("rows", rows(100, 200));
        Map<String, Object> unmodifiable = java.util.Collections.unmodifiableMap(result);
        List<Map<String, Object>> unmodifiableRows = java.util.Collections.unmodifiableList(rows(100, 200));
        Map<String, Object> outer = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(Map.of(
                "big", 9007199254740993L, "dec", new java.math.BigDecimal("1.00"), "sci", new java.math.BigDecimal("1E+5"),
                "d", 0.1, "f", 1.5f, "rows", unmodifiableRows)));

        ToolExecutor executor = executor(outer);
        String plain = executor.unformattedJson(outer);
        String out = executor.execute("probe", "{}");
        JsonNode node = JSON.readTree(out);
        assertTrue(node.get("truncated").asBoolean());
        for (String key : new String[]{"big", "dec", "sci", "d", "f"}) {
            String token = "\"" + key + "\":" + plain.substring(plain.indexOf("\"" + key + "\":") + key.length() + 3)
                    .split("[,}]")[0];
            assertTrue(out.contains(token), "number text must be unchanged, expected " + token + " in " + out);
        }
        assertEquals(20, node.get("rows").size());
        // The tool's own containers are untouched
        assertEquals(6, outer.size());
        assertEquals(100, unmodifiableRows.size());
        assertEquals(200, unmodifiableRows.get(99).get("p").toString().length());
    }

    // ==================== Real engine path (including the concurrent read-only path) ====================

    @Test
    void engineWritesToolMessagesWithinBudgetValidJsonAndMarkedTruncated() throws Exception {
        List<String> capturedBodies = new CopyOnWriteArrayList<>();
        AtomicInteger llmRound = new AtomicInteger();
        mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            capturedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String sse;
            if (llmRound.incrementAndGet() == 1) {
                // Two read-only calls in one turn -> they take the concurrent M5 path
                sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":["
                        + "{\"index\":0,\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"huge_a\",\"arguments\":\"{}\"}},"
                        + "{\"index\":1,\"id\":\"call_b\",\"type\":\"function\",\"function\":{\"name\":\"huge_b\",\"arguments\":\"{}\"}}"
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
        mockLlm.start();
        int port = mockLlm.getAddress().getPort();

        ToolRegistry registry = new ToolRegistry();
        registry.register(new HugeTools());
        com.debugagent.autoconfigure.DebugAgentProperties props = new com.debugagent.autoconfigure.DebugAgentProperties();
        props.getLlm().setBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.getLlm().setApiKey("test-key");
        props.getLlm().setModel("test-model");
        OpenAiClient client = new OpenAiClient(props.getLlm().getBaseUrl(), "test-key", 5, 0, 10, 10);
        DebugAgentEngine engine = new DebugAgentEngine(client, registry, new ToolExecutor(registry, 5), props);

        List<String> toolResults = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        engine.chat("run huge tools", "m6-session", new ChatCallback() {
            @Override public void onContent(String chunk) {}
            @Override public void onToolStart(String toolName, String arguments) {}
            @Override public void onToolResult(String toolName, String result) { toolResults.add(result); }
            @Override public void onComplete() { done.countDown(); }
            @Override public void onError(String error) { done.countDown(); }
        });
        assertTrue(done.await(10, TimeUnit.SECONDS), "chat did not finish");
        assertEquals(2, capturedBodies.size());

        assertEquals(2, toolResults.size());
        for (String result : toolResults) {
            assertTrue(result.length() <= 12000, "tool result within budget, got " + result.length());
            JsonNode node = JSON.readTree(result);
            assertTrue(node.get("truncated").asBoolean(), "trimmed result is marked: " + result.substring(0, 80));
        }
        // The tool messages the engine actually sent to the model
        JsonNode round2 = JSON.readTree(capturedBodies.get(1));
        int toolMessages = 0;
        for (JsonNode msg : round2.get("messages")) {
            if ("tool".equals(msg.get("role").asText())) {
                toolMessages++;
                String content = msg.get("content").asText();
                assertTrue(content.length() <= 12000, "tool message within budget, got " + content.length());
                assertTrue(JSON.readTree(content).get("truncated").asBoolean());
            }
        }
        assertEquals(2, toolMessages);
    }
}
