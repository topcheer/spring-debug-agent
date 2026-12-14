package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract {@code get_log_buffer}, tool name {@code get_recent_logs} in Spring (docs/design/m8-rules.md):
 * the top-level array becomes an object; the parameters of the contract are added, the old ones stay.
 */
class RecentLogsContractM8Test {

    private static final List<String> COMMON = List.of("total", "returned", "entries", "filters");

    @Test
    void withDefaultArgumentsEveryCommonKeyIsThere() throws Exception {
        JsonNode r = M8ToolCalls.call(new LogInspector(), "get_recent_logs");
        assertTrue(r.isObject(), "the top-level array becomes an object: " + r);
        for (String key : COMMON) {
            assertTrue(r.has(key), "common key " + key + " missing: " + r);
        }
        assertTrue(r.get("total").isInt() && r.get("returned").isInt(), r.toString());
        assertTrue(r.get("entries").isArray(), r.toString());
        for (String filter : List.of("level", "source", "contains", "since_seconds", "limit")) {
            assertTrue(r.get("filters").has(filter), "filters." + filter + " missing: " + r);
        }
        // Contract correction of 2026-12-14 20:28: limit defaults to 20 (50 overran the M6 budget on chatty hosts).
        assertEquals(20, r.get("filters").get("limit").asInt(), r.toString());
        assertTrue(r.get("returned").asInt() <= 20, "limit defaults to 20: " + r);
    }

    @Test
    void theDefaultLimitIsTwentyEntries() throws Exception {
        LogInspector inspector = new LogInspector(); // attaches its appender first
        Logger logger = LoggerFactory.getLogger("m8.recent.default");
        for (int i = 0; i < 25; i++) {
            logger.warn("m8 default entry {}", i);
        }
        JsonNode r = M8ToolCalls.call(inspector, "get_recent_logs", "{\"source\":\"m8.recent.default\"}");
        assertTrue(r.get("total").asInt() >= 25, "the buffer also holds other loggers' entries: " + r);
        assertEquals(20, r.get("returned").asInt(), r.toString());
        assertEquals(20, r.get("filters").get("limit").asInt(), r.toString());
        assertEquals("m8 default entry 24", r.get("entries").get(0).get("message").asText(), "newest first: " + r);

        // max_entries is the other name of limit and the range stays 1 to 200.
        JsonNode byOldName = M8ToolCalls.call(inspector, "get_recent_logs", "{\"source\":\"m8.recent.default\",\"max_entries\":200}");
        assertEquals(25, byOldName.get("returned").asInt(), byOldName.toString());
        assertEquals(200, byOldName.get("filters").get("limit").asInt(), byOldName.toString());
        JsonNode capped = M8ToolCalls.call(inspector, "get_recent_logs", "{\"source\":\"m8.recent.default\",\"limit\":500}");
        assertEquals(200, capped.get("filters").get("limit").asInt(), "the range stays 1 to 200: " + capped);
        JsonNode floored = M8ToolCalls.call(inspector, "get_recent_logs", "{\"source\":\"m8.recent.default\",\"limit\":0}");
        assertEquals(1, floored.get("filters").get("limit").asInt(), floored.toString());
    }

    @Test
    void theFiltersAreAppliedAndReported() throws Exception {
        LogInspector inspector = new LogInspector(); // attaches its appender first
        Logger logger = LoggerFactory.getLogger("m8.recent.logs");
        logger.info("m8 info entry alpha");
        logger.warn("m8 warn entry beta");
        logger.error("m8 error entry gamma");

        JsonNode r = M8ToolCalls.call(inspector, "get_recent_logs",
                "{\"source\":\"m8.recent.logs\",\"contains\":\"entry\",\"level\":\"info\"}");
        assertTrue(r.get("total").asInt() >= 3, r.toString());
        assertTrue(r.get("returned").asInt() >= 3, r.toString());
        assertEquals("info", r.get("filters").get("level").asText(), r.toString());
        assertEquals("m8.recent.logs", r.get("filters").get("source").asText(), r.toString());
        assertEquals("entry", r.get("filters").get("contains").asText(), r.toString());
        assertTrue(r.get("filters").get("since_seconds").isNull(), r.toString());
        // Newest first.
        assertTrue(r.get("entries").get(0).get("message").asText().contains("gamma"), "newest first: " + r);
        for (JsonNode entry : r.get("entries")) {
            assertEquals("m8.recent.logs", entry.get("source").asText(), entry.toString());
            assertEquals(entry.get("logger").asText(), entry.get("source").asText(), entry.toString());
            assertTrue(entry.has("exception"), "exception is there, null when there was none: " + entry);
            Instant.parse(entry.get("timestamp").asText());
        }
    }

    @Test
    void limitAndTheOldMaxEntriesBothWorkAndTheLevelFloorApplies() throws Exception {
        LogInspector inspector = new LogInspector(); // attaches its appender first
        Logger logger = LoggerFactory.getLogger("m8.recent.limits");
        for (int i = 0; i < 12; i++) {
            logger.info("m8 limit entry {}", i);
        }
        JsonNode byLimit = M8ToolCalls.call(inspector, "get_recent_logs",
                "{\"source\":\"m8.recent.limits\",\"level\":\"info\",\"limit\":5}");
        assertEquals(5, byLimit.get("returned").asInt(), byLimit.toString());
        assertEquals(5, byLimit.get("filters").get("limit").asInt(), byLimit.toString());

        JsonNode byOldName = M8ToolCalls.call(inspector, "get_recent_logs",
                "{\"source\":\"m8.recent.limits\",\"level\":\"info\",\"max_entries\":3}");
        assertEquals(3, byOldName.get("returned").asInt(), "the old parameter stays: " + byOldName);

        JsonNode errorsOnly = M8ToolCalls.call(inspector, "get_recent_logs",
                "{\"source\":\"m8.recent.limits\",\"level\":\"error\"}");
        assertEquals(0, errorsOnly.get("returned").asInt(), "no ERROR among the INFO entries: " + errorsOnly);
        LoggerFactory.getLogger("m8.recent.limits").error("m8 error entry delta");
        errorsOnly = M8ToolCalls.call(inspector, "get_recent_logs",
                "{\"source\":\"m8.recent.limits\",\"level\":\"error\"}");
        assertEquals(1, errorsOnly.get("returned").asInt(), errorsOnly.toString());
        assertEquals("m8 error entry delta", errorsOnly.get("entries").get(0).get("message").asText(), errorsOnly.toString());
        for (JsonNode entry : errorsOnly.get("entries")) {
            assertEquals("ERROR", entry.get("level").asText(), errorsOnly.toString());
        }

        List<String> parameters = M8ToolCalls.parameterNames(new LogInspector(), "get_recent_logs");
        for (String name : List.of("limit", "level", "source", "contains", "since_seconds", "max_entries")) {
            assertTrue(parameters.contains(name), "parameter " + name + " missing: " + parameters);
        }
    }
}
