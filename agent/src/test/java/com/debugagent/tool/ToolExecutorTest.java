package com.debugagent.tool;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolExecutorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A diagnostic tool that dies with an Error, and one that throws a checked-style Exception. */
    public static final class BrokenTools {

        @DebugTool(description = "always throws an Error")
        public String boom() {
            throw new AssertionError("kaboom");
        }

        @DebugTool(description = "always throws an Exception")
        public String crash() {
            throw new IllegalStateException("illegal state");
        }

        @DebugTool(description = "returns quotes and newlines")
        public String messy() {
            return "a\"b\nc";
        }

        @DebugTool(description = "ok")
        public String ok() {
            return "fine";
        }

        @DebugTool(description = "needs a keyword")
        public String needsKeyword(@ToolParam(description = "kw", required = true) String keyword) {
            return "got " + keyword;
        }
    }

    private static ToolExecutor executor() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new BrokenTools());
        return new ToolExecutor(registry);
    }

    @Test
    void toolThatThrowsErrorIsReportedAsErrorMapNotPropagated() throws Exception {
        String result = executor().execute("boom", "{}");
        JsonNode node = JSON.readTree(result);
        assertTrue(node.has("error"), "an Error must come back as {\"error\": ...}, got: " + result);
        assertTrue(node.get("error").asText().contains("kaboom"), result);
        assertTrue(node.get("error").asText().contains("boom"), result);
    }

    @Test
    void toolThatThrowsExceptionIsReportedAsErrorMap() throws Exception {
        JsonNode node = JSON.readTree(executor().execute("crash", "{}"));
        assertTrue(node.get("error").asText().contains("illegal state"));
    }

    @Test
    void unknownToolIsReportedAsErrorMap() throws Exception {
        JsonNode node = JSON.readTree(executor().execute("no_such_tool_exists", "{}"));
        assertTrue(node.get("error").asText().contains("Unknown tool"));
    }

    @Test
    void malformedArgumentsAreReportedAsErrorMap() throws Exception {
        JsonNode node = JSON.readTree(executor().execute("ok", "{not json"));
        assertTrue(node.has("error"));
    }

    @Test
    void omittedRequiredParameterIsAValidationErrorNeverAToolCrash() throws Exception {
        // {} and a blank value are both "omitted": the body used to receive null and die on keyword.toLowerCase()
        assertEquals("{\"error\":\"keyword is required\"}", executor().execute("needs_keyword", "{}"));
        assertEquals("{\"error\":\"keyword is required\"}", executor().execute("needs_keyword", "{\"keyword\": \"  \"}"));
        assertEquals("\"got x\"", executor().execute("needs_keyword", "{\"keyword\":\"x\"}"));
    }

    @Test
    void successfulResultsAreUnchangedAndErrorJsonStaysValid() throws Exception {
        assertEquals("\"fine\"", executor().execute("ok", "{}"));
        assertEquals("\"a\\\"b\\nc\"", executor().execute("messy", "{}"));
    }
}
