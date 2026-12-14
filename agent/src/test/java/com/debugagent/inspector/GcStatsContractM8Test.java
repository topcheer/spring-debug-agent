package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract {@code get_gc_stats} (docs/design/m8-rules.md): the top-level array becomes an object with the
 * common keys; the array the tool returned before moves to {@code spring.collectors} unchanged.
 */
class GcStatsContractM8Test {

    private static final List<String> COMMON =
            List.of("collection_count", "generation_counts", "pause_total_ms", "heap_size_bytes", "last_gc", "error");

    @Test
    void theAnswerIsAnObjectWithEveryCommonKeyAndTheOldArrayUnderSpring() throws Exception {
        JsonNode r = M8ToolCalls.call(new JvmInspector(), "get_gc_stats");

        assertTrue(r.isObject(), "the top-level array becomes an object: " + r);
        for (String key : COMMON) {
            assertTrue(r.has(key), "common key " + key + " missing: " + r);
        }
        JsonNode collectors = r.path("spring").path("collectors");
        assertTrue(collectors.isArray() && collectors.size() > 0, "spring.collectors: " + r);
        long counts = 0;
        long times = 0;
        for (JsonNode collector : collectors) {
            // The per-collector entry exactly as before M8.
            assertEquals("name", collector.fieldNames().next(), collector.toString());
            assertTrue(collector.has("collectionCount") && collector.has("collectionTimeMs") && collector.has("memoryPools"),
                    collector.toString());
            counts += collector.get("collectionCount").asLong();
            times += collector.get("collectionTimeMs").asLong();
            assertEquals(collector.get("collectionCount").asLong(),
                    r.get("generation_counts").get(collector.get("name").asText()).asLong(), r.toString());
        }
        assertEquals(counts, r.get("collection_count").asLong(), r.toString());
        assertEquals(times, r.get("pause_total_ms").asLong(), r.toString());
        assertTrue(r.get("heap_size_bytes").asLong() > 0, r.toString());
        assertTrue(r.get("last_gc").isNull(), "last_gc is null on the JVM: " + r);
        assertTrue(r.get("error").isNull(), r.toString());
        assertEquals(true, r.path("spring").get("pause_time_is_upper_bound").asBoolean(),
                "the JVM reports the collector's elapsed time, an upper bound of the stop time: " + r);
    }
}
